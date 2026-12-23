package dev.ide.applog;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dependency-free JSON writer and flat-object parser for `:applog-runtime` Binder RPC payloads.
 * Pure Java 8 (no lambdas/records, no external dependencies, compatible with Android 4.1 stub jar).
 */
final class MiniJson {

    private MiniJson() {}

    static void appendString(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        String hex = Integer.toHexString(c);
                        sb.append("\\u");
                        for (int k = hex.length(); k < 4; k++) sb.append('0');
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    static void appendKv(StringBuilder sb, String key, String value, boolean comma) {
        if (comma) sb.append(',');
        appendString(sb, key);
        sb.append(':');
        appendString(sb, value == null ? "" : value);
    }

    static void appendKvNullable(StringBuilder sb, String key, String value, boolean comma) {
        if (comma) sb.append(',');
        appendString(sb, key);
        sb.append(':');
        if (value == null) sb.append("null");
        else appendString(sb, value);
    }

    static void appendKvInt(StringBuilder sb, String key, int value, boolean comma) {
        if (comma) sb.append(',');
        appendString(sb, key);
        sb.append(':').append(value);
    }

    static void appendKvLong(StringBuilder sb, String key, long value, boolean comma) {
        if (comma) sb.append(',');
        appendString(sb, key);
        sb.append(':').append(value);
    }

    static void appendKvBool(StringBuilder sb, String key, boolean value, boolean comma) {
        if (comma) sb.append(',');
        appendString(sb, key);
        sb.append(':').append(value ? "true" : "false");
    }

    /** Parses a flat JSON object (`{"k":"v","n":1,"b":true}`) into String values for RPC args. */
    static Map<String, String> parseFlatObject(String json) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (json == null) return out;
        int len = json.length();
        int i = skipWs(json, 0, len);
        if (i >= len || json.charAt(i) != '{') return out;
        i++;
        while (i < len) {
            i = skipWs(json, i, len);
            if (i >= len || json.charAt(i) == '}') break;
            if (json.charAt(i) == ',') { i++; continue; }
            if (json.charAt(i) != '"') break;
            int[] next = new int[1];
            String key = readString(json, i, len, next);
            i = skipWs(json, next[0], len);
            if (i >= len || json.charAt(i) != ':') break;
            i = skipWs(json, i + 1, len);
            if (i >= len) break;
            String val;
            if (json.charAt(i) == '"') {
                val = readString(json, i, len, next);
                i = next[0];
            } else {
                int start = i;
                while (i < len && json.charAt(i) != ',' && json.charAt(i) != '}') i++;
                val = json.substring(start, i).trim();
                if ("null".equals(val)) val = null;
            }
            if (key != null && val != null) out.put(key, val);
        }
        return out;
    }

    private static int skipWs(String s, int i, int len) {
        while (i < len && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static String readString(String s, int quotePos, int len, int[] nextOut) {
        StringBuilder sb = new StringBuilder();
        int i = quotePos + 1;
        while (i < len) {
            char c = s.charAt(i++);
            if (c == '"') {
                nextOut[0] = i;
                return sb.toString();
            }
            if (c == '\\' && i < len) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 <= len) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append('u');
                            }
                        }
                        break;
                    default: sb.append(esc); break;
                }
            } else {
                sb.append(c);
            }
        }
        nextOut[0] = len;
        return sb.toString();
    }
}
