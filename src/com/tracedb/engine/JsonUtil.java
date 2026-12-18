package com.tracedb.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight zero-dependency JSON utility for TraceDB serialization and API request parsing.
 */
public final class JsonUtil {

    private JsonUtil() {}

    public static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b");  break;
                case '\f': sb.append("\\f");  break;
                case '\n': sb.append("\\n");  break;
                case '\r': sb.append("\\r");  break;
                case '\t': sb.append("\\t");  break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    public static String quote(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + escape(value) + "\"";
    }

    /**
     * Parses a flat JSON object (string, number, boolean, or null values) into a String map.
     */
    public static Map<String, String> parseFlatJson(String json) {
        Map<String, String> map = new LinkedHashMap<>();
        if (json == null) {
            return map;
        }
        String s = json.trim();
        if (s.isEmpty() || s.charAt(0) != '{') {
            return map;
        }

        int i = 1;
        int n = s.length();

        while (i < n) {
            i = skipWhitespace(s, i);
            if (i >= n || s.charAt(i) == '}') {
                break;
            }
            if (s.charAt(i) == ',') {
                i++;
                continue;
            }
            if (s.charAt(i) != '"') {
                break;
            }

            ParseResult keyRes = parseString(s, i);
            String key = keyRes.value;
            i = skipWhitespace(s, keyRes.nextIndex);

            if (i >= n || s.charAt(i) != ':') {
                break;
            }
            i = skipWhitespace(s, i + 1);
            if (i >= n) {
                break;
            }

            if (s.charAt(i) == '"') {
                ParseResult valRes = parseString(s, i);
                map.put(key, valRes.value);
                i = valRes.nextIndex;
            } else {
                int start = i;
                while (i < n && s.charAt(i) != ',' && s.charAt(i) != '}') {
                    i++;
                }
                String raw = s.substring(start, i).trim();
                if ("null".equals(raw)) {
                    map.put(key, null);
                } else {
                    map.put(key, raw);
                }
            }
        }
        return map;
    }

    private static int skipWhitespace(String s, int index) {
        while (index < s.length() && Character.isWhitespace(s.charAt(index))) {
            index++;
        }
        return index;
    }

    private static ParseResult parseString(String s, int quoteStart) {
        StringBuilder sb = new StringBuilder();
        int i = quoteStart + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case '"':  sb.append('"');  i += 2; break;
                    case '\\': sb.append('\\'); i += 2; break;
                    case '/':  sb.append('/');  i += 2; break;
                    case 'b':  sb.append('\b'); i += 2; break;
                    case 'f':  sb.append('\f'); i += 2; break;
                    case 'n':  sb.append('\n'); i += 2; break;
                    case 'r':  sb.append('\r'); i += 2; break;
                    case 't':  sb.append('\t'); i += 2; break;
                    case 'u':
                        if (i + 5 < n) {
                            String hex = s.substring(i + 2, i + 6);
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 6;
                        } else {
                            i += 2;
                        }
                        break;
                    default:
                        sb.append(next);
                        i += 2;
                }
            } else if (c == '"') {
                return new ParseResult(sb.toString(), i + 1);
            } else {
                sb.append(c);
                i++;
            }
        }
        return new ParseResult(sb.toString(), n);
    }

    private static final class ParseResult {
        final String value;
        final int nextIndex;

        ParseResult(String value, int nextIndex) {
            this.value = value;
            this.nextIndex = nextIndex;
        }
    }
}
