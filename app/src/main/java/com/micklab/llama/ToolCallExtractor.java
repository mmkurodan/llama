package com.micklab.llama;

import android.util.Log;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts tool calls from model responses, including:
 * - Direct tool_calls field from structured responses
 * - Tool call patterns from reasoning/thinking logs
 * 
 * Supports patterns like:
 * <|channel>thought ... <|tool_call>call:web_search{...}<tool_call|>
 * 
 * Handles escape sequences from various models:
 * - Gemma-4: <|tool_call>call:get_time{format:<|"|>readable<|"|>}<tool_call|>
 * - Standard: <|tool_call>call:web_search{query="search term"}<tool_call|>
 */
class ToolCallExtractor {
    private static final String TAG = "ToolCallExtractor";
    private static final boolean DEBUG = true; // Enable for debugging Gemma param parsing
    
    /**
     * Pattern for extracting tool calls from thinking logs:
     * <|tool_call>call:TOOL_NAME{...}<tool_call|>
     * 
     * This pattern is lenient to handle multiline reasoning text, nested braces in
     * arguments, and both Gemma/native closing marker variants.
     */
    private static final Pattern TOOL_CALL_PATTERN = 
        Pattern.compile("<\\|tool_call>call:([a-zA-Z_][a-zA-Z0-9_]*)\\{([\\s\\S]*?)\\}(?:<tool_call\\|>|<\\|tool_call\\|>)");
    
    /**
     * Qwen3.5 / Qwen3-Coder XML format (the {@code <tool_call>} wrapper is optional because
     * control-token pieces may be dropped by detokenization):
     * <pre>
     * &lt;tool_call&gt;
     * &lt;function=get_time&gt;
     * &lt;parameter=format&gt;
     * iso
     * &lt;/parameter&gt;
     * &lt;/function&gt;
     * &lt;/tool_call&gt;
     * </pre>
     */
    private static final Pattern XML_FUNCTION_PATTERN =
        Pattern.compile("(?:<tool_call>\\s*)?<function=([a-zA-Z_][a-zA-Z0-9_.\\-]*)>([\\s\\S]*?)</function>(?:\\s*</tool_call>)?");
    private static final Pattern XML_PARAMETER_PATTERN =
        Pattern.compile("<parameter=([^>\\s]+)>\\n?([\\s\\S]*?)\\n?</parameter>");

    /** Hermes / Qwen2.5 / Qwen3 JSON format: {@code <tool_call>{"name":..,"arguments":{..}}</tool_call>}. */
    private static final Pattern HERMES_JSON_PATTERN =
        Pattern.compile("<tool_call>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_call>");

    private ToolCallExtractor() {
    }

    /**
     * Removes recognised tool-call markup (all supported formats) from {@code content}, so the
     * visible assistant text does not repeat the raw call.
     */
    static String stripToolCallMarkup(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        String stripped = TOOL_CALL_PATTERN.matcher(content).replaceAll("");
        stripped = XML_FUNCTION_PATTERN.matcher(stripped).replaceAll("");
        stripped = HERMES_JSON_PATTERN.matcher(stripped).replaceAll("");
        return stripped.trim();
    }

    private static JSONObject newToolCall(String name, String argumentsJson) throws JSONException {
        JSONObject toolCall = new JSONObject();
        toolCall.put("type", "function");
        JSONObject function = new JSONObject();
        function.put("name", name);
        function.put("arguments", argumentsJson);
        toolCall.put("function", function);
        return toolCall;
    }

    /** XML parameter values are raw text; keep numbers/booleans/objects typed, else a string. */
    private static Object coerceXmlValue(String raw) {
        String v = raw.trim();
        if (v.isEmpty()) {
            return v;
        }
        char c = v.charAt(0);
        if (c == '{' || c == '[' || c == '-' || Character.isDigit(c)
                || "true".equals(v) || "false".equals(v) || "null".equals(v)) {
            try {
                Object parsed = new org.json.JSONTokener(v).nextValue();
                if (parsed != null) {
                    return parsed;
                }
            } catch (JSONException ignored) {
                // fall through to string
            }
        }
        return v;
    }

    private static void extractXmlToolCalls(String content, List<JSONObject> out) {
        Matcher m = XML_FUNCTION_PATTERN.matcher(content);
        while (m.find()) {
            String name = m.group(1);
            try {
                JSONObject args = new JSONObject();
                Matcher pm = XML_PARAMETER_PATTERN.matcher(m.group(2));
                while (pm.find()) {
                    args.put(pm.group(1), coerceXmlValue(pm.group(2)));
                }
                if (DEBUG) {
                    Log.d(TAG, "Extracted XML tool call: name=" + name + ", args=" + args);
                }
                out.add(newToolCall(name, args.toString()));
            } catch (JSONException e) {
                Log.w(TAG, "Failed to build XML tool call for: " + name, e);
            }
        }
    }

    private static void extractHermesToolCalls(String content, List<JSONObject> out) {
        Matcher m = HERMES_JSON_PATTERN.matcher(content);
        while (m.find()) {
            try {
                JSONObject obj = new JSONObject(m.group(1));
                String name = obj.optString("name", "");
                if (name.isEmpty()) {
                    continue;
                }
                Object args = obj.opt("arguments");
                if (args == null) {
                    args = obj.opt("parameters");
                }
                String argsJson = args == null ? "{}"
                        : (args instanceof String ? (String) args : args.toString());
                out.add(newToolCall(name, argsJson));
            } catch (JSONException e) {
                Log.w(TAG, "Failed to parse Hermes tool call: " + m.group(1), e);
            }
        }
    }
    
