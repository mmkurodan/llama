package com.micklab.llama;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfRenderer;
import android.os.BatteryManager;
import android.os.ParcelFileDescriptor;
import android.content.res.AssetManager;
import android.util.Base64;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.UUID;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ollama-compatible API server that provides /api/* plus llama.cpp WebUI-compatible routes.
 * Uses registered Configurations as model names.
 * Uses ModelManager for unified model management with busy state.
 */
public class OllamaApiServer {
    private static final String TAG = "OllamaApiServer";
    public static final int DEFAULT_PORT = 11434;
    private static final String PREFS_NAME = "ollama_prefs";
    private static final String PREF_LOG_LEVEL = "log_level";
    private static final int LOG_LEVEL_MAX_DEBUG = 0;
    private static final int MAX_BUSY_QUEUE_SIZE = 10;
    // Busy-queue max wait is user-configurable (Settings). Default 600s; a stored value of
    // 0 (or negative) means "wait indefinitely" until the slot frees or a model reset is requested.
    private static final String PREF_BUSY_QUEUE_WAIT_SECONDS = "busy_queue_wait_seconds";
    private static final int DEFAULT_BUSY_QUEUE_WAIT_SECONDS = 600;
    private static final long BUSY_QUEUE_WAIT_UNLIMITED = Long.MAX_VALUE;
    private static final long BUSY_QUEUE_POLL_INTERVAL_MS = 100L;
    private static final String DEFAULT_CONFIG_NAME = "default";
    private static final String SERVER_ROLE_MODEL = "model";
    private static final String SERVER_ROLE_ROUTER = "router";
    private static final String WEBUI_ASSET_ROOT = "webui/";
    private static final String MTMD_MEDIA_MARKER = "<__media__>";
    private static final int MAX_REMOTE_MEDIA_BYTES = 10 * 1024 * 1024;
    // Hard cap on a single request body. Guards against a malicious/buggy Content-Length (or a huge
    // inline base64 image) allocating an unbounded buffer and OOM-killing the app.
    private static final int MAX_REQUEST_BODY_BYTES = 64 * 1024 * 1024;
    // /api/import/gguf: Base64 encoded GGUF. 256 MB covers ~190 MB binary model.
    private static final int MAX_IMPORT_BODY_BYTES = 256 * 1024 * 1024;
    private static final String BUILD_INFO = "llama.cpp build 8653 (1f34806c441f335f7d66e56fdb8ab3f5d09684e9)";
    private static final Map<String, String> WEBUI_CONTENT_TYPES;

    static {
        Map<String, String> contentTypes = new HashMap<>();
        contentTypes.put("index.html", "text/html; charset=utf-8");
        contentTypes.put("bundle.js", "application/javascript; charset=utf-8");
        contentTypes.put("bundle.css", "text/css; charset=utf-8");
        contentTypes.put("loading.html", "text/html; charset=utf-8");
        // PWA assets
        contentTypes.put("manifest.webmanifest", "application/manifest+json; charset=utf-8");
        contentTypes.put("sw.js", "application/javascript; charset=utf-8");
        contentTypes.put("icon-192.png", "image/png");
        contentTypes.put("icon-512.png", "image/png");
        contentTypes.put("icon-512-maskable.png", "image/png");
        contentTypes.put("swagger.html", "text/html; charset=utf-8");
        // App extensions for the WebUI: download confirm/progress + UI translation
        contentTypes.put("app-ext.js", "application/javascript; charset=utf-8");
        WEBUI_CONTENT_TYPES = Collections.unmodifiableMap(contentTypes);
    }

    // CORS header values — centralised so a future settings toggle (enable/disable, allowed-origins)
    // touches one place without requiring a structural redesign.
    private static final String CORS_ALLOW_ORIGIN  = "Access-Control-Allow-Origin: *";
    private static final String CORS_ALLOW_METHODS = "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS";
    private static final String CORS_ALLOW_HEADERS =
            "Access-Control-Allow-Headers: Authorization, Content-Type, X-Api-Key, Anthropic-Version";
    private static final String CORS_MAX_AGE       = "Access-Control-Max-Age: 86400";
    // SharedPreference key — mirrored in SettingsActivity with the same string value.
    static final String PREF_CORS_ENABLED = "cors_enabled";

    private final Context context;
    private final ConfigurationManager configManager;
    private final ModelManager modelManager;
    
    private volatile ServerSocket serverSocket;
    private ExecutorService executorService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private static final Object TOKEN_COMPLETE = new Object();
    private final Map<String, byte[]> webUiAssetCache = new ConcurrentHashMap<>();
    
    // Track active client connections for disconnectAll
    private final java.util.Set<Socket> activeConnections = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final AtomicInteger waitingRequestCount = new AtomicInteger(0);