    /**
     * Extract tool calls from model response content, including thinking logs.
     * Returns JSONArray with tool call objects, or null if none found.
     */
    static JSONArray extractToolCalls(String content) throws JSONException {
        if (content == null || content.isEmpty()) {
            return null;
        }
        
        List<JSONObject> toolCalls = new ArrayList<>();
        
        // Try to extract from thinking log patterns
        Matcher matcher = TOOL_CALL_PATTERN.matcher(content);
        while (matcher.find()) {
            String toolName = matcher.group(1);
            String params = matcher.group(2).trim();
            
            if (DEBUG) {
                Log.d(TAG, "Extracted tool call: name=" + toolName + ", raw_params=" + params);
            }
            
            try {
                JSONObject toolCall = new JSONObject();
                toolCall.put("type", "function");
                
                JSONObject function = new JSONObject();
                function.put("name", toolName);
                
                // Parse parameters as JSON if possible, otherwise as key=value pairs
                try {
                    if (params.startsWith("{")) {
                        function.put("arguments", params);
                    } else {
                        // Try to parse as key=value pairs (including Gemma format)
                        JSONObject args = parseKeyValueParams(params);
                        String argsJson = args.toString();
                        if (DEBUG) {
                            Log.d(TAG, "Parsed arguments for " + toolName + ": " + argsJson);
                        }
                        function.put("arguments", argsJson);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to parse arguments for " + toolName + ": " + params, e);
                    function.put("arguments", "{}");
                }
                
                toolCall.put("function", function);
                toolCalls.add(toolCall);
            } catch (JSONException e) {
                // Log but continue extracting other tool calls
                Log.w(TAG, "Failed to create tool call object for: " + toolName, e);
            }
        }
        
        if (toolCalls.isEmpty()) {
            extractXmlToolCalls(content, toolCalls);
        }
        if (toolCalls.isEmpty()) {
            extractHermesToolCalls(content, toolCalls);
        }

        if (DEBUG && !toolCalls.isEmpty()) {
            Log.d(TAG, "Extracted " + toolCalls.size() + " tool calls");
        }
        
        return toolCalls.isEmpty() ? null : new JSONArray(toolCalls);
    }
    
    /**
     * Parse key=value parameters from tool call arguments.
     * 
     * Supports multiple formats:
     * - Standard: key="value" or key='value'
     * - Gemma-4: key:<|"|>value<|"|> (with quote escape sequences)
     * - Simple: key=value
     * 
     * Example inputs and outputs:
     * - query="search term" → {"query": "search term"}
     * - format:<|"|>readable<|"|> → {"format": "readable"}
     * - max_results=5 → {"max_results": "5"}
     */
    private static JSONObject parseKeyValueParams(String params) throws JSONException {
        JSONObject result = new JSONObject();
        
        if (params == null || params.trim().isEmpty()) {
            return result;
        }
        
        // Split by commas (but be careful with quoted values)
        String[] pairs = splitParams(params);
        
        for (String pair : pairs) {
            pair = pair.trim();
            if (pair.isEmpty()) {
                continue;
            }
            
            String key = ParameterEscapeUtil.extractKey(pair);
            String value = ParameterEscapeUtil.extractValue(pair);
            
            if (!key.isEmpty()) {
                if (DEBUG) {
                    Log.d(TAG, "Parsed param: key=" + key + ", value=" + value);
                }
                result.put(key, value);
            }
        }
        
        if (result.length() == 0 && !params.isEmpty()) {
            // If no matches, still log for debugging
            Log.w(TAG, "Failed to parse any params from: " + params);
            // Return empty object, not raw wrapper - empty object is safer for JSON parsing
            return result;
        }
        
        return result;
    }
    
    /**
     * Split parameter string by comma, respecting quoted values.
     * Handles both standard quotes and Gemma escape sequences.
     */
    private static String[] splitParams(String params) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inGemmaQuote = false;
        boolean inStandardQuote = false;
        
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            
            // Check for Gemma quote sequences: <|"|> or <|'|>
            if (i + 3 < params.length() && params.charAt(i) == '<' && params.charAt(i + 1) == '|') {
                if (params.substring(i, i + 4).equals("<|\"|>")) {
                    inGemmaQuote = !inGemmaQuote;
                    current.append(params.substring(i, i + 4));
                    i += 3;
                    continue;
                } else if (params.substring(i, i + 4).equals("<|'|>")) {
                    inGemmaQuote = !inGemmaQuote;
                    current.append(params.substring(i, i + 4));
                    i += 3;
                    continue;
                }
            }
            
            // Check for standard quotes
            if (c == '"' && (i == 0 || params.charAt(i - 1) != '\\')) {
                inStandardQuote = !inStandardQuote;
            }
            
            // Check for comma delimiter (outside quotes)
            if (c == ',' && !inGemmaQuote && !inStandardQuote) {
                if (current.length() > 0) {
                    parts.add(current.toString());
                    current = new StringBuilder();
                }
            } else {
                current.append(c);
            }
        }
        
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        
        return parts.toArray(new String[0]);
    }
    
    /**
     * Extract thinking content from model response if present.
     * Returns the thinking block content, or null if none found.
     */
    static String extractThinkingContent(String content) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        
        // Look for thinking markers
        Pattern thinkingPattern = Pattern.compile("<\\|channel>thought\\s*([\\s\\S]*?)<channel\\|>");
        Matcher matcher = thinkingPattern.matcher(content);
        
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        
        // Alternative pattern
        Pattern altPattern = Pattern.compile("<think>([^<]*)</think>");
        Matcher altMatcher = altPattern.matcher(content);
        
        if (altMatcher.find()) {
            return altMatcher.group(1).trim();
        }
        
        return null;
    }
}