    private static class TokenError {
        final String error;
        TokenError(String error) {
            if (error == null) {
                this.error = "unknown error";
            } else {
                String trimmed = error.trim();
                this.error = trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed) ? "unknown error" : error;
            }
        }
    }
    
    private static String stripResponseMarkers(String text) {
        return ResponseMarkerSanitizer.stripResponseMarkers(text);
    }

    private static final class PreparedMessages {
        final JSONArray messages;
        final List<byte[]> mediaFiles;

        PreparedMessages(JSONArray messages, List<byte[]> mediaFiles) {
            this.messages = messages;
            this.mediaFiles = mediaFiles;
        }

        boolean hasMedia() {
            return mediaFiles != null && !mediaFiles.isEmpty();
        }

        byte[][] toMediaArray() {
            if (!hasMedia()) {
                return new byte[0][];
            }
            return mediaFiles.toArray(new byte[0][]);
        }
    }

    private static final class RequestedModalities {
        final boolean vision;
        final boolean audio;

        RequestedModalities(boolean vision, boolean audio) {
            this.vision = vision;
            this.audio = audio;
        }
    }

    private static final class InvalidMediaException extends Exception {
        InvalidMediaException(String message) {
            super(message);
        }

        InvalidMediaException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static JSONObject copyJsonObject(JSONObject source) throws JSONException {
        JSONObject copy = new JSONObject();
        if (source == null) {
            return copy;
        }
        java.util.Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            copy.put(key, source.opt(key));
        }
        return copy;
    }

    private static byte[] readAllBytesLimited(InputStream inputStream, int maxBytes) throws IOException {
        try (InputStream in = inputStream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Remote media exceeds size limit");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static byte[] decodeImageUrl(JSONObject imageUrl) throws InvalidMediaException {
        if (imageUrl == null) {
            throw new InvalidMediaException("image_url is required");
        }
        String url = imageUrl.optString("url", "");
        if (url.isEmpty()) {
            throw new InvalidMediaException("image_url.url is required");
        }

        if (url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8)) {
            try {
                URLConnection connection = new URL(url).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                return validateImageBytes(readAllBytesLimited(connection.getInputStream(), MAX_REMOTE_MEDIA_BYTES));
            } catch (IOException e) {
                throw new InvalidMediaException("Failed to download image input", e);
            }
        }

        int commaIndex = url.indexOf(',');
        if (commaIndex <= 0) {
            throw new InvalidMediaException("Invalid image_url.url");
        }
        String header = url.substring(0, commaIndex).toLowerCase(Locale.ROOT);
        if (!header.startsWith("data:image/") || !header.endsWith(";base64")) {
            throw new InvalidMediaException("image_url.url must be a base64 data URL");
        }
        try {
            return validateImageBytes(Base64.decode(url.substring(commaIndex + 1), Base64.DEFAULT));
        } catch (IllegalArgumentException e) {
            throw new InvalidMediaException("image_url.url contains invalid base64 data", e);
        }
    }

    /**
     * Rejects image formats the native mtmd/stb_image decoder cannot read but that are the DEFAULT
     * camera/screenshot formats on modern Android (HEIC/HEIF, WebP, AVIF). Previously these were
     * accepted by the header check and then failed deep in native with a generic
     * "failed to decode multimodal input"; here we fail early with an actionable message.
     */
    private static byte[] validateImageBytes(byte[] data) throws InvalidMediaException {
        String unsupported = detectUnsupportedImageFormat(data);
        if (unsupported != null) {
            throw new InvalidMediaException("unsupported image format: " + unsupported
                    + " (the on-device decoder supports PNG, JPEG, BMP and GIF; please convert to PNG or JPEG)");
        }
        return data;
    }

    private static String detectUnsupportedImageFormat(byte[] data) {
        if (data == null || data.length < 12) {
            return null;
        }
        // WEBP: "RIFF"<4 bytes>"WEBP"
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "webp";
        }
        // ISO-BMFF (HEIF/HEIC/AVIF): bytes 4..7 == "ftyp", major brand at 8..11
        if (data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            String brand = new String(data, 8, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            if (brand.startsWith("avi")) {
                return "avif";
            }
            if (brand.startsWith("hei") || brand.startsWith("hev")
                    || brand.startsWith("mif") || brand.startsWith("msf")) {
                return "heic";
            }
        }
        return null;
    }

    private static byte[] decodeInputAudio(JSONObject inputAudio) throws InvalidMediaException {
        if (inputAudio == null) {
            throw new InvalidMediaException("input_audio is required");
        }
        String data = inputAudio.optString("data", "");
        String format = inputAudio.optString("format", "").toLowerCase(Locale.ROOT);
        if (data.isEmpty()) {
            throw new InvalidMediaException("input_audio.data is required");
        }
        if (!"wav".equals(format) && !"mp3".equals(format)) {
            throw new InvalidMediaException("input_audio.format must be either 'wav' or 'mp3'");
        }
        try {
            return Base64.decode(data, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new InvalidMediaException("input_audio.data contains invalid base64 data", e);
        }
    }

    private static PreparedMessages normalizeMessagesForMedia(
            JSONArray messages,
            boolean allowVision,
            boolean allowAudio
    ) throws JSONException, InvalidMediaException {
        JSONArray normalizedMessages = new JSONArray();
        List<byte[]> mediaFiles = new ArrayList<>();

        for (int i = 0; i < messages.length(); i++) {
            JSONObject original = messages.getJSONObject(i);
            JSONObject normalized = copyJsonObject(original);
            Object rawContent = original.opt("content");
            if (!(rawContent instanceof JSONArray)) {
                normalizedMessages.put(normalized);
                continue;
            }

            JSONArray contentParts = (JSONArray) rawContent;
            StringBuilder textContent = new StringBuilder();
            for (int partIndex = 0; partIndex < contentParts.length(); partIndex++) {
                JSONObject part = contentParts.getJSONObject(partIndex);
                String type = part.optString("type", "");
                if ("text".equals(type) || "input_text".equals(type) || ("".equals(type) && part.has("text"))) {
                    textContent.append(part.optString("text", ""));
                } else if ("image_url".equals(type)) {
                    if (!allowVision) {
                        throw new InvalidMediaException("image input is not supported by the current model");
                    }
                    mediaFiles.add(decodeImageUrl(part.optJSONObject("image_url")));
                    textContent.append(MTMD_MEDIA_MARKER);
                } else if ("input_audio".equals(type)) {
                    if (!allowAudio) {
                        throw new InvalidMediaException("audio input is not supported by the current model");
                    }
                    mediaFiles.add(decodeInputAudio(part.optJSONObject("input_audio")));
                    textContent.append(MTMD_MEDIA_MARKER);
                } else if ("media_marker".equals(type)) {
                    textContent.append(MTMD_MEDIA_MARKER);
                } else {
                    throw new InvalidMediaException("unsupported content[].type: " + type);
                }
            }

            normalized.put("content", textContent.toString());
            normalizedMessages.put(normalized);
        }

        return new PreparedMessages(normalizedMessages, mediaFiles);
    }

    /** Ollama image entry (raw base64 or data URL) → data URL accepted by decodeImageUrl. */
    private static String ollamaImageToDataUrl(String raw) {
        String v = raw == null ? "" : raw.trim();
        return v.startsWith("data:") ? v : "data:image/jpeg;base64," + v;
    }

    /**
     * Ollama-native {@code messages[].images:["<base64>", …]} → OpenAI-style content parts
     * ({image_url…, text}) in place, so the shared media pipeline sees the images.
     */
    private static void convertOllamaImagesInMessages(JSONArray messages) throws JSONException {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            JSONArray images = m.optJSONArray("images");
            if (images == null || images.length() == 0) {
                m.remove("images");
                continue;
            }
            JSONArray parts = new JSONArray();
            for (int k = 0; k < images.length(); k++) {
                String img = images.optString(k, "");
                if (img.isEmpty()) continue;
                JSONObject url = new JSONObject();
                url.put("url", ollamaImageToDataUrl(img));
                JSONObject part = new JSONObject();
                part.put("type", "image_url");
                part.put("image_url", url);
                parts.put(part);
            }
            Object existing = m.opt("content");
            if (existing instanceof JSONArray) {
                JSONArray ea = (JSONArray) existing;
                for (int k = 0; k < ea.length(); k++) parts.put(ea.get(k));
            } else if (existing instanceof String && !((String) existing).isEmpty()) {
                JSONObject t = new JSONObject();
                t.put("type", "text");
                t.put("text", (String) existing);
                parts.put(t);
            }
            m.remove("images");
            if (parts.length() > 0) m.put("content", parts);
        }
    }

    private static boolean hasResponsesContentBlocks(Object content) {
        if (!(content instanceof JSONArray)) {
            return false;
        }
        JSONArray blocks = (JSONArray) content;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject blk = blocks.optJSONObject(i);
            if (blk == null) {
                continue;
            }
            String t = blk.optString("type", "");
            if ("input_text".equals(t) || "input_image".equals(t) || "output_text".equals(t)) {
                return true;
            }
        }
        return false;
    }

    private static RequestedModalities detectRequestedModalities(JSONArray messages) throws JSONException {
        boolean vision = false;
        boolean audio = false;
        for (int i = 0; i < messages.length(); i++) {
            Object rawContent = messages.getJSONObject(i).opt("content");
            if (!(rawContent instanceof JSONArray)) {
                continue;
            }

            JSONArray contentParts = (JSONArray) rawContent;
            for (int partIndex = 0; partIndex < contentParts.length(); partIndex++) {
                String type = contentParts.getJSONObject(partIndex).optString("type", "");
                if ("image_url".equals(type)) {
                    vision = true;
                } else if ("input_audio".equals(type)) {
                    audio = true;
                }
                if (vision && audio) {
                    return new RequestedModalities(true, true);
                }
            }
        }
        return new RequestedModalities(vision, audio);
    }

    private static final class NativeChatCompletionResult {
        final String content;
        final String reasoningContent;
        final JSONArray toolCalls;
        final String finishReason;

        NativeChatCompletionResult(
                String content,
                String reasoningContent,
                JSONArray toolCalls,
                String finishReason
        ) {
            this.content = content;
            this.reasoningContent = reasoningContent;
            this.toolCalls = toolCalls;
            this.finishReason = finishReason;
        }
    }

    private static JSONArray prepareMessagesForNativeChat(
            JSONArray messages,
            String settingsSystemPrompt
    ) throws JSONException {
        JSONArray normalizedMessages = new JSONArray();
        String apiSystemPrompt = null;

        for (int i = 0; i < messages.length(); i++) {
            JSONObject original = messages.getJSONObject(i);
            JSONObject normalized = copyJsonObject(original);

            Object rawContent = normalized.opt("content");
            if (rawContent instanceof String) {
                normalized.put(
                        "content",
                        PromptTemplateManager.stripTemplateMarkers((String) rawContent)
                );
            }

            if ("system".equals(normalized.optString("role", ""))) {
                Object systemContent = normalized.opt("content");
                if (systemContent == JSONObject.NULL || systemContent == null) {
                    apiSystemPrompt = null;
                } else if (systemContent instanceof String) {
                    apiSystemPrompt = (String) systemContent;
                } else {
                    apiSystemPrompt = String.valueOf(systemContent);
                }
                continue;
            }

            normalizedMessages.put(normalized);
        }

        String resolvedSystemPrompt = PromptTemplateManager.resolveSystemPrompt(
                apiSystemPrompt,
                settingsSystemPrompt
        );
        if (resolvedSystemPrompt == null || resolvedSystemPrompt.isEmpty()) {
            return normalizedMessages;
        }

        JSONArray withSystem = new JSONArray();
        JSONObject systemMessage = new JSONObject();
        systemMessage.put("role", "system");
        systemMessage.put("content", resolvedSystemPrompt);
        withSystem.put(systemMessage);
        for (int i = 0; i < normalizedMessages.length(); i++) {
            withSystem.put(normalizedMessages.getJSONObject(i));
        }
        return withSystem;
    }

    private static String serializeToolChoice(Object toolChoice) {
        return SharedToolManager.serializeToolChoice(toolChoice);
    }

    private boolean hasSharedToolConfig() {
        return McpSettingsHelper.hasSharedToolConfigForNonWebUi(context);
    }

    private static JSONArray buildGenerateMessages(String prompt, String apiSystem) throws JSONException {
        JSONArray messages = new JSONArray();
        if (apiSystem != null) {
            JSONObject systemMessage = new JSONObject();
            systemMessage.put("role", "system");
            systemMessage.put("content", apiSystem);
            messages.put(systemMessage);
        }

        JSONObject userMessage = new JSONObject();
        userMessage.put("role", "user");
        userMessage.put("content", prompt != null ? prompt : "");
        messages.put(userMessage);
        return messages;
    }

    private static NativeChatCompletionResult parseNativeChatCompletionResult(String rawJson)
            throws JSONException {
        JSONObject json = new JSONObject(rawJson);
        String error = json.optString("error", "");
        if (!error.isEmpty()) {
            throw new RuntimeException(error);
        }

        JSONArray toolCalls = json.optJSONArray("tool_calls");
        String finishReason = json.optString(
                "finish_reason",
                toolCalls != null && toolCalls.length() > 0 ? "tool_calls" : "stop"
        );
        String content = json.optString("content", "");
        String reasoningContent = json.optString("reasoning_content", null);

        // Jinja parser fallback (legacy template) leaves raw <think>…</think> tags in
        // content without populating reasoning_content.  Extract them here.
        if (reasoningContent == null && content.contains("<think>")) {
            String[] parts = PromptTemplateManager.extractThinkingContent(content);
            reasoningContent = parts[0].isEmpty() ? null : parts[0];
            content = parts[1];
        } else {
            content = PromptTemplateManager.stripBlankThinkingBlocks(content);
        }

        return new NativeChatCompletionResult(content, reasoningContent, toolCalls, finishReason);
    }

    private static JSONArray buildToolCallDeltas(JSONArray toolCalls) throws JSONException {
        JSONArray deltas = new JSONArray();
        if (toolCalls == null) {
            return deltas;
        }

        for (int i = 0; i < toolCalls.length(); i++) {
            JSONObject toolCall = toolCalls.getJSONObject(i);
            JSONObject delta = new JSONObject();
            delta.put("index", i);
            if (toolCall.has("id") && !toolCall.isNull("id")) {
                delta.put("id", toolCall.get("id"));
            }
            delta.put("type", toolCall.optString("type", "function"));
            JSONObject function = toolCall.optJSONObject("function");
            if (function != null) {
                JSONObject functionDelta = new JSONObject();
                if (function.has("name") && !function.isNull("name")) {
                    functionDelta.put("name", function.getString("name"));
                }
                if (function.has("arguments") && !function.isNull("arguments")) {
                    functionDelta.put("arguments", function.getString("arguments"));
                }
                delta.put("function", functionDelta);
            }
            deltas.put(delta);
        }
        return deltas;
    }

    /** Marker placed in tokenQueue to distinguish reasoning content from regular content. */
    private static final class ReasoningToken {
        final String content;
        ReasoningToken(String c) { content = c; }
    }

    /**
     * Wraps a StreamTokenFilter and intercepts &lt;think&gt;…&lt;/think&gt; blocks.
     *
     * <ul>
     *   <li>Structured mode ({@code reasoningSink != null}): thinking content is routed to
     *       {@code reasoningSink} (which enqueues it as {@link ReasoningToken}); regular content
     *       goes to the downstream {@link StreamTokenFilter} as before.</li>
     *   <li>Strip mode ({@code reasoningSink == null}): all recognised reasoning tags and their
     *       content are suppressed entirely.</li>
     * </ul>
     */
    private static final class ThinkBlockStreamFilter {
        private static final String OPEN_TAG  = PromptTemplateManager.THINK_OPEN_TAG;
        private static final String CLOSE_TAG = PromptTemplateManager.THINK_CLOSE_TAG;
        // Hold-back to avoid splitting the close tag across two flush cycles
        private static final int HOLDBACK = Math.max(OPEN_TAG.length(), CLOSE_TAG.length()) - 1;

        // Extended tag pairs stripped when enableThinking=false.
        // Each row: { openTag, closeTag } – lowercase; detection is case-insensitive.
        private static final String[][] REASONING_PAIRS = {
            {"<think>",         "</think>"},
            {"<analysis>",      "</analysis>"},
            {"<commentary>",    "</commentary>"},
            {"<deliberate>",    "</deliberate>"},
            {"<final>",         "</final>"},
            {"<answer>",        "</answer>"},
            {"<tool_call>",     "</tool_call>"},
            {"<tool_response>", "</tool_response>"},
            {"<tool_result>",   "</tool_result>"},
            {"[think]",         "[/think]"},
            {"[THINK]",         "[/THINK]"},
            {"[final]",         "[/final]"},
            {"[FINAL]",         "[/FINAL]"},
        };
        // Named tag stems used to detect attribute-bearing opens, e.g. <think token_budget="N">
        private static final String[] ATTR_TAG_STEMS = {
            "think", "analysis", "commentary", "deliberate", "final",
            "answer", "tool_call", "tool_response", "tool_result"
        };
        // Hold-back for the multi-tag strip path – must cover the longest open/close tag
        // plus extra room for attribute-bearing tags (e.g. <think token_budget="8192">)
        private static final int MULTI_HOLDBACK = 64;

        private final StreamTokenFilter inner;
        // Non-null = structured mode; null = strip mode.
        private final java.util.function.Consumer<String> reasoningSink;
        private final StringBuilder pending = new StringBuilder();

        // Structured-mode state
        private boolean inThinkBlock = false;
        // Strip-mode state: null = NORMAL, non-null = inside a reasoning block
        private String activeCloseTag = null;

        /** Structured mode: route thinking content to {@code reasoningSink}. */
        ThinkBlockStreamFilter(StreamTokenFilter inner,
                               java.util.function.Consumer<String> reasoningSink) {
            this.inner = inner;
            this.reasoningSink = java.util.Objects.requireNonNull(reasoningSink);
        }

        /** Strip mode: suppress all recognised reasoning blocks. */
        ThinkBlockStreamFilter(StreamTokenFilter inner) {
            this.inner = inner;
            this.reasoningSink = null;
        }

        void onToken(String token) {
            if (token == null || token.isEmpty()) return;
            pending.append(token);
            flush(false);
        }

        void onComplete() {
            flush(true);
            inner.onComplete();
        }

        void onError(String error) {
            flush(true);
            inner.onError(error);
        }

        // ── Helpers for the multi-tag strip path ───────────────────────────────────────

        /** Result of locating the earliest reasoning open tag in the pending buffer. */
        private static final class TagMatch {
            final int start;    // index of first char of open tag in text
            final int end;      // index just after the last char of open tag
            final String close; // corresponding close tag (lowercase)
            TagMatch(int start, int end, String close) {
                this.start = start;
                this.end   = end;
                this.close = close;
            }
        }

        /**
         * Case-insensitive search of {@code needle} in {@code haystack}.
         * Returns -1 if not found.
         */
        private static int indexOfCI(String haystack, String needle) {
            return haystack.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT));
        }

        /**
         * Find the earliest reasoning open tag in {@code text} and return a {@link TagMatch},
         * or {@code null} if none found.  Handles:
         * <ul>
         *   <li>Exact simple tags from {@link #REASONING_PAIRS}</li>
         *   <li>Attribute-bearing named tags, e.g. {@code <think token_budget="N">}</li>
         *   <li>Pipe-token pairs {@code <|word|>}</li>
         * </ul>
         */
        private static TagMatch findEarliestOpenTag(String text) {
            TagMatch best = null;

            // Exact simple pairs (case-insensitive)
            for (String[] pair : REASONING_PAIRS) {
                int idx = indexOfCI(text, pair[0]);
                if (idx >= 0 && (best == null || idx < best.start)) {
                    best = new TagMatch(idx, idx + pair[0].length(), pair[1]);
                }
            }

            // Attribute-bearing named tags: <stem ...>
            for (String stem : ATTR_TAG_STEMS) {
                String prefix = "<" + stem;
                int idx = indexOfCI(text, prefix);
                if (idx >= 0 && (best == null || idx < best.start)) {
                    int afterPrefix = idx + prefix.length();
                    if (afterPrefix < text.length()) {
                        char next = text.charAt(afterPrefix);
                        if (next == ' ' || next == '\t' || next == '\r' || next == '\n') {
                            int gt = text.indexOf('>', afterPrefix);
                            if (gt >= 0) {
                                best = new TagMatch(idx, gt + 1, "</" + stem + ">");
                            }
                        }
                    }
                }
            }

            // Pipe-token pairs: <|word|> … </|word|>
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<\\|([a-zA-Z_]+)\\|>")
                    .matcher(text);
            if (m.find()) {
                int idx = m.start();
                if (best == null || idx < best.start) {
                    best = new TagMatch(idx, m.end(), "</|" + m.group(1) + "|>");
                }
            }

            return best;
        }

        // ── Main flush logic ────────────────────────────────────────────────────────────

        private void flush(boolean flushAll) {
            while (pending.length() > 0) {
                String text = pending.toString();

                if (reasoningSink != null) {
                    // ── Structured mode: route <think> content to reasoningSink ──────
                    if (inThinkBlock) {
                        int endIdx = text.indexOf(CLOSE_TAG);
                        if (endIdx >= 0) {
                            String inside = text.substring(0, endIdx);
                            if (!inside.trim().isEmpty()) reasoningSink.accept(inside);   // isBlank() is API 33
                            inThinkBlock = false;
                            int after = endIdx + CLOSE_TAG.length();
                            while (after < text.length()
                                    && (text.charAt(after) == '\n' || text.charAt(after) == '\r')) {
                                after++;
                            }
                            pending.setLength(0);
                            pending.append(text, after, text.length());
                        } else if (flushAll) {
                            if (!text.isEmpty()) reasoningSink.accept(text);
                            pending.setLength(0);
                            break;
                        } else {
                            int safe = Math.max(0, text.length() - HOLDBACK);
                            if (safe > 0) reasoningSink.accept(text.substring(0, safe));
                            pending.setLength(0);
                            pending.append(text, safe, text.length());
                            break;
                        }
                    } else {
                        int openIdx = text.indexOf(OPEN_TAG);
                        if (openIdx >= 0) {
                            if (openIdx > 0) inner.onToken(text.substring(0, openIdx));
                            inThinkBlock = true;
                            // <think> itself is not forwarded to either channel
                            pending.setLength(0);
                            pending.append(text, openIdx + OPEN_TAG.length(), text.length());
                        } else if (flushAll) {
                            if (!text.isEmpty()) inner.onToken(text);
                            pending.setLength(0);
                            break;
                        } else {
                            int safe = Math.max(0, text.length() - HOLDBACK);
                            if (safe > 0) inner.onToken(text.substring(0, safe));
                            pending.setLength(0);
                            pending.append(text, safe, text.length());
                            break;
                        }
                    }

                } else {
                    // ── enableThinking=false: strip ALL reasoning tags ────────────────
                    if (activeCloseTag != null) {
                        int endIdx = indexOfCI(text, activeCloseTag);
                        if (endIdx >= 0) {
                            // Discard block content and close tag
                            int after = endIdx + activeCloseTag.length();
                            while (after < text.length()
                                    && (text.charAt(after) == '\n' || text.charAt(after) == '\r')) {
                                after++;
                            }
                            activeCloseTag = null;
                            pending.setLength(0);
                            pending.append(text, after, text.length());
                        } else if (flushAll) {
                            // Unclosed block at end — discard
                            pending.setLength(0);
                            break;
                        } else {
                            // Hold back to catch partial close tag at tail
                            int safe = Math.max(0, text.length() - MULTI_HOLDBACK);
                            pending.setLength(0);
                            pending.append(text, safe, text.length());
                            break;
                        }
                    } else {
                        TagMatch match = findEarliestOpenTag(text);
                        if (match != null) {
                            if (match.start > 0) inner.onToken(text.substring(0, match.start));
                            activeCloseTag = match.close;
                            pending.setLength(0);
                            pending.append(text, match.end, text.length());
                        } else if (flushAll) {
                            if (!text.isEmpty()) inner.onToken(text);
                            pending.setLength(0);
                            break;
                        } else {
                            int safe = Math.max(0, text.length() - MULTI_HOLDBACK);
                            if (safe > 0) inner.onToken(text.substring(0, safe));
                            pending.setLength(0);
                            pending.append(text, safe, text.length());
                            break;
                        }
                    }
                }
            }
        }
    } // end ThinkBlockStreamFilter

    private static class StreamTokenFilter {
        private static class ParseResult {
            final String output;
            final String remaining;
            final boolean endMarkerDetected;

            ParseResult(String output, String remaining, boolean endMarkerDetected) {
                this.output = output;
                this.remaining = remaining;
                this.endMarkerDetected = endMarkerDetected;
            }
        }

        private final java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue;
        private final Runnable onEndMarkerDetected;
        private final StringBuilder pending = new StringBuilder();
        private final AtomicBoolean completionQueued = new AtomicBoolean(false);
        private boolean finishedByEndMarker = false;

        StreamTokenFilter(
                java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue,
                Runnable onEndMarkerDetected
        ) {
            this.tokenQueue = tokenQueue;
            this.onEndMarkerDetected = onEndMarkerDetected;
        }

        void onToken(String token) {
            if (token == null || token.isEmpty() || finishedByEndMarker) {
                return;
            }
            pending.append(token);
            flushFiltered(false);
        }

        void onComplete() {
            if (finishedByEndMarker) {
                queueCompleteOnce();
                return;
            }
            flushFiltered(true);
            if (!finishedByEndMarker) {
                queueCompleteOnce();
            }
        }

        void onError(String error) {
            if (finishedByEndMarker) {
                queueCompleteOnce();
                return;
            }
            flushFiltered(true);
            if (finishedByEndMarker) {
                return;
            }
            tokenQueue.offer(new TokenError(error));
        }

        private void flushFiltered(boolean flushAll) {
            if (pending.length() == 0 || finishedByEndMarker) {
                return;
            }
            ParseResult parsed = parsePending(pending.toString(), flushAll);
            pending.setLength(0);
            pending.append(parsed.remaining);
            if (!parsed.output.isEmpty()) {
                tokenQueue.offer(parsed.output);
            }
            if (parsed.endMarkerDetected) {
                finishedByEndMarker = true;
                pending.setLength(0);
                if (onEndMarkerDetected != null) {
                    onEndMarkerDetected.run();
                }
                queueCompleteOnce();
            }
        }

        private void queueCompleteOnce() {
            if (completionQueued.compareAndSet(false, true)) {
                tokenQueue.offer(TOKEN_COMPLETE);
            }
        }

        private ParseResult parsePending(String text, boolean flushAll) {
            StringBuilder output = new StringBuilder();
            int i = 0;

            while (i < text.length()) {
                int markerPos = ResponseMarkerSanitizer.findNextMarkerStart(text, i);
                if (markerPos < 0) {
                    if (flushAll) {
                        output.append(text, i, text.length());
                        return new ParseResult(output.toString(), "", false);
                    }
                    int keepFrom = text.length();
                    if (text.length() - i >= 2
                            && text.charAt(text.length() - 2) == '<'
                            && text.charAt(text.length() - 1) == '|') {
                        keepFrom = text.length() - 2;
                    } else if (text.length() - i >= 1 && text.charAt(text.length() - 1) == '<') {
                        keepFrom = text.length() - 1;
                    }
                    if (keepFrom > i) {
                        output.append(text, i, keepFrom);
                    }
                    return new ParseResult(output.toString(), text.substring(keepFrom), false);
                }

                if (markerPos > i) {
                    output.append(text, i, markerPos);
                }

                String tail = text.substring(markerPos);
                String tailLower = tail.toLowerCase(Locale.ROOT);

                boolean matchesStart = ResponseMarkerSanitizer.startsWithImStartMarker(tailLower);
                boolean matchesImEnd = ResponseMarkerSanitizer.startsWithImEndMarker(tailLower);
                boolean matchesGenericEnd = ResponseMarkerSanitizer.startsWithGenericEndMarker(tailLower);

                if (!matchesStart && !matchesImEnd && !matchesGenericEnd) {
                    if (ResponseMarkerSanitizer.isPossibleMarkerPrefix(tailLower)) {
                        if (flushAll) {
                            return new ParseResult(output.toString(), "", false);
                        }
                        return new ParseResult(output.toString(), tail, false);
                    }
                    output.append(text, markerPos, markerPos + 2);
                    i = markerPos + 2;
                    continue;
                }

                if (matchesGenericEnd) {
                    return new ParseResult(output.toString(), "", true);
                }

                int closePos = tailLower.indexOf("|>");
                if (closePos < 0) {
                    if (flushAll) {
                        return new ParseResult(output.toString(), "", matchesImEnd);
                    }
                    return new ParseResult(output.toString(), tail, false);
                }

                i = markerPos + closePos + 2;
                if (matchesImEnd) {
                    return new ParseResult(output.toString(), "", true);
                }
            }

            return new ParseResult(output.toString(), "", false);
        }
    }

    private int port = DEFAULT_PORT;
    
    public interface ServerListener {
        void onServerStarted(int port);
        void onServerStopped();
        void onServerError(String error);
        void onRequest(String method, String path);
        void onModelLoading(String configName);
        void onModelLoaded(String configName);
        void onGenerating(String configName);
    }
    
    private ServerListener listener;
    
    public OllamaApiServer(Context context, ModelManager modelManager) {
        this.context = context;
        this.configManager = new ConfigurationManager(context);
        this.modelManager = modelManager;
    }
    
    public void setListener(ServerListener listener) {
        this.listener = listener;
    }

    /** Returns "\n(in:N  out:M  Xs  temp:T°C)" if showPerfMetrics is enabled, else "". */
    private String buildPerfMetricsSuffix() {
        android.content.SharedPreferences prefs = context.getSharedPreferences("ollama_prefs", android.content.Context.MODE_PRIVATE);
        if (!prefs.getBoolean("show_perf_metrics", false)) return "";
        LlamaNative llama = modelManager.getLlama();
        if (llama == null) return "";
        int nIn  = llama.getLastNPromptTokens();
        int nOut = llama.getLastNEvalTokens();
        double sec = llama.getLastTotalTimeMs() / 1000.0;
        String timeStr = (sec < 60.0)
                ? String.format(Locale.US, "%.1fs", sec)
                : String.format(Locale.US, "%dm%.1fs", (int)(sec / 60), sec % 60);
        String tpsStr = (sec > 0.0)
                ? String.format(Locale.US, "%.1ftok/s", nOut / sec)
                : "-";
        String tempStr = getDeviceTempString();
        return String.format(Locale.US,
                "\n(in: %d  out: %d  time: %s  %s  temp: %s)", nIn, nOut, timeStr, tpsStr, tempStr);
    }

    private String getDeviceTempString() {
        try {
            Intent intent = context.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return "?°C";
            int tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (tenths == Integer.MIN_VALUE) return "?°C";
            return String.format(Locale.US, "%.1f°C", tenths / 10.0f);
        } catch (Exception e) {
            return "?°C";
        }
    }

    /** Appends the perf metrics suffix to content if showPerfMetrics is enabled. */
    private String appendPerfMetrics(String content) {
        String suffix = buildPerfMetricsSuffix();
        return suffix.isEmpty() ? content : content + suffix;
    }

    /**
     * Adds Ollama-compatible performance fields to a final {@code done:true} response object,
     * using the metrics from the most recent generation. Durations are in nanoseconds, matching
     * the Ollama API ({@code total_duration}, {@code load_duration}, {@code prompt_eval_count},
     * {@code prompt_eval_duration}, {@code eval_count}, {@code eval_duration}). No-op if the
     * native context is unavailable. Always emitted (Ollama clients rely on these for tok/s).
     */
    private void putOllamaMetrics(JSONObject obj) {
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama == null) return;
            long loadNs       = Math.round(llama.getLastLoadTimeMs()       * 1.0e6);
            long promptEvalNs = Math.round(llama.getLastPromptEvalTimeMs() * 1.0e6);
            long evalNs       = Math.round(llama.getLastTotalTimeMs()      * 1.0e6); // decode time
            obj.put("total_duration", loadNs + promptEvalNs + evalNs);
            obj.put("load_duration", loadNs);
            obj.put("prompt_eval_count", llama.getLastNPromptTokens());
            obj.put("prompt_eval_duration", promptEvalNs);
            obj.put("eval_count", llama.getLastNEvalTokens());
            obj.put("eval_duration", evalNs);
        } catch (JSONException e) {
            Log.w(TAG, "Failed to add Ollama perf metrics", e);
        }
    }
    
    public void setPort(int port) {
        this.port = port;
    }
    
    public int getPort() {
        return port;
    }
    
    public boolean isRunning() {
        return running.get();
    }
    
    public void start() {
        if (running.get()) {
            Log.w(TAG, "Server already running");
            return;
        }

        // Bounded, cached-style pool: reuse idle threads but cap the maximum so a connection flood
        // cannot spawn unbounded threads (each of which may buffer a large request body) and OOM the
        // app. When every handler thread is busy the connection is refused with 503 (see
        // rejectSaturated) instead of being run on the acceptor: one silent connection on the
        // acceptor (a browser preconnect, a LAN scanner, a client that vanished without FIN) could
        // leave the whole server deaf.
        int maxHandlerThreads = Math.max(32, Runtime.getRuntime().availableProcessors() * 8);
        executorService = new ThreadPoolExecutor(
                0, maxHandlerThreads,
                60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new ThreadPoolExecutor.AbortPolicy());
        try {
            serverSocket = bindServerSocket();
        } catch (IOException e) {
            Log.e(TAG, "Failed to start server", e);
            DiagnosticsLogger.logEvent(context, "api-bind-failed", "port=" + port + ": " + e);
            if (listener != null) {
                listener.onServerError("Failed to start server: " + e.getMessage());
            }
            return;
        }
        running.set(true);
        Log.i(TAG, "Llama API server started on port " + port + " (0.0.0.0)");
        startAcceptor(serverSocket);
        startHealthMonitor();
        if (listener != null) {
            listener.onServerStarted(port);
        }
    }

    private ServerSocket bindServerSocket() throws IOException {
        // Bind to 0.0.0.0 to accept external connections. SO_REUSEADDR so a self-heal rebind does not
        // fail on sockets of the previous listener still in TIME_WAIT.
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 50);
        return socket;
    }

    /** Guards serverSocket swaps between stop() and the health monitor's rebind. Never held while sleeping. */
    private final Object listenerLock = new Object();

    /** The thread blocked in accept(); kept so the health monitor can report its state. */
    private volatile Thread acceptorThread;
    private volatile long lastAcceptMs = 0L;
    private final AtomicLong acceptedCount = new AtomicLong(0);

    /**
     * Run the accept loop on a dedicated thread (not the handler pool, and not via submit(): an
     * exception escaping a submitted task is stored in its Future and silently dropped — the
     * listening socket stays open, so the kernel keeps completing handshakes into the backlog
     * that nobody accepts: requests hang forever, then once the backlog is full browsers report
     * "connection timed out" while the app still shows the server as running).
     */
    private void startAcceptor(final ServerSocket socket) {
        Thread t = new Thread(() -> acceptLoop(socket), "api-acceptor-" + port);
        t.setDaemon(true);
        acceptorThread = t;
        t.start();
    }

    private void acceptLoop(ServerSocket socket) {
        long lastErrorLogMs = 0L;
        int consecutiveErrors = 0;
        try {
            while (running.get() && !socket.isClosed()) {
                Socket clientSocket = null;
                try {
                    clientSocket = socket.accept();
                    lastAcceptMs = System.currentTimeMillis();
                    acceptedCount.incrementAndGet();
                    consecutiveErrors = 0;
                    // Bound how long a handler waits for the request line/headers/body. Without it,
                    // every connection that never sends a request pinned a handler thread forever.
                    // Only request parsing reads the socket, so streaming replies are unaffected.
                    try {
                        clientSocket.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
                    } catch (IOException e) {
                        Log.w(TAG, "setSoTimeout failed", e);
                    }
                    activeConnections.add(clientSocket);
                    final Socket accepted = clientSocket;
                    try {
                        executorService.execute(() -> handleClient(accepted));
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        rejectSaturated(accepted);
                    }
                } catch (Throwable t) {
                    // Never let one connection end the loop. Covers IOException from accept()
                    // (e.g. EMFILE: out of file descriptors) and Errors such as
                    // OutOfMemoryError("pthread_create failed") when the pool starts a thread.
                    if (!running.get() || socket.isClosed()) {
                        break;
                    }
                    consecutiveErrors++;
                    if (clientSocket != null) {
                        activeConnections.remove(clientSocket);
                        try {
                            clientSocket.close();
                        } catch (IOException ignored) {
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastErrorLogMs > 60_000L) {
                        lastErrorLogMs = now;
                        Log.e(TAG, "Error in accept loop", t);
                        try {
                            DiagnosticsLogger.logEvent(context, "api-accept-error",
                                    t.getClass().getSimpleName() + ": " + t.getMessage()
                                            + "; consecutive=" + consecutiveErrors
                                            + "; " + serverStateSummary());
                        } catch (Throwable ignored) {
                        }
                    }
                    // Back off so a persistent error (no fds, no memory) does not spin a core.
                    try {
                        Thread.sleep(Math.min(1000L, 50L * consecutiveErrors));
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        } finally {
            if (running.get() && serverSocket == socket) {
                // Unexpected exit while the server should be up: say so instead of leaving a
                // listening socket that nobody accepts on. The health monitor rebinds.
                Log.e(TAG, "API acceptor exited unexpectedly");
                try {
                    DiagnosticsLogger.logEvent(context, "api-acceptor-exited", serverStateSummary());
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** One-line snapshot of the server's internals for diagnostics events. */
    private String serverStateSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("port=").append(port);
        Thread acc = acceptorThread;
        sb.append(" acceptor=").append(acc == null ? "none" : (acc.isAlive() ? acc.getState().name() : "DEAD"));
        if (executorService instanceof ThreadPoolExecutor) {
            ThreadPoolExecutor pool = (ThreadPoolExecutor) executorService;
            sb.append(" pool=").append(pool.getActiveCount()).append('/').append(pool.getMaximumPoolSize());
        }
        sb.append(" open=").append(activeConnections.size());
        sb.append(" accepted=").append(acceptedCount.get());
        long last = lastAcceptMs;
        sb.append(" lastAcceptAgo=").append(last == 0L ? "never" : ((System.currentTimeMillis() - last) / 1000L) + "s");
        try {
            String[] fds = new File("/proc/self/fd").list();
            if (fds != null) {
                sb.append(" fds=").append(fds.length);
            }
        } catch (Throwable ignored) {
        }
        sb.append(" threads=").append(Thread.activeCount());
        return sb.toString();
    }

    // ---- Health monitor: self-probe over loopback + process-freeze detection ----

    private static final long HEALTH_INTERVAL_MS = 15_000L;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 3_000;
    private static final int PROBE_READ_TIMEOUT_MS = 5_000;
    private volatile Thread healthThread;

    private void startHealthMonitor() {
        Thread t = new Thread(this::healthLoop, "api-health-" + port);
        t.setDaemon(true);
        healthThread = t;
        t.start();
    }

    private void healthLoop() {
        int failures = 0;
        long lastUptime = SystemClock.uptimeMillis();
        long lastElapsed = SystemClock.elapsedRealtime();
        while (running.get() && Thread.currentThread() == healthThread) {
            try {
                Thread.sleep(HEALTH_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (!running.get()) {
                return;
            }
            // uptimeMillis stops in deep sleep, elapsedRealtime does not. If uptime advanced far
            // beyond our sleep, the CPU was awake but this process did not run: it was frozen
            // (cached-app freezer / OEM background restriction). Connections made meanwhile hang.
            long nowUptime = SystemClock.uptimeMillis();
            long nowElapsed = SystemClock.elapsedRealtime();
            long uptimeGap = nowUptime - lastUptime;
            long elapsedGap = nowElapsed - lastElapsed;
            lastUptime = nowUptime;
            lastElapsed = nowElapsed;
            if (uptimeGap > HEALTH_INTERVAL_MS + 20_000L) {
                String msg = "process did not run for ~" + ((uptimeGap - HEALTH_INTERVAL_MS) / 1000L)
                        + "s while the CPU was awake (frozen by system/OEM?); wall gap="
                        + (elapsedGap / 1000L) + "s";
                Log.w(TAG, msg);
                DiagnosticsLogger.logEvent(context, "api-process-frozen", msg);
                failures = 0;
                continue; // just thawed: give the acceptor a moment before probing
            }

            String probeError = probeSelf();
            if (probeError == null) {
                if (failures > 0) {
                    DiagnosticsLogger.logEvent(context, "api-selfprobe-recovered",
                            "after " + failures + " failure(s); " + serverStateSummary());
                }
                failures = 0;
                continue;
            }
            failures++;
            String state = serverStateSummary();
            Log.w(TAG, "API self-probe failed (" + failures + "): " + probeError + "; " + state);
            DiagnosticsLogger.logEvent(context, "api-selfprobe-failed",
                    "#" + failures + " " + probeError + "; " + state + acceptorStack());
            if (failures >= 2) {
                rebindListener("self-probe failed " + failures + "x: " + probeError);
                failures = 0;
            }
        }
    }

    private static final String SELF_PROBE_PATH = "/api/_selfprobe";

    /** GET /api/_selfprobe over loopback. Returns null when the server answered (any status), else the error. */
    private String probeSelf() {
        try (Socket s = new Socket()) {
            s.connect(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                    PROBE_CONNECT_TIMEOUT_MS);
            s.setSoTimeout(PROBE_READ_TIMEOUT_MS);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + SELF_PROBE_PATH + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
                    + "User-Agent: llama-selfprobe\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String status = r.readLine();
            if (status == null || !status.startsWith("HTTP/")) {
                return "no HTTP status line (" + status + ")";
            }
            return null;
        } catch (java.net.SocketTimeoutException e) {
            return "timeout: " + e.getMessage();
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private String acceptorStack() {
        Thread acc = acceptorThread;
        if (acc == null || !acc.isAlive()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("; acceptor stack:");
        StackTraceElement[] st = acc.getStackTrace();
        for (int i = 0; i < Math.min(8, st.length); i++) {
            sb.append(" < ").append(st[i]);
        }
        return sb.toString();
    }

    /**
     * Self-heal: close the current listener (drops whatever is stuck in its backlog and unblocks
     * the old acceptor), bind a fresh one and start a new acceptor. Handler threads and open
     * client connections are left alone, so a running generation is not interrupted.
     */
    private void rebindListener(String reason) {
        if (!running.get()) {
            return;
        }
        Log.w(TAG, "Rebinding API listener: " + reason);
        synchronized (listenerLock) {
            ServerSocket old = serverSocket;
            if (old != null) {
                try {
                    old.close();
                } catch (IOException ignored) {
                }
            }
        }
        Thread oldAcceptor = acceptorThread;
        if (oldAcceptor != null) {
            oldAcceptor.interrupt();
        }
        if (executorService instanceof ThreadPoolExecutor && ((ThreadPoolExecutor) executorService).isShutdown()) {
            int maxHandlerThreads = Math.max(32, Runtime.getRuntime().availableProcessors() * 8);
            executorService = new ThreadPoolExecutor(0, maxHandlerThreads, 60L, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
        }
        IOException lastError = null;
        for (int attempt = 0; attempt < 5 && running.get(); attempt++) {
            try {
                synchronized (listenerLock) {
                    // stop() may have run while we slept: do not leave a listener bound behind it
                    // (it would hold the port and make the next start() fail with EADDRINUSE).
                    if (!running.get()) {
                        return;
                    }
                    ServerSocket fresh = bindServerSocket();
                    serverSocket = fresh;
                    startAcceptor(fresh);
                }
                DiagnosticsLogger.logEvent(context, "api-listener-rebound", reason + "; " + serverStateSummary());
                if (listener != null) {
                    listener.onServerStarted(port);
                }
                return;
            } catch (IOException e) {
                lastError = e;
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        String msg = "API listener rebind failed: " + (lastError == null ? "stopped" : lastError.getMessage());
        Log.e(TAG, msg);
        DiagnosticsLogger.logEvent(context, "api-listener-rebind-failed", msg);
        if (listener != null) {
            listener.onServerError(msg);
        }
    }

    /** Read timeout for request line, headers and body (inactivity, per read). */
    private static final int CLIENT_READ_TIMEOUT_MS = 30_000;
    private final java.util.concurrent.atomic.AtomicLong lastSaturationLogMs =
            new java.util.concurrent.atomic.AtomicLong(0);

    /** All handler threads busy: answer 503 and close on the acceptor, without reading anything. */
    private void rejectSaturated(Socket clientSocket) {
        activeConnections.remove(clientSocket);
        try {
            clientSocket.setSoTimeout(1000);
            String body = "{\"error\":\"server busy: too many open connections\"}";
            String response = "HTTP/1.1 503 Service Unavailable\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Connection: close\r\n"
                    + "Retry-After: 5\r\n"
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body;
            clientSocket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
            clientSocket.getOutputStream().flush();
        } catch (IOException ignored) {
        } finally {
            try {
                clientSocket.close();
            } catch (IOException ignored) {
            }
        }
        long now = System.currentTimeMillis();
        long last = lastSaturationLogMs.get();
        if (now - last > 60_000 && lastSaturationLogMs.compareAndSet(last, now)) {
            Log.w(TAG, "API handler pool saturated; refusing connections with 503");
            DiagnosticsLogger.logEvent(context, "api-saturated",
                    "all handler threads busy; open connections=" + activeConnections.size());
        }
    }

    public void stop() {
        running.set(false);
        Thread health = healthThread;
        healthThread = null;
        if (health != null) {
            health.interrupt();
        }
        
        // Close all active client connections
        disconnectAll();
        
        synchronized (listenerLock) {
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException e) {
                    Log.e(TAG, "Error closing server socket", e);
                }
            }
        }

        if (executorService != null) {
            executorService.shutdownNow();
        }
        
        Log.i(TAG, "Llama API server stopped");
        if (listener != null) {
            listener.onServerStopped();
        }
    }
    
    /**
     * Disconnect all active client connections.
     * This is used when reinitializing the model to stop ongoing requests.
     */
    public void disconnectAll() {
        synchronized (activeConnections) {
            for (Socket socket : activeConnections) {
                try {
                    if (!socket.isClosed()) {
                        socket.close();
                    }
                } catch (IOException e) {
                    Log.w(TAG, "Error closing client socket", e);
                }
            }
            activeConnections.clear();
        }
        Log.i(TAG, "Disconnected all active connections");
    }
    
    private void handleClient(Socket clientSocket) {
        try {
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8));
            OutputStream outputStream = clientSocket.getOutputStream();
            
            // Read request line
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) {
                clientSocket.close();
                return;
            }
            
            String[] requestParts = requestLine.split(" ");
            if (requestParts.length < 2) {
                sendErrorResponse(outputStream, 400, "Bad Request");
                clientSocket.close();
                return;
            }
            
            String method = requestParts[0];
            String requestTarget = requestParts[1];
            String path = requestTarget;
            String query = "";
            int queryIndex = requestTarget.indexOf('?');
            if (queryIndex >= 0) {
                path = requestTarget.substring(0, queryIndex);
                query = requestTarget.substring(queryIndex + 1);
            }
            Map<String, String> queryParams = parseQueryParameters(query);
            
            if (SELF_PROBE_PATH.equals(path)) {
                // Health monitor's loopback probe: stay out of the request log / UI so it does not
                // spam every 15 s. Drain the headers first: closing with unread input sends RST,
                // which can discard the reply on the client side and fake a probe failure.
                String h;
                while ((h = reader.readLine()) != null && !h.isEmpty()) {
                    // discard
                }
                sendJsonResponse(outputStream, 200, "{\"status\":\"ok\"}");
                clientSocket.close();
                return;
            }
            if (!isEmbeddingPath(path)) {
                Log.d(TAG, "Request: " + method + " " + path);
            }
            if (listener != null) {
                listener.onRequest(method, path);
            }
            
            // Read headers
            Map<String, String> headers = new HashMap<>();
            String headerLine;
            int contentLength = 0;
            while ((headerLine = reader.readLine()) != null && !headerLine.isEmpty()) {
                int colonIndex = headerLine.indexOf(':');
                if (colonIndex > 0) {
                    String key = headerLine.substring(0, colonIndex).trim().toLowerCase();
                    String value = headerLine.substring(colonIndex + 1).trim();
                    headers.put(key, value);
                    if ("content-length".equals(key)) {
                        try {
                            contentLength = Integer.parseInt(value.trim());
                        } catch (NumberFormatException e) {
                            // Previously this threw and the connection was closed with no response;
                            // the client saw a reset instead of a proper error.
                            sendErrorResponse(outputStream, 400, "Invalid Content-Length header");
                            clientSocket.close();
                            return;
                        }
                    }
                }
            }

            if (contentLength < 0) {
                sendErrorResponse(outputStream, 400, "Invalid Content-Length header");
                clientSocket.close();
                return;
            }
            int effectiveBodyLimit = ("/api/import/gguf".equals(path)
                    || "/api/profiles/create".equals(path)
                    || "/api/profiles".equals(path))
                    ? MAX_IMPORT_BODY_BYTES : MAX_REQUEST_BODY_BYTES;
            if (contentLength > effectiveBodyLimit) {
                sendErrorResponse(outputStream, 413,
                        "Request body too large (max " + effectiveBodyLimit + " bytes)");
                clientSocket.close();
                return;
            }

            // Read the body until the full Content-Length (a byte count) has been consumed. A single
            // Reader.read() is not guaranteed to fill its buffer, so large bodies (e.g. a base64
            // image) were previously truncated and then failed JSON parsing as a misleading
            // "Invalid JSON". Track progress in UTF-8 bytes (the Reader yields decoded chars) so
            // multibyte bodies neither truncate nor block waiting for chars that will never arrive.
            String body = "";
            if (contentLength > 0) {
                StringBuilder bodyBuilder = new StringBuilder(Math.min(contentLength, 1 << 16));
                char[] chunk = new char[8192];
                int bytesConsumed = 0;
                while (bytesConsumed < contentLength) {
                    int r = reader.read(chunk, 0, chunk.length);
                    if (r == -1) {
                        break;
                    }
                    bodyBuilder.append(chunk, 0, r);
                    bytesConsumed += new String(chunk, 0, r).getBytes(StandardCharsets.UTF_8).length;
                }
                body = bodyBuilder.toString();
            }

            // Avoid dumping an entire (possibly multi-MB base64 image) body into logcat.
            // Embedding endpoints are called at high frequency — skip body logging for them.
            if (!isEmbeddingPath(path)) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Raw request body (" + body.length() + " chars):\n"
                            + (body.length() > 2048 ? body.substring(0, 2048) + "…[truncated]" : body));
                }
                logMaxDebugPayload("api.request.body", body);
            }
            
            // Route request
            if ("POST".equals(method)) {
                if ("/api/generate".equals(path)) {
                    handleGenerate(outputStream, body);
                } else if ("/api/chat".equals(path)) {
                    handleChat(outputStream, body);
                } else if ("/api/tags".equals(path) || "/api/tags/".equals(path)) {
                    handleTags(outputStream);
                } else if ("/v1/chat/completions".equals(path)) {
                    handleOpenAiChat(outputStream, body);
                } else if ("/v1/completions".equals(path)) {
                    handleOpenAiCompletions(outputStream, body);
                } else if ("/v1/messages".equals(path)) {
                    handleAnthropicMessages(outputStream, body, headers);
                } else if ("/v1/messages/count_tokens".equals(path)) {
                    handleAnthropicCountTokens(outputStream, body);
                } else if ("/api/embed".equals(path)) {
                    handleEmbed(outputStream, body);
                } else if ("/api/embeddings".equals(path)) {
                    handleEmbeddings(outputStream, body);
                } else if ("/v1/embeddings".equals(path)) {
                    handleOpenAiEmbeddings(outputStream, body);
                } else if ("/api/tokenize".equals(path)) {
                    handleOllamaTokenize(outputStream, body);
                } else if ("/v1/responses/input_tokens".equals(path)) {
                    handleOpenAiInputTokens(outputStream, body);
                } else if ("/api/show".equals(path)) {
                    handleShow(outputStream, body);
                } else if ("/models/load".equals(path)) {
                    handleLoadModel(outputStream, body);
                } else if ("/models/unload".equals(path)) {
                    handleUnloadModel(outputStream, body);
                } else if ("/api/profiles/create".equals(path) || "/api/profiles".equals(path)) {
                    handleCreateProfile(outputStream, body);
                } else if ("/api/import/gguf".equals(path)) {
                    handleImportGguf(outputStream, body);
                } else if (isGeminiGeneratePath(path)) {
                    String modelFromPath = geminiModelFromPath(path);
                    boolean geminiStream = path.endsWith(":streamGenerateContent");
                    handleGeminiGenerate(outputStream, body, modelFromPath, geminiStream);
                } else if (isGeminiCountTokensPath(path)) {
                    handleGeminiCountTokens(outputStream, body, geminiModelFromPath(path));
                } else if (isGeminiEmbedContentPath(path)) {
                    handleGeminiEmbedContent(outputStream, body, geminiModelFromPath(path));
                } else if ("/v1/responses".equals(path)) {
                    handleOpenAiResponses(outputStream, body);
                } else {
                    sendErrorResponse(outputStream, 404, "Not Found");
                }
            } else if ("GET".equals(method)) {
                if ("/api/tags".equals(path) || "/api/tags/".equals(path)) {
                    handleTags(outputStream);
                } else if ("/api/ps".equals(path)) {
                    handlePs(outputStream);
                } else if ("/lora-adapters".equals(path)) {
                    handleLoraAdapters(outputStream);
                } else if (path.startsWith("/v1/models/") && path.length() > "/v1/models/".length()) {
                    String modelId = URLDecoder.decode(path.substring("/v1/models/".length()), StandardCharsets.UTF_8.name());
                    handleModelGet(outputStream, modelId);
                } else if ("/".equals(path) || "/index.html".equals(path)) {
                    handleWebUi(outputStream, path);
                } else if ("/api".equals(path)) {
                    sendJsonResponse(outputStream, 200, "{\"status\":\"Ollama is running\"}");
                } else if ("/health".equals(path) || "/v1/health".equals(path)) {
                    handleHealth(outputStream);
                } else if ("/v1/models".equals(path) || "/models".equals(path)) {
                    handleModelsList(outputStream, headers);
                } else if ("/v1beta/models".equals(path) || "/v1beta/models/".equals(path)) {
                    handleGeminiModelsList(outputStream);
                } else if (path.startsWith("/v1beta/models/") && path.length() > "/v1beta/models/".length()
                        && !isGeminiGeneratePath(path) && !isGeminiCountTokensPath(path) && !isGeminiEmbedContentPath(path)) {
                    String geminiModelId = URLDecoder.decode(path.substring("/v1beta/models/".length()), StandardCharsets.UTF_8.name());
                    handleGeminiModelGet(outputStream, geminiModelId);
                } else if ("/props".equals(path)) {
                    handleProps(outputStream, queryParams);
                } else if ("/slots".equals(path)) {
                    handleSlots(outputStream, queryParams);
                } else if ("/api/diagnostics".equals(path)) {
                    handleDiagnostics(outputStream, queryParams);
                } else if ("/api/download/check".equals(path)) {
                    handleDownloadCheck(outputStream, queryParams);
                } else if ("/api/download/status".equals(path)) {
                    handleDownloadStatus(outputStream);
                } else if ("/api/ui/language".equals(path)) {
                    handleUiLanguage(outputStream);
                } else if (isWebUiPath(path)) {
                    handleWebUi(outputStream, path);
                } else {
                    sendErrorResponse(outputStream, 404, "Not Found");
                }
            } else if ("OPTIONS".equals(method)) {
                handleCors(outputStream);
            } else if ("DELETE".equals(method)) {
                if ("/api/delete".equals(path)) {
                    try {
                        JSONObject req = new JSONObject(body);
                        String modelId = resolveRequestedModel(req.optString("model", null));
                        handleModelDelete(outputStream, modelId);
                    } catch (JSONException e) {
                        sendErrorResponse(outputStream, 400, "Invalid JSON");
                    }
                } else if (path.startsWith("/v1/models/") && path.length() > "/v1/models/".length()) {
                    String modelId = URLDecoder.decode(path.substring("/v1/models/".length()), StandardCharsets.UTF_8.name());
                    handleModelDelete(outputStream, modelId);
                } else {
                    sendErrorResponse(outputStream, 404, "Not Found");
                }
            } else {
                sendErrorResponse(outputStream, 405, "Method Not Allowed");
            }
            
            clientSocket.close();
        } catch (Exception e) {
            Log.e(TAG, "Error handling client", e);
            try {
                clientSocket.close();
            } catch (IOException ignored) {}
        } catch (Throwable t) {
            // Errors (NoSuchMethodError from an API missing on an old Android, OutOfMemoryError on a
            // huge body, StackOverflowError on a pathological JSON, ...) must fail this one request,
            // not escape the pool thread: an uncaught Throwable kills the whole process and the
            // loaded model with it (Play crash on Android 7-12, 2026.12.04.0654).
            Log.e(TAG, "Fatal error handling client (request dropped, server kept alive)", t);
            try {
                DiagnosticsLogger.logEvent(context, "api-handler-error",
                        t.getClass().getName() + ": " + t.getMessage()
                                + (t.getStackTrace().length > 0 ? " at " + t.getStackTrace()[0] : ""));
            } catch (Throwable ignored) {
            }
            try {
                sendErrorResponse(clientSocket.getOutputStream(), 500, "Internal server error");
            } catch (Throwable ignored) {
                // response may already be partially written; just close
            }
            try {
                clientSocket.close();
            } catch (IOException ignored) {}
        } finally {
            activeConnections.remove(clientSocket);
        }
    }

    private Map<String, String> parseQueryParameters(String query) {
        Map<String, String> params = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return params;
        }

        String[] pairs = query.split("&");
        for (String pair : pairs) {
            if (pair == null || pair.isEmpty()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String key = separator >= 0 ? pair.substring(0, separator) : pair;
            String value = separator >= 0 ? pair.substring(separator + 1) : "";
            params.put(decodeQueryComponent(key), decodeQueryComponent(value));
        }
        return params;
    }

    /**
     * URL-decodes a query component. Must NOT use URLDecoder.decode(String, Charset): that
     * overload is API 33+, and on Android 7-12 (minSdk 24) it throws NoSuchMethodError, which
     * escapes catch(Exception) and kills the whole process (Play crash, 2026.12.04.0654).
     */
    private static String decodeQueryComponent(String raw) {
        try {
            return URLDecoder.decode(raw, "UTF-8");
        } catch (java.io.UnsupportedEncodingException | IllegalArgumentException e) {
            return raw;   // malformed %-escape: keep the raw text instead of failing the request
        }
    }

    private boolean isWebUiPath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        return !path.startsWith("/api")
                && !path.startsWith("/v1/")
                && !path.startsWith("/v1beta/")
                && !"/models".equals(path)
                && !path.startsWith("/models/")
                && !"/props".equals(path)
                && !"/slots".equals(path)
                && !"/health".equals(path)
                && !"/metrics".equals(path)
                && !"/cors-proxy".equals(path)
                && !"/lora-adapters".equals(path);
    }

    private String getServerRole() {
        return configManager.listConfigurations().size() > 1 ? SERVER_ROLE_ROUTER : SERVER_ROLE_MODEL;
    }

    private String resolveRequestedModel(String requestedModel) {
        if (requestedModel != null) {
            String trimmed = requestedModel.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }

        String current = modelManager.getCurrentConfigName();
        if (current != null && !current.trim().isEmpty()) {
            return current.trim();
        }

        List<String> configs = configManager.listConfigurations();
        String initial = configManager.getInitialConfigName();
        if (configs.contains(initial)) {
            return initial;
        }
        if (configs.contains(DEFAULT_CONFIG_NAME)) {
            return DEFAULT_CONFIG_NAME;
        }
        if (!configs.isEmpty()) {
            return configs.get(0);
        }
        return DEFAULT_CONFIG_NAME;
    }

    private ConfigurationManager.Configuration loadResolvedConfiguration(String requestedModel) throws IOException, JSONException {
        return configManager.loadConfiguration(resolveRequestedModel(requestedModel));
    }

    private void handleHealth(OutputStream outputStream) throws IOException {
        try {
            JSONObject response = new JSONObject();
            response.put("status", "ok");
            response.put("role", getServerRole());
            response.put("webui", true);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            Log.e(TAG, "Failed to build health response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    /**
     * Serves the on-device diagnostics logs as {@code text/plain} for memory analysis (read-only):
     * <ul>
     *   <li>{@code file=process} (default) — {@code diagnostics/process_diagnostics.log}: the memory
     *       snapshots (smapsRollup / anonPlusSwap / RssAnon), model-load, generation and
     *       previous-exit records. Bounded (~512KB) so it is returned whole.</li>
     *   <li>{@code file=ollama} — the unified {@code ollama.log}; can be large, so only the last
     *       {@code tail} bytes (default 512KB) are returned.</li>
     *   <li>{@code file=state} — {@code diagnostics/last_state.txt}: the newest snapshot only.</li>
     * </ul>
     * {@code tail=<bytes>} overrides how many trailing bytes to return (hard-capped at 4MB).
     */
    private void handleDiagnostics(OutputStream outputStream, Map<String, String> queryParams) throws IOException {
        String which = queryParams.containsKey("file") ? queryParams.get("file") : "process";
        // Every diagnostics response starts with the current environment report (app version,
        // device, OS/OEM ROM, memory, power/background policy) so a pasted log is self-describing.
        // file=env returns only the report; env=0 suppresses it.
        String envReport = "0".equals(queryParams.get("env")) ? ""
                : DiagnosticsLogger.buildEnvironmentReport(context) + "\n";
        if ("env".equals(which)) {
            sendBinaryResponse(outputStream, 200, "text/plain; charset=utf-8",
                    envReport.getBytes(StandardCharsets.UTF_8));
            return;
        }
        File file;
        long defaultTail;
        if ("ollama".equals(which)) {
            file = DiagnosticsLogger.getOllamaLogFile(context);
            defaultTail = 512L * 1024L;
        } else if ("state".equals(which)) {
            file = DiagnosticsLogger.getLastStateFile(context);
            defaultTail = 0L;
        } else {
            which = "process";
            file = DiagnosticsLogger.getProcessDiagnosticsLogFile(context);
            defaultTail = 0L;
        }
        if (file == null || !file.exists()) {
            sendErrorResponse(outputStream, 404, "diagnostics file not available: " + which);
            return;
        }
        long tail = defaultTail;
        String tailParam = queryParams.get("tail");
        if (tailParam != null) {
            try {
                tail = Math.max(0L, Long.parseLong(tailParam.trim()));
            } catch (NumberFormatException ignored) {
                // fall back to the default tail
            }
        }
        byte[] log = readFileTail(file, tail, 4L * 1024L * 1024L);
        byte[] head = envReport.getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + log.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(log, 0, body, head.length, log.length);
        sendBinaryResponse(outputStream, 200, "text/plain; charset=utf-8", body);
    }

    /** Reads the trailing {@code tailBytes} of {@code file} ({@code 0} = whole file), hard-capped at {@code maxBytes}. */
    private byte[] readFileTail(File file, long tailBytes, long maxBytes) throws IOException {
        long length = file.length();
        long want = tailBytes > 0 ? Math.min(tailBytes, length) : length;
        if (want > maxBytes) {
            want = maxBytes;
        }
        long start = length - want;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            raf.seek(start);
            byte[] buf = new byte[(int) want];
            raf.readFully(buf);
            return buf;
        }
    }

    private void handleModelsList(OutputStream outputStream, Map<String, String> headers) throws IOException {
        try {
            // Anthropic clients send 'anthropic-version' or 'x-api-key' headers.
            boolean anthropicClient = headers != null
                    && (headers.containsKey("anthropic-version") || headers.containsKey("x-api-key"));
            List<String> configNames = new ArrayList<>(configManager.listConfigurations());
            if (anthropicClient) {
                JSONArray data = new JSONArray();
                for (String name : configNames) {
                    JSONObject m = new JSONObject();
                    m.put("type", "model");
                    m.put("id", name);
                    m.put("display_name", name);
                    m.put("created_at", "2024-01-01T00:00:00Z");
                    data.put(m);
                }
                JSONObject response = new JSONObject();
                response.put("data", data);
                response.put("has_more", false);
                if (!configNames.isEmpty()) {
                    response.put("first_id", configNames.get(0));
                    response.put("last_id", configNames.get(configNames.size() - 1));
                }
                sendJsonResponse(outputStream, 200, response.toString());
                return;
            }
            JSONArray data = new JSONArray();
            JSONArray models = new JSONArray();
            long created = System.currentTimeMillis() / 1000L;
            String loadedConfig = modelManager.getCurrentConfigName();
            boolean isLoaded = modelManager.isModelLoaded();

            for (String configName : configNames) {
                ConfigurationManager.Configuration config = configManager.loadConfiguration(configName);
                File modelFile = ModelFileHelper.resolveStoredModelFile(context, config.modelUrl);
                boolean thisConfigLoaded = isLoaded && configName.equals(loadedConfig);
                PromptTemplateManager.ModelFamily family = PromptTemplateManager.detectModelFamily(
                        modelFile != null ? modelFile.getAbsolutePath() : config.modelUrl);

                JSONObject dataEntry = new JSONObject();
                dataEntry.put("id", configName);
                dataEntry.put("name", configName);
                dataEntry.put("object", "model");
                dataEntry.put("owned_by", "llamacpp");
                dataEntry.put("created", created);
                dataEntry.put("in_cache", modelFile != null && modelFile.exists());
                dataEntry.put("path", modelFile != null ? modelFile.getAbsolutePath() : config.modelUrl);

                JSONObject status = new JSONObject();
                status.put("value", thisConfigLoaded ? "loaded" : "unloaded");
                dataEntry.put("status", status);
                dataEntry.put("tags", new JSONArray());
                data.put(dataEntry);

                JSONObject details = new JSONObject();
                details.put("format", "gguf");
                details.put("family", family.name().toLowerCase(Locale.US));
                details.put("parameter_size", "unknown");
                details.put("quantization_level", "unknown");

                JSONObject modelEntry = new JSONObject();
                modelEntry.put("name", configName);
                modelEntry.put("model", configName);
                modelEntry.put("modified_at", getTimestamp());
                modelEntry.put("size", modelFile != null && modelFile.exists() ? modelFile.length() : 0);
                JSONObject modalities = buildModelModalities(configName, config);
                JSONArray capabilities = new JSONArray();
                if (modalities.optBoolean("vision", false) || modalities.optBoolean("audio", false)) {
                    capabilities.put("multimodal");
                }
                modelEntry.put("capabilities", capabilities);
                modelEntry.put("modalities", modalities);
                modelEntry.put("details", details);
                models.put(modelEntry);
            }

            JSONObject response = new JSONObject();
            response.put("object", "list");
            response.put("data", data);
            response.put("models", models);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (IOException | JSONException e) {
            Log.e(TAG, "Failed to build models response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private void handleProps(OutputStream outputStream, Map<String, String> queryParams) throws IOException {
        try {
            String modelName = resolveRequestedModel(queryParams.get("model"));
            ConfigurationManager.Configuration config = configManager.loadConfiguration(modelName);
            JSONObject response = buildPropsResponse(modelName, config);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (IOException | JSONException e) {
            Log.e(TAG, "Failed to build props response", e);
            sendErrorResponse(outputStream, 400, "Unknown model");
        }
    }

    private JSONObject buildPropsResponse(String modelName, ConfigurationManager.Configuration config) throws JSONException {
        File modelFile = ModelFileHelper.resolveStoredModelFile(context, config.modelUrl);
        JSONObject response = new JSONObject();
        response.put("default_generation_settings", buildDefaultGenerationSettings(modelName, config));
        response.put("total_slots", 1);
        response.put("model_path", modelFile != null ? modelFile.getAbsolutePath() : "");
        response.put("model_alias", modelName);
        response.put("role", getServerRole());

        response.put("modalities", buildModelModalities(modelName, config));

        String chatTemplate = "";
        if (modelManager.isModelLoaded() && modelName.equals(modelManager.getCurrentConfigName())) {
            // cached at load: the native getter waits for g_mutex for a whole generation
            chatTemplate = modelManager.getCachedChatTemplate();
        }
        if ((chatTemplate == null || chatTemplate.isEmpty()) && config.customChatTemplate != null) {
            chatTemplate = config.customChatTemplate;
        }
        response.put("chat_template", chatTemplate != null ? chatTemplate : "");
        response.put("bos_token", "");
        response.put("eos_token", "");
        response.put("build_info", BUILD_INFO);
        response.put("webui_settings", buildWebUiSettings(config));
        response.put("webui", true);
        return response;
    }

    private JSONObject buildModelModalities(
            String modelName,
            ConfigurationManager.Configuration config
    ) throws JSONException {
        JSONObject modalities = new JSONObject();
        boolean isLoadedCurrentModel = modelManager.isModelLoaded()
                && modelName != null
                && modelName.equals(modelManager.getCurrentConfigName());
        if (isLoadedCurrentModel) {
            ModelFileHelper.InferredModalities advertised =
                    modelManager.getAdvertisedModalities(modelName);
            modalities.put("vision", advertised.supportsVision());
            modalities.put("audio", advertised.supportsAudio());
            return modalities;
        }

        ModelFileHelper.InferredModalities inferred = ModelFileHelper.inferAutoDetectedModalities(
                context,
                config != null ? config.modelUrl : null);
        modalities.put("vision", inferred.supportsVision());
        modalities.put("audio", inferred.supportsAudio());
        return modalities;
    }

    private JSONObject buildDefaultGenerationSettings(String modelName, ConfigurationManager.Configuration config) throws JSONException {
        JSONObject settings = new JSONObject();
        settings.put("id", 0);
        settings.put("id_task", 0);
        settings.put("n_ctx", Math.max(1, config.nCtx));
        settings.put("speculative", false);
        settings.put("is_processing", modelManager.isBusy() && modelName.equals(resolveRequestedModel(modelManager.getCurrentConfigName())));
        settings.put("params", buildPropsParams(config));
        settings.put("prompt", "");

        JSONObject nextToken = new JSONObject();
        nextToken.put("has_next_token", false);
        nextToken.put("has_new_line", false);
        nextToken.put("n_remain", 0);
        nextToken.put("n_decoded", 0);
        nextToken.put("stopping_word", "");
        settings.put("next_token", nextToken);
        return settings;
    }

    private JSONObject buildPropsParams(ConfigurationManager.Configuration config) throws JSONException {
        int nPredict = config.nPredict > 0 ? config.nPredict : config.nCtx;
        String reasoningFormat = config.enableThinking ? "auto" : "none";
        JSONObject params = new JSONObject();
        params.put("n_predict", nPredict);
        params.put("seed", -1);
        params.put("temperature", config.temp);
        params.put("dynatemp_range", config.dynatempRange);
        params.put("dynatemp_exponent", config.dynatempExponent);
        params.put("top_k", config.topK);
        params.put("top_p", config.topP);
        params.put("min_p", config.minP);
        params.put("top_n_sigma", config.topNSigma);
        params.put("xtc_probability", config.xtcProbability);
        params.put("xtc_threshold", config.xtcThreshold);
        params.put("typ_p", config.typicalP);
        params.put("repeat_last_n", config.penaltyLastN);
        params.put("repeat_penalty", config.penaltyRepeat);
        params.put("presence_penalty", config.penaltyPresent);
        params.put("frequency_penalty", config.penaltyFreq);
        params.put("dry_multiplier", config.dryMultiplier);
        params.put("dry_base", config.dryBase);
        params.put("dry_allowed_length", config.dryAllowedLength);
        params.put("dry_penalty_last_n", config.dryPenaltyLastN);
        params.put("dry_sequence_breakers", stringListToJsonArray(parseDrySequenceBreakers(config.drySequenceBreakers)));
        params.put("mirostat", config.mirostat);
        params.put("mirostat_tau", config.mirostatTau);
        params.put("mirostat_eta", config.mirostatEta);
        params.put("stop", new JSONArray());
        // Only advertise max_tokens when nPredict is explicitly capped. When nPredict=0
        // (unlimited), omitting max_tokens lets the WebUI treat the limit as unset and
        // avoids sending nCtx back in requests which would wrongly cap generation.
        if (config.nPredict > 0) params.put("max_tokens", config.nPredict);
        params.put("n_keep", 0);
        params.put("n_discard", 0);
        params.put("ignore_eos", false);
        params.put("stream", config.streaming);
        params.put("logit_bias", new JSONArray());
        params.put("n_probs", 0);
        params.put("min_keep", 0);
        params.put("grammar", "");
        params.put("grammar_lazy", false);
        params.put("grammar_triggers", new JSONArray());
        params.put("preserved_tokens", new JSONArray());
        params.put("chat_format", PromptTemplateManager.detectModelFamily(config.modelUrl).name().toLowerCase(Locale.US));
        params.put("reasoning_format", reasoningFormat);
        params.put("reasoning_in_content", false);
        params.put("generation_prompt", "");
        params.put("samplers", stringListToJsonArray(defaultSamplers()));
        params.put("backend_sampling", false);
        params.put("speculative.n_max", 0);
        params.put("speculative.n_min", 0);
        params.put("speculative.p_min", 0);
        params.put("timings_per_token", false);
        params.put("post_sampling_probs", false);
        params.put("lora", new JSONArray());
        // Model-specific chat_template_kwargs for reasoning toggle
        PromptTemplateManager.ReasoningCapability cap =
                PromptTemplateManager.detectReasoningCapability(config.modelUrl);
        params.put("chat_template_kwargs",
                PromptTemplateManager.buildThinkingKwargs(cap, config.enableThinking));
        return params;
    }

    private JSONObject buildWebUiSettings(ConfigurationManager.Configuration config) throws JSONException {
        JSONObject settings = new JSONObject();
        settings.put("systemMessage", config.systemPrompt != null ? config.systemPrompt : "");
        settings.put("showSystemMessage", config.systemPrompt != null && !config.systemPrompt.isEmpty());
        settings.put("showThoughtInProgress", config.enableThinking);
        // Problem 1: sync disableReasoningParsing so the WebUI sends reasoning_format=none
        // when the app's Thinking toggle is off, preventing reasoning extraction and
        // ensuring <think> blocks are stripped server-side rather than sent back to the API.
        settings.put("disableReasoningParsing", !config.enableThinking);
        // Problem 2: surface the raw thinking flag so the bundle can derive
        // chat_template_kwargs for the generation request.
        settings.put("enableThinking", config.enableThinking);
        // Inform the WebUI which chat_template_kwargs key to use for this model family
        // so it sends the model-appropriate reasoning-toggle parameter.
        PromptTemplateManager.ReasoningCapability webUiCap =
                PromptTemplateManager.detectReasoningCapability(config.modelUrl);
        String kwargsKey = PromptTemplateManager.getThinkingKwargsKey(webUiCap);
        if (kwargsKey != null) {
            settings.put("thinkingKwargsKey", kwargsKey);
        }
        settings.put("excludeReasoningFromContext", false);
        settings.put("sendOnEnter", false);
        settings.put("showRawModelNames", false);
        settings.put(
                McpSettingsHelper.WEBUI_SHARED_MCP_SERVERS_KEY,
                McpSettingsHelper.getSharedMcpServersJson(context));
        settings.put(
                McpSettingsHelper.WEBUI_SHARED_FUNCTION_DEFINITIONS_KEY,
                McpSettingsHelper.getSharedFunctionDefinitionsJson(context));
        // Version counter that the WebUI uses to detect model (re)loads. When this value
        // changes, the WebUI resets its settings to the app-side defaults (force-sync),
        // so the loaded model's profile settings (system prompt, thinking toggle, etc.)
        // become the WebUI's initial state. Subsequent user changes in the WebUI are then
        // preserved until the next model load or reset.
        settings.put("settings_version", modelManager.getWebUiVersion());
        return settings;
    }

    private void handleSlots(OutputStream outputStream, Map<String, String> queryParams) throws IOException {
        try {
            String modelName = resolveRequestedModel(queryParams.get("model"));
            ConfigurationManager.Configuration config = configManager.loadConfiguration(modelName);
            JSONArray response = new JSONArray();

            JSONObject slot = new JSONObject();
            slot.put("id", 0);
            slot.put("id_task", 0);
            slot.put("n_ctx", Math.max(1, config.nCtx));
            slot.put("speculative", false);
            slot.put("is_processing", modelManager.isBusy() && modelName.equals(modelManager.getCurrentConfigName()));
            slot.put("params", buildSlotParams(config));

            JSONObject nextToken = new JSONObject();
            nextToken.put("has_next_token", false);
            nextToken.put("has_new_line", false);
            nextToken.put("n_remain", 0);
            nextToken.put("n_decoded", 0);
            slot.put("next_token", nextToken);

            response.put(slot);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (IOException | JSONException e) {
            Log.e(TAG, "Failed to build slots response", e);
            sendErrorResponse(outputStream, 400, "Unknown model");
        }
    }

    private JSONObject buildSlotParams(ConfigurationManager.Configuration config) throws JSONException {
        int nPredict = config.nPredict > 0 ? config.nPredict : config.nCtx;
        String reasoningFormat = config.enableThinking ? "auto" : "none";
        JSONObject params = new JSONObject();
        params.put("n_predict", nPredict);
        params.put("seed", -1);
        params.put("temperature", config.temp);
        params.put("dynatemp_range", config.dynatempRange);
        params.put("dynatemp_exponent", config.dynatempExponent);
        params.put("top_k", config.topK);
        params.put("top_p", config.topP);
        params.put("min_p", config.minP);
        params.put("top_n_sigma", config.topNSigma);
        params.put("xtc_probability", config.xtcProbability);
        params.put("xtc_threshold", config.xtcThreshold);
        params.put("typical_p", config.typicalP);
        params.put("repeat_last_n", config.penaltyLastN);
        params.put("repeat_penalty", config.penaltyRepeat);
        params.put("presence_penalty", config.penaltyPresent);
        params.put("frequency_penalty", config.penaltyFreq);
        params.put("dry_multiplier", config.dryMultiplier);
        params.put("dry_base", config.dryBase);
        params.put("dry_allowed_length", config.dryAllowedLength);
        params.put("dry_penalty_last_n", config.dryPenaltyLastN);
        params.put("mirostat", config.mirostat);
        params.put("mirostat_tau", config.mirostatTau);
        params.put("mirostat_eta", config.mirostatEta);
        if (config.nPredict > 0) params.put("max_tokens", config.nPredict);
        params.put("n_keep", 0);
        params.put("n_discard", 0);
        params.put("ignore_eos", false);
        params.put("stream", config.streaming);
        params.put("n_probs", 0);
        params.put("min_keep", 0);
        params.put("chat_format", PromptTemplateManager.detectModelFamily(config.modelUrl).name().toLowerCase(Locale.US));
        params.put("reasoning_format", reasoningFormat);
        params.put("reasoning_in_content", false);
        params.put("generation_prompt", "");
        params.put("samplers", stringListToJsonArray(defaultSamplers()));
        params.put("backend_sampling", false);
        params.put("speculative.n_max", 0);
        params.put("speculative.n_min", 0);
        params.put("speculative.p_min", 0);
        params.put("timings_per_token", false);
        params.put("post_sampling_probs", false);
        params.put("lora", new JSONArray());
        PromptTemplateManager.ReasoningCapability slotCap =
                PromptTemplateManager.detectReasoningCapability(config.modelUrl);
        params.put("chat_template_kwargs",
                PromptTemplateManager.buildThinkingKwargs(slotCap, config.enableThinking));
        return params;
    }

    private JSONArray stringListToJsonArray(List<String> values) {
        JSONArray array = new JSONArray();
        if (values == null) {
            return array;
        }
        for (String value : values) {
            array.put(value);
        }
        return array;
    }

    private List<String> parseDrySequenceBreakers(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return values;
        }
        String[] parts = raw.split(",");
        for (String part : parts) {
            if (part == null) {
                continue;
            }
            String normalized = part.replace("\\n", "\n").trim();
            if (!normalized.isEmpty()) {
                values.add(normalized);
            }
        }
        return values;
    }

    private List<String> defaultSamplers() {
        List<String> samplers = new ArrayList<>();
        samplers.add("top_k");
        samplers.add("typ_p");
        samplers.add("top_p");
        samplers.add("min_p");
        samplers.add("temperature");
        return samplers;
    }

    /**
     * Problem 4: apply the {@code samplers} array from the request body to the native
     * sampler chain.  An absent or empty field resets to the built-in default order.
     * Must be called AFTER {@link #applyRequestOverrides} / {@link ModelManager#applyConfiguration}.
     */
    private void applySamplerOrderOverride(JSONObject request) {
        if (request == null) return;
        JSONArray arr = request.optJSONArray("samplers");
        String order = "";
        if (arr != null && arr.length() > 0) {
            List<String> parts = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) parts.add(s);
            }
            order = android.text.TextUtils.join(";", parts);   // String.join is API 26 > minSdk 24
        }
        modelManager.getLlama().setSamplerOrder(order);
    }

    private void handleLoadModel(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            if (!acquireGenerationSlot(outputStream, "/models/load")) {
                return;
            }
            try {
                boolean success = modelManager.loadConfiguration(model);
                JSONObject response = new JSONObject();
                response.put("success", success);
                if (!success) {
                    response.put("error", "Failed to load model");
                }
                sendJsonResponse(outputStream, success ? 200 : 500, response.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid load-model request", e);
            sendErrorResponse(outputStream, 400, "Invalid JSON");
        }
    }

    private void handleUnloadModel(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = body.isEmpty() ? new JSONObject() : new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            if (modelManager.isBusy()) {
                sendErrorResponse(outputStream, 503, "Model is busy");
                return;
            }
            if (modelManager.isModelLoaded() && model.equals(modelManager.getCurrentConfigName())) {
                modelManager.free();
                if (modelManager.isModelLoaded()) {
                    sendErrorResponse(outputStream, 503, "Model is busy, unload skipped");
                    return;
                }
            }
            JSONObject response = new JSONObject();
            response.put("success", true);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            Log.e(TAG, "Invalid unload-model request", e);
            sendErrorResponse(outputStream, 400, "Invalid JSON");
        }
    }

    // --- keep_alive parsing -------------------------------------------------------

    /**
     * Parses the Ollama {@code keep_alive} field from a request object.
     * Returns the resolved value in seconds: {@code 0} = unload immediately,
     * negative = keep loaded indefinitely (our default).
     */
    private static long parseKeepAlive(JSONObject request) {
        if (!request.has("keep_alive")) return -1L;
        Object raw = request.opt("keep_alive");
        if (raw instanceof Number) return ((Number) raw).longValue();
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return -1L;
            try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
            if (s.length() > 1) {
                char unit = s.charAt(s.length() - 1);
                try {
                    long val = Long.parseLong(s.substring(0, s.length() - 1));
                    switch (unit) {
                        case 's': return val;
                        case 'm': return val * 60L;
                        case 'h': return val * 3600L;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        return -1L;
    }

    // --- Phase 1: new endpoints ---------------------------------------------------

    private void handlePs(OutputStream outputStream) throws IOException {
        try {
            JSONArray models = new JSONArray();
            if (modelManager.isModelLoaded()) {
                String configName = modelManager.getCurrentConfigName();
                ConfigurationManager.Configuration config = configManager.loadConfiguration(configName);
                File modelFile = config != null
                        ? ModelFileHelper.resolveStoredModelFile(context, config.modelUrl) : null;
                PromptTemplateManager.ModelFamily family = PromptTemplateManager.detectModelFamily(
                        modelFile != null ? modelFile.getAbsolutePath() : configName);
                String familyName = family.name().toLowerCase(Locale.US);

                JSONObject entry = new JSONObject();
                entry.put("name", configName);
                entry.put("model", configName);
                entry.put("size", modelFile != null && modelFile.exists() ? modelFile.length() : 0L);
                entry.put("digest", modelFile != null && modelFile.exists() ? computeModelDigest(modelFile) : "");
                entry.put("expires_at", "0001-01-01T00:00:00Z");
                entry.put("size_vram", 0);

                JSONObject details = new JSONObject();
                details.put("parent_model", "");
                details.put("format", "gguf");
                details.put("family", familyName);
                JSONArray families = new JSONArray();
                families.put(familyName);
                details.put("families", families);
                details.put("parameter_size", "unknown");
                details.put("quantization_level", "unknown");
                entry.put("details", details);

                models.put(entry);
            }
            JSONObject response = new JSONObject();
            response.put("models", models);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            Log.e(TAG, "Failed to build ps response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private void handleShow(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String modelName = resolveRequestedModel(request.optString("model", null));
            ConfigurationManager.Configuration config = configManager.loadConfiguration(modelName);
            File modelFile = ModelFileHelper.resolveStoredModelFile(context, config.modelUrl);
            PromptTemplateManager.ModelFamily family = PromptTemplateManager.detectModelFamily(
                    modelFile != null ? modelFile.getAbsolutePath() : config.modelUrl);
            String familyName = family.name().toLowerCase(Locale.US);

            String chatTemplate = "";
            if (modelManager.isModelLoaded() && modelName.equals(modelManager.getCurrentConfigName())) {
                // cached at load: the native getter waits for g_mutex for a whole generation
                chatTemplate = modelManager.getCachedChatTemplate();
            }
            if ((chatTemplate == null || chatTemplate.isEmpty()) && config.customChatTemplate != null) {
                chatTemplate = config.customChatTemplate;
            }

            JSONObject details = new JSONObject();
            details.put("parent_model", "");
            details.put("format", "gguf");
            details.put("family", familyName);
            JSONArray families = new JSONArray();
            families.put(familyName);
            details.put("families", families);
            details.put("parameter_size", "unknown");
            details.put("quantization_level", "unknown");

            JSONObject modalities = buildModelModalities(modelName, config);
            JSONArray capabilities = new JSONArray();
            if (modalities.optBoolean("vision", false) || modalities.optBoolean("audio", false)) {
                capabilities.put("multimodal");
            }

            JSONObject response = new JSONObject();
            response.put("license", "");
            response.put("modelfile", "");
            response.put("parameters", "");
            response.put("template", chatTemplate != null ? chatTemplate : "");
            response.put("details", details);
            response.put("model_info", new JSONObject());
            response.put("capabilities", capabilities);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException | IOException e) {
            Log.e(TAG, "Failed to build show response", e);
            sendErrorResponse(outputStream, 404, "model not found");
        }
    }

    /**
     * Create a new profile (configuration) referencing a given model path — WITHOUT downloading or
     * importing the model. Remote/HuggingFace URLs are fetched lazily on the next run that loads the
     * profile; local filenames are resolved from storage at that time.
     *
     * Request body (JSON):
     *   {
     *     "name":  "<new profile name>",   // required
     *     "model": "<path or URL>",        // model reference (alias: "modelUrl")
     *     "from":  "<source profile>",     // optional: copy this profile, then swap only the model
     *     "overwrite": false,              // optional: allow replacing an existing profile
     *     "overrides": { ... },            // optional: individual Configuration field overrides
     *     "<configField>": <value>         // optional: individual fields may also be set at top level
     *   }
     *
     * With "from", the source profile is copied and only the model (plus any explicit overrides) is
     * replaced. Without it, a fresh default configuration is the base.
     *
    /**
     * POST /api/import/gguf — standalone GGUF import (no profile creation).
     * Body: {"filename": "model.gguf", "data": "<Base64>"}
     * Response: {"status":"ok","filename":"model.gguf"}
     */
    private void handleImportGguf(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject req = new JSONObject(body != null ? body : "{}");
            String filename = req.optString("filename", "").trim();
            String data64   = req.optString("data", "").trim();
            if (filename.isEmpty() || !ModelFileHelper.isGgufFilename(filename)) {
                sendErrorResponse(outputStream, 400, "Missing or invalid .gguf filename");
                return;
            }
            if (data64.isEmpty()) {
                sendErrorResponse(outputStream, 400, "Missing field: data (Base64)");
                return;
            }
            String err = importGgufData(data64, filename);
            if (err != null) {
                sendErrorResponse(outputStream, 500, "Import failed: " + err);
                return;
            }
            JSONObject resp = new JSONObject();
            resp.put("status", "ok");
            resp.put("filename", filename);
            sendJsonResponse(outputStream, 200, resp.toString());
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        }
    }

    /** Base64 デコードして getModelStorageDir() に保存する共通ヘルパー。成功時 null、失敗時エラー文字列。 */
    private String importGgufData(String data64, String filename) {
        byte[] bytes;
        try {
            bytes = android.util.Base64.decode(data64, android.util.Base64.NO_WRAP);
        } catch (IllegalArgumentException e) {
            return "Base64 decode failed: " + e.getMessage();
        }
        File destDir = ModelFileHelper.getModelStorageDir(context);
        if (!destDir.exists()) destDir.mkdirs();
        File tmp = new File(destDir, filename + ".import_tmp");
        File dest = new File(destDir, filename);
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp, false)) {
            fos.write(bytes);
        } catch (IOException e) {
            tmp.delete();
            return "Write failed: " + e.getMessage();
        }
        if (dest.exists()) dest.delete();
        if (!tmp.renameTo(dest)) {
            tmp.delete();
            return "Rename failed for: " + filename;
        }
        return null;
    }

    /**
     * Extended field:
     *   "gguf_data": "<Base64-encoded GGUF bytes>"  // optional: import model file before creating profile
     *
     * When "gguf_data" is present the server decodes and saves the bytes as "model" filename into
     * getModelStorageDir(), then proceeds with profile creation using that filename.
     */
    private void handleCreateProfile(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = (body != null && !body.trim().isEmpty())
                    ? new JSONObject(body) : new JSONObject();

            String name = request.optString("name", "").trim();
            if (name.isEmpty()) {
                sendErrorResponse(outputStream, 400, "Missing required field: name");
                return;
            }

            String model = request.optString("model", request.optString("modelUrl", "")).trim();
            String from = request.optString("from", request.optString("source", "")).trim();

            // Don't clobber an existing profile unless explicitly allowed.
            boolean overwrite = request.optBoolean("overwrite", false);
            if (!overwrite && configManager.listConfigurations().contains(name)) {
                sendErrorResponse(outputStream, 409, "Profile already exists: " + name);
                return;
            }

            // If gguf_data is provided, import the model file.
            // Done AFTER the profile existence check so the model is not overwritten
            // when the profile creation would be rejected anyway.
            String ggufData = request.optString("gguf_data", "").trim();
            if (!ggufData.isEmpty()) {
                String filename = ModelFileHelper.extractFilename(model);

                // overwrite=true かつ model が空 → 既存プロファイルのモデルファイル名を継承する
                if ((filename == null || filename.isEmpty() || !ModelFileHelper.isGgufFilename(filename))
                        && overwrite) {
                    try {
                        ConfigurationManager.Configuration existing =
                                configManager.loadConfiguration(name);
                        filename = ModelFileHelper.extractFilename(existing.modelUrl);
                    } catch (Exception ignored) {}
                }

                if (filename == null || filename.isEmpty() || !ModelFileHelper.isGgufFilename(filename)) {
                    sendErrorResponse(outputStream, 400,
                            "gguf_data requires a valid .gguf filename in \"model\"");
                    return;
                }

                File destFile = new File(ModelFileHelper.getModelStorageDir(context), filename);
                if (!overwrite && destFile.exists()) {
                    // overwrite=false かつ同名ファイルあり → 既存ファイルを再利用してインポートをスキップ
                } else {
                    String importError = importGgufData(ggufData, filename);
                    if (importError != null) {
                        sendErrorResponse(outputStream, 500, "GGUF import failed: " + importError);
                        return;
                    }
                }
                request.put("model", filename);
                model = filename;
            }

            // Base config: a copy of the source profile ("from"), else a fresh default.
            JSONObject base;
            if (!from.isEmpty()) {
                ConfigurationManager.Configuration src;
                try {
                    src = configManager.loadConfiguration(from);
                } catch (IOException e) {
                    sendErrorResponse(outputStream, 404, "Source profile not found: " + from);
                    return;
                }
                base = src.toJSON();
            } else {
                base = new ConfigurationManager.Configuration().toJSON();
            }

            // Merge individual field values. Top-level request keys (except control keys) override the
            // base; an explicit "overrides" object then takes final precedence.
            java.util.Set<String> controlKeys = new java.util.HashSet<>(java.util.Arrays.asList(
                    "name", "model", "modelUrl", "from", "source", "overwrite", "overrides"));
            java.util.Iterator<String> keys = request.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (controlKeys.contains(key)) continue;
                base.put(key, request.get(key));
            }
            JSONObject overrides = request.optJSONObject("overrides");
            if (overrides != null) {
                java.util.Iterator<String> oKeys = overrides.keys();
                while (oKeys.hasNext()) {
                    String key = oKeys.next();
                    base.put(key, overrides.get(key));
                }
            }

            // Name + model are authoritative regardless of base/overrides.
            base.put("name", name);
            if (!model.isEmpty()) {
                base.put("modelUrl", model);
            }

            ConfigurationManager.Configuration config = ConfigurationManager.Configuration.fromJSON(base);
            config.name = name;
            if (!model.isEmpty()) {
                config.modelUrl = model;
            }

            // Persist only — no download/import here. Remote (HuggingFace) models are fetched lazily
            // on the next run that loads this profile.
            try {
                configManager.saveConfiguration(config);
            } catch (IOException | JSONException e) {
                Log.e(TAG, "Failed to save new profile", e);
                sendErrorResponse(outputStream, 500, "Failed to save profile");
                return;
            }

            boolean remote = ModelFileHelper.isRemoteModelReference(config.modelUrl);
            File modelFile = ModelFileHelper.resolveStoredModelFile(context, config.modelUrl);
            boolean present = modelFile != null && modelFile.exists();

            JSONObject response = new JSONObject();
            response.put("status", "created");
            response.put("name", config.name);
            response.put("copiedFrom", from.isEmpty() ? JSONObject.NULL : from);
            response.put("model", config.modelUrl);
            // download_pending: not on-device yet; fetched on next run that loads the profile.
            response.put("download_pending", remote && !present);
            response.put("configuration", config.toJSON());
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            Log.e(TAG, "Failed to create profile", e);
            sendErrorResponse(outputStream, 400, "Invalid request: " + e.getMessage());
        }
    }

    private void handleModelGet(OutputStream outputStream, String modelId) throws IOException {
        try {
            String loadedConfig = modelManager.getCurrentConfigName();
            boolean isLoaded = modelManager.isModelLoaded();
            long created = System.currentTimeMillis() / 1000L;

            for (String configName : configManager.listConfigurations()) {
                if (!configName.equals(modelId)) continue;
                ConfigurationManager.Configuration config = configManager.loadConfiguration(configName);
                File modelFile = ModelFileHelper.resolveStoredModelFile(context, config.modelUrl);
                PromptTemplateManager.ModelFamily family = PromptTemplateManager.detectModelFamily(
                        modelFile != null ? modelFile.getAbsolutePath() : config.modelUrl);

                JSONObject entry = new JSONObject();
                entry.put("id", configName);
                entry.put("name", configName);
                entry.put("object", "model");
                entry.put("owned_by", "llamacpp");
                entry.put("created", created);
                entry.put("in_cache", modelFile != null && modelFile.exists());
                entry.put("path", modelFile != null ? modelFile.getAbsolutePath() : config.modelUrl);
                JSONObject status = new JSONObject();
                status.put("value", (isLoaded && configName.equals(loadedConfig)) ? "loaded" : "unloaded");
                entry.put("status", status);
                entry.put("tags", new JSONArray());
                JSONObject details = new JSONObject();
                details.put("format", "gguf");
                details.put("family", family.name().toLowerCase(Locale.US));
                details.put("parameter_size", "unknown");
                details.put("quantization_level", "unknown");
                entry.put("details", details);

                sendJsonResponse(outputStream, 200, entry.toString());
                return;
            }
            sendErrorResponse(outputStream, 404, "model '" + modelId + "' not found");
        } catch (JSONException | IOException e) {
            Log.e(TAG, "Failed to build model-get response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private void handleModelDelete(OutputStream outputStream, String modelId) throws IOException {
        try {
            if (!configManager.listConfigurations().contains(modelId)) {
                sendErrorResponse(outputStream, 404, "model '" + modelId + "' not found");
                return;
            }
            if (modelManager.isBusy()) {
                sendErrorResponse(outputStream, 503, "Model is busy");
                return;
            }
            if (modelManager.isModelLoaded() && modelId.equals(modelManager.getCurrentConfigName())) {
                modelManager.free();
            }
            if (!configManager.deleteConfiguration(modelId)) {
                sendErrorResponse(outputStream, 500, "Failed to delete model");
                return;
            }
            sendJsonResponse(outputStream, 200, "{\"status\":\"success\"}");
        } catch (Exception e) {
            Log.e(TAG, "Failed to delete model: " + modelId, e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private void handleLoraAdapters(OutputStream outputStream) throws IOException {
        try {
            JSONArray result = new JSONArray();
            int id = 0;
            for (String configName : configManager.listConfigurations()) {
                ConfigurationManager.Configuration config = configManager.loadConfiguration(configName);
                if (config.loraAdapterUrl == null || config.loraAdapterUrl.isEmpty()) continue;
                File adapterFile = ModelFileHelper.resolveStoredModelFile(context, config.loraAdapterUrl);
                if (adapterFile == null) continue;
                JSONObject entry = new JSONObject();
                entry.put("id", id++);
                entry.put("path", adapterFile.getAbsolutePath());
                entry.put("scale", config.loraAdapterScale);
                result.put(entry);
            }
            sendJsonResponse(outputStream, 200, result.toString());
        } catch (JSONException | IOException e) {
            Log.e(TAG, "Failed to build lora-adapters response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private void applyNPredictOverride(JSONObject request, ConfigurationManager.Configuration config) {
        if (request == null || config == null) return;
        int override = -1;
        // Check top-level and options sub-object (Ollama API uses options.num_predict)
        JSONObject options = request.optJSONObject("options");
        if (request.has("num_predict")) {
            override = request.optInt("num_predict", -1);
        } else if (options != null && options.has("num_predict")) {
            override = options.optInt("num_predict", -1);
        } else if (request.has("n_predict")) {
            override = request.optInt("n_predict", -1);
        } else if (options != null && options.has("n_predict")) {
            override = options.optInt("n_predict", -1);
        } else if (request.has("max_tokens")) {
            override = request.optInt("max_tokens", -1);
        }
        int effective = override >= -1 && override != 0 ? override : config.nPredict;
        try {
            modelManager.getLlama().setNPredict(effective);
        } catch (Exception ignored) {}
        applyReasoningBudget(request, config);
    }

    /**
     * Per-request thinking budget for the native reasoning-budget sampler (consumed by the next
     * generation). Thinking off → -2 (no budget sampler). Thinking on → the explicit cap from
     * reasoning_budget_tokens / thinking_budget_tokens (top level or options; Anthropic
     * thinking.budget_tokens and Gemini thinkingBudget are mapped to it), else -1 = auto: the native
     * side caps thinking so the answer always keeps part of the remaining context. Without it a
     * small model (Qwen3.5-2B) could think until n_ctx ran out and answer nothing.
     */
    private void applyReasoningBudget(JSONObject request, ConfigurationManager.Configuration config) {
        int budget = -2;
        if (resolveEnableThinking(request, config)) {
            budget = -1;
            JSONObject options = request.optJSONObject("options");
            String[] keys = {"reasoning_budget_tokens", "thinking_budget_tokens", "reasoning_budget"};
            for (String key : keys) {
                Object v = request.has(key) ? request.opt(key)
                        : (options != null && options.has(key) ? options.opt(key) : null);
                if (v instanceof Number && ((Number) v).intValue() >= 0) {
                    budget = ((Number) v).intValue();
                    break;
                }
            }
        }
        try {
            modelManager.getLlama().setReasoningBudget(budget);
        } catch (Throwable ignored) {
            // older native lib without the method: no budget, same as before
        }
    }

    /**
     * Extract options.num_ctx from the request and notify ModelManager.
     * If the requested n_ctx differs from the currently loaded one, a model reload is triggered.
     * Must be called BEFORE modelManager.loadConfiguration().
     */
    private void applyNumCtxOverride(JSONObject request) {
        if (request == null) return;
        JSONObject options = request.optJSONObject("options");
        int numCtx = 0;
        if (options != null && options.has("num_ctx")) {
            numCtx = options.optInt("num_ctx", 0);
        } else if (request.has("num_ctx")) {
            numCtx = request.optInt("num_ctx", 0);
        }
        if (numCtx > 0) {
            modelManager.setNCtxOverrideForNextLoad(numCtx);
        }
    }

    /**
     * Resolve the effective {@code enableThinking} for this request.
     * <p>
     * Priority (highest first):
     * <ol>
     *   <li>{@code reasoning_format} field in the request body:
     *       {@code "none"} → thinking disabled, {@code "auto"} → thinking enabled.</li>
     *   <li>The model config's {@code enableThinking} flag.</li>
     * </ol>
     * This lets the WebUI's "Disable reasoning content parsing" toggle
     * ({@code reasoning_format=none}) override the per-profile setting on a
     * per-request basis, without touching the saved configuration.
     */
    private static boolean resolveEnableThinking(JSONObject request, ConfigurationManager.Configuration config) {
        boolean configDefault = config == null || config.enableThinking;
        if (request == null) return configDefault;

        // 1st priority: "think" (Ollama standard — boolean or level string)
        Object think = request.opt("think");
        if (think instanceof Boolean) return (Boolean) think;
        if (think instanceof String) {
            String s = (String) think;
            if (!s.isEmpty()) return !"false".equalsIgnoreCase(s);
        }

        // 2nd priority: reasoning_format (our WebUI and compatible clients)
        String fmt = request.optString("reasoning_format", null);
        if (fmt != null) return !"none".equalsIgnoreCase(fmt);

        // 3rd priority: chat_template_kwargs — model-specific thinking keys
        JSONObject kwargs = request.optJSONObject("chat_template_kwargs");
        if (kwargs != null) {
            if (kwargs.has("enable_thinking"))
                return kwargs.optBoolean("enable_thinking", configDefault);
            if (kwargs.has("enable_reasoning"))
                return kwargs.optBoolean("enable_reasoning", configDefault);
            if (kwargs.has("reasoning"))
                return !"off".equalsIgnoreCase(kwargs.optString("reasoning", ""));
        }

        return configDefault;
    }

    private void applyRequestOverrides(ConfigurationManager.Configuration config, JSONObject request) {
        if (config == null || request == null) {
            return;
        }

        // Merge options sub-object (Ollama API convention) into request for uniform handling
        JSONObject options = request.optJSONObject("options");

        if (options != null && options.has("temperature") && !request.has("temperature")) {
            try { request.put("temperature", options.get("temperature")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("top_k") && !request.has("top_k")) {
            try { request.put("top_k", options.get("top_k")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("top_p") && !request.has("top_p")) {
            try { request.put("top_p", options.get("top_p")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("min_p") && !request.has("min_p")) {
            try { request.put("min_p", options.get("min_p")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("repeat_penalty") && !request.has("repeat_penalty")) {
            try { request.put("repeat_penalty", options.get("repeat_penalty")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("repeat_last_n") && !request.has("repeat_last_n")) {
            try { request.put("repeat_last_n", options.get("repeat_last_n")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("mirostat") && !request.has("mirostat")) {
            try { request.put("mirostat", options.get("mirostat")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("mirostat_tau") && !request.has("mirostat_tau")) {
            try { request.put("mirostat_tau", options.get("mirostat_tau")); } catch (Exception ignored) {}
        }
        if (options != null && options.has("mirostat_eta") && !request.has("mirostat_eta")) {
            try { request.put("mirostat_eta", options.get("mirostat_eta")); } catch (Exception ignored) {}
        }
        // Ollama puts these in "options" too; previously only the top-level fields were honoured,
        // so options.presence_penalty etc. were silently ignored.
        if (options != null) {
            String[][] aliases = {
                    {"presence_penalty", "presence_penalty"},
                    {"frequency_penalty", "frequency_penalty"},
                    {"typical_p", "typ_p"},
                    {"typ_p", "typ_p"},
            };
            for (String[] a : aliases) {
                if (options.has(a[0]) && !request.has(a[1])) {
                    try { request.put(a[1], options.get(a[0])); } catch (Exception ignored) {}
                }
            }
        }

        if (request.has("temperature")) {
            config.temp = request.optDouble("temperature", config.temp);
        }
        if (request.has("top_k")) {
            config.topK = request.optInt("top_k", config.topK);
        }
        if (request.has("top_p")) {
            config.topP = request.optDouble("top_p", config.topP);
        }
        if (request.has("min_p")) {
            config.minP = request.optDouble("min_p", config.minP);
        }
        if (request.has("dynatemp_range")) {
            config.dynatempRange = request.optDouble("dynatemp_range", config.dynatempRange);
        }
        if (request.has("dynatemp_exponent")) {
            config.dynatempExponent = request.optDouble("dynatemp_exponent", config.dynatempExponent);
        }
        if (request.has("xtc_probability")) {
            config.xtcProbability = request.optDouble("xtc_probability", config.xtcProbability);
        }
        if (request.has("xtc_threshold")) {
            config.xtcThreshold = request.optDouble("xtc_threshold", config.xtcThreshold);
        }
        if (request.has("typ_p")) {
            config.typicalP = request.optDouble("typ_p", config.typicalP);
        }
        if (request.has("repeat_last_n")) {
            config.penaltyLastN = request.optInt("repeat_last_n", config.penaltyLastN);
        }
        if (request.has("repeat_penalty")) {
            config.penaltyRepeat = request.optDouble("repeat_penalty", config.penaltyRepeat);
        }
        if (request.has("presence_penalty")) {
            config.penaltyPresent = request.optDouble("presence_penalty", config.penaltyPresent);
        }
        if (request.has("frequency_penalty")) {
            config.penaltyFreq = request.optDouble("frequency_penalty", config.penaltyFreq);
        }
        if (request.has("dry_multiplier")) {
            config.dryMultiplier = request.optDouble("dry_multiplier", config.dryMultiplier);
        }
        if (request.has("dry_base")) {
            config.dryBase = request.optDouble("dry_base", config.dryBase);
        }
        if (request.has("dry_allowed_length")) {
            config.dryAllowedLength = request.optInt("dry_allowed_length", config.dryAllowedLength);
        }
        if (request.has("dry_penalty_last_n")) {
            config.dryPenaltyLastN = request.optInt("dry_penalty_last_n", config.dryPenaltyLastN);
        }
        if (request.has("mirostat")) {
            config.mirostat = request.optInt("mirostat", config.mirostat);
        }
        if (request.has("mirostat_tau")) {
            config.mirostatTau = request.optDouble("mirostat_tau", config.mirostatTau);
        }
        if (request.has("mirostat_eta")) {
            config.mirostatEta = request.optDouble("mirostat_eta", config.mirostatEta);
        }
    }

    /**
     * WebUI pre-flight: would using {@code model} download files first? Lists each file with its
     * size so the WebUI can ask the user before sending the request that triggers the download.
     */
    private void handleDownloadCheck(OutputStream outputStream, Map<String, String> queryParams) throws IOException {
        try {
            String model = resolveRequestedModel(queryParams.get("model"));
            List<ModelManager.PendingDownload> pending = modelManager.getPendingDownloads(model, true);
            modelManager.resolveDownloadSizes(pending);
            JSONObject response = new JSONObject();
            response.put("model", model);
            response.put("needs_download", !pending.isEmpty());
            JSONArray files = new JSONArray();
            for (ModelManager.PendingDownload d : pending) {
                JSONObject f = new JSONObject();
                f.put("name", d.fileName);
                f.put("size", d.sizeBytes);
                f.put("projector", d.projector);
                files.put(f);
            }
            response.put("files", files);
            response.put("total_bytes", ModelManager.totalDownloadBytes(pending));
            ModelManager.DownloadState state = modelManager.getDownloadState();
            response.put("download_active", state.active);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 500, "Failed to build download check");
        }
    }

    /** Progress of the model download in progress (polled by the WebUI progress popup). */
    private void handleDownloadStatus(OutputStream outputStream) throws IOException {
        try {
            ModelManager.DownloadState state = modelManager.getDownloadState();
            JSONObject response = new JSONObject();
            response.put("active", state.active);
            response.put("file", state.fileName != null ? state.fileName : "");
            response.put("model", state.configName != null ? state.configName : "");
            response.put("percent", state.percent);
            response.put("total_bytes", state.totalBytes);
            response.put("downloaded_bytes", state.downloadedBytes());
            response.put("busy", modelManager.isBusy());
            response.put("model_loaded", modelManager.isModelLoaded());
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 500, "Failed to build download status");
        }
    }

    /** The app's display language, so the WebUI can follow it. */
    private void handleUiLanguage(OutputStream outputStream) throws IOException {
        try {
            JSONObject response = new JSONObject();
            response.put("language", AppLanguageManager.getOrInitDisplayLanguage(context));
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 500, "Failed to read language");
        }
    }

    private void handleWebUi(OutputStream outputStream, String path) throws IOException {
        String assetName = resolveWebUiAssetName(path);
        byte[] assetBytes;
        try {
            assetBytes = loadWebUiAsset(assetName);
        } catch (IOException e) {
            Log.w(TAG, "WebUI asset not found: " + assetName, e);
            sendErrorResponse(outputStream, 404, "Not Found");
            return;
        }
        if (assetBytes == null) {
            sendErrorResponse(outputStream, 404, "Not Found");
            return;
        }
        if ("index.html".equals(assetName)) {
            assetBytes = injectWebUiDefaults(assetBytes);
        }
        sendBinaryResponse(outputStream, 200, WEBUI_CONTENT_TYPES.get(assetName), assetBytes);
    }

    private static final String WEBUI_EXT_SCRIPT_TAG = "<script src=\"./app-ext.js\"></script>";

    /**
     * Tell the WebUI which model to pre-select on a new chat when none is loaded yet (the app's
     * initial profile, "default Light"). Without it the WebUI only auto-selects a loaded model, so
     * on first launch no model was selected.
     */
    private byte[] injectWebUiDefaults(byte[] indexHtml) {
        try {
            String html = new String(indexHtml, StandardCharsets.UTF_8);
            if (!html.contains(WEBUI_EXT_SCRIPT_TAG)) {
                return indexHtml;
            }
            String defaultModel = configManager.getInitialConfigName();
            String script = "<script>window.__mmDefaultModel=" + JSONObject.quote(defaultModel)
                    .replace("</", "<\\/") + ";</script>";
            return html.replace(WEBUI_EXT_SCRIPT_TAG, script + WEBUI_EXT_SCRIPT_TAG)
                    .getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "Failed to inject WebUI defaults", e);
            return indexHtml;
        }
    }

    private String resolveWebUiAssetName(String path) {
        if (path == null || path.isEmpty() || "/".equals(path) || "/index.html".equals(path)) {
            return "index.html";
        }
        if ("/swagger".equals(path) || "/swagger/".equals(path)) {
            return "swagger.html";
        }
        String normalized = path.startsWith("/") ? path.substring(1) : path;
        if (WEBUI_CONTENT_TYPES.containsKey(normalized)) {
            return normalized;
        }
        return "index.html";
    }

    private byte[] loadWebUiAsset(String assetName) throws IOException {
        byte[] cached = webUiAssetCache.get(assetName);
        if (cached != null) {
            return cached;
        }

        AssetManager assetManager = context.getAssets();
        try (InputStream inputStream = assetManager.open(WEBUI_ASSET_ROOT + assetName);
             ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = inputStream.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            byte[] bytes = buffer.toByteArray();
            webUiAssetCache.put(assetName, bytes);
            return bytes;
        }
    }
    
    private void handleGenerate(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            String prompt = request.optString("prompt", "");
            String apiSystem = request.optString("system", null); // Optional system from API
            JSONArray tools = request.optJSONArray("tools");
            boolean stream = request.optBoolean("stream", true);
            boolean hasSharedToolConfig = hasSharedToolConfig();
            long keepAlive = parseKeepAlive(request);
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "generate request model=" + model + " stream=" + stream + " promptLen=" + prompt.length());
            }
            if (request.has("tools") && tools == null) {
                sendErrorResponse(outputStream, 400, "'tools' must be an array");
                return;
            }

            if (prompt.isEmpty()) {
                if (!acquireGenerationSlot(outputStream, "/api/generate")) return;
                try {
                    if (keepAlive != 0 && !modelManager.loadConfiguration(model)) {
                        sendErrorResponse(outputStream, 500, "Failed to load model: " + model);
                        return;
                    }
                    JSONObject result = new JSONObject();
                    result.put("model", model);
                    result.put("created_at", getTimestamp());
                    result.put("response", "");
                    result.put("done", true);
                    sendJsonResponse(outputStream, 200, result.toString());
                } finally {
                    modelManager.release();
                    if (keepAlive == 0) modelManager.free();
                }
                return;
            }

            // Ollama-native top-level "images": ["<base64>", …] → media for the vision pipeline.
            final List<byte[]> genMediaList = new ArrayList<>();
            JSONArray genImages = request.optJSONArray("images");
            if (genImages != null) {
                try {
                    for (int k = 0; k < genImages.length(); k++) {
                        String img = genImages.optString(k, "");
                        if (img.isEmpty()) continue;
                        JSONObject u = new JSONObject();
                        u.put("url", ollamaImageToDataUrl(img));
                        genMediaList.add(decodeImageUrl(u));
                    }
                } catch (InvalidMediaException e) {
                    sendErrorResponse(outputStream, 400, e.getMessage());
                    return;
                }
            }
            final byte[][] genMedia = genMediaList.toArray(new byte[0][]);
            StringBuilder genMarkers = new StringBuilder();
            for (int k = 0; k < genMedia.length; k++) genMarkers.append(MTMD_MEDIA_MARKER);
            final String effPrompt = genMarkers + prompt;

            if (!acquireGenerationSlot(outputStream, "/api/generate")) {
                return;
            }

            try {
                applyNumCtxOverride(request);
                // Load model/configuration if needed (will be fast if same config already loaded)
                if (!modelManager.loadConfiguration(model, genMedia.length > 0, false)) {
                    sendErrorResponse(outputStream, 500, "Failed to load configuration: " + model);
                    return;
                }
                if (genMedia.length > 0 && !modelManager.supportsVision()) {
                    sendErrorResponse(outputStream, 400, "image input is not supported by the current model");
                    return;
                }
                if (abortIfResetRequested(outputStream, "/api/generate")) {
                    return;
                }

                // Structured output: apply format/grammar (GBNF / JSON Schema) to the sampler.
                applyStructuredOutputConstraint(request);

                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    // Problem 3: apply per-request sampling overrides (temperature, top_k, …)
                    applyRequestOverrides(config, request);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply /api/generate request overrides", e);
                }
                // Problem 4: apply custom sampler chain order from request
                applySamplerOrderOverride(request);

                applyNPredictOverride(request, config);

                if (listener != null) {
                    listener.onGenerating(model);
                }

                // Use PromptTemplateManager for prompt generation
                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String customTemplate = (config != null) ? config.customChatTemplate : null;
                String settingsSystemPrompt = (config != null) ? config.systemPrompt : null;
                boolean enableThinking = resolveEnableThinking(request, config);
                String modelPath = modelManager.getCurrentModelPath();

                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            buildGenerateMessages(prompt, apiSystem),
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            serializeToolChoice(request.opt("tool_choice")),
                            request.optBoolean("parallel_tool_calls", false),
                            enableThinking,
                            new byte[0][],
                            true,
                            true
                    );
                    if (toolResult != null) {
                        sendOllamaGenerateToolResponse(outputStream, model, stream, toolResult);
                        return;
                    }
                }
                
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptForGenerateWithSelection(
                                effPrompt,
                                apiSystem,
                                customTemplate,
                                ggufChatTemplate,
                                settingsSystemPrompt,
                                modelPath,
                                enableThinking);
                logTemplateSelection("generate", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("api.generate.prompt", promptToUse);
                if (abortIfResetRequested(outputStream, "/api/generate")) {
                    return;
                }

                if (stream) {
                    final boolean[] errorSent = { false };
                    final AtomicBoolean clientDisconnected = new AtomicBoolean(false);
                    final Runnable onClientDisconnected = () -> {
                        if (clientDisconnected.compareAndSet(false, true)) {
                            Log.w(TAG, "Client disconnected during /api/generate stream");
                            modelManager.getLlama().cancelGeneration();
                        }
                    };
                    // Start chunked response
                    String header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/x-ndjson\r\n" +
                            corsOriginHeader() +
                            "Transfer-Encoding: chunked\r\n" +
                            "\r\n";
                    outputStream.write(header.getBytes(StandardCharsets.UTF_8));
                    outputStream.flush();

                    final Object writeLock = new Object();
                    // Use a queue + writer thread so the native generation thread is never blocked by network I/O
                    final java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue = new java.util.concurrent.LinkedBlockingQueue<>();
                    final StreamTokenFilter streamTokenFilter = new StreamTokenFilter(
                            tokenQueue,
                            () -> modelManager.getLlama().cancelGeneration()
                    );
                    // Think ON → structured mode: <think> content → delta.reasoning_content.
                    // Think OFF → strip mode: all reasoning blocks suppressed.
                    final ThinkBlockStreamFilter thinkBlockFilter = enableThinking
                            ? new ThinkBlockStreamFilter(streamTokenFilter,
                                    tok -> tokenQueue.offer(new ReasoningToken(tok)))
                            : new ThinkBlockStreamFilter(streamTokenFilter);
                    final Thread writerThread = new Thread(() -> {
                        try {
                            while (true) {
                                Object ev = tokenQueue.take();
                                if (ev == TOKEN_COMPLETE) {
                                    if (errorSent[0]) {
                                        break;
                                    }
                                    try {
                                        String metricsSuffix = buildPerfMetricsSuffix();
                                        if (!metricsSuffix.isEmpty()) {
                                            JSONObject metricsChunk = new JSONObject();
                                            metricsChunk.put("model", model);
                                            metricsChunk.put("created_at", getTimestamp());
                                            metricsChunk.put("response", metricsSuffix);
                                            metricsChunk.put("done", false);
                                            byte[] mBytes = (metricsChunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                            synchronized (writeLock) {
                                                outputStream.write((Integer.toHexString(mBytes.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
                                                outputStream.write(mBytes);
                                                outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                            }
                                        }
                                        JSONObject chunk = new JSONObject();
                                        chunk.put("model", model);
                                        chunk.put("created_at", getTimestamp());
                                        chunk.put("response", "");
                                        chunk.put("done", true);
                                        putOllamaMetrics(chunk);
                                        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing final streaming chunk", e);
                                        onClientDisconnected.run();
                                     }
                                     break;
                                 } else if (ev instanceof TokenError) {
                                     TokenError te = (TokenError) ev;
                                     try {
                                        errorSent[0] = true;
                                        JSONObject err = new JSONObject();
                                        err.put("error", te.error);
                                        byte[] chunkBytes = (err.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing error chunk", e);
                                        onClientDisconnected.run();
                                     }
                                     break;
                                 } else {
                                     try {
                                        JSONObject chunk = new JSONObject();
                                        chunk.put("model", model);
                                        chunk.put("created_at", getTimestamp());
                                        if (ev instanceof ReasoningToken) {
                                            chunk.put("thinking", ((ReasoningToken) ev).content);
                                            chunk.put("response", "");
                                        } else {
                                            String safeToken = stripResponseMarkers((String) ev);
                                            chunk.put("response", safeToken);
                                            logMaxDebugPayload("api.generate.stream.chunk.response", safeToken);
                                        }
                                        chunk.put("done", false);
                                        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing streaming chunk", e);
                                        onClientDisconnected.run();
                                        break;
                                     }
                                 }
                             }
                         } catch (InterruptedException ie) {
                             Log.w(TAG, "Writer thread interrupted", ie);
                            Thread.currentThread().interrupt();
                        } finally {
                            try { outputStream.flush(); } catch (Exception ignored) {}
                        }
                    }, "OllamaApiWriter-" + Thread.currentThread().getId());
                    writerThread.start();

                    final boolean[] streamedAny = { false };
                    modelManager.getLlama().setTokenListener(new LlamaNative.TokenListener() {
                        private int tokenCount = 0;

                        @Override
                        public void onToken(String token) {
                            tokenCount++;
                            streamedAny[0] = true;
                            if (BuildConfig.DEBUG && (tokenCount % 50 == 0)) {
                                Log.d(TAG, "generate stream tokens=" + tokenCount);
                            }
                            logMaxDebugPayload("api.generate.stream.model.token", token);
                            thinkBlockFilter.onToken(token);
                        }

                        @Override
                        public void onComplete() {
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "generate stream complete tokens=" + tokenCount);
                            }
                            thinkBlockFilter.onComplete();
                        }

                        @Override
                        public void onError(String error) {
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "generate stream error: " + error);
                            }
                            thinkBlockFilter.onError(error);
                        }
                    });

                    String streamResult = null;
                    try {
                        // This will trigger token callbacks
                        streamResult = genMedia.length > 0 ? modelManager.generate(promptToUse, genMedia) : modelManager.generate(promptToUse);
                    } finally {
                        modelManager.getLlama().setTokenListener(null);
                        if (!errorSent[0] && !clientDisconnected.get()) {
                            enqueueTerminalStreamResult(tokenQueue, streamedAny[0], streamResult);
                        }
                    }
                    try {
                        writerThread.join(5000);
                        if (writerThread.isAlive()) {
                            Log.w(TAG, "Writer thread did not finish before timeout (generate)");
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        Log.w(TAG, "Writer thread join interrupted (generate)", ie);
                    }
                } else {
                    // Non-streaming response
                    String rawResponse = genMedia.length > 0 ? modelManager.generate(promptToUse, genMedia) : modelManager.generate(promptToUse);
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendErrorResponse(outputStream, 400, ModelManager.ctxLimitMessage(rawResponse));
                        return;
                    }
                    logMaxDebugPayload("api.generate.nonstream.model.raw", rawResponse);
                    final String genReasoning;
                    final String genContent;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        genReasoning = parts[0];
                        genContent   = parts[1];
                    } else {
                        genReasoning = null;
                        genContent   = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String response = appendPerfMetrics(stripResponseMarkers(genContent));
                    logMaxDebugPayload("api.generate.nonstream.response", response);
                    JSONObject result = new JSONObject();
                    result.put("model", model);
                    result.put("created_at", getTimestamp());
                    result.put("response", response);
                    if (genReasoning != null && !genReasoning.isEmpty()) {
                        result.put("thinking", genReasoning);
                    }
                    result.put("done", true);
                    putOllamaMetrics(result);
                    logMaxDebugPayload("api.generate.nonstream.response.json", result.toString());

                    sendJsonResponse(outputStream, 200, result.toString());
                }
            } finally {
                modelManager.release();
                if (keepAlive == 0) modelManager.free();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in generate request", e);
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Tool-enabled generate request failed", e);
            sendErrorResponse(outputStream, 500, e.getMessage() != null ? e.getMessage() : "Tool-enabled generate failed");
        }
    }
    
    private void handleChat(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            JSONArray messages = request.optJSONArray("messages");
            JSONArray tools = request.optJSONArray("tools");
            boolean stream = request.optBoolean("stream", true);
            boolean hasSharedToolConfig = hasSharedToolConfig();
            long keepAlive = parseKeepAlive(request);

            if (messages == null) {
                if (!acquireGenerationSlot(outputStream, "/api/chat")) return;
                try {
                    if (keepAlive != 0 && !modelManager.loadConfiguration(model)) {
                        sendErrorResponse(outputStream, 500, "Failed to load model: " + model);
                        return;
                    }
                    JSONObject result = new JSONObject();
                    result.put("model", model);
                    result.put("created_at", getTimestamp());
                    result.put("done", true);
                    sendJsonResponse(outputStream, 200, result.toString());
                } finally {
                    modelManager.release();
                    if (keepAlive == 0) modelManager.free();
                }
                return;
            }
            if (messages.length() == 0) {
                sendErrorResponse(outputStream, 400, "messages must not be empty");
                return;
            }
            convertOllamaImagesInMessages(messages);
            if (request.has("tools") && tools == null) {
                sendErrorResponse(outputStream, 400, "'tools' must be an array");
                return;
            }

            if (!acquireGenerationSlot(outputStream, "/api/chat")) {
                return;
            }

            try {
                applyNumCtxOverride(request);
                RequestedModalities requestedModalities = detectRequestedModalities(messages);

                // Load model/configuration if needed (will be fast if same config already loaded)
                if (!modelManager.loadConfiguration(
                        model,
                        requestedModalities.vision,
                        requestedModalities.audio)) {
                    sendErrorResponse(outputStream, 500, "Failed to load configuration: " + model);
                    return;
                }
                if (abortIfResetRequested(outputStream, "/api/chat")) {
                    return;
                }

                // Structured output: apply format/grammar (GBNF / JSON Schema) to the sampler.
                applyStructuredOutputConstraint(request);

                // Get configuration for prompt template settings
                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    // Problem 3: apply per-request sampling overrides (temperature, top_k, …)
                    applyRequestOverrides(config, request);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply /api/chat request overrides", e);
                }
                // Problem 4: apply custom sampler chain order from request
                applySamplerOrderOverride(request);

                applyNPredictOverride(request, config);

                // Use PromptTemplateManager for prompt generation
                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String customTemplate = (config != null) ? config.customChatTemplate : null;
                String settingsSystemPrompt = (config != null) ? config.systemPrompt : null;
                boolean enableThinking = resolveEnableThinking(request, config);
                String modelPath = modelManager.getCurrentModelPath();
                DiagnosticsLogger.logEvent(context, "mm-diag",
                        "endpoint=/api/chat reqVision=" + requestedModalities.vision
                                + " reqAudio=" + requestedModalities.audio
                                + " supportsVision=" + modelManager.supportsVision()
                                + " supportsAudio=" + modelManager.supportsAudio());
                PreparedMessages preparedMessages = normalizeMessagesForMedia(
                        messages,
                        modelManager.supportsVision(),
                        modelManager.supportsAudio()
                );
                DiagnosticsLogger.logEvent(context, "mm-diag",
                        "endpoint=/api/chat mediaExtracted="
                                + (preparedMessages.hasMedia() ? preparedMessages.mediaFiles.size() : 0));
                
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                preparedMessages.messages,
                                customTemplate,
                                ggufChatTemplate,
                                settingsSystemPrompt,
                                modelPath,
                                enableThinking);
                logTemplateSelection("chat", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("api.chat.prompt", promptToUse);
                if (abortIfResetRequested(outputStream, "/api/chat")) {
                    return;
                }

                if (listener != null) {
                    listener.onGenerating(model);
                }

                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            preparedMessages.messages,
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            serializeToolChoice(request.opt("tool_choice")),
                            request.optBoolean("parallel_tool_calls", false),
                            enableThinking,
                            preparedMessages.toMediaArray(),
                            true,
                            true
                    );
                    if (toolResult != null) {
                        sendOllamaChatToolResponse(outputStream, model, stream, toolResult);
                        return;
                    }
                }

                if (stream) {
                    final boolean[] errorSent = { false };
                    final AtomicBoolean clientDisconnected = new AtomicBoolean(false);
                    final Runnable onClientDisconnected = () -> {
                        if (clientDisconnected.compareAndSet(false, true)) {
                            Log.w(TAG, "Client disconnected during /api/chat stream");
                            modelManager.getLlama().cancelGeneration();
                        }
                    };
                    // Start chunked response
                    String header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/x-ndjson\r\n" +
                            corsOriginHeader() +
                            "Transfer-Encoding: chunked\r\n" +
                            "\r\n";
                    outputStream.write(header.getBytes(StandardCharsets.UTF_8));
                    outputStream.flush();

                    final Object writeLock = new Object();
                    // Use a queue + writer thread so the native generation thread is never blocked by network I/O
                    final java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue = new java.util.concurrent.LinkedBlockingQueue<>();
                    final StreamTokenFilter streamTokenFilter = new StreamTokenFilter(
                            tokenQueue,
                            () -> modelManager.getLlama().cancelGeneration()
                    );
                    // Think ON → structured mode: <think> content → message.reasoning_content.
                    // Think OFF → strip mode: all reasoning blocks suppressed.
                    final ThinkBlockStreamFilter thinkBlockFilter = enableThinking
                            ? new ThinkBlockStreamFilter(streamTokenFilter,
                                    tok -> tokenQueue.offer(new ReasoningToken(tok)))
                            : new ThinkBlockStreamFilter(streamTokenFilter);
                    final Thread writerThread = new Thread(() -> {
                        try {
                            while (true) {
                                Object ev = tokenQueue.take();
                                if (ev == TOKEN_COMPLETE) {
                                    if (errorSent[0]) {
                                        break;
                                    }
                                    try {
                                        String metricsSuffix = buildPerfMetricsSuffix();
                                        if (!metricsSuffix.isEmpty()) {
                                            JSONObject metricsChunk = new JSONObject();
                                            metricsChunk.put("model", model);
                                            metricsChunk.put("created_at", getTimestamp());
                                            JSONObject metricsMsg = new JSONObject();
                                            metricsMsg.put("role", "assistant");
                                            metricsMsg.put("content", metricsSuffix);
                                            metricsChunk.put("message", metricsMsg);
                                            metricsChunk.put("done", false);
                                            byte[] mBytes = (metricsChunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                            synchronized (writeLock) {
                                                outputStream.write((Integer.toHexString(mBytes.length) + "\r\n").getBytes(StandardCharsets.UTF_8));
                                                outputStream.write(mBytes);
                                                outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                            }
                                        }
                                        JSONObject chunk = new JSONObject();
                                        chunk.put("model", model);
                                        chunk.put("created_at", getTimestamp());

                                        JSONObject message = new JSONObject();
                                        message.put("role", "assistant");
                                        message.put("content", "");
                                        chunk.put("message", message);
                                        chunk.put("done", true);
                                        putOllamaMetrics(chunk);

                                        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing final streaming chunk", e);
                                        onClientDisconnected.run();
                                     }
                                     break;
                                 } else if (ev instanceof TokenError) {
                                     TokenError te = (TokenError) ev;
                                     try {
                                        errorSent[0] = true;
                                        JSONObject err = new JSONObject();
                                        err.put("error", te.error);
                                        byte[] chunkBytes = (err.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing error chunk", e);
                                        onClientDisconnected.run();
                                     }
                                     break;
                                 } else {
                                     try {
                                        JSONObject chunk = new JSONObject();
                                        chunk.put("model", model);
                                        chunk.put("created_at", getTimestamp());

                                        JSONObject message = new JSONObject();
                                        message.put("role", "assistant");
                                        if (ev instanceof ReasoningToken) {
                                            message.put("content", "");
                                            message.put("thinking", ((ReasoningToken) ev).content);
                                        } else {
                                            String safeToken = stripResponseMarkers((String) ev);
                                            message.put("content", safeToken);
                                            logMaxDebugPayload("api.chat.stream.chunk.content", safeToken);
                                        }
                                        chunk.put("message", message);
                                        chunk.put("done", false);

                                        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                                        synchronized (writeLock) {
                                            String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
                                            outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
                                            outputStream.write(chunkBytes);
                                             outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
                                             outputStream.flush();
                                         }
                                     } catch (Exception e) {
                                        Log.w(TAG, "Error writing streaming chunk", e);
                                        onClientDisconnected.run();
                                        break;
                                     }
                                 }
                             }
                         } catch (InterruptedException ie) {
                             Log.w(TAG, "Writer thread interrupted", ie);
                            Thread.currentThread().interrupt();
                        } finally {
                            try { outputStream.flush(); } catch (Exception ignored) {}
                        }
                    }, "OllamaApiWriter-" + Thread.currentThread().getId());
                    writerThread.start();

                    // Tracks whether native emitted any token. If a generation ends up producing
                    // nothing on the stream (e.g. a context-fit shortfall that could not be
                    // auto-promoted — the intermediate error is intentionally suppressed from the
                    // stream), we deliver generate()'s returned message as content below so the
                    // client isn't left with an empty/hung stream.
                    final boolean[] streamedAny = { false };
                    modelManager.getLlama().setTokenListener(new LlamaNative.TokenListener() {
                        private int tokenCount = 0;

                        @Override
                        public void onToken(String token) {
                            tokenCount++;
                            streamedAny[0] = true;
                            if (BuildConfig.DEBUG && (tokenCount % 50 == 0)) {
                                Log.d(TAG, "chat stream tokens=" + tokenCount);
                            }
                            logMaxDebugPayload("api.chat.stream.model.token", token);
                            thinkBlockFilter.onToken(token);
                        }

                        @Override
                        public void onComplete() {
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "chat stream complete tokens=" + tokenCount);
                            }
                            thinkBlockFilter.onComplete();
                        }

                        @Override
                        public void onError(String error) {
                            if (BuildConfig.DEBUG) {
                                Log.d(TAG, "chat stream error: " + error);
                            }
                            thinkBlockFilter.onError(error);
                        }
                    });

                    String streamResult = null;
                    try {
                        streamResult = modelManager.generate(promptToUse, preparedMessages.toMediaArray());
                    } finally {
                        modelManager.getLlama().setTokenListener(null);
                        if (!errorSent[0] && !clientDisconnected.get()) {
                            enqueueTerminalStreamResult(tokenQueue, streamedAny[0], streamResult);
                        }
                    }
                    try {
                        writerThread.join(5000);
                        if (writerThread.isAlive()) {
                            Log.w(TAG, "Writer thread did not finish before timeout (chat)");
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        Log.w(TAG, "Writer thread join interrupted (chat)", ie);
                    }
                } else {
                    // Non-streaming response
                    String rawResponse = modelManager.generate(promptToUse, preparedMessages.toMediaArray());
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendErrorResponse(outputStream, 400, ModelManager.ctxLimitMessage(rawResponse));
                        return;
                    }
                    logMaxDebugPayload("api.chat.nonstream.model.raw", rawResponse);
                    final String chatReasoning;
                    final String chatContent;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        chatReasoning = parts[0];
                        chatContent   = parts[1];
                    } else {
                        chatReasoning = null;
                        chatContent   = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String response = appendPerfMetrics(stripResponseMarkers(chatContent));
                    logMaxDebugPayload("api.chat.nonstream.response", response);

                    JSONObject result = new JSONObject();
                    result.put("model", model);
                    result.put("created_at", getTimestamp());

                    JSONObject message = new JSONObject();
                    message.put("role", "assistant");
                    message.put("content", response);
                    if (chatReasoning != null && !chatReasoning.isEmpty()) {
                        message.put("thinking", chatReasoning);
                    }
                    result.put("message", message);
                    result.put("done", true);
                    putOllamaMetrics(result);
                    logMaxDebugPayload("api.chat.nonstream.response.json", result.toString());

                    sendJsonResponse(outputStream, 200, result.toString());
                }
            } finally {
                modelManager.release();
                if (keepAlive == 0) modelManager.free();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in chat request", e);
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        } catch (InvalidMediaException e) {
            Log.e(TAG, "Invalid media in chat request", e);
            sendErrorResponse(outputStream, 400, e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Tool-enabled chat request failed", e);
            sendErrorResponse(outputStream, 500, e.getMessage() != null ? e.getMessage() : "Tool-enabled chat failed");
        }
    }

    private void handleOpenAiChat(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            JSONArray messages = request.optJSONArray("messages");
            JSONArray tools = request.optJSONArray("tools");
            boolean stream = request.optBoolean("stream", true);
            boolean preEncodeOnly = request.has("n_predict") && request.optInt("n_predict", -1) == 0;
            final String chatId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
            final long createdAt = System.currentTimeMillis() / 1000L;

            if (messages == null || messages.length() == 0) {
                sendOpenAiErrorResponse(outputStream, 400, "No messages provided", "invalid_request_error");
                return;
            }
            if (request.has("tools") && tools == null) {
                sendOpenAiErrorResponse(outputStream, 400, "'tools' must be an array", "invalid_request_error");
                return;
            }

            if (!acquireGenerationSlot(outputStream, "/v1/chat/completions", true)) {
                return;
            }
            applyNumCtxOverride(request);

            try {
                RequestedModalities requestedModalities = detectRequestedModalities(messages);

                if (!modelManager.loadConfiguration(
                        model,
                        requestedModalities.vision,
                        requestedModalities.audio)) {
                    sendOpenAiErrorResponse(outputStream, 500, "Failed to load configuration: " + model, "server_error");
                    return;
                }
                if (modelManager.isResetPendingOrInProgress()) {
                    sendOpenAiErrorResponse(outputStream, 503, "Model reset requested", "unavailable_error");
                    return;
                }

                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    applyRequestOverrides(config, request);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply OpenAI request overrides", e);
                }
                // Problem 4: apply custom sampler chain order from request
                applySamplerOrderOverride(request);

                applyNPredictOverride(request, config);

                // Structured output: handle "response_format" (json_object / json_schema) and
                // also clear any grammar left over from a previous request.
                applyStructuredOutputConstraint(request);

                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String customTemplate = config != null ? config.customChatTemplate : null;
                String settingsSystemPrompt = config != null ? config.systemPrompt : null;
                boolean enableThinking = resolveEnableThinking(request, config);
                DiagnosticsLogger.logEvent(context, "mm-diag",
                        "endpoint=/v1/chat reqVision=" + requestedModalities.vision
                                + " reqAudio=" + requestedModalities.audio
                                + " supportsVision=" + modelManager.supportsVision()
                                + " supportsAudio=" + modelManager.supportsAudio());
                PreparedMessages preparedMessages = normalizeMessagesForMedia(
                        messages,
                        modelManager.supportsVision(),
                        modelManager.supportsAudio()
                );
                DiagnosticsLogger.logEvent(context, "mm-diag",
                        "endpoint=/v1/chat mediaExtracted="
                                + (preparedMessages.hasMedia() ? preparedMessages.mediaFiles.size() : 0));

                if (preEncodeOnly) {
                    JSONObject preResp = buildOpenAiChatResponse(model, "");
                    putChatMeta(preResp, chatId, createdAt);
                    sendJsonResponse(outputStream, 200, preResp.toString());
                    return;
                }

                boolean hasSharedToolConfig = hasSharedToolConfig();
                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            preparedMessages.messages,
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            serializeToolChoice(request.opt("tool_choice")),
                            request.optBoolean("parallel_tool_calls", false),
                            enableThinking,
                            preparedMessages.toMediaArray(),
                            true,
                            true
                    );
                    if (toolResult != null) {
                        if (stream) {
                            String header = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: text/event-stream\r\n" +
                                    "Cache-Control: no-cache\r\n" +
                                    "Connection: keep-alive\r\n" +
                                    corsOriginHeader() +
                                    "\r\n";
                            outputStream.write(header.getBytes(StandardCharsets.UTF_8));
                            outputStream.flush();
                            JSONObject roleChunk = buildOpenAiRoleChunk(model);
                            putChatMeta(roleChunk, chatId, createdAt);
                            sendSseEvent(outputStream, roleChunk.toString());

                            if ((toolResult.content != null && !toolResult.content.isEmpty())
                                    || (toolResult.reasoningContent != null && !toolResult.reasoningContent.isEmpty())
                                    || (toolResult.toolCalls != null && toolResult.toolCalls.length() > 0)) {
                                JSONObject contentChunk = buildOpenAiStreamChunk(
                                        model,
                                        toolResult.content,
                                        toolResult.reasoningContent,
                                        buildToolCallDeltas(toolResult.toolCalls),
                                        null
                                );
                                putChatMeta(contentChunk, chatId, createdAt);
                                sendSseEvent(outputStream, contentChunk.toString());
                            }

                            JSONObject finalChunk = buildOpenAiStreamChunk(
                                    model, "", null, null, toolResult.finishReason);
                            putChatMeta(finalChunk, chatId, createdAt);
                            sendSseEvent(outputStream, finalChunk.toString());
                            sendSseEvent(outputStream, "[DONE]");
                        } else {
                            JSONObject toolResp = buildOpenAiChatResponse(
                                    model,
                                    toolResult.content,
                                    toolResult.reasoningContent,
                                    toolResult.toolCalls,
                                    toolResult.finishReason
                            );
                            putChatMeta(toolResp, chatId, createdAt);
                            sendJsonResponse(outputStream, 200, toolResp.toString());
                        }
                        return;
                    }
                }

                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                preparedMessages.messages,
                                customTemplate,
                                ggufChatTemplate,
                                settingsSystemPrompt,
                                modelPath,
                                enableThinking);
                logTemplateSelection("chat.completions", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("openai.chat.prompt", promptToUse);

                if (stream) {
                    String header = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: keep-alive\r\n" +
                            corsOriginHeader() +
                            "\r\n";
                    outputStream.write(header.getBytes(StandardCharsets.UTF_8));
                    outputStream.flush();
                    JSONObject roleChunkNonTool = buildOpenAiRoleChunk(model);
                    putChatMeta(roleChunkNonTool, chatId, createdAt);
                    sendSseEvent(outputStream, roleChunkNonTool.toString());

                    final Object writeLock = new Object();
                    final boolean[] errorSent = { false };
                    final AtomicBoolean clientDisconnected = new AtomicBoolean(false);
                    final Runnable onClientDisconnected = () -> {
                        if (clientDisconnected.compareAndSet(false, true)) {
                            Log.w(TAG, "Client disconnected during /v1/chat/completions stream");
                            modelManager.getLlama().cancelGeneration();
                        }
                    };
                    final java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue = new java.util.concurrent.LinkedBlockingQueue<>();
                    final StreamTokenFilter streamTokenFilter = new StreamTokenFilter(
                            tokenQueue,
                            () -> modelManager.getLlama().cancelGeneration()
                    );
                    // Think ON → structured mode: <think> content → delta.reasoning_content.
                    // Think OFF → strip mode: all reasoning blocks suppressed.
                    final ThinkBlockStreamFilter thinkBlockFilter = enableThinking
                            ? new ThinkBlockStreamFilter(streamTokenFilter,
                                    tok -> tokenQueue.offer(new ReasoningToken(tok)))
                            : new ThinkBlockStreamFilter(streamTokenFilter);
                    final Thread writerThread = new Thread(() -> {
                        try {
                            while (true) {
                                Object ev = tokenQueue.take();
                                if (ev == TOKEN_COMPLETE) {
                                    synchronized (writeLock) {
                                        String metricsSuffix = buildPerfMetricsSuffix();
                                        if (!metricsSuffix.isEmpty()) {
                                            JSONObject metricsChunk = buildOpenAiStreamChunk(model, metricsSuffix, null, null, null);
                                            putChatMeta(metricsChunk, chatId, createdAt);
                                            sendSseEvent(outputStream, metricsChunk.toString());
                                        }
                                        JSONObject stopChunk = buildOpenAiStreamChunk(model, "", null, null, "stop");
                                        putChatMeta(stopChunk, chatId, createdAt);
                                        sendSseEvent(outputStream, stopChunk.toString());
                                        sendSseEvent(outputStream, "[DONE]");
                                    }
                                    break;
                                } else if (ev instanceof TokenError) {
                                    TokenError tokenError = (TokenError) ev;
                                    errorSent[0] = true;
                                    synchronized (writeLock) {
                                        sendSseEvent(outputStream, buildOpenAiErrorObject(500, tokenError.error, "server_error").toString());
                                        sendSseEvent(outputStream, "[DONE]");
                                    }
                                    break;
                                } else if (ev instanceof ReasoningToken) {
                                    synchronized (writeLock) {
                                        JSONObject reasoningChunk = buildOpenAiStreamChunk(model, null,
                                                ((ReasoningToken) ev).content, null, null);
                                        putChatMeta(reasoningChunk, chatId, createdAt);
                                        sendSseEvent(outputStream, reasoningChunk.toString());
                                    }
                                } else {
                                    String token = stripResponseMarkers((String) ev);
                                    if (token.isEmpty()) {
                                        continue;
                                    }
                                    synchronized (writeLock) {
                                        JSONObject tokenChunk = buildOpenAiStreamChunk(model, token, null, null, null);
                                        putChatMeta(tokenChunk, chatId, createdAt);
                                        sendSseEvent(outputStream, tokenChunk.toString());
                                    }
                                }
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Error writing OpenAI chat stream", e);
                            onClientDisconnected.run();
                        } finally {
                            try {
                                outputStream.flush();
                            } catch (Exception ignored) {
                            }
                        }
                    }, "OpenAiApiWriter-" + Thread.currentThread().getId());
                    writerThread.start();

                    // Tracks whether any token reached the stream. An n_ctx auto-promotion reloads
                    // the model mid-generate(), which clears this native token listener, so the
                    // retried generation's tokens never arrive here — and a suppressed CTX_TOO_SMALL
                    // (auto-expand off, or over-budget) streams nothing either. In both cases we fall
                    // back to delivering generate()'s returned text as a single content chunk so the
                    // client isn't left with an empty response.
                    final boolean[] streamedAny = { false };
                    modelManager.getLlama().setTokenListener(new LlamaNative.TokenListener() {
                        @Override
                        public void onToken(String token) {
                            streamedAny[0] = true;
                            thinkBlockFilter.onToken(token);
                        }

                        @Override
                        public void onComplete() {
                            thinkBlockFilter.onComplete();
                        }

                        @Override
                        public void onError(String error) {
                            thinkBlockFilter.onError(error);
                        }
                    });

                    String streamResult = null;
                    try {
                        streamResult = modelManager.generate(promptToUse, preparedMessages.toMediaArray());
                    } finally {
                        modelManager.getLlama().setTokenListener(null);
                        if (!errorSent[0] && !clientDisconnected.get()) {
                            enqueueTerminalStreamResult(tokenQueue, streamedAny[0], streamResult);
                        }
                    }

                    try {
                        writerThread.join(5000);
                        if (writerThread.isAlive()) {
                            Log.w(TAG, "OpenAI writer thread did not finish before timeout");
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        Log.w(TAG, "OpenAI writer thread join interrupted", ie);
                    }
                } else {
                    String rawResponse = modelManager.generate(promptToUse, preparedMessages.toMediaArray());
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendOpenAiErrorResponse(outputStream, 400,
                                ModelManager.ctxLimitMessage(rawResponse), "invalid_request_error");
                        return;
                    }
                    final String oaiReasoning;
                    final String oaiContent;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        oaiReasoning = parts[0];
                        oaiContent   = parts[1];
                    } else {
                        oaiReasoning = null;
                        oaiContent   = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String response = appendPerfMetrics(stripResponseMarkers(oaiContent));
                    JSONObject finalResp = buildOpenAiChatResponse(model, response,
                            (oaiReasoning != null && !oaiReasoning.isEmpty()) ? oaiReasoning : null,
                            null, "stop");
                    putChatMeta(finalResp, chatId, createdAt);
                    sendJsonResponse(outputStream, 200, finalResp.toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in OpenAI chat request", e);
            sendOpenAiErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage(), "invalid_request_error");
        } catch (InvalidMediaException e) {
            Log.e(TAG, "Invalid media in OpenAI chat request", e);
            sendOpenAiErrorResponse(outputStream, 400, e.getMessage(), "invalid_request_error");
        } catch (Exception e) {
            Log.e(TAG, "OpenAI chat request failed", e);
            sendOpenAiErrorResponse(
                    outputStream,
                    500,
                    e.getMessage() != null ? e.getMessage() : "OpenAI chat request failed",
                    "server_error");
        }
    }

    /**
     * Route generate()'s returned string onto a stream's token queue when nothing was streamed.
     * A terminal context-limit condition ({@link ModelManager#isCtxLimitError}) is surfaced as a
     * protocol error frame (via {@link TokenError}, which each emitter renders per wire format) —
     * never as fake assistant content — so GBNF / JSON-schema clients see a real server error. Any
     * other non-empty return (e.g. an auto-promote reload that cleared the listener) is delivered as
     * content so the client never receives an empty stream.
     */
    private void enqueueTerminalStreamResult(
            java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue,
            boolean streamedAny,
            String streamResult) {
        if (ModelManager.isCtxLimitError(streamResult)) {
            tokenQueue.offer(new TokenError(ModelManager.ctxLimitMessage(streamResult)));
            return;
        }
        if (!streamedAny && streamResult != null && !streamResult.isEmpty()) {
            tokenQueue.offer(stripResponseMarkers(streamResult));
        }
        tokenQueue.offer(TOKEN_COMPLETE);
    }

    // ==================== Shared streaming driver ====================

    /**
     * Formats streaming generation events for a specific wire protocol. The driver
     * ({@link #runStreamingGeneration}) owns the token queue, filter threads and generation lifecycle;
     * the emitter only serializes each event onto {@code outputStream} (already synchronized by the
     * driver, so implementations must not spawn their own writers).
     */
    private interface StreamEmitter {
        /** Write the HTTP status line, headers and any protocol prologue (e.g. an opening SSE frame). */
        void onStart(OutputStream out) throws IOException;
        /** A visible (non-reasoning) content token. */
        void onText(OutputStream out, String token) throws IOException;
        /** A reasoning/thinking token (only delivered when thinking is enabled). */
        void onReasoning(OutputStream out, String token) throws IOException;
        /** Generation finished successfully: write the terminal frames. */
        void onComplete(OutputStream out) throws IOException;
        /** Generation failed mid-stream: write an error frame so the client is not left hanging. */
        void onError(OutputStream out, String message) throws IOException;
    }

    /**
     * Runs a streaming generation and pushes each token to {@code emitter}. Mirrors the queue +
     * writer-thread + think-block-filter pattern used by {@link #handleOpenAiChat} so the native
     * generation thread is never blocked on network I/O, and factors it out for reuse by the
     * {@code /v1/completions} and {@code /v1/messages} endpoints.
     */
    private void runStreamingGeneration(
            OutputStream outputStream,
            String prompt,
            byte[][] media,
            boolean enableThinking,
            StreamEmitter emitter) throws IOException {
        final Object writeLock = new Object();
        final boolean[] errorSent = { false };
        final AtomicBoolean clientDisconnected = new AtomicBoolean(false);
        final Runnable onClientDisconnected = () -> {
            if (clientDisconnected.compareAndSet(false, true)) {
                Log.w(TAG, "Client disconnected during streaming response");
                modelManager.getLlama().cancelGeneration();
            }
        };
        final java.util.concurrent.LinkedBlockingQueue<Object> tokenQueue =
                new java.util.concurrent.LinkedBlockingQueue<>();
        final StreamTokenFilter streamTokenFilter = new StreamTokenFilter(
                tokenQueue, () -> modelManager.getLlama().cancelGeneration());
        final ThinkBlockStreamFilter thinkBlockFilter = enableThinking
                ? new ThinkBlockStreamFilter(streamTokenFilter,
                        tok -> tokenQueue.offer(new ReasoningToken(tok)))
                : new ThinkBlockStreamFilter(streamTokenFilter);

        emitter.onStart(outputStream);

        final Thread writerThread = new Thread(() -> {
            try {
                while (true) {
                    Object ev = tokenQueue.take();
                    if (ev == TOKEN_COMPLETE) {
                        synchronized (writeLock) { emitter.onComplete(outputStream); }
                        break;
                    } else if (ev instanceof TokenError) {
                        errorSent[0] = true;
                        synchronized (writeLock) { emitter.onError(outputStream, ((TokenError) ev).error); }
                        break;
                    } else if (ev instanceof ReasoningToken) {
                        synchronized (writeLock) { emitter.onReasoning(outputStream, ((ReasoningToken) ev).content); }
                    } else {
                        String token = stripResponseMarkers((String) ev);
                        if (token.isEmpty()) {
                            continue;
                        }
                        synchronized (writeLock) { emitter.onText(outputStream, token); }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Error writing streaming response", e);
                onClientDisconnected.run();
            } finally {
                try { outputStream.flush(); } catch (Exception ignored) {}
            }
        }, "StreamWriter-" + Thread.currentThread().getId());
        writerThread.start();

        final boolean[] streamedAny = { false };
        modelManager.getLlama().setTokenListener(new LlamaNative.TokenListener() {
            @Override public void onToken(String token) { streamedAny[0] = true; thinkBlockFilter.onToken(token); }
            @Override public void onComplete() { thinkBlockFilter.onComplete(); }
            @Override public void onError(String error) { thinkBlockFilter.onError(error); }
        });

        String streamResult = null;
        try {
            streamResult = modelManager.generate(prompt, media);
        } finally {
            modelManager.getLlama().setTokenListener(null);
            if (!errorSent[0] && !clientDisconnected.get()) {
                enqueueTerminalStreamResult(tokenQueue, streamedAny[0], streamResult);
            }
        }

        try {
            writerThread.join(5000);
            if (writerThread.isAlive()) {
                Log.w(TAG, "Stream writer thread did not finish before timeout");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Stream writer thread join interrupted", ie);
        }
    }

    // ==================== OpenAI legacy text completion (/v1/completions) ====================

    /**
     * OpenAI legacy completions. Unlike {@code /v1/chat/completions} this feeds the prompt to the
     * model verbatim (no chat template) and returns {@code object: "text_completion"} with the text on
     * {@code choices[].text}. Multimodal input is not part of this protocol; use chat/messages for that.
     */
    private void handleOpenAiCompletions(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            String prompt = extractCompletionPrompt(request.opt("prompt"));
            boolean stream = request.optBoolean("stream", false);
            final String cmplId = "cmpl-" + UUID.randomUUID().toString().replace("-", "");
            final long createdAt = System.currentTimeMillis() / 1000L;

            if (prompt == null) {
                sendOpenAiErrorResponse(outputStream, 400, "'prompt' is required (string or array of strings)", "invalid_request_error");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/v1/completions", true)) {
                return;
            }
            applyNumCtxOverride(request);
            try {
                if (!modelManager.loadConfiguration(model)) {
                    sendOpenAiErrorResponse(outputStream, 500, "Failed to load configuration: " + model, "server_error");
                    return;
                }
                if (modelManager.isResetPendingOrInProgress()) {
                    sendOpenAiErrorResponse(outputStream, 503, "Model reset requested", "unavailable_error");
                    return;
                }
                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    applyRequestOverrides(config, request);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply /v1/completions overrides", e);
                }
                applySamplerOrderOverride(request);
                applyNPredictOverride(request, config);
                applyStructuredOutputConstraint(request);

                final String promptToUse = prompt;
                logMaxDebugPayload("openai.completions.prompt", promptToUse);

                if (stream) {
                    final String modelF = model;
                    runStreamingGeneration(outputStream, promptToUse, new byte[0][], false, new StreamEmitter() {
                        @Override public void onStart(OutputStream out) throws IOException {
                            out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                        @Override public void onText(OutputStream out, String token) throws IOException {
                            try {
                                JSONObject chunk = buildTextCompletionChunk(modelF, token, null);
                                putCompletionMeta(chunk, cmplId, createdAt);
                                sendSseEvent(out, chunk.toString());
                            } catch (JSONException ignored) {}
                        }
                        @Override public void onReasoning(OutputStream out, String token) { /* not exposed by legacy completions */ }
                        @Override public void onComplete(OutputStream out) throws IOException {
                            try {
                                String metrics = buildPerfMetricsSuffix();
                                if (!metrics.isEmpty()) {
                                    JSONObject mc = buildTextCompletionChunk(modelF, metrics, null);
                                    putCompletionMeta(mc, cmplId, createdAt);
                                    sendSseEvent(out, mc.toString());
                                }
                                JSONObject stop = buildTextCompletionChunk(modelF, "", "stop");
                                putCompletionMeta(stop, cmplId, createdAt);
                                sendSseEvent(out, stop.toString());
                                sendSseEvent(out, "[DONE]");
                            } catch (JSONException ignored) {}
                        }
                        @Override public void onError(OutputStream out, String message) throws IOException {
                            try {
                                sendSseEvent(out, buildOpenAiErrorObject(500, message, "server_error").toString());
                                sendSseEvent(out, "[DONE]");
                            } catch (JSONException ignored) {}
                        }
                    });
                } else {
                    String rawResponse = modelManager.generate(promptToUse, new byte[0][]);
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendOpenAiErrorResponse(outputStream, 400,
                                ModelManager.ctxLimitMessage(rawResponse), "invalid_request_error");
                        return;
                    }
                    String content = appendPerfMetrics(stripResponseMarkers(
                            PromptTemplateManager.stripThinkingBlocks(rawResponse)));
                    JSONObject resp = buildTextCompletionResponse(model, content, "stop");
                    putCompletionMeta(resp, cmplId, createdAt);
                    sendJsonResponse(outputStream, 200, resp.toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in /v1/completions request", e);
            sendOpenAiErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage(), "invalid_request_error");
        } catch (Exception e) {
            Log.e(TAG, "/v1/completions request failed", e);
            sendOpenAiErrorResponse(outputStream, 500,
                    e.getMessage() != null ? e.getMessage() : "completions failed", "server_error");
        }
    }

    /** Accepts OpenAI {@code prompt} as a string or an array of strings (joined). Null if absent/empty. */
    private static String extractCompletionPrompt(Object promptObj) {
        if (promptObj instanceof String) {
            String s = (String) promptObj;
            return s.isEmpty() ? "" : s;
        }
        if (promptObj instanceof JSONArray) {
            JSONArray arr = (JSONArray) promptObj;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append("\n");
                sb.append(arr.optString(i, ""));
            }
            return sb.toString();
        }
        return null;
    }

    private boolean isCorsEnabled() {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_CORS_ENABLED, true);
    }

    /** Returns "Access-Control-Allow-Origin: *\r\n" when CORS is enabled, "" otherwise. */
    private String corsOriginHeader() {
        return isCorsEnabled() ? CORS_ALLOW_ORIGIN + "\r\n" : "";
    }

    private String sseHeader() {
        return "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: keep-alive\r\n" +
                corsOriginHeader() +
                "\r\n";
    }

    private static void putCompletionMeta(JSONObject obj, String id, long created) throws JSONException {
        obj.put("id", id);
        obj.put("created", created);
    }

    private JSONObject buildTextCompletionResponse(String model, String text, String finishReason) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("object", "text_completion");
        response.put("model", model);
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("text", text != null ? text : "");
        choice.put("finish_reason", finishReason != null ? finishReason : "stop");
        choice.put("logprobs", JSONObject.NULL);
        JSONArray choices = new JSONArray();
        choices.put(choice);
        response.put("choices", choices);
        putOpenAiUsage(response);
        return response;
    }

    private JSONObject buildTextCompletionChunk(String model, String text, String finishReason) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("object", "text_completion");
        response.put("model", model);
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("text", text != null ? text : "");
        choice.put("finish_reason", finishReason != null ? finishReason : JSONObject.NULL);
        choice.put("logprobs", JSONObject.NULL);
        JSONArray choices = new JSONArray();
        choices.put(choice);
        response.put("choices", choices);
        return response;
    }

    // ==================== Anthropic Messages API (/v1/messages) ====================

    /**
     * Anthropic-compatible Messages endpoint. Anthropic requests are translated into the same internal
     * OpenAI-style message/tool representation used by {@link #handleOpenAiChat} (so mmproj vision/audio
     * and shared tool execution are reused), then results are re-serialized into Anthropic's response
     * and SSE event shapes. Supports system prompts, multi-turn, thinking blocks, image/audio input and
     * basic tool_use/tool_result round-trips.
     */
    private void handleAnthropicMessages(OutputStream outputStream, String body, Map<String, String> headers) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            JSONArray anthropicMessages = request.optJSONArray("messages");
            if (anthropicMessages == null || anthropicMessages.length() == 0) {
                sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", "'messages' is required");
                return;
            }
            if (!request.has("max_tokens")) {
                sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", "'max_tokens' is required");
                return;
            }
            boolean stream = request.optBoolean("stream", false);
            final String msgId = "msg_" + UUID.randomUUID().toString().replace("-", "");

            // Parse anthropic-beta header for feature flags.
            String betaHeader = headers != null ? headers.getOrDefault("anthropic-beta", "") : "";
            boolean interleavedThinkingBeta = betaHeader.contains("interleaved-thinking");

            // Translate Anthropic → internal OpenAI-style messages + tools.
            JSONArray messages = anthropicToInternalMessages(request.opt("system"), anthropicMessages);
            JSONArray tools = anthropicToolsToOpenAi(request.optJSONArray("tools"));

            // Build a synthetic OpenAI-style request so the existing override/thinking plumbing applies.
            JSONObject oai = new JSONObject();
            if (request.has("max_tokens")) oai.put("max_tokens", request.opt("max_tokens"));
            if (request.has("temperature")) oai.put("temperature", request.opt("temperature"));
            if (request.has("top_p")) oai.put("top_p", request.opt("top_p"));
            if (request.has("top_k")) oai.put("top_k", request.opt("top_k"));
            JSONObject thinking = request.optJSONObject("thinking");
            if (thinking != null) {
                oai.put("think", "enabled".equalsIgnoreCase(thinking.optString("type", "")));
                if (thinking.has("budget_tokens")) {
                    oai.put("reasoning_budget_tokens", thinking.optInt("budget_tokens", -1));
                }
            } else if (interleavedThinkingBeta) {
                oai.put("think", true);
            }

            if (!acquireGenerationSlot(outputStream, "/v1/messages", false)) {
                return;
            }
            applyNumCtxOverride(oai);
            try {
                RequestedModalities mods = detectRequestedModalities(messages);
                if (!modelManager.loadConfiguration(model, mods.vision, mods.audio)) {
                    sendAnthropicErrorResponse(outputStream, 500, "api_error", "Failed to load configuration: " + model);
                    return;
                }
                if (modelManager.isResetPendingOrInProgress()) {
                    sendAnthropicErrorResponse(outputStream, 503, "overloaded_error", "Model reset requested");
                    return;
                }
                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    applyRequestOverrides(config, oai);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply /v1/messages overrides", e);
                }
                applyNPredictOverride(oai, config);
                applyStructuredOutputConstraint(new JSONObject());

                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String customTemplate = config != null ? config.customChatTemplate : null;
                String settingsSystemPrompt = config != null ? config.systemPrompt : null;
                boolean enableThinking = resolveEnableThinking(oai, config);

                PreparedMessages prepared = normalizeMessagesForMedia(
                        messages, modelManager.supportsVision(), modelManager.supportsAudio());

                // Tool-enabled turn: SharedToolManager returns a complete result (not token-streamed).
                boolean hasSharedToolConfig = hasSharedToolConfig();
                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            prepared.messages,
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            serializeToolChoice(anthropicToOpenAiToolChoice(request.optJSONObject("tool_choice"))),
                            false,
                            enableThinking,
                            prepared.toMediaArray(),
                            true,
                            true);
                    if (toolResult != null) {
                        if (stream) {
                            sendAnthropicToolStream(outputStream, msgId, model, toolResult);
                        } else {
                            JSONObject resp = buildAnthropicResponse(msgId, model,
                                    toolResult.content, toolResult.reasoningContent,
                                    toolResult.toolCalls, mapAnthropicStopReason(toolResult.finishReason));
                            sendJsonResponse(outputStream, 200, resp.toString());
                        }
                        return;
                    }
                }

                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                prepared.messages, customTemplate, ggufChatTemplate,
                                settingsSystemPrompt, modelPath, enableThinking);
                logTemplateSelection("anthropic.messages", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("anthropic.messages.prompt", promptToUse);

                if (stream) {
                    final String modelF = model;
                    runStreamingGeneration(outputStream, promptToUse, prepared.toMediaArray(), enableThinking,
                            new AnthropicStreamEmitter(msgId, modelF));
                } else {
                    String rawResponse = modelManager.generate(promptToUse, prepared.toMediaArray());
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error",
                                ModelManager.ctxLimitMessage(rawResponse));
                        return;
                    }
                    final String reasoning;
                    final String contentText;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        reasoning = parts[0];
                        contentText = parts[1];
                    } else {
                        reasoning = null;
                        contentText = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String finalText = appendPerfMetrics(stripResponseMarkers(contentText));
                    JSONObject resp = buildAnthropicResponse(msgId, model, finalText,
                            (reasoning != null && !reasoning.isEmpty()) ? reasoning : null,
                            null, "end_turn");
                    sendJsonResponse(outputStream, 200, resp.toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in /v1/messages request", e);
            sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", "Invalid JSON: " + e.getMessage());
        } catch (InvalidMediaException e) {
            Log.e(TAG, "Invalid media in /v1/messages request", e);
            sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "/v1/messages request failed", e);
            sendAnthropicErrorResponse(outputStream, 500, "api_error",
                    e.getMessage() != null ? e.getMessage() : "messages request failed");
        }
    }

    /** Anthropic {@code /v1/messages/count_tokens}: returns the prompt token count without generating. */
    private void handleAnthropicCountTokens(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            JSONArray anthropicMessages = request.optJSONArray("messages");
            if (anthropicMessages == null || anthropicMessages.length() == 0) {
                sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", "'messages' is required");
                return;
            }
            JSONArray messages = anthropicToInternalMessages(request.opt("system"), anthropicMessages);
            if (!acquireGenerationSlot(outputStream, "/v1/messages/count_tokens", false)) {
                return;
            }
            try {
                RequestedModalities mods = detectRequestedModalities(messages);
                if (!modelManager.loadConfiguration(model, mods.vision, mods.audio)) {
                    sendAnthropicErrorResponse(outputStream, 500, "api_error", "Failed to load configuration: " + model);
                    return;
                }
                ConfigurationManager.Configuration config = null;
                String customTemplate = null, settingsSystemPrompt = null;
                try {
                    config = configManager.loadConfiguration(model);
                    customTemplate = config.customChatTemplate;
                    settingsSystemPrompt = config.systemPrompt;
                } catch (Exception ignored) {}
                PreparedMessages prepared = normalizeMessagesForMedia(
                        messages, modelManager.supportsVision(), modelManager.supportsAudio());
                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                prepared.messages, customTemplate, ggufChatTemplate,
                                settingsSystemPrompt, modelPath, false);
                int tokenCount = 0;
                try {
                    JSONObject parsed = new JSONObject(modelManager.getLlama().tokenize(promptResult.prompt));
                    if (parsed.has("ids")) {
                        tokenCount = parsed.getJSONArray("ids").length();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "count_tokens tokenize failed", e);
                }
                JSONObject result = new JSONObject();
                result.put("input_tokens", Math.max(0, tokenCount));
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", "Invalid JSON: " + e.getMessage());
        } catch (InvalidMediaException e) {
            sendAnthropicErrorResponse(outputStream, 400, "invalid_request_error", e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "/v1/messages/count_tokens failed", e);
            sendAnthropicErrorResponse(outputStream, 500, "api_error",
                    e.getMessage() != null ? e.getMessage() : "count_tokens failed");
        }
    }

    // ---- Anthropic <-> internal conversion ----

    /**
     * Converts an Anthropic {@code system} field (string or array of text blocks) plus {@code messages}
     * into the internal OpenAI-style message array consumed by {@link #normalizeMessagesForMedia} and
     * {@link PromptTemplateManager}. Image/audio blocks become {@code image_url}/{@code input_audio}
     * parts; {@code tool_use} becomes assistant {@code tool_calls}; {@code tool_result} becomes a
     * {@code tool} role message.
     */
    private JSONArray anthropicToInternalMessages(Object system, JSONArray anthropicMessages) throws JSONException {
        JSONArray out = new JSONArray();
        String systemText = anthropicTextFromBlocks(system);
        if (systemText != null && !systemText.isEmpty()) {
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", systemText);
            out.put(sys);
        }
        for (int i = 0; i < anthropicMessages.length(); i++) {
            JSONObject msg = anthropicMessages.getJSONObject(i);
            String role = msg.optString("role", "user");
            Object content = msg.opt("content");
            if (content instanceof String) {
                JSONObject m = new JSONObject();
                m.put("role", role);
                m.put("content", content);
                out.put(m);
                continue;
            }
            if (!(content instanceof JSONArray)) {
                continue;
            }
            JSONArray blocks = (JSONArray) content;
            JSONArray parts = new JSONArray();          // text/image/audio parts for this message
            JSONArray toolCalls = new JSONArray();       // assistant tool_use blocks
            for (int b = 0; b < blocks.length(); b++) {
                JSONObject block = blocks.getJSONObject(b);
                String type = block.optString("type", "");
                switch (type) {
                    case "text": {
                        JSONObject p = new JSONObject();
                        p.put("type", "text");
                        p.put("text", block.optString("text", ""));
                        parts.put(p);
                        break;
                    }
                    case "image": {
                        parts.put(anthropicImageToOpenAiPart(block.optJSONObject("source")));
                        break;
                    }
                    case "audio": { // local extension (not in Anthropic's public schema) for mmproj audio
                        parts.put(anthropicAudioToOpenAiPart(block.optJSONObject("source")));
                        break;
                    }
                    case "thinking": {
                        // Extended thinking block in prior assistant turns — preserve as context.
                        String thinkText = block.optString("thinking", "");
                        if (!thinkText.isEmpty()) {
                            JSONObject p = new JSONObject();
                            p.put("type", "text");
                            p.put("text", "<thinking>" + thinkText + "</thinking>");
                            parts.put(p);
                        }
                        break;
                    }
                    case "redacted_thinking":
                        // Opaque redacted block — drop silently.
                        break;
                    case "tool_use": {
                        JSONObject call = new JSONObject();
                        call.put("id", block.optString("id", "call_" + b));
                        call.put("type", "function");
                        JSONObject fn = new JSONObject();
                        fn.put("name", block.optString("name", ""));
                        fn.put("arguments", block.opt("input") != null ? block.get("input").toString() : "{}");
                        call.put("function", fn);
                        toolCalls.put(call);
                        break;
                    }
                    case "tool_result": {
                        // Emitted as its own tool-role message (OpenAI convention).
                        JSONObject toolMsg = new JSONObject();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", block.optString("tool_use_id", ""));
                        toolMsg.put("content", anthropicTextFromBlocks(block.opt("content")));
                        out.put(toolMsg);
                        break;
                    }
                    case "document": {
                        JSONObject source = block.optJSONObject("source");
                        String title = block.optString("title", "");
                        String context = block.optString("context", "");
                        if (source != null) {
                            String sourceType = source.optString("type", "");
                            if ("text".equals(sourceType)) {
                                String docText = source.optString("data", "");
                                StringBuilder sb = new StringBuilder();
                                if (!title.isEmpty()) sb.append("[").append(title).append("]\n");
                                if (!context.isEmpty()) sb.append(context).append("\n");
                                sb.append(docText);
                                JSONObject p = new JSONObject();
                                p.put("type", "text");
                                p.put("text", sb.toString());
                                parts.put(p);
                            } else if ("base64".equals(sourceType)) {
                                String mediaType = source.optString("media_type", "");
                                String data = source.optString("data", "");
                                if ("application/pdf".equals(mediaType)) {
                                    List<byte[]> pages = renderPdfToImages(data);
                                    if (pages != null && !pages.isEmpty()) {
                                        // Always add a text header so text-only models still get
                                        // context even if images are stripped by normalizeMessagesForMedia.
                                        StringBuilder hdr = new StringBuilder();
                                        if (!title.isEmpty()) hdr.append("[Document: ").append(title).append("]\n");
                                        hdr.append("[PDF — ").append(pages.size()).append(" page(s) attached as image(s)]");
                                        if (!context.isEmpty()) hdr.append("\n").append(context);
                                        JSONObject tp = new JSONObject();
                                        tp.put("type", "text");
                                        tp.put("text", hdr.toString());
                                        parts.put(tp);
                                        // Page images for vision models.
                                        for (byte[] pageBytes : pages) {
                                            String b64 = Base64.encodeToString(pageBytes, Base64.NO_WRAP);
                                            JSONObject imgPart = new JSONObject();
                                            imgPart.put("type", "image_url");
                                            JSONObject imgUrl = new JSONObject();
                                            imgUrl.put("url", "data:image/png;base64," + b64);
                                            imgPart.put("image_url", imgUrl);
                                            parts.put(imgPart);
                                        }
                                    } else {
                                        // Rendering failed — text fallback.
                                        JSONObject p = new JSONObject();
                                        p.put("type", "text");
                                        p.put("text", title.isEmpty() ? "[PDF document]" : "[PDF document: " + title + "]");
                                        parts.put(p);
                                    }
                                }
                            } else if ("url".equals(sourceType)) {
                                String url = source.optString("url", "");
                                if (!url.isEmpty()) {
                                    JSONObject imgPart = new JSONObject();
                                    imgPart.put("type", "image_url");
                                    JSONObject imgUrl = new JSONObject();
                                    imgUrl.put("url", url);
                                    imgPart.put("image_url", imgUrl);
                                    parts.put(imgPart);
                                }
                            }
                        }
                        break;
                    }
                    default:
                        // Unknown block: fall back to any text field so nothing is silently dropped.
                        if (block.has("text")) {
                            JSONObject p = new JSONObject();
                            p.put("type", "text");
                            p.put("text", block.optString("text", ""));
                            parts.put(p);
                        }
                        break;
                }
            }
            // tool_result blocks already appended their own messages; only emit a role message if this
            // turn carried text/media/tool_use.
            if (parts.length() > 0 || toolCalls.length() > 0) {
                JSONObject m = new JSONObject();
                m.put("role", role);
                // Collapse a single text-only part to a plain string (cheaper prompt path).
                if (parts.length() == 1 && "text".equals(parts.getJSONObject(0).optString("type"))
                        && toolCalls.length() == 0) {
                    m.put("content", parts.getJSONObject(0).optString("text", ""));
                } else if (parts.length() > 0) {
                    m.put("content", parts);
                } else {
                    m.put("content", "");
                }
                if (toolCalls.length() > 0) {
                    m.put("tool_calls", toolCalls);
                }
                out.put(m);
            }
        }
        return out;
    }

    /** Joins the text of an Anthropic content value (string, or array of blocks) into a plain string. */
    private static String anthropicTextFromBlocks(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return "";
        }
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject block = arr.optJSONObject(i);
                if (block != null && "text".equals(block.optString("type", "text"))) {
                    sb.append(block.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return String.valueOf(value);
    }

    private static JSONObject anthropicImageToOpenAiPart(JSONObject source) throws JSONException {
        JSONObject part = new JSONObject();
        part.put("type", "image_url");
        JSONObject imageUrl = new JSONObject();
        if (source != null && "url".equals(source.optString("type", ""))) {
            imageUrl.put("url", source.optString("url", ""));
        } else if (source != null) {
            String mediaType = source.optString("media_type", "image/jpeg");
            String data = source.optString("data", "");
            imageUrl.put("url", "data:" + mediaType + ";base64," + data);
        }
        part.put("image_url", imageUrl);
        return part;
    }

    private static JSONObject anthropicAudioToOpenAiPart(JSONObject source) throws JSONException {
        JSONObject part = new JSONObject();
        part.put("type", "input_audio");
        JSONObject audio = new JSONObject();
        if (source != null) {
            audio.put("data", source.optString("data", ""));
            String mediaType = source.optString("media_type", "");
            String format = source.optString("format", "");
            if (format.isEmpty() && mediaType.contains("mp3")) format = "mp3";
            if (format.isEmpty()) format = "wav";
            audio.put("format", format);
        }
        part.put("input_audio", audio);
        return part;
    }

    /** Anthropic tools ({name, description, input_schema}) → OpenAI function tools. Null-safe. */
    private static JSONArray anthropicToolsToOpenAi(JSONArray anthropicTools) throws JSONException {
        if (anthropicTools == null || anthropicTools.length() == 0) {
            return null;
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < anthropicTools.length(); i++) {
            JSONObject t = anthropicTools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = new JSONObject();
            fn.put("name", t.optString("name", ""));
            if (t.has("description")) fn.put("description", t.optString("description", ""));
            JSONObject schema = t.optJSONObject("input_schema");
            fn.put("parameters", schema != null ? schema : new JSONObject());
            JSONObject wrapper = new JSONObject();
            wrapper.put("type", "function");
            wrapper.put("function", fn);
            out.put(wrapper);
        }
        return out;
    }

    /** Anthropic tool_choice ({type:auto|any|tool, name?}) → OpenAI tool_choice. */
    private static Object anthropicToOpenAiToolChoice(JSONObject toolChoice) throws JSONException {
        if (toolChoice == null) {
            return null;
        }
        String type = toolChoice.optString("type", "auto");
        if ("any".equals(type)) {
            return "required";
        }
        if ("tool".equals(type) && toolChoice.has("name")) {
            JSONObject choice = new JSONObject();
            choice.put("type", "function");
            JSONObject fn = new JSONObject();
            fn.put("name", toolChoice.optString("name", ""));
            choice.put("function", fn);
            return choice;
        }
        return "auto";
    }

    private static String mapAnthropicStopReason(String openAiFinishReason) {
        if ("tool_calls".equals(openAiFinishReason)) return "tool_use";
        if ("length".equals(openAiFinishReason)) return "max_tokens";
        return "end_turn";
    }

    // ---- Anthropic response serialization ----

    /**
     * Builds a non-streaming Anthropic {@code message} response. Thinking (if any) becomes a
     * {@code thinking} content block, text a {@code text} block, and OpenAI tool_calls become
     * {@code tool_use} blocks.
     */
    private JSONObject buildAnthropicResponse(String msgId, String model, String content,
            String reasoning, JSONArray toolCalls, String stopReason) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("id", msgId);
        response.put("type", "message");
        response.put("role", "assistant");
        response.put("model", model);

        JSONArray contentBlocks = new JSONArray();
        if (reasoning != null && !reasoning.isEmpty()) {
            JSONObject thinkingBlock = new JSONObject();
            thinkingBlock.put("type", "thinking");
            thinkingBlock.put("thinking", reasoning);
            contentBlocks.put(thinkingBlock);
        }
        if (content != null && !content.isEmpty()) {
            JSONObject textBlock = new JSONObject();
            textBlock.put("type", "text");
            textBlock.put("text", content);
            contentBlocks.put(textBlock);
        }
        if (toolCalls != null) {
            for (int i = 0; i < toolCalls.length(); i++) {
                JSONObject call = toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject toolUse = new JSONObject();
                toolUse.put("type", "tool_use");
                toolUse.put("id", call.optString("id", "toolu_" + i));
                toolUse.put("name", fn != null ? fn.optString("name", "") : "");
                toolUse.put("input", parseJsonObjectOrEmpty(fn != null ? fn.optString("arguments", "{}") : "{}"));
                contentBlocks.put(toolUse);
            }
        }
        if (contentBlocks.length() == 0) {
            JSONObject textBlock = new JSONObject();
            textBlock.put("type", "text");
            textBlock.put("text", "");
            contentBlocks.put(textBlock);
        }
        response.put("content", contentBlocks);
        response.put("stop_reason", stopReason);
        response.put("stop_sequence", JSONObject.NULL);
        response.put("usage", anthropicUsage());
        return response;
    }

    private JSONObject anthropicUsage() throws JSONException {
        JSONObject usage = new JSONObject();
        int inTokens = 0, outTokens = 0;
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama != null) {
                inTokens = llama.getLastNPromptTokens();
                outTokens = llama.getLastNEvalTokens();
            }
        } catch (Exception ignored) {}
        usage.put("input_tokens", inTokens);
        usage.put("output_tokens", outTokens);
        return usage;
    }

    private static JSONObject parseJsonObjectOrEmpty(String json) {
        try {
            return new JSONObject(json);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** Renders up to 10 pages of a base64-encoded PDF to PNG byte arrays (max 1024px wide). */
    private List<byte[]> renderPdfToImages(String base64Data) {
        List<byte[]> images = new ArrayList<>();
        File tmpFile = null;
        PdfRenderer renderer = null;
        ParcelFileDescriptor pfd = null;
        try {
            byte[] pdfBytes = Base64.decode(base64Data, Base64.DEFAULT);
            tmpFile = File.createTempFile("pdf_doc", ".pdf", context.getCacheDir());
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(pdfBytes);
            }
            pfd = ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(pfd);
            int maxPages = Math.min(renderer.getPageCount(), 10);
            for (int p = 0; p < maxPages; p++) {
                PdfRenderer.Page page = renderer.openPage(p);
                int w = page.getWidth(), h = page.getHeight();
                if (w > 1024) { h = h * 1024 / w; w = 1024; }
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                page.close();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.PNG, 80, baos);
                bmp.recycle();
                images.add(baos.toByteArray());
            }
        } catch (Exception e) {
            Log.w(TAG, "PDF rendering failed", e);
            return null;
        } finally {
            if (renderer != null) try { renderer.close(); } catch (Exception ignored) {}
            if (pfd != null) try { pfd.close(); } catch (Exception ignored) {}
            if (tmpFile != null) tmpFile.delete();
        }
        return images.isEmpty() ? null : images;
    }

    /** Anthropic SSE frame: {@code event: <type>\n data: <json>\n\n}. */
    private void sendAnthropicSse(OutputStream out, String eventType, String data) throws IOException {
        out.write(("event: " + eventType + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Streams a completed tool-enabled turn as Anthropic SSE events. The underlying tool call is
     * produced in one shot by {@link SharedToolManager}, so each block is emitted whole.
     */
    private void sendAnthropicToolStream(OutputStream out, String msgId, String model,
            SharedToolManager.ChatResult result) throws IOException, JSONException {
        out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
        out.flush();
        sendAnthropicSse(out, "message_start", anthropicMessageStart(msgId, model).toString());
        int index = 0;
        if (result.reasoningContent != null && !result.reasoningContent.isEmpty()) {
            emitWholeThinkingBlock(out, index++, result.reasoningContent);
        }
        if (result.content != null && !result.content.isEmpty()) {
            emitWholeTextBlock(out, index++, result.content);
        }
        if (result.toolCalls != null) {
            for (int i = 0; i < result.toolCalls.length(); i++) {
                JSONObject call = result.toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject start = new JSONObject();
                start.put("type", "content_block_start");
                start.put("index", index);
                JSONObject cb = new JSONObject();
                cb.put("type", "tool_use");
                cb.put("id", call.optString("id", "toolu_" + i));
                cb.put("name", fn != null ? fn.optString("name", "") : "");
                cb.put("input", new JSONObject());
                start.put("content_block", cb);
                sendAnthropicSse(out, "content_block_start", start.toString());

                JSONObject delta = new JSONObject();
                delta.put("type", "content_block_delta");
                delta.put("index", index);
                JSONObject d = new JSONObject();
                d.put("type", "input_json_delta");
                d.put("partial_json", fn != null ? fn.optString("arguments", "{}") : "{}");
                delta.put("delta", d);
                sendAnthropicSse(out, "content_block_delta", delta.toString());
                emitContentBlockStop(out, index);
                index++;
            }
        }
        sendAnthropicMessageDelta(out, mapAnthropicStopReason(result.finishReason));
        sendAnthropicSse(out, "message_stop", "{\"type\":\"message_stop\"}");
    }

    private JSONObject anthropicMessageStart(String msgId, String model) throws JSONException {
        JSONObject message = new JSONObject();
        message.put("id", msgId);
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("model", model);
        message.put("content", new JSONArray());
        message.put("stop_reason", JSONObject.NULL);
        message.put("stop_sequence", JSONObject.NULL);
        JSONObject usage = new JSONObject();
        int inTokens = 0;
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama != null) inTokens = llama.getLastNPromptTokens();
        } catch (Exception ignored) {}
        usage.put("input_tokens", inTokens);
        usage.put("output_tokens", 0);
        message.put("usage", usage);
        JSONObject event = new JSONObject();
        event.put("type", "message_start");
        event.put("message", message);
        return event;
    }

    private void emitWholeTextBlock(OutputStream out, int index, String text) throws IOException, JSONException {
        JSONObject start = new JSONObject();
        start.put("type", "content_block_start");
        start.put("index", index);
        JSONObject cb = new JSONObject();
        cb.put("type", "text");
        cb.put("text", "");
        start.put("content_block", cb);
        sendAnthropicSse(out, "content_block_start", start.toString());
        JSONObject delta = new JSONObject();
        delta.put("type", "content_block_delta");
        delta.put("index", index);
        JSONObject d = new JSONObject();
        d.put("type", "text_delta");
        d.put("text", text);
        delta.put("delta", d);
        sendAnthropicSse(out, "content_block_delta", delta.toString());
        emitContentBlockStop(out, index);
    }

    private void emitWholeThinkingBlock(OutputStream out, int index, String text) throws IOException, JSONException {
        JSONObject start = new JSONObject();
        start.put("type", "content_block_start");
        start.put("index", index);
        JSONObject cb = new JSONObject();
        cb.put("type", "thinking");
        cb.put("thinking", "");
        start.put("content_block", cb);
        sendAnthropicSse(out, "content_block_start", start.toString());
        JSONObject delta = new JSONObject();
        delta.put("type", "content_block_delta");
        delta.put("index", index);
        JSONObject d = new JSONObject();
        d.put("type", "thinking_delta");
        d.put("thinking", text);
        delta.put("delta", d);
        sendAnthropicSse(out, "content_block_delta", delta.toString());
        emitContentBlockStop(out, index);
    }

    private void emitContentBlockStop(OutputStream out, int index) throws IOException, JSONException {
        JSONObject stop = new JSONObject();
        stop.put("type", "content_block_stop");
        stop.put("index", index);
        sendAnthropicSse(out, "content_block_stop", stop.toString());
    }

    private void sendAnthropicMessageDelta(OutputStream out, String stopReason) throws IOException, JSONException {
        JSONObject event = new JSONObject();
        event.put("type", "message_delta");
        JSONObject delta = new JSONObject();
        delta.put("stop_reason", stopReason);
        delta.put("stop_sequence", JSONObject.NULL);
        event.put("delta", delta);
        JSONObject usage = new JSONObject();
        int outTokens = 0;
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama != null) outTokens = llama.getLastNEvalTokens();
        } catch (Exception ignored) {}
        usage.put("output_tokens", outTokens);
        event.put("usage", usage);
        sendAnthropicSse(out, "message_delta", event.toString());
    }

    private void sendAnthropicErrorResponse(OutputStream out, int statusCode, String type, String message)
            throws IOException {
        try {
            JSONObject error = new JSONObject();
            error.put("type", type);
            error.put("message", message);
            JSONObject wrapper = new JSONObject();
            wrapper.put("type", "error");
            wrapper.put("error", error);
            sendJsonResponse(out, statusCode, wrapper.toString());
        } catch (JSONException e) {
            sendErrorResponse(out, statusCode, message);
        }
    }

    /**
     * Token-by-token Anthropic SSE emitter with a small state machine that keeps a thinking block and a
     * text block correctly ordered and balanced (start/delta/stop). Thinking tokens (when enabled)
     * arrive before text tokens, matching Anthropic's block ordering.
     */
    private final class AnthropicStreamEmitter implements StreamEmitter {
        private final String msgId;
        private final String model;
        private static final int NONE = 0, THINKING = 1, TEXT = 2;
        private int state = NONE;
        private int nextIndex = 0;
        private int currentIndex = -1;

        AnthropicStreamEmitter(String msgId, String model) {
            this.msgId = msgId;
            this.model = model;
        }

        @Override public void onStart(OutputStream out) throws IOException {
            out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                sendAnthropicSse(out, "message_start", anthropicMessageStart(msgId, model).toString());
            } catch (JSONException ignored) {}
        }

        private void closeCurrent(OutputStream out) throws IOException {
            if (state != NONE && currentIndex >= 0) {
                try { emitContentBlockStop(out, currentIndex); } catch (JSONException ignored) {}
            }
        }

        private void openText(OutputStream out) throws IOException {
            closeCurrent(out);
            currentIndex = nextIndex++;
            state = TEXT;
            try {
                JSONObject start = new JSONObject();
                start.put("type", "content_block_start");
                start.put("index", currentIndex);
                JSONObject cb = new JSONObject();
                cb.put("type", "text");
                cb.put("text", "");
                start.put("content_block", cb);
                sendAnthropicSse(out, "content_block_start", start.toString());
            } catch (JSONException ignored) {}
        }

        private void openThinking(OutputStream out) throws IOException {
            closeCurrent(out);
            currentIndex = nextIndex++;
            state = THINKING;
            try {
                JSONObject start = new JSONObject();
                start.put("type", "content_block_start");
                start.put("index", currentIndex);
                JSONObject cb = new JSONObject();
                cb.put("type", "thinking");
                cb.put("thinking", "");
                start.put("content_block", cb);
                sendAnthropicSse(out, "content_block_start", start.toString());
            } catch (JSONException ignored) {}
        }

        @Override public void onText(OutputStream out, String token) throws IOException {
            if (state != TEXT) {
                openText(out);
            }
            try {
                JSONObject delta = new JSONObject();
                delta.put("type", "content_block_delta");
                delta.put("index", currentIndex);
                JSONObject d = new JSONObject();
                d.put("type", "text_delta");
                d.put("text", token);
                delta.put("delta", d);
                sendAnthropicSse(out, "content_block_delta", delta.toString());
            } catch (JSONException ignored) {}
        }

        @Override public void onReasoning(OutputStream out, String token) throws IOException {
            if (state != THINKING) {
                openThinking(out);
            }
            try {
                JSONObject delta = new JSONObject();
                delta.put("type", "content_block_delta");
                delta.put("index", currentIndex);
                JSONObject d = new JSONObject();
                d.put("type", "thinking_delta");
                d.put("thinking", token);
                delta.put("delta", d);
                sendAnthropicSse(out, "content_block_delta", delta.toString());
            } catch (JSONException ignored) {}
        }

        @Override public void onComplete(OutputStream out) throws IOException {
            String metrics = buildPerfMetricsSuffix();
            if (metrics != null && !metrics.isEmpty()) {
                if (state != TEXT) {
                    openText(out);
                }
                onText(out, metrics);
            }
            if (state == NONE) {
                // Nothing was emitted: send an empty text block so the stream is well-formed.
                openText(out);
            }
            closeCurrent(out);
            try {
                sendAnthropicMessageDelta(out, "end_turn");
            } catch (JSONException ignored) {}
            sendAnthropicSse(out, "message_stop", "{\"type\":\"message_stop\"}");
        }

        @Override public void onError(OutputStream out, String message) throws IOException {
            closeCurrent(out);
            try {
                JSONObject error = new JSONObject();
                error.put("type", "error");
                JSONObject e = new JSONObject();
                e.put("type", "api_error");
                e.put("message", message);
                error.put("error", e);
                sendAnthropicSse(out, "error", error.toString());
            } catch (JSONException ignored) {}
            sendAnthropicSse(out, "message_stop", "{\"type\":\"message_stop\"}");
        }
    }

    // ==================== Google Gemini ====================

    /**
     * Returns true for Gemini generateContent / streamGenerateContent paths:
     *   POST /v1beta/models/{model}:generateContent
     *   POST /v1beta/models/{model}:streamGenerateContent
     *   POST /v1/models/{model}:generateContent        (v1 alias)
     *   POST /v1/models/{model}:streamGenerateContent  (v1 alias)
     */
    private static boolean isGeminiGeneratePath(String path) {
        if (path == null) return false;
        return (path.startsWith("/v1beta/models/") || path.startsWith("/v1/models/"))
                && (path.endsWith(":generateContent") || path.endsWith(":streamGenerateContent"));
    }

    private static boolean isGeminiCountTokensPath(String path) {
        if (path == null) return false;
        return (path.startsWith("/v1beta/models/") || path.startsWith("/v1/models/"))
                && path.endsWith(":countTokens");
    }

    private static boolean isGeminiEmbedContentPath(String path) {
        if (path == null) return false;
        return (path.startsWith("/v1beta/models/") || path.startsWith("/v1/models/"))
                && (path.endsWith(":embedContent") || path.endsWith(":batchEmbedContents"));
    }

    /** GET /v1beta/models — lists all configs in Gemini model format. */
    private void handleGeminiModelsList(OutputStream outputStream) throws IOException {
        try {
            List<String> configs = new ArrayList<>(configManager.listConfigurations());
            JSONArray models = new JSONArray();
            for (String name : configs) {
                models.put(buildGeminiModelObject(name));
            }
            JSONObject response = new JSONObject();
            response.put("models", models);
            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            sendGeminiErrorResponse(outputStream, 500, "INTERNAL", "Failed to list models");
        }
    }

    /** GET /v1beta/models/{model} — returns a single config in Gemini model format. */
    private void handleGeminiModelGet(OutputStream outputStream, String modelId) throws IOException {
        try {
            String resolved = resolveRequestedModel(modelId);
            if (!configManager.listConfigurations().contains(resolved)) {
                sendGeminiErrorResponse(outputStream, 404, "NOT_FOUND", "model '" + modelId + "' not found");
                return;
            }
            sendJsonResponse(outputStream, 200, buildGeminiModelObject(resolved).toString());
        } catch (JSONException e) {
            sendGeminiErrorResponse(outputStream, 500, "INTERNAL", "Failed to get model");
        }
    }

    private JSONObject buildGeminiModelObject(String name) throws JSONException {
        ConfigurationManager.Configuration config = null;
        try { config = configManager.loadConfiguration(name); } catch (Exception ignored) {}
        int nCtx = config != null ? config.nCtx : 2048;
        JSONObject model = new JSONObject();
        model.put("name", "models/" + name);
        model.put("baseModelId", "");
        model.put("version", "1.0");
        model.put("displayName", name);
        model.put("description", "");
        model.put("inputTokenLimit", nCtx);
        model.put("outputTokenLimit", nCtx);
        JSONArray methods = new JSONArray();
        methods.put("generateContent");
        methods.put("streamGenerateContent");
        methods.put("countTokens");
        methods.put("embedContent");
        model.put("supportedGenerationMethods", methods);
        return model;
    }

    /** POST /v1beta/models/{model}:countTokens — tokenises the prompt and returns totalTokens. */
    private void handleGeminiCountTokens(OutputStream outputStream, String body,
            String modelFromPath) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(modelFromPath);
            JSONArray contents = request.optJSONArray("contents");
            if (contents == null || contents.length() == 0) {
                sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "'contents' is required");
                return;
            }
            Object systemInstruction = request.opt("systemInstruction");
            JSONArray messages = geminiContentsToInternalMessages(systemInstruction, contents);
            if (!acquireGenerationSlot(outputStream, "/v1beta/models:countTokens", false)) return;
            try {
                if (!modelManager.loadConfiguration(model)) {
                    sendGeminiErrorResponse(outputStream, 500, "INTERNAL", "Failed to load configuration: " + model);
                    return;
                }
                ConfigurationManager.Configuration config = null;
                String customTemplate = null, settingsSystemPrompt = null;
                try {
                    config = configManager.loadConfiguration(model);
                    customTemplate = config.customChatTemplate;
                    settingsSystemPrompt = config.systemPrompt;
                } catch (Exception ignored) {}
                PreparedMessages prepared = normalizeMessagesForMedia(messages, false, false);
                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                prepared.messages, customTemplate, ggufChatTemplate,
                                settingsSystemPrompt, modelPath, false);
                int tokenCount = 0;
                try {
                    JSONObject tok = new JSONObject(modelManager.getLlama().tokenize(promptResult.prompt));
                    if (tok.has("ids")) tokenCount = tok.getJSONArray("ids").length();
                } catch (Exception e) {
                    Log.w(TAG, "Gemini countTokens tokenize failed", e);
                }
                JSONObject response = new JSONObject();
                response.put("totalTokens", Math.max(0, tokenCount));
                sendJsonResponse(outputStream, 200, response.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "Invalid JSON: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Gemini countTokens failed", e);
            sendGeminiErrorResponse(outputStream, 500, "INTERNAL",
                    e.getMessage() != null ? e.getMessage() : "countTokens failed");
        }
    }

    /**
     * POST /v1beta/models/{model}:embedContent — Gemini embedding endpoint.
     * Accepts single {@code content} or batch {@code requests:[{model,content},...]} form.
     * Response: {@code {"embedding":{"values":[...]}}} or
     *           {@code {"embeddings":[{"values":[...]},...]}} for batch.
     */
    private void handleGeminiEmbedContent(OutputStream outputStream, String body,
            String modelFromPath) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            boolean isBatch = body.contains("\"requests\"");
            String model = resolveRequestedModel(modelFromPath);
            if (!acquireGenerationSlot(outputStream, "/v1beta/models:embedContent", false)) return;
            try {
                if (!loadModelForEmbedding(model)) {
                    sendGeminiErrorResponse(outputStream, 500, "INTERNAL", "Failed to load configuration: " + model);
                    return;
                }
                if (isBatch) {
                    JSONArray reqs = request.optJSONArray("requests");
                    if (reqs == null || reqs.length() == 0) {
                        sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "'requests' is required");
                        return;
                    }
                    JSONArray embeddings = new JSONArray();
                    for (int i = 0; i < reqs.length(); i++) {
                        JSONObject r = reqs.optJSONObject(i);
                        String text = r != null ? geminiContentToText(r.optJSONObject("content")) : "";
                        float[] vec = computeEmbeddingOrNull(text);
                        JSONObject emb = new JSONObject();
                        emb.put("values", vec != null ? floatArrayToJson(vec) : new JSONArray());
                        embeddings.put(emb);
                    }
                    sendJsonResponse(outputStream, 200,
                            new JSONObject().put("embeddings", embeddings).toString());
                } else {
                    String text = geminiContentToText(request.optJSONObject("content"));
                    if (text.isEmpty()) {
                        sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "'content' is required");
                        return;
                    }
                    float[] vec = computeEmbeddingOrNull(text);
                    JSONObject values = new JSONObject();
                    values.put("values", vec != null ? floatArrayToJson(vec) : new JSONArray());
                    sendJsonResponse(outputStream, 200,
                            new JSONObject().put("embedding", values).toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "Invalid JSON: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Gemini embedContent failed", e);
            sendGeminiErrorResponse(outputStream, 500, "INTERNAL",
                    e.getMessage() != null ? e.getMessage() : "embedContent failed");
        }
    }

    /** Extracts plain text from a Gemini content object ({parts:[{text:"..."},...]}). */
    private static String geminiContentToText(JSONObject content) {
        if (content == null) return "";
        JSONArray parts = content.optJSONArray("parts");
        return parts != null ? geminiPartsToText(parts) : "";
    }

    /** Extracts the model name from a Gemini path (the segment between "models/" and ":action"). */
    private static String geminiModelFromPath(String path) {
        // path = "/v1beta/models/gemini-2.0-flash:generateContent"
        int modelsIdx = path.indexOf("/models/");
        if (modelsIdx < 0) return "default";
        String afterModels = path.substring(modelsIdx + "/models/".length());
        int colonIdx = afterModels.lastIndexOf(':');
        String raw = colonIdx > 0 ? afterModels.substring(0, colonIdx) : afterModels;
        try {
            return java.net.URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException e) {
            return raw;
        }
    }

    /**
     * Handles Gemini generateContent and streamGenerateContent. Translates the Gemini request into
     * the internal OpenAI-style representation, runs generation (or shared-tool execution), then
     * serialises the result as a Gemini GenerateContentResponse.
     */
    private void handleGeminiGenerate(OutputStream outputStream, String body,
            String modelFromPath, boolean stream) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(modelFromPath);

            JSONArray contents = request.optJSONArray("contents");
            if (contents == null || contents.length() == 0) {
                sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "'contents' is required");
                return;
            }

            // Translate Gemini → internal OpenAI-style messages + tools.
            Object systemInstruction = request.opt("systemInstruction");
            JSONArray messages = geminiContentsToInternalMessages(systemInstruction, contents);
            JSONArray tools = geminiToolsToOpenAi(request.optJSONArray("tools"));
            String toolChoice = geminiToolChoiceToOpenAi(request.optJSONObject("toolConfig"));

            // Translate generationConfig → synthetic OpenAI-style params.
            JSONObject oai = new JSONObject();
            JSONObject genConfig = request.optJSONObject("generationConfig");
            if (genConfig != null) {
                if (genConfig.has("maxOutputTokens")) oai.put("max_tokens", genConfig.opt("maxOutputTokens"));
                if (genConfig.has("temperature"))     oai.put("temperature", genConfig.opt("temperature"));
                if (genConfig.has("topP"))            oai.put("top_p", genConfig.opt("topP"));
                if (genConfig.has("topK"))            oai.put("top_k", genConfig.opt("topK"));
                // responseMimeType: "application/json" → JSON mode
                String mimeType = genConfig.optString("responseMimeType", "");
                if ("application/json".equals(mimeType)) {
                    oai.put("response_format", new JSONObject().put("type", "json_object"));
                }
                // thinkingConfig: enable thinking with optional budget
                JSONObject thinkingConfig = genConfig.optJSONObject("thinkingConfig");
                if (thinkingConfig != null) {
                    int budget = thinkingConfig.optInt("thinkingBudget", -1);
                    // budget > 0 → enable thinking; budget == 0 → disable; -1 or absent → model default
                    if (budget != 0) oai.put("think", true);
                    if (budget > 0) oai.put("reasoning_budget_tokens", budget);
                }
            }

            String geminiEndpoint = stream
                    ? "/v1beta/models:streamGenerateContent"
                    : "/v1beta/models:generateContent";
            if (!acquireGenerationSlot(outputStream, geminiEndpoint, false)) {
                return;
            }
            applyNumCtxOverride(oai);
            try {
                RequestedModalities mods = detectRequestedModalities(messages);
                if (!modelManager.loadConfiguration(model, mods.vision, mods.audio)) {
                    sendGeminiErrorResponse(outputStream, 500, "INTERNAL", "Failed to load configuration: " + model);
                    return;
                }
                if (modelManager.isResetPendingOrInProgress()) {
                    sendGeminiErrorResponse(outputStream, 503, "UNAVAILABLE", "Model reset requested");
                    return;
                }
                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    applyRequestOverrides(config, oai);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply Gemini request overrides", e);
                }
                applyNPredictOverride(oai, config);
                applyStructuredOutputConstraint(new JSONObject());

                String ggufChatTemplate = modelManager.getLlama().getChatTemplate();
                String customTemplate  = config != null ? config.customChatTemplate : null;
                String settingsSystemPrompt = config != null ? config.systemPrompt : null;
                boolean enableThinking = resolveEnableThinking(oai, config);

                PreparedMessages prepared = normalizeMessagesForMedia(
                        messages, modelManager.supportsVision(), modelManager.supportsAudio());

                // Tool-enabled path.
                boolean hasSharedToolConfig = hasSharedToolConfig();
                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            prepared.messages,
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            SharedToolManager.serializeToolChoice(toolChoice),
                            false,
                            enableThinking,
                            prepared.toMediaArray(),
                            true,
                            true);
                    if (toolResult != null) {
                        if (stream) {
                            sendGeminiToolStream(outputStream, model, toolResult);
                        } else {
                            JSONObject resp = buildGeminiResponse(model,
                                    toolResult.content, toolResult.reasoningContent,
                                    toolResult.toolCalls,
                                    geminiFinishReason(toolResult.finishReason));
                            sendJsonResponse(outputStream, 200, resp.toString());
                        }
                        return;
                    }
                }

                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                prepared.messages, customTemplate, ggufChatTemplate,
                                settingsSystemPrompt, modelPath, enableThinking);
                logTemplateSelection("gemini.generate", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("gemini.generate.prompt", promptToUse);

                if (stream) {
                    final String modelF = model;
                    runStreamingGeneration(outputStream, promptToUse, prepared.toMediaArray(), enableThinking,
                            new GeminiStreamEmitter(modelF, enableThinking));
                } else {
                    String rawResponse = modelManager.generate(promptToUse, prepared.toMediaArray());
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT",
                                ModelManager.ctxLimitMessage(rawResponse));
                        return;
                    }
                    final String reasoning;
                    final String contentText;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        reasoning = parts[0];
                        contentText = parts[1];
                    } else {
                        reasoning = null;
                        contentText = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String finalText = appendPerfMetrics(stripResponseMarkers(contentText));
                    JSONObject resp = buildGeminiResponse(model, finalText,
                            (reasoning != null && !reasoning.isEmpty()) ? reasoning : null,
                            null, "STOP");
                    sendJsonResponse(outputStream, 200, resp.toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in Gemini request", e);
            sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", "Invalid JSON: " + e.getMessage());
        } catch (InvalidMediaException e) {
            Log.e(TAG, "Invalid media in Gemini request", e);
            sendGeminiErrorResponse(outputStream, 400, "INVALID_ARGUMENT", e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Gemini request failed", e);
            sendGeminiErrorResponse(outputStream, 500, "INTERNAL",
                    e.getMessage() != null ? e.getMessage() : "generateContent failed");
        }
    }

    // ---- Gemini <-> internal conversion ----

    /**
     * Converts Gemini {@code contents} (+ optional {@code systemInstruction}) into internal
     * OpenAI-style messages. Gemini roles: "user" / "model". Parts: text, inlineData (image),
     * functionCall (→ tool_calls), functionResponse (→ tool role message).
     */
    private static JSONArray geminiContentsToInternalMessages(
            Object systemInstruction, JSONArray contents) throws JSONException {
        JSONArray out = new JSONArray();

        // systemInstruction: {parts:[{text:"..."}]} or plain string.
        String sysText = geminiPartsToText(systemInstruction instanceof JSONObject
                ? ((JSONObject) systemInstruction).optJSONArray("parts") : null);
        if (sysText != null && !sysText.isEmpty()) {
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", sysText);
            out.put(sys);
        }

        for (int i = 0; i < contents.length(); i++) {
            JSONObject content = contents.optJSONObject(i);
            if (content == null) continue;
            String role = content.optString("role", "user");
            // Gemini "model" → OpenAI "assistant"
            String oaiRole = "model".equals(role) ? "assistant" : "user";
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null || parts.length() == 0) continue;

            JSONArray textParts  = new JSONArray();
            JSONArray toolCalls  = new JSONArray();

            for (int p = 0; p < parts.length(); p++) {
                JSONObject part = parts.optJSONObject(p);
                if (part == null) continue;

                if (part.has("text")) {
                    JSONObject tp = new JSONObject();
                    tp.put("type", "text");
                    tp.put("text", part.optString("text", ""));
                    textParts.put(tp);

                } else if (part.has("inlineData")) {
                    // Inline media: {mimeType, data(base64)}. Route by mimeType.
                    JSONObject inline = part.optJSONObject("inlineData");
                    if (inline != null) {
                        String mimeType = inline.optString("mimeType", "image/jpeg");
                        String data     = inline.optString("data", "");
                        if (mimeType.startsWith("audio/")) {
                            // Audio → input_audio part (format: mp3 or wav/pcm fallback)
                            String fmt = mimeType.contains("mp3") ? "mp3" : "wav";
                            JSONObject audioPart = new JSONObject();
                            audioPart.put("type", "input_audio");
                            JSONObject audioObj = new JSONObject();
                            audioObj.put("data", data);
                            audioObj.put("format", fmt);
                            audioPart.put("input_audio", audioObj);
                            textParts.put(audioPart);
                        } else {
                            // Image (or unknown) → image_url data-URI
                            JSONObject imgPart = new JSONObject();
                            imgPart.put("type", "image_url");
                            JSONObject imgUrl = new JSONObject();
                            imgUrl.put("url", "data:" + mimeType + ";base64," + data);
                            imgPart.put("image_url", imgUrl);
                            textParts.put(imgPart);
                        }
                    }

                } else if (part.has("fileData")) {
                    // fileData: {mimeType, fileUri}. Only HTTPS URIs can be fetched;
                    // gs:// Google Cloud URIs require auth and are silently dropped.
                    JSONObject fd = part.optJSONObject("fileData");
                    if (fd != null) {
                        String uri      = fd.optString("fileUri", "");
                        String mimeType = fd.optString("mimeType", "image/jpeg");
                        if (uri.startsWith("https://") || uri.startsWith("http://")) {
                            JSONObject imgPart = new JSONObject();
                            imgPart.put("type", "image_url");
                            JSONObject imgUrl = new JSONObject();
                            imgUrl.put("url", uri);
                            imgPart.put("image_url", imgUrl);
                            textParts.put(imgPart);
                        }
                        // gs:// or unsupported schemes: drop silently
                    }

                } else if (part.has("functionCall")) {
                    JSONObject fc = part.optJSONObject("functionCall");
                    if (fc != null) {
                        JSONObject call = new JSONObject();
                        call.put("type", "function");
                        // Gemini does not always provide an id; generate one.
                        call.put("id", "call_" + p);
                        JSONObject fn = new JSONObject();
                        fn.put("name", fc.optString("name", ""));
                        Object args = fc.opt("args");
                        fn.put("arguments", args != null ? args.toString() : "{}");
                        call.put("function", fn);
                        toolCalls.put(call);
                    }

                } else if (part.has("functionResponse")) {
                    // Tool result: emitted as a separate "tool" role message.
                    JSONObject fr = part.optJSONObject("functionResponse");
                    if (fr != null) {
                        JSONObject toolMsg = new JSONObject();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", "call_" + p);
                        Object response = fr.opt("response");
                        toolMsg.put("content", response != null ? response.toString() : "{}");
                        out.put(toolMsg);
                    }
                }
            }

            // Emit the assistant/user message if it carried text or tool_calls.
            if (textParts.length() > 0 || toolCalls.length() > 0) {
                JSONObject m = new JSONObject();
                m.put("role", oaiRole);
                if (textParts.length() == 1 && "text".equals(textParts.getJSONObject(0).optString("type"))
                        && toolCalls.length() == 0) {
                    m.put("content", textParts.getJSONObject(0).optString("text", ""));
                } else if (textParts.length() > 0) {
                    m.put("content", textParts);
                } else {
                    m.put("content", "");
                }
                if (toolCalls.length() > 0) {
                    m.put("tool_calls", toolCalls);
                }
                out.put(m);
            }
        }
        return out;
    }

    /** Joins text from a Gemini parts array into a plain string. Null-safe. */
    private static String geminiPartsToText(JSONArray parts) {
        if (parts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.optJSONObject(i);
            if (p != null && p.has("text")) {
                sb.append(p.optString("text", ""));
            }
        }
        return sb.toString();
    }

    /**
     * Converts Gemini tools (array of {functionDeclarations:[...]}) to OpenAI function tools.
     * Normalises Gemini's uppercase type names ("OBJECT" → "object") in parameter schemas.
     */
    private static JSONArray geminiToolsToOpenAi(JSONArray geminiTools) throws JSONException {
        if (geminiTools == null || geminiTools.length() == 0) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < geminiTools.length(); i++) {
            JSONObject toolGroup = geminiTools.optJSONObject(i);
            if (toolGroup == null) continue;
            JSONArray decls = toolGroup.optJSONArray("functionDeclarations");
            if (decls == null) continue;
            for (int d = 0; d < decls.length(); d++) {
                JSONObject decl = decls.optJSONObject(d);
                if (decl == null) continue;
                JSONObject fn = new JSONObject();
                fn.put("name", decl.optString("name", ""));
                if (decl.has("description")) fn.put("description", decl.optString("description", ""));
                JSONObject schema = decl.optJSONObject("parameters");
                fn.put("parameters", schema != null ? normalizeGeminiSchema(schema) : new JSONObject());
                JSONObject wrapper = new JSONObject();
                wrapper.put("type", "function");
                wrapper.put("function", fn);
                out.put(wrapper);
            }
        }
        return out.length() > 0 ? out : null;
    }

    /** Recursively lower-cases Gemini schema "type" values ("OBJECT" → "object" etc.). */
    private static JSONObject normalizeGeminiSchema(JSONObject schema) throws JSONException {
        JSONObject out = new JSONObject(schema.toString());
        if (out.has("type")) {
            out.put("type", out.optString("type", "").toLowerCase(java.util.Locale.US));
        }
        JSONObject props = out.optJSONObject("properties");
        if (props != null) {
            JSONObject normalizedProps = new JSONObject();
            java.util.Iterator<String> keys = props.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject prop = props.optJSONObject(key);
                normalizedProps.put(key, prop != null ? normalizeGeminiSchema(prop) : props.opt(key));
            }
            out.put("properties", normalizedProps);
        }
        JSONObject items = out.optJSONObject("items");
        if (items != null) out.put("items", normalizeGeminiSchema(items));
        return out;
    }

    /**
     * Maps Gemini toolConfig.functionCallingConfig.mode to an OpenAI tool_choice value.
     * AUTO → null (server default), ANY → "required", NONE → "none".
     */
    private static String geminiToolChoiceToOpenAi(JSONObject toolConfig) {
        if (toolConfig == null) return null;
        JSONObject fcc = toolConfig.optJSONObject("functionCallingConfig");
        if (fcc == null) return null;
        String mode = fcc.optString("mode", "AUTO");
        if ("ANY".equals(mode))  return "required";
        if ("NONE".equals(mode)) return "none";
        return null; // AUTO = server default
    }

    /** Maps an OpenAI finish reason to a Gemini finishReason string. */
    private static String geminiFinishReason(String openAiReason) {
        if ("length".equals(openAiReason))     return "MAX_TOKENS";
        if ("tool_calls".equals(openAiReason)) return "STOP";
        return "STOP";
    }

    // ---- Gemini response serialization ----

    /**
     * Builds a non-streaming Gemini GenerateContentResponse. Thinking (if any) becomes a
     * {@code thought:true} part before the text part. Tool calls become {@code functionCall} parts.
     */
    private JSONObject buildGeminiResponse(String model, String content, String reasoning,
            JSONArray toolCalls, String finishReason) throws JSONException {
        JSONArray parts = new JSONArray();

        if (reasoning != null && !reasoning.isEmpty()) {
            JSONObject thinkPart = new JSONObject();
            thinkPart.put("thought", true);
            thinkPart.put("text", reasoning);
            parts.put(thinkPart);
        }
        if (toolCalls != null && toolCalls.length() > 0) {
            for (int i = 0; i < toolCalls.length(); i++) {
                JSONObject call = toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject fcPart = new JSONObject();
                JSONObject fc = new JSONObject();
                fc.put("name", fn != null ? fn.optString("name", "") : "");
                fc.put("args", parseJsonObjectOrEmpty(fn != null ? fn.optString("arguments", "{}") : "{}"));
                fcPart.put("functionCall", fc);
                parts.put(fcPart);
            }
        } else {
            JSONObject textPart = new JSONObject();
            textPart.put("text", content != null ? content : "");
            parts.put(textPart);
        }

        JSONObject candidateContent = new JSONObject();
        candidateContent.put("parts", parts);
        candidateContent.put("role", "model");

        JSONObject candidate = new JSONObject();
        candidate.put("content", candidateContent);
        candidate.put("finishReason", finishReason != null ? finishReason : "STOP");
        candidate.put("index", 0);

        JSONObject response = new JSONObject();
        response.put("candidates", new JSONArray().put(candidate));
        response.put("usageMetadata", geminiUsageMetadata());
        response.put("modelVersion", model);
        return response;
    }

    private JSONObject geminiUsageMetadata() throws JSONException {
        JSONObject meta = new JSONObject();
        int inTokens = 0, outTokens = 0;
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama != null) {
                inTokens  = llama.getLastNPromptTokens();
                outTokens = llama.getLastNEvalTokens();
            }
        } catch (Exception ignored) {}
        meta.put("promptTokenCount",     inTokens);
        meta.put("candidatesTokenCount", outTokens);
        meta.put("totalTokenCount",      inTokens + outTokens);
        return meta;
    }

    /** Sends a completed tool-enabled turn as Gemini SSE events (one data frame per block). */
    private void sendGeminiToolStream(OutputStream out, String model,
            SharedToolManager.ChatResult result) throws IOException, JSONException {
        out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
        out.flush();
        // Emit thinking block if present.
        if (result.reasoningContent != null && !result.reasoningContent.isEmpty()) {
            JSONArray thinkParts = new JSONArray();
            JSONObject tp = new JSONObject();
            tp.put("thought", true);
            tp.put("text", result.reasoningContent);
            thinkParts.put(tp);
            sendGeminiSseChunk(out, model, thinkParts, null);
        }
        // Emit final content or tool calls.
        JSONArray parts = new JSONArray();
        if (result.toolCalls != null && result.toolCalls.length() > 0) {
            for (int i = 0; i < result.toolCalls.length(); i++) {
                JSONObject call = result.toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject fcPart = new JSONObject();
                JSONObject fc = new JSONObject();
                fc.put("name", fn != null ? fn.optString("name", "") : "");
                fc.put("args", parseJsonObjectOrEmpty(fn != null ? fn.optString("arguments", "{}") : "{}"));
                fcPart.put("functionCall", fc);
                parts.put(fcPart);
            }
        } else {
            JSONObject textPart = new JSONObject();
            textPart.put("text", result.content != null ? result.content : "");
            parts.put(textPart);
        }
        sendGeminiSseChunk(out, model, parts, "STOP");
    }

    private void sendGeminiSseChunk(OutputStream out, String model,
            JSONArray parts, String finishReason) throws IOException, JSONException {
        JSONObject candidateContent = new JSONObject();
        candidateContent.put("parts", parts);
        candidateContent.put("role", "model");
        JSONObject candidate = new JSONObject();
        candidate.put("content", candidateContent);
        if (finishReason != null) candidate.put("finishReason", finishReason);
        candidate.put("index", 0);
        JSONObject chunk = new JSONObject();
        chunk.put("candidates", new JSONArray().put(candidate));
        if (finishReason != null) chunk.put("usageMetadata", geminiUsageMetadata());
        chunk.put("modelVersion", model);
        sendSseEvent(out, chunk.toString());
    }

    /** Sends a Gemini error as {@code {"error":{"code":N,"message":"...","status":"S"}}}. */
    private void sendGeminiErrorResponse(OutputStream out, int code, String status, String message)
            throws IOException {
        try {
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message);
            err.put("status", status);
            JSONObject wrapper = new JSONObject();
            wrapper.put("error", err);
            sendJsonResponse(out, code, wrapper.toString());
        } catch (JSONException e) {
            sendErrorResponse(out, code, message);
        }
    }

    /** Streaming emitter that serialises each token as a Gemini SSE chunk. */
    private final class GeminiStreamEmitter implements StreamEmitter {
        private final String model;
        private final boolean enableThinking;
        private final StringBuilder thinkBuf = new StringBuilder();
        private final StringBuilder textBuf  = new StringBuilder();

        GeminiStreamEmitter(String model, boolean enableThinking) {
            this.model         = model;
            this.enableThinking = enableThinking;
        }

        @Override public void onStart(OutputStream out) throws IOException {
            out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override public void onText(OutputStream out, String token) throws IOException {
            try {
                JSONArray parts = new JSONArray();
                JSONObject p = new JSONObject();
                p.put("text", token);
                parts.put(p);
                sendGeminiSseChunk(out, model, parts, null);
            } catch (JSONException ignored) {}
        }

        @Override public void onReasoning(OutputStream out, String token) throws IOException {
            if (!enableThinking) return;
            try {
                JSONArray parts = new JSONArray();
                JSONObject p = new JSONObject();
                p.put("thought", true);
                p.put("text", token);
                parts.put(p);
                sendGeminiSseChunk(out, model, parts, null);
            } catch (JSONException ignored) {}
        }

        @Override public void onComplete(OutputStream out) throws IOException {
            String metrics = buildPerfMetricsSuffix();
            if (metrics != null && !metrics.isEmpty()) {
                onText(out, metrics);
            }
            try {
                // Final chunk carries finishReason + usageMetadata.
                JSONArray parts = new JSONArray();
                JSONObject p = new JSONObject();
                p.put("text", "");
                parts.put(p);
                sendGeminiSseChunk(out, model, parts, "STOP");
            } catch (JSONException ignored) {}
        }

        @Override public void onError(OutputStream out, String message) throws IOException {
            try {
                JSONObject errObj = new JSONObject();
                errObj.put("code", 500);
                errObj.put("message", message);
                errObj.put("status", "INTERNAL");
                JSONObject wrapper = new JSONObject();
                wrapper.put("error", errObj);
                sendSseEvent(out, wrapper.toString());
            } catch (JSONException ignored) {}
        }
    }

    // ==================== OpenAI Responses API ====================

    /**
     * OpenAI Responses API: {@code POST /v1/responses}.
     *
     * <p>Stateless implementation (no server-side conversation storage). Supports:
     * <ul>
     *   <li>{@code input}: plain string, OpenAI chat-style message array, or Responses API item array
     *       (type=message / type=function_call / type=function_call_output).</li>
     *   <li>{@code instructions}: prepended system message.</li>
     *   <li>{@code tools}: OpenAI function tool array; shared MCP tools are injected as usual.</li>
     *   <li>{@code reasoning.effort}: maps to the model's thinking toggle.</li>
     *   <li>{@code stream}: SSE event stream following the {@code response.*} event schema.</li>
     * </ul>
     */
    private void handleOpenAiResponses(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));

            Object inputRaw = request.opt("input");
            if (inputRaw == null || inputRaw == JSONObject.NULL) {
                sendOpenAiErrorResponse(outputStream, 400, "'input' is required", "invalid_request_error");
                return;
            }

            boolean stream = request.optBoolean("stream", false);
            final String respId = "resp_" + UUID.randomUUID().toString().replace("-", "");

            // Convert Responses API input → internal OpenAI-style messages.
            JSONArray messages = responsesInputToMessages(request.opt("instructions"), inputRaw);
            JSONArray tools = request.optJSONArray("tools");  // already OpenAI format

            // Build synthetic oai overrides object.
            JSONObject oai = new JSONObject();
            if (request.has("max_output_tokens")) oai.put("max_tokens", request.opt("max_output_tokens"));
            if (request.has("temperature"))       oai.put("temperature", request.opt("temperature"));
            if (request.has("top_p"))             oai.put("top_p", request.opt("top_p"));
            if (request.has("top_k"))             oai.put("top_k", request.opt("top_k"));
            // reasoning.effort → enable thinking
            JSONObject reasoning = request.optJSONObject("reasoning");
            if (reasoning != null && !reasoning.optString("effort", "").isEmpty()) {
                String effort = reasoning.optString("effort", "medium");
                oai.put("think", !"low".equals(effort));
            }

            if (!acquireGenerationSlot(outputStream, "/v1/responses", true)) {
                return;
            }
            applyNumCtxOverride(oai);
            try {
                RequestedModalities mods = detectRequestedModalities(messages);
                if (!modelManager.loadConfiguration(model, mods.vision, mods.audio)) {
                    sendOpenAiErrorResponse(outputStream, 500, "Failed to load configuration: " + model, "server_error");
                    return;
                }
                if (modelManager.isResetPendingOrInProgress()) {
                    sendOpenAiErrorResponse(outputStream, 503, "Model reset requested", "server_error");
                    return;
                }
                ConfigurationManager.Configuration config = null;
                try {
                    config = configManager.loadConfiguration(model);
                    applyRequestOverrides(config, oai);
                    modelManager.applyConfiguration(config);
                } catch (Exception e) {
                    Log.w(TAG, "Could not apply /v1/responses overrides", e);
                }
                applyNPredictOverride(oai, config);
                applyStructuredOutputConstraint(new JSONObject());

                String ggufChatTemplate   = modelManager.getLlama().getChatTemplate();
                String customTemplate     = config != null ? config.customChatTemplate : null;
                String settingsSystemPrompt = config != null ? config.systemPrompt : null;
                boolean enableThinking    = resolveEnableThinking(oai, config);

                String toolChoice = request.has("tool_choice")
                        ? SharedToolManager.serializeToolChoice(request.opt("tool_choice"))
                        : null;
                boolean parallelToolCalls = request.optBoolean("parallel_tool_calls", false);

                PreparedMessages prepared = normalizeMessagesForMedia(
                        messages, modelManager.supportsVision(), modelManager.supportsAudio());

                // Tool-enabled path.
                boolean hasSharedToolConfig = hasSharedToolConfig();
                if ((tools != null && tools.length() > 0) || hasSharedToolConfig) {
                    SharedToolManager.ChatResult toolResult = SharedToolManager.generateWithTools(
                            context,
                            modelManager.getLlama(),
                            prepared.messages,
                            tools,
                            customTemplate,
                            settingsSystemPrompt,
                            toolChoice,
                            parallelToolCalls,
                            enableThinking,
                            prepared.toMediaArray(),
                            true,
                            true);
                    if (toolResult != null) {
                        if (stream) {
                            sendResponsesToolStream(outputStream, respId, model, toolResult);
                        } else {
                            JSONObject resp = buildResponsesResponse(respId, model,
                                    toolResult.content, toolResult.reasoningContent,
                                    toolResult.toolCalls, "completed");
                            sendJsonResponse(outputStream, 200, resp.toString());
                        }
                        return;
                    }
                }

                String modelPath = modelManager.getCurrentModelPath();
                PromptTemplateManager.PromptBuildResult promptResult =
                        PromptTemplateManager.buildPromptFromMessagesWithSelection(
                                prepared.messages, customTemplate, ggufChatTemplate,
                                settingsSystemPrompt, modelPath, enableThinking);
                logTemplateSelection("openai.responses", promptResult.selection);
                String promptToUse = promptResult.prompt;
                logMaxDebugPayload("openai.responses.prompt", promptToUse);

                if (stream) {
                    runStreamingGeneration(outputStream, promptToUse, prepared.toMediaArray(), enableThinking,
                            new ResponsesStreamEmitter(respId, model, enableThinking));
                } else {
                    String rawResponse = modelManager.generate(promptToUse, prepared.toMediaArray());
                    if (ModelManager.isCtxLimitError(rawResponse)) {
                        sendOpenAiErrorResponse(outputStream, 400,
                                ModelManager.ctxLimitMessage(rawResponse), "invalid_request_error");
                        return;
                    }
                    final String reasoningText;
                    final String contentText;
                    if (enableThinking) {
                        String[] parts = PromptTemplateManager.extractThinkingContent(rawResponse);
                        reasoningText = parts[0];
                        contentText   = parts[1];
                    } else {
                        reasoningText = null;
                        contentText   = PromptTemplateManager.stripThinkingBlocks(rawResponse);
                    }
                    String finalText = appendPerfMetrics(stripResponseMarkers(contentText));
                    JSONObject resp = buildResponsesResponse(respId, model, finalText,
                            (reasoningText != null && !reasoningText.isEmpty()) ? reasoningText : null,
                            null, "completed");
                    sendJsonResponse(outputStream, 200, resp.toString());
                }
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            Log.e(TAG, "Invalid JSON in /v1/responses request", e);
            sendOpenAiErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage(), "invalid_request_error");
        } catch (InvalidMediaException e) {
            Log.e(TAG, "Invalid media in /v1/responses request", e);
            sendOpenAiErrorResponse(outputStream, 400, e.getMessage(), "invalid_request_error");
        } catch (Exception e) {
            Log.e(TAG, "/v1/responses request failed", e);
            sendOpenAiErrorResponse(outputStream, 500,
                    e.getMessage() != null ? e.getMessage() : "responses request failed", "server_error");
        }
    }

    // ---- Responses API input conversion ----

    /**
     * Converts Responses API {@code input} (string, chat-message array, or Responses-item array) plus
     * an optional {@code instructions} system prompt into the internal OpenAI-style message array.
     *
     * <p>Supported item types in array form:
     * <ul>
     *   <li>No {@code type} field (plain chat message): passed through as-is.</li>
     *   <li>{@code type:"message"}: Responses API message item; unwraps role/content.</li>
     *   <li>{@code type:"function_call"}: prior assistant tool call; rebuilds as assistant
     *       message with tool_calls.</li>
     *   <li>{@code type:"function_call_output"}: tool result; becomes {@code role:"tool"} message.</li>
     * </ul>
     */
    private static JSONArray responsesInputToMessages(Object instructions, Object input)
            throws JSONException {
        JSONArray out = new JSONArray();

        // instructions → system message.
        if (instructions instanceof String) {
            String sys = ((String) instructions).trim();
            if (!sys.isEmpty()) {
                JSONObject sysMsg = new JSONObject();
                sysMsg.put("role", "system");
                sysMsg.put("content", sys);
                out.put(sysMsg);
            }
        }

        if (input instanceof String) {
            JSONObject userMsg = new JSONObject();
            userMsg.put("role", "user");
            userMsg.put("content", (String) input);
            out.put(userMsg);
            return out;
        }

        if (!(input instanceof JSONArray)) {
            return out;
        }

        JSONArray items = (JSONArray) input;
        for (int i = 0; i < items.length(); i++) {
            Object raw = items.opt(i);
            if (!(raw instanceof JSONObject)) {
                continue;
            }
            JSONObject item = (JSONObject) raw;
            String type = item.optString("type", "");

            if (type.isEmpty()) {
                // Typeless {role, content:[…]} is a valid Responses "easy" message. When its
                // content array uses Responses block types (input_text / input_image /
                // output_text), convert it like a typed "message" item; otherwise it is a
                // plain OpenAI chat message — pass through directly.
                if (item.has("role") && hasResponsesContentBlocks(item.opt("content"))) {
                    type = "message";
                } else {
                    out.put(item);
                    continue;
                }
            }

            switch (type) {
                case "message": {
                    // Responses API message item: {type, role, content:[{type:"input_text"|"text",text}]}
                    String role    = item.optString("role", "user");
                    Object content = item.opt("content");
                    JSONObject m   = new JSONObject();
                    m.put("role", role);
                    if (content instanceof String) {
                        m.put("content", content);
                    } else if (content instanceof JSONArray) {
                        JSONArray blocks   = (JSONArray) content;
                        JSONArray oaiParts = new JSONArray();
                        boolean   allText  = true;
                        StringBuilder textOnly = new StringBuilder();
                        for (int b = 0; b < blocks.length(); b++) {
                            JSONObject blk  = blocks.optJSONObject(b);
                            if (blk == null) continue;
                            String btype    = blk.optString("type", "text");
                            if ("input_text".equals(btype) || "text".equals(btype)
                                    || "output_text".equals(btype)) {
                                String txt = blk.optString("text", "");
                                textOnly.append(txt);
                                JSONObject p = new JSONObject();
                                p.put("type", "text");
                                p.put("text", txt);
                                oaiParts.put(p);
                            } else if ("image_url".equals(btype) || "input_image".equals(btype)) {
                                allText = false;
                                // image_url.url may be a string or an {url} object.
                                Object imgUrlRaw = blk.opt("image_url");
                                String url;
                                if (imgUrlRaw instanceof JSONObject) {
                                    url = ((JSONObject) imgUrlRaw).optString("url", "");
                                } else if (imgUrlRaw instanceof String) {
                                    url = (String) imgUrlRaw;
                                } else {
                                    url = blk.optString("url", "");
                                }
                                JSONObject p = new JSONObject();
                                p.put("type", "image_url");
                                JSONObject img = new JSONObject();
                                img.put("url", url);
                                p.put("image_url", img);
                                oaiParts.put(p);
                            } else if ("input_audio".equals(btype)) {
                                allText = false;
                                // {type, data: base64, format: "wav"|"mp3"|"pcm16"|...}
                                String audioData = blk.optString("data", "");
                                String rawFmt    = blk.optString("format", "wav")
                                        .toLowerCase(Locale.ROOT);
                                String audioFmt  = "mp3".equals(rawFmt) ? "mp3" : "wav";
                                JSONObject p = new JSONObject();
                                p.put("type", "input_audio");
                                JSONObject audioObj = new JSONObject();
                                audioObj.put("data", audioData);
                                audioObj.put("format", audioFmt);
                                p.put("input_audio", audioObj);
                                oaiParts.put(p);
                            } else {
                                allText = false;
                            }
                        }
                        // Collapse single-text to plain string for efficiency.
                        if (allText && oaiParts.length() > 0) {
                            m.put("content", textOnly.toString());
                        } else if (oaiParts.length() > 0) {
                            m.put("content", oaiParts);
                        } else {
                            m.put("content", "");
                        }
                    } else {
                        m.put("content", "");
                    }
                    out.put(m);
                    break;
                }
                case "function_call": {
                    // Prior assistant tool call: {type, id, call_id, name, arguments}
                    JSONObject assistantMsg = new JSONObject();
                    assistantMsg.put("role", "assistant");
                    assistantMsg.put("content", "");
                    JSONObject tc = new JSONObject();
                    tc.put("type", "function");
                    tc.put("id", item.optString("call_id", item.optString("id", "call_" + i)));
                    JSONObject fn = new JSONObject();
                    fn.put("name", item.optString("name", ""));
                    fn.put("arguments", item.optString("arguments", "{}"));
                    tc.put("function", fn);
                    assistantMsg.put("tool_calls", new JSONArray().put(tc));
                    out.put(assistantMsg);
                    break;
                }
                case "function_call_output": {
                    // Tool result: {type, call_id, output}
                    JSONObject toolMsg = new JSONObject();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", item.optString("call_id", "call_" + i));
                    toolMsg.put("content", item.optString("output", ""));
                    out.put(toolMsg);
                    break;
                }
                default:
                    // Unknown item type: skip silently.
                    break;
            }
        }
        return out;
    }

    // ---- Responses API response serialization ----

    /**
     * Builds a non-streaming Responses API {@code response} object. Thinking becomes a
     * {@code reasoning} output item; text becomes a {@code message} output item; tool calls
     * become {@code function_call} output items.
     */
    private JSONObject buildResponsesResponse(String respId, String model,
            String content, String reasoningText, JSONArray toolCalls,
            String status) throws JSONException {
        JSONArray output    = new JSONArray();
        int       outIndex  = 0;

        if (reasoningText != null && !reasoningText.isEmpty()) {
            JSONObject rsItem = new JSONObject();
            rsItem.put("type", "reasoning");
            rsItem.put("id", "rs_" + respId.substring(5));
            JSONArray summary = new JSONArray();
            JSONObject st = new JSONObject();
            st.put("type", "summary_text");
            st.put("text", reasoningText);
            summary.put(st);
            rsItem.put("summary", summary);
            output.put(rsItem);
            outIndex++;
        }

        if (toolCalls != null && toolCalls.length() > 0) {
            for (int i = 0; i < toolCalls.length(); i++) {
                JSONObject call = toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject fcItem = new JSONObject();
                fcItem.put("type", "function_call");
                fcItem.put("id", "fc_" + i + "_" + respId.substring(5));
                fcItem.put("call_id", call.optString("id", "call_" + i));
                fcItem.put("name", fn != null ? fn.optString("name", "") : "");
                fcItem.put("arguments", fn != null ? fn.optString("arguments", "{}") : "{}");
                fcItem.put("status", "completed");
                output.put(fcItem);
            }
        } else {
            JSONObject msgItem = new JSONObject();
            msgItem.put("type", "message");
            msgItem.put("id", "msg_" + respId.substring(5));
            msgItem.put("role", "assistant");
            msgItem.put("status", "completed");
            JSONArray contentArr = new JSONArray();
            JSONObject textPart  = new JSONObject();
            textPart.put("type", "output_text");
            textPart.put("text", content != null ? content : "");
            contentArr.put(textPart);
            msgItem.put("content", contentArr);
            output.put(msgItem);
        }

        JSONObject response = new JSONObject();
        response.put("id", respId);
        response.put("object", "response");
        response.put("created_at", System.currentTimeMillis() / 1000L);
        response.put("status", status);
        response.put("model", model);
        response.put("output", output);
        response.put("usage", responsesUsage());
        response.put("error", JSONObject.NULL);
        return response;
    }

    /** Builds a minimal response object with empty output (used for in_progress events). */
    private static JSONObject buildResponsesSkeleton(String respId, String model, String status)
            throws JSONException {
        JSONObject r = new JSONObject();
        r.put("id", respId);
        r.put("object", "response");
        r.put("created_at", System.currentTimeMillis() / 1000L);
        r.put("status", status);
        r.put("model", model);
        r.put("output", new JSONArray());
        return r;
    }

    private JSONObject responsesUsage() throws JSONException {
        JSONObject usage = new JSONObject();
        int inTokens = 0, outTokens = 0;
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama != null) {
                inTokens  = llama.getLastNPromptTokens();
                outTokens = llama.getLastNEvalTokens();
            }
        } catch (Exception ignored) {}
        usage.put("input_tokens",  inTokens);
        usage.put("output_tokens", outTokens);
        usage.put("total_tokens",  inTokens + outTokens);
        return usage;
    }

    /** Sends a completed tool-enabled Responses API turn as SSE events. */
    private void sendResponsesToolStream(OutputStream out, String respId, String model,
            SharedToolManager.ChatResult result) throws IOException, JSONException {
        out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
        out.flush();

        sendResponsesSse(out, "response.created", buildResponsesSkeleton(respId, model, "in_progress"));

        int outIndex = 0;

        // Reasoning block (if any).
        if (result.reasoningContent != null && !result.reasoningContent.isEmpty()) {
            JSONObject rsItem = new JSONObject();
            rsItem.put("type", "reasoning");
            rsItem.put("id", "rs_" + respId.substring(5));
            rsItem.put("summary", new JSONArray());
            sendResponsesItemAdded(out, outIndex, rsItem);

            JSONObject summaryPart = new JSONObject();
            summaryPart.put("type", "summary_text");
            summaryPart.put("text", "");
            sendResponsesSse(out, "response.reasoning_summary_part.added",
                    makeOutputSummaryEvent(outIndex, 0, summaryPart));
            sendResponsesSse(out, "response.reasoning_summary_text.delta",
                    new JSONObject().put("output_index", outIndex).put("summary_index", 0)
                            .put("delta", result.reasoningContent));
            summaryPart.put("text", result.reasoningContent);
            sendResponsesSse(out, "response.reasoning_summary_text.done",
                    new JSONObject().put("output_index", outIndex).put("summary_index", 0)
                            .put("text", result.reasoningContent));
            sendResponsesSse(out, "response.reasoning_summary_part.done",
                    makeOutputSummaryEvent(outIndex, 0, summaryPart));

            JSONArray summary = new JSONArray().put(summaryPart);
            rsItem.put("summary", summary);
            sendResponsesItemDone(out, outIndex, rsItem);
            outIndex++;
        }

        // Function calls or text message.
        if (result.toolCalls != null && result.toolCalls.length() > 0) {
            for (int i = 0; i < result.toolCalls.length(); i++) {
                JSONObject call = result.toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject fn = call.optJSONObject("function");
                JSONObject fcItem = new JSONObject();
                fcItem.put("type", "function_call");
                fcItem.put("id", "fc_" + i + "_" + respId.substring(5));
                fcItem.put("call_id", call.optString("id", "call_" + i));
                fcItem.put("name", fn != null ? fn.optString("name", "") : "");
                fcItem.put("arguments", fn != null ? fn.optString("arguments", "{}") : "{}");
                fcItem.put("status", "completed");
                sendResponsesItemAdded(out, outIndex, fcItem);
                sendResponsesItemDone(out, outIndex, fcItem);
                outIndex++;
            }
        } else {
            JSONObject msgItem = new JSONObject();
            msgItem.put("type", "message");
            msgItem.put("id", "msg_" + respId.substring(5));
            msgItem.put("role", "assistant");
            msgItem.put("status", "in_progress");
            msgItem.put("content", new JSONArray());
            sendResponsesItemAdded(out, outIndex, msgItem);

            String text = result.content != null ? result.content : "";
            JSONObject textPart = new JSONObject();
            textPart.put("type", "output_text");
            textPart.put("text", "");
            sendResponsesSse(out, "response.content_part.added",
                    makeOutputContentEvent(outIndex, 0, textPart));
            sendResponsesSse(out, "response.output_text.delta",
                    new JSONObject().put("output_index", outIndex).put("content_index", 0)
                            .put("delta", text));
            textPart.put("text", text);
            sendResponsesSse(out, "response.output_text.done",
                    new JSONObject().put("output_index", outIndex).put("content_index", 0)
                            .put("text", text));
            sendResponsesSse(out, "response.content_part.done",
                    makeOutputContentEvent(outIndex, 0, textPart));

            JSONArray contentArr = new JSONArray().put(textPart);
            msgItem.put("content", contentArr);
            msgItem.put("status", "completed");
            sendResponsesItemDone(out, outIndex, msgItem);
        }

        // response.completed
        JSONObject finalResp = buildResponsesResponse(respId, model,
                result.content, result.reasoningContent, result.toolCalls, "completed");
        sendResponsesSse(out, "response.completed", finalResp);
    }

    private void sendResponsesSse(OutputStream out, String eventType, JSONObject payload)
            throws IOException {
        try {
            JSONObject event = new JSONObject(payload.toString());
            event.put("type", eventType);
            sendSseEvent(out, event.toString());
        } catch (JSONException ignored) {
            sendSseEvent(out, "{\"type\":\"" + eventType + "\"}");
        }
    }

    private void sendResponsesItemAdded(OutputStream out, int index, JSONObject item)
            throws IOException, JSONException {
        sendResponsesSse(out, "response.output_item.added",
                new JSONObject().put("output_index", index).put("item", item));
    }

    private void sendResponsesItemDone(OutputStream out, int index, JSONObject item)
            throws IOException, JSONException {
        sendResponsesSse(out, "response.output_item.done",
                new JSONObject().put("output_index", index).put("item", item));
    }

    private static JSONObject makeOutputContentEvent(int outIdx, int contentIdx, JSONObject part)
            throws JSONException {
        return new JSONObject()
                .put("output_index", outIdx)
                .put("content_index", contentIdx)
                .put("part", part);
    }

    private static JSONObject makeOutputSummaryEvent(int outIdx, int summaryIdx, JSONObject part)
            throws JSONException {
        return new JSONObject()
                .put("output_index", outIdx)
                .put("summary_index", summaryIdx)
                .put("part", part);
    }

    // ---- Responses API streaming emitter ----

    /**
     * Streaming emitter for {@code /v1/responses}. Follows the response.* SSE event schema.
     * Emits a {@code reasoning} output item for thinking tokens, then a {@code message} output item
     * for text tokens.
     */
    private final class ResponsesStreamEmitter implements StreamEmitter {
        private static final int PHASE_NONE = 0, PHASE_REASONING = 1, PHASE_TEXT = 2;

        private final String  respId;
        private final String  model;
        private final boolean enableThinking;
        private int phase      = PHASE_NONE;
        private int outIndex   = 0;
        private final StringBuilder reasoningBuf = new StringBuilder();
        private final StringBuilder textBuf      = new StringBuilder();

        ResponsesStreamEmitter(String respId, String model, boolean enableThinking) {
            this.respId        = respId;
            this.model         = model;
            this.enableThinking = enableThinking;
        }

        @Override public void onStart(OutputStream out) throws IOException {
            out.write(sseHeader().getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                sendResponsesSse(out, "response.created", buildResponsesSkeleton(respId, model, "in_progress"));
            } catch (JSONException ignored) {}
        }

        @Override public void onReasoning(OutputStream out, String token) throws IOException {
            if (!enableThinking) return;
            try {
                if (phase != PHASE_REASONING) {
                    closeCurrentPhase(out);
                    phase = PHASE_REASONING;
                    // response.output_item.added (reasoning)
                    JSONObject rsItem = new JSONObject();
                    rsItem.put("type", "reasoning");
                    rsItem.put("id", "rs_" + respId.substring(5));
                    rsItem.put("summary", new JSONArray());
                    sendResponsesItemAdded(out, outIndex, rsItem);
                    // response.reasoning_summary_part.added
                    JSONObject part = new JSONObject().put("type", "summary_text").put("text", "");
                    sendResponsesSse(out, "response.reasoning_summary_part.added",
                            makeOutputSummaryEvent(outIndex, 0, part));
                }
                reasoningBuf.append(token);
                sendResponsesSse(out, "response.reasoning_summary_text.delta",
                        new JSONObject().put("output_index", outIndex)
                                .put("summary_index", 0).put("delta", token));
            } catch (JSONException ignored) {}
        }

        @Override public void onText(OutputStream out, String token) throws IOException {
            try {
                if (phase != PHASE_TEXT) {
                    closeCurrentPhase(out);
                    phase = PHASE_TEXT;
                    // response.output_item.added (message)
                    JSONObject msgItem = new JSONObject();
                    msgItem.put("type", "message");
                    msgItem.put("id", "msg_" + respId.substring(5));
                    msgItem.put("role", "assistant");
                    msgItem.put("status", "in_progress");
                    msgItem.put("content", new JSONArray());
                    sendResponsesItemAdded(out, outIndex, msgItem);
                    // response.content_part.added
                    JSONObject part = new JSONObject().put("type", "output_text").put("text", "");
                    sendResponsesSse(out, "response.content_part.added",
                            makeOutputContentEvent(outIndex, 0, part));
                }
                textBuf.append(token);
                sendResponsesSse(out, "response.output_text.delta",
                        new JSONObject().put("output_index", outIndex)
                                .put("content_index", 0).put("delta", token));
            } catch (JSONException ignored) {}
        }

        private void closeCurrentPhase(OutputStream out) throws IOException {
            if (phase == PHASE_REASONING) {
                try {
                    String rt = reasoningBuf.toString();
                    sendResponsesSse(out, "response.reasoning_summary_text.done",
                            new JSONObject().put("output_index", outIndex)
                                    .put("summary_index", 0).put("text", rt));
                    JSONObject part = new JSONObject().put("type", "summary_text").put("text", rt);
                    sendResponsesSse(out, "response.reasoning_summary_part.done",
                            makeOutputSummaryEvent(outIndex, 0, part));
                    JSONObject rsItem = new JSONObject()
                            .put("type", "reasoning")
                            .put("id", "rs_" + respId.substring(5))
                            .put("summary", new JSONArray().put(part));
                    sendResponsesItemDone(out, outIndex, rsItem);
                } catch (JSONException ignored) {}
                outIndex++;
            } else if (phase == PHASE_TEXT) {
                try {
                    String tt = textBuf.toString();
                    sendResponsesSse(out, "response.output_text.done",
                            new JSONObject().put("output_index", outIndex)
                                    .put("content_index", 0).put("text", tt));
                    JSONObject part = new JSONObject().put("type", "output_text").put("text", tt);
                    sendResponsesSse(out, "response.content_part.done",
                            makeOutputContentEvent(outIndex, 0, part));
                    JSONObject msgItem = new JSONObject()
                            .put("type", "message")
                            .put("id", "msg_" + respId.substring(5))
                            .put("role", "assistant")
                            .put("status", "completed")
                            .put("content", new JSONArray().put(part));
                    sendResponsesItemDone(out, outIndex, msgItem);
                } catch (JSONException ignored) {}
                outIndex++;
            }
        }

        @Override public void onComplete(OutputStream out) throws IOException {
            String metrics = buildPerfMetricsSuffix();
            if (metrics != null && !metrics.isEmpty()) {
                onText(out, metrics);
            }
            if (phase == PHASE_NONE) {
                // Nothing emitted: open + immediately close an empty text item.
                onText(out, "");
            }
            closeCurrentPhase(out);
            // response.completed
            try {
                String rt = reasoningBuf.length() > 0 ? reasoningBuf.toString() : null;
                JSONObject finalResp = buildResponsesResponse(
                        respId, model, textBuf.toString(), rt, null, "completed");
                JSONObject event = new JSONObject(finalResp.toString());
                event.put("type", "response.completed");
                sendSseEvent(out, event.toString());
            } catch (JSONException ignored) {}
        }

        @Override public void onError(OutputStream out, String message) throws IOException {
            try {
                closeCurrentPhase(out);
                JSONObject errResp = new JSONObject();
                errResp.put("type", "response.failed");
                JSONObject response = new JSONObject();
                response.put("id", respId);
                response.put("object", "response");
                response.put("status", "failed");
                JSONObject err = new JSONObject();
                err.put("code", "server_error");
                err.put("message", message);
                response.put("error", err);
                errResp.put("response", response);
                sendSseEvent(out, errResp.toString());
            } catch (JSONException ignored) {}
        }
    }

    // ==================== Embeddings ====================

    /** Ollama /api/embed : { "model", "input": string | [string,...] } -> { "model", "embeddings": [[...]], "total_duration", "load_duration", "prompt_eval_count" } */
    private void handleEmbed(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            List<String> inputs = extractEmbeddingInputs(request.opt("input"));
            if (inputs.isEmpty()) {
                sendErrorResponse(outputStream, 400, "'input' is required");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/api/embed")) {
                return;
            }
            long startNs = System.nanoTime();
            try {
                long loadStartNs = System.nanoTime();
                if (!loadModelForEmbedding(model)) {
                    sendErrorResponse(outputStream, 500, "Failed to load configuration: " + model);
                    return;
                }
                long loadDurationNs = System.nanoTime() - loadStartNs;
                JSONArray embeddings = new JSONArray();
                int totalPromptTokens = 0;
                for (String in : inputs) {
                    float[] vec = computeEmbeddingOrNull(in);
                    if (vec == null) {
                        sendErrorResponse(outputStream, 500, "Embedding generation failed");
                        return;
                    }
                    embeddings.put(floatArrayToJson(vec));
                    LlamaNative llama = modelManager.getLlama();
                    if (llama != null) totalPromptTokens += llama.getLastNPromptTokens();
                }
                long totalDurationNs = System.nanoTime() - startNs;
                JSONObject result = new JSONObject();
                result.put("model", model);
                result.put("embeddings", embeddings);
                result.put("total_duration", totalDurationNs);
                result.put("load_duration", loadDurationNs);
                result.put("prompt_eval_count", totalPromptTokens);
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        }
    }

    /** Ollama legacy /api/embeddings : { "model", "prompt" } -> { "embedding": [...] } */
    private void handleEmbeddings(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            String prompt = request.optString("prompt", "");
            if (prompt.isEmpty()) {
                sendErrorResponse(outputStream, 400, "'prompt' is required");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/api/embeddings")) {
                return;
            }
            try {
                if (!loadModelForEmbedding(model)) {
                    sendErrorResponse(outputStream, 500, "Failed to load configuration: " + model);
                    return;
                }
                float[] vec = computeEmbeddingOrNull(prompt);
                if (vec == null) {
                    sendErrorResponse(outputStream, 500, "Embedding generation failed");
                    return;
                }
                JSONObject result = new JSONObject();
                result.put("embedding", floatArrayToJson(vec));
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        }
    }

    /** OpenAI /v1/embeddings : { "model", "input": string | [string,...] } -> { object:list, data:[...] } */
    private void handleOpenAiEmbeddings(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            List<String> inputs = extractEmbeddingInputs(request.opt("input"));
            if (inputs.isEmpty()) {
                sendOpenAiErrorResponse(outputStream, 400, "'input' is required", "invalid_request_error");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/v1/embeddings", true)) {
                return;
            }
            try {
                if (!loadModelForEmbedding(model)) {
                    sendOpenAiErrorResponse(outputStream, 500, "Failed to load configuration: " + model, "server_error");
                    return;
                }
                JSONArray data = new JSONArray();
                int totalPromptTokens = 0;
                for (int i = 0; i < inputs.size(); i++) {
                    float[] vec = computeEmbeddingOrNull(inputs.get(i));
                    if (vec == null) {
                        sendOpenAiErrorResponse(outputStream, 500, "Embedding generation failed", "server_error");
                        return;
                    }
                    LlamaNative llama = modelManager.getLlama();
                    if (llama != null) totalPromptTokens += llama.getLastNPromptTokens();
                    JSONObject item = new JSONObject();
                    item.put("object", "embedding");
                    item.put("index", i);
                    item.put("embedding", floatArrayToJson(vec));
                    data.put(item);
                }
                JSONObject result = new JSONObject();
                result.put("object", "list");
                result.put("data", data);
                result.put("model", model);
                result.put("usage", new JSONObject()
                        .put("prompt_tokens", totalPromptTokens)
                        .put("total_tokens", totalPromptTokens));
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendOpenAiErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage(), "invalid_request_error");
        }
    }

    private List<String> extractEmbeddingInputs(Object input) {
        List<String> out = new ArrayList<>();
        if (input instanceof String) {
            String s = (String) input;
            if (!s.isEmpty()) {
                out.add(s);
            }
        } else if (input instanceof JSONArray) {
            JSONArray arr = (JSONArray) input;
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "");
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /** Calls native embed and parses {"embedding":[...]}; returns null on error (caller holds the slot). */
    /**
     * Prepare the model for an embedding request. When the resident embedding fast-lane is
     * configured, load ONLY the dedicated resident model, leaving the main chat model untouched
     * (so alternating chat/embedding never reloads the chat model). Otherwise fall back to the
     * legacy behaviour of switching the main slot to the requested config. Returns false on
     * load failure; the caller is responsible for sending the appropriate error response.
     */
    private boolean loadModelForEmbedding(String model) {
        if (modelManager.isResidentEmbeddingEnabled()) {
            return modelManager.ensureEmbeddingModelLoaded();
        }
        return modelManager.loadConfiguration(model);
    }

    private float[] computeEmbeddingOrNull(String text) {
        String json = modelManager.isResidentEmbeddingEnabled()
                ? modelManager.embedResident(text)
                : modelManager.embed(text);
        if (json == null) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(json);
            JSONArray arr = obj.optJSONArray("embedding");
            if (arr == null) {
                Log.w(TAG, "embed returned error: " + obj.optString("error", json));
                return null;
            }
            float[] vec = new float[arr.length()];
            for (int i = 0; i < arr.length(); i++) {
                vec[i] = (float) arr.optDouble(i, 0.0);
            }
            return vec;
        } catch (JSONException e) {
            Log.w(TAG, "embed parse error", e);
            return null;
        }
    }

    private JSONArray floatArrayToJson(float[] vec) throws JSONException {
        JSONArray arr = new JSONArray();
        for (float v : vec) {
            arr.put(Float.isFinite(v) ? (double) v : 0.0);
        }
        return arr;
    }

    /** Ollama /api/tokenize : { "model", "content": string } -> { "tokens": [...] } */
    private void handleOllamaTokenize(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = request.optString("model", "default");
            String content = request.optString("content", "");
            if (content.isEmpty()) {
                sendErrorResponse(outputStream, 400, "'content' is required");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/api/tokenize")) {
                return;
            }
            try {
                if (!modelManager.loadConfiguration(model)) {
                    sendErrorResponse(outputStream, 500, "Failed to load configuration: " + model);
                    return;
                }
                String resultJson = modelManager.getLlama().tokenize(content);
                JSONObject parsed = new JSONObject(resultJson);
                if (parsed.has("error")) {
                    sendErrorResponse(outputStream, 500, parsed.getString("error"));
                    return;
                }
                JSONObject result = new JSONObject();
                result.put("tokens", parsed.getJSONArray("ids"));
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage());
        }
    }

    /** OpenAI /v1/responses/input_tokens : { "model", "input": string } -> { "input_tokens": N, "object": "response.input_tokens" } */
    private void handleOpenAiInputTokens(OutputStream outputStream, String body) throws IOException {
        try {
            JSONObject request = new JSONObject(body);
            String model = resolveRequestedModel(request.optString("model", null));
            String input = request.optString("input", "");
            if (input.isEmpty()) {
                sendOpenAiErrorResponse(outputStream, 400, "'input' is required", "invalid_request_error");
                return;
            }
            if (!acquireGenerationSlot(outputStream, "/v1/responses/input_tokens", true)) {
                return;
            }
            try {
                if (!modelManager.loadConfiguration(model)) {
                    sendOpenAiErrorResponse(outputStream, 500, "Failed to load configuration: " + model, "server_error");
                    return;
                }
                String resultJson = modelManager.getLlama().tokenize(input);
                JSONObject parsed = new JSONObject(resultJson);
                if (parsed.has("error")) {
                    sendOpenAiErrorResponse(outputStream, 500, parsed.getString("error"), "server_error");
                    return;
                }
                JSONObject result = new JSONObject();
                result.put("input_tokens", parsed.getInt("count"));
                result.put("object", "response.input_tokens");
                sendJsonResponse(outputStream, 200, result.toString());
            } finally {
                modelManager.release();
            }
        } catch (JSONException e) {
            sendOpenAiErrorResponse(outputStream, 400, "Invalid JSON: " + e.getMessage(), "invalid_request_error");
        }
    }

    /**
     * Applies the structured-output constraint from an /api/chat or /api/generate request to the
     * native sampler for the upcoming generation. Reads "grammar" (raw GBNF) and "format"
     * (Ollama: the string "json" or a JSON Schema object). Always set-or-clears, so a constraint
     * from a previous request never leaks into the next one.
     */
    /**
     * Reads structured-output fields from the request and applies (or clears) the grammar
     * constraint for the next native generate() call.
     *
     * Ollama fields:  "grammar" (raw GBNF)  /  "format" ("json" | JSON-Schema object)
     * OpenAI fields:  "response_format" → type "json_object" | "json_schema" | "text"
     *
     * Always calls setGrammarConstraint so a constraint from a previous request is cleared
     * when the new request does not include one.
     */
    private void applyStructuredOutputConstraint(JSONObject request) {
        String gbnf = "";
        String schema = "";
        try {
            // Ollama: "grammar" (raw GBNF)
            gbnf = request.optString("grammar", "");

            // Ollama: "format" — "json" or JSON-Schema object
            Object format = request.opt("format");
            if (format instanceof JSONObject) {
                schema = format.toString();
            } else if (format instanceof String) {
                String f = ((String) format).trim();
                if ("json".equalsIgnoreCase(f)) {
                    schema = "{\"type\":\"object\"}";
                } else if (f.startsWith("{")) {
                    schema = f;
                }
            }

            // OpenAI: "response_format" → { "type": "json_object" | "json_schema" | "text" }
            if (schema.isEmpty() && gbnf.isEmpty()) {
                JSONObject rf = request.optJSONObject("response_format");
                if (rf != null) {
                    String rfType = rf.optString("type", "").trim();
                    if ("json_object".equalsIgnoreCase(rfType)) {
                        schema = "{\"type\":\"object\"}";
                    } else if ("json_schema".equalsIgnoreCase(rfType)) {
                        // { "type": "json_schema", "json_schema": { "name": "...", "schema": {...} } }
                        JSONObject jsPkg = rf.optJSONObject("json_schema");
                        if (jsPkg != null) {
                            JSONObject jsSchema = jsPkg.optJSONObject("schema");
                            if (jsSchema != null) {
                                schema = jsSchema.toString();
                            }
                        }
                    }
                    // "text" → no constraint; schema stays ""
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyStructuredOutputConstraint parse failed", t);
        }
        modelManager.setGrammarConstraint(gbnf, schema);
    }

    /**
     * Max time (ms) a queued request waits for the generation slot, read from Settings
     * ({@link #PREF_BUSY_QUEUE_WAIT_SECONDS}, default {@value #DEFAULT_BUSY_QUEUE_WAIT_SECONDS}s).
     * A stored value &le; 0 means "wait indefinitely" and returns {@link #BUSY_QUEUE_WAIT_UNLIMITED}.
     * Read per-request so a Settings change applies without restarting the server.
     */
    private long getBusyQueueWaitMs() {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int seconds = prefs.getInt(PREF_BUSY_QUEUE_WAIT_SECONDS, DEFAULT_BUSY_QUEUE_WAIT_SECONDS);
            if (seconds <= 0) {
                return BUSY_QUEUE_WAIT_UNLIMITED;
            }
            return seconds * 1000L;
        } catch (Exception e) {
            return DEFAULT_BUSY_QUEUE_WAIT_SECONDS * 1000L;
        }
    }

    private boolean acquireGenerationSlot(OutputStream outputStream, String endpoint) throws IOException {
        return acquireGenerationSlot(outputStream, endpoint, false);
    }

    private boolean acquireGenerationSlot(OutputStream outputStream, String endpoint, boolean openAiStyle) throws IOException {
        if (modelManager.isResetPendingOrInProgress()) {
            Log.i(TAG, "Rejecting request while model reset is pending for " + endpoint);
            sendBusyResponse(outputStream, 503, "Model reset in progress", openAiStyle);
            return false;
        }

        if (modelManager.tryAcquire()) {
            return true;
        }

        int queued = waitingRequestCount.incrementAndGet();
        if (queued > MAX_BUSY_QUEUE_SIZE) {
            waitingRequestCount.decrementAndGet();
            Log.w(TAG, "Busy queue full for " + endpoint + " queued=" + queued);
            sendBusyResponse(outputStream, 503, "Model busy queue is full (max 10)", openAiStyle);
            return false;
        }

        final long waitMs = getBusyQueueWaitMs();
        final boolean unlimited = waitMs >= BUSY_QUEUE_WAIT_UNLIMITED;
        final long deadline = unlimited ? 0L : System.currentTimeMillis() + waitMs;
        boolean acquired = false;
        try {
            while (unlimited || System.currentTimeMillis() < deadline) {
                if (modelManager.isResetPendingOrInProgress()) {
                    break;
                }
                if (modelManager.tryAcquire()) {
                    acquired = true;
                    break;
                }
                try {
                    Thread.sleep(BUSY_QUEUE_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            waitingRequestCount.decrementAndGet();
        }

        if (modelManager.isResetPendingOrInProgress()) {
            Log.i(TAG, "Aborting queued request while model reset is pending for " + endpoint);
            sendBusyResponse(outputStream, 503, "Model reset in progress", openAiStyle);
            return false;
        }

        if (!acquired) {
            // With an unlimited wait this is only reachable via thread interruption (the reset case
            // is handled above), so report that instead of a nonsensical timeout duration.
            String waitDesc = unlimited
                    ? "the request was interrupted"
                    : ("queue wait timed out after " + (waitMs / 1000L) + " seconds");
            Log.w(TAG, "Busy queue not acquired for " + endpoint
                    + " waitMs=" + (unlimited ? "unlimited" : String.valueOf(waitMs)));
            sendBusyResponse(outputStream, 503, "Model is busy; " + waitDesc, openAiStyle);
            return false;
        }

        return true;
    }

    private void sendBusyResponse(OutputStream outputStream, int statusCode, String message, boolean openAiStyle)
            throws IOException {
        if (openAiStyle) {
            sendOpenAiErrorResponse(outputStream, statusCode, message, "unavailable_error");
        } else {
            sendErrorResponse(outputStream, statusCode, message);
        }
    }

    private boolean abortIfResetRequested(OutputStream outputStream, String endpoint) throws IOException {
        if (!modelManager.isResetPendingOrInProgress()) {
            return false;
        }
        Log.i(TAG, endpoint + ": aborting request because model reset was requested");
        sendErrorResponse(outputStream, 503, "Model reset requested");
        return true;
    }
    
    private void handleTags(OutputStream outputStream) throws IOException {
        try {
            List<String> configs = configManager.listConfigurations();
            JSONArray models = new JSONArray();

            for (String configName : configs) {
                ConfigurationManager.Configuration config = configManager.loadConfiguration(configName);
                File modelFile = config != null
                        ? ModelFileHelper.resolveStoredModelFile(context, config.modelUrl)
                        : null;
                PromptTemplateManager.ModelFamily family = PromptTemplateManager.detectModelFamily(
                        modelFile != null ? modelFile.getAbsolutePath() : configName);
                String familyName = family.name().toLowerCase(Locale.US);
                boolean fileExists = modelFile != null && modelFile.exists();

                JSONObject model = new JSONObject();
                model.put("name", configName);
                model.put("model", configName);
                model.put("modified_at", getTimestamp());
                model.put("size", fileExists ? modelFile.length() : 0);
                model.put("digest", fileExists ? computeModelDigest(modelFile) : "");

                JSONObject details = new JSONObject();
                details.put("parent_model", "");
                details.put("format", "gguf");
                details.put("family", familyName);
                JSONArray families = new JSONArray();
                families.put(familyName);
                details.put("families", families);
                details.put("parameter_size", "unknown");
                details.put("quantization_level", "unknown");
                model.put("details", details);

                models.put(model);
            }

            JSONObject response = new JSONObject();
            response.put("models", models);

            sendJsonResponse(outputStream, 200, response.toString());
        } catch (JSONException e) {
            Log.e(TAG, "Error building tags response", e);
            sendErrorResponse(outputStream, 500, "Internal Server Error");
        }
    }

    private static String computeModelDigest(File modelFile) {
        try {
            String input = modelFile.getAbsolutePath() + ":" + modelFile.length() + ":" + modelFile.lastModified();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("sha256:");
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    private void logTemplateSelection(String contextLabel, PromptTemplateManager.TemplateSelectionResult selection) {
        if (selection == null) {
            return;
        }
        String message = "Prompt template selection (" + contextLabel + "): " + selection.reason;
        Log.i(TAG, message);
        sendProcessingLog(message);
    }

    private static boolean isEmbeddingPath(String path) {
        return "/api/embed".equals(path)
                || "/api/embeddings".equals(path)
                || "/v1/embeddings".equals(path)
                || (path != null && (path.endsWith(":embedContent") || path.endsWith(":batchEmbedContents")));
    }

    private boolean isMaxDebugEnabled() {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int defaultLogLevel = 2;
        return prefs.getInt(PREF_LOG_LEVEL, defaultLogLevel) == LOG_LEVEL_MAX_DEBUG;
    }

    private void logMaxDebugPayload(String label, String payload) {
        if (!isMaxDebugEnabled()) {
            return;
        }
        String safe = payload == null ? "null" : payload;
        if (safe.isEmpty()) {
            String msg = "[MAX_DEBUG] " + label + " (empty)";
            Log.d(TAG, msg);
            sendProcessingLog(msg);
            return;
        }
        final int chunkSize = 1800;
        int index = 0;
        for (int start = 0; start < safe.length(); start += chunkSize) {
            int end = Math.min(start + chunkSize, safe.length());
            String msg = "[MAX_DEBUG] " + label + " part=" + index + " \"" + safe.substring(start, end) + "\"";
            Log.d(TAG, msg);
            sendProcessingLog(msg);
            index++;
        }
    }

    private void sendProcessingLog(String message) {
        Intent intent = new Intent(OllamaForegroundService.ACTION_LOG);
        intent.putExtra(OllamaForegroundService.EXTRA_LOG_MESSAGE, message);
        context.sendBroadcast(intent);
    }
    
    private void handleCors(OutputStream outputStream) throws IOException {
        String response;
        if (isCorsEnabled()) {
            response = "HTTP/1.1 204 No Content\r\n" +
                CORS_ALLOW_ORIGIN  + "\r\n" +
                CORS_ALLOW_METHODS + "\r\n" +
                CORS_ALLOW_HEADERS + "\r\n" +
                CORS_MAX_AGE       + "\r\n" +
                "\r\n";
        } else {
            response = "HTTP/1.1 204 No Content\r\n\r\n";
        }
        outputStream.write(response.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }
    
    private void sendJsonResponse(OutputStream outputStream, int statusCode, String body) throws IOException {
        String status = statusCode == 200 ? "OK" : (statusCode == 400 ? "Bad Request" :
                        (statusCode == 404 ? "Not Found" : (statusCode == 503 ? "Service Unavailable" : "Error")));

        String response = "HTTP/1.1 " + statusCode + " " + status + "\r\n" +
            "Content-Type: application/json\r\n" +
            corsOriginHeader() +
            "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n" +
            "\r\n" +
            body;
        
        outputStream.write(response.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    private void sendBinaryResponse(OutputStream outputStream, int statusCode, String contentType, byte[] body)
            throws IOException {
        String status = statusCode == 200 ? "OK" : (statusCode == 404 ? "Not Found" : "Error");
        String response = "HTTP/1.1 " + statusCode + " " + status + "\r\n" +
                "Content-Type: " + contentType + "\r\n" +
                corsOriginHeader() +
                "Content-Length: " + body.length + "\r\n" +
                "Cross-Origin-Embedder-Policy: require-corp\r\n" +
                "Cross-Origin-Opener-Policy: same-origin\r\n" +
                "\r\n";
        outputStream.write(response.getBytes(StandardCharsets.UTF_8));
        outputStream.write(body);
        outputStream.flush();
    }

    private void sendSseEvent(OutputStream outputStream, String data) throws IOException {
        outputStream.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    private static void putChatMeta(JSONObject obj, String id, long created) throws JSONException {
        obj.put("id", id);
        obj.put("created", created);
    }

    private JSONObject buildOpenAiChatResponse(String model, String content) throws JSONException {
        return buildOpenAiChatResponse(model, content, null, null, "stop");
    }

    private void sendOllamaChatToolResponse(
            OutputStream outputStream,
            String model,
            boolean stream,
            SharedToolManager.ChatResult toolResult
    ) throws IOException, JSONException {
        JSONObject chunk = buildOllamaChatResponse(model, toolResult);
        if (!stream) {
            sendJsonResponse(outputStream, 200, chunk.toString());
            return;
        }

        String header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/x-ndjson\r\n" +
                corsOriginHeader() +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n";
        outputStream.write(header.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();

        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
        outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
        outputStream.write(chunkBytes);
        outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
        outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    private void sendOllamaGenerateToolResponse(
            OutputStream outputStream,
            String model,
            boolean stream,
            SharedToolManager.ChatResult toolResult
    ) throws IOException, JSONException {
        JSONObject chunk = buildOllamaGenerateResponse(model, toolResult);
        if (!stream) {
            sendJsonResponse(outputStream, 200, chunk.toString());
            return;
        }

        String header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/x-ndjson\r\n" +
                corsOriginHeader() +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n";
        outputStream.write(header.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();

        byte[] chunkBytes = (chunk.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        String chunkSize = Integer.toHexString(chunkBytes.length) + "\r\n";
        outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
        outputStream.write(chunkBytes);
        outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
        outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    /**
     * Ollama's /api/chat returns {@code function.arguments} as a JSON object, while the native
     * parser / ToolCallExtractor produce OpenAI-style calls whose arguments are a JSON string.
     */
    private static JSONArray toOllamaToolCalls(JSONArray openAiToolCalls) throws JSONException {
        JSONArray out = new JSONArray();
        for (int i = 0; i < openAiToolCalls.length(); i++) {
            JSONObject call = openAiToolCalls.optJSONObject(i);
            if (call == null) {
                continue;
            }
            JSONObject fn = call.optJSONObject("function");
            JSONObject function = new JSONObject();
            function.put("name", fn != null ? fn.optString("name", "") : "");
            Object args = fn != null ? fn.opt("arguments") : null;
            function.put("arguments", args instanceof JSONObject
                    ? args
                    : parseJsonObjectOrEmpty(args != null && args != JSONObject.NULL ? args.toString() : "{}"));
            JSONObject converted = new JSONObject();
            if (call.has("id")) {
                converted.put("id", call.get("id"));
            }
            converted.put("function", function);
            out.put(converted);
        }
        return out;
    }

    private JSONObject buildOllamaChatResponse(
            String model,
            SharedToolManager.ChatResult toolResult
    ) throws JSONException {
        JSONObject result = new JSONObject();
        result.put("model", model);
        result.put("created_at", getTimestamp());

        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        message.put("content", toolResult.content != null ? toolResult.content : "");
        if (toolResult.reasoningContent != null && !toolResult.reasoningContent.isEmpty()) {
            message.put("thinking", toolResult.reasoningContent);
        }
        if (toolResult.toolCalls != null && toolResult.toolCalls.length() > 0) {
            message.put("tool_calls", toOllamaToolCalls(toolResult.toolCalls));
        }

        result.put("message", message);
        result.put("done", true);
        result.put("done_reason", toolResult.finishReason != null ? toolResult.finishReason : "stop");
        putOllamaMetrics(result);
        return result;
    }

    private JSONObject buildOllamaGenerateResponse(
            String model,
            SharedToolManager.ChatResult toolResult
    ) throws JSONException {
        JSONObject result = new JSONObject();
        result.put("model", model);
        result.put("created_at", getTimestamp());
        result.put(
                "response",
                stripResponseMarkers(toolResult.content != null ? toolResult.content : "")
        );
        if (toolResult.reasoningContent != null && !toolResult.reasoningContent.isEmpty()) {
            result.put("thinking", toolResult.reasoningContent);
        }
        if (toolResult.toolCalls != null && toolResult.toolCalls.length() > 0) {
            result.put("tool_calls", toolResult.toolCalls);
        }
        result.put("done", true);
        result.put("done_reason", toolResult.finishReason != null ? toolResult.finishReason : "stop");
        putOllamaMetrics(result);
        return result;
    }

    private JSONObject buildOpenAiChatResponse(
            String model,
            String content,
            String reasoningContent,
            JSONArray toolCalls,
            String finishReason
    ) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("object", "chat.completion");
        response.put("model", model);

        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        message.put("content", content != null ? content : "");
        if (reasoningContent != null && !reasoningContent.isEmpty()) {
            message.put("reasoning_content", reasoningContent);
        }
        if (toolCalls != null && toolCalls.length() > 0) {
            message.put("tool_calls", toolCalls);
        }

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finishReason != null ? finishReason : "stop");

        JSONArray choices = new JSONArray();
        choices.put(choice);
        response.put("choices", choices);
        putOpenAiUsage(response);
        return response;
    }

    /** Adds an OpenAI-style {@code usage} object (prompt/completion/total tokens) from the last generation. */
    private void putOpenAiUsage(JSONObject response) {
        try {
            LlamaNative llama = modelManager.getLlama();
            if (llama == null) return;
            int promptTokens = llama.getLastNPromptTokens();
            int completionTokens = llama.getLastNEvalTokens();
            JSONObject usage = new JSONObject();
            usage.put("prompt_tokens", promptTokens);
            usage.put("completion_tokens", completionTokens);
            usage.put("total_tokens", promptTokens + completionTokens);
            response.put("usage", usage);
        } catch (JSONException e) {
            Log.w(TAG, "Failed to add OpenAI usage", e);
        }
    }

    private JSONObject buildOpenAiStreamChunk(String model, String content, boolean done) throws JSONException {
        return buildOpenAiStreamChunk(model, content, null, null, done ? "stop" : null);
    }

    private JSONObject buildOpenAiStreamChunk(
            String model,
            String content,
            String reasoningContent,
            JSONArray toolCalls,
            String finishReason
    ) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("object", "chat.completion.chunk");
        response.put("model", model);

        JSONObject delta = new JSONObject();
        if (content != null && !content.isEmpty()) {
            delta.put("content", content);
        }
        if (reasoningContent != null && !reasoningContent.isEmpty()) {
            delta.put("reasoning_content", reasoningContent);
        }
        if (toolCalls != null && toolCalls.length() > 0) {
            delta.put("tool_calls", toolCalls);
        }

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason != null ? finishReason : JSONObject.NULL);

        JSONArray choices = new JSONArray();
        choices.put(choice);
        response.put("choices", choices);
        return response;
    }

    private JSONObject buildOpenAiRoleChunk(String model) throws JSONException {
        JSONObject response = new JSONObject();
        response.put("object", "chat.completion.chunk");
        response.put("model", model);

        JSONObject delta = new JSONObject();
        delta.put("role", "assistant");

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", JSONObject.NULL);

        JSONArray choices = new JSONArray();
        choices.put(choice);
        response.put("choices", choices);
        return response;
    }

    private JSONObject buildOpenAiErrorObject(int statusCode, String message, String type) throws JSONException {
        JSONObject error = new JSONObject();
        error.put("message", message);
        error.put("type", type);
        error.put("code", statusCode);

        JSONObject wrapper = new JSONObject();
        wrapper.put("error", error);
        return wrapper;
    }

    private void sendOpenAiErrorResponse(OutputStream outputStream, int statusCode, String message, String type)
            throws IOException {
        try {
            sendJsonResponse(outputStream, statusCode, buildOpenAiErrorObject(statusCode, message, type).toString());
        } catch (JSONException e) {
            sendErrorResponse(outputStream, statusCode, message);
        }
    }
     
    private void sendStreamingResponse(OutputStream outputStream, String body) throws IOException {
        String response = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/x-ndjson\r\n" +
            corsOriginHeader() +
            "Transfer-Encoding: chunked\r\n" +
            "\r\n";
        
        outputStream.write(response.getBytes(StandardCharsets.UTF_8));
        
        // Write chunk
        byte[] chunk = (body + "\n").getBytes(StandardCharsets.UTF_8);
        String chunkSize = Integer.toHexString(chunk.length) + "\r\n";
        outputStream.write(chunkSize.getBytes(StandardCharsets.UTF_8));
        outputStream.write(chunk);
        outputStream.write("\r\n".getBytes(StandardCharsets.UTF_8));
        
        // End chunk
        outputStream.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }
    
    private void sendErrorResponse(OutputStream outputStream, int statusCode, String message) throws IOException {
        try {
            JSONObject error = new JSONObject();
            error.put("error", message);
            sendJsonResponse(outputStream, statusCode, error.toString());
        } catch (JSONException e) {
            sendJsonResponse(outputStream, statusCode, "{\"error\":\"" + message + "\"}");
        }
    }
    
    private String getTimestamp() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }
}
