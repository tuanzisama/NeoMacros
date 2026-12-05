package ink.tuanzi.neomacros.core.module.manifest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict JSON (RFC 8259) reader for the package manifest. It rejects what
 * lenient readers let through, each with its own message: comments, trailing
 * commas, unquoted or single-quoted keys, duplicate keys. Every failure
 * names the line and column of the offending character, for example
 * {@code neomacro.json:3:5: unexpected '/' (comments are not allowed in the manifest)}.
 *
 * <p>Objects decode to insertion-ordered maps, arrays to lists, strings to
 * {@link String}, numbers to {@link BigDecimal}, and the literals to their
 * Java counterparts.</p>
 */
public final class StrictJson {

    private static final String COMMENTS = "(comments are not allowed in the manifest)";

    private final String text;
    private final String fileName;
    private int pos;

    private StrictJson(String text, String fileName) {
        // A UTF-8 byte-order mark is editor noise, not content.
        this.text = text.startsWith("\uFEFF") ? text.substring(1) : text;
        this.fileName = fileName;
    }

    /** Parses one document; the top-level value must be an object. */
    public static Map<String, Object> parseObject(String text, String fileName)
            throws ManifestParseException {
        Object root = parseValue(text, fileName);
        if (!(root instanceof Map<?, ?> map)) {
            throw new ManifestParseException(fileName + ": the manifest must be a JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> object = (Map<String, Object>) map;
        return object;
    }

    /** Parses one document of any shape (diagnostics and tests). */
    public static Object parseValue(String text, String fileName) throws ManifestParseException {
        StrictJson parser = new StrictJson(text == null ? "" : text, fileName);
        try {
            parser.skipWhitespace();
            Object value = parser.value();
            parser.skipWhitespace();
            if (parser.pos < parser.text.length()) {
                throw parser.error("unexpected trailing content");
            }
            return value;
        } catch (ManifestParseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw parser.error("invalid JSON: " + e.getMessage());
        }
    }

    private Object value() {
        if (pos >= text.length()) {
            throw error("unexpected end of file (a value was expected)");
        }
        char c = text.charAt(pos);
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case '\'' -> throw error("unexpected ''' (JSON strings need double quotes)");
            case '/' -> throw error("unexpected '/' " + COMMENTS);
            case '#' -> throw error("unexpected '#' " + COMMENTS);
            case 't' -> literal("true", Boolean.TRUE);
            case 'f' -> literal("false", Boolean.FALSE);
            case 'n' -> literal("null", null);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) {
                    yield number();
                }
                throw error("unexpected '" + printable(c) + "' (a JSON value was expected)");
            }
        };
    }

    private Map<String, Object> object() {
        pos++; // '{'
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> firstDefined = new LinkedHashMap<>();
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return out;
        }
        while (true) {
            skipWhitespace();
            char c = peekOrEof();
            if (c == '}') {
                // Only reachable right after a comma: an empty object was
                // handled above.
                throw error("trailing comma (no entry follows the last ',')");
            }
            if (c == '/') {
                throw error("unexpected '/' " + COMMENTS);
            }
            if (c != '"') {
                int keyStart = pos;
                throw errorAt(keyStart, c == '\''
                        ? "unexpected ''' (JSON strings need double quotes)"
                        : "unquoted key '" + bareWord() + "' (JSON strings need double quotes)");
            }
            int keyStart = pos;
            String key = string();
            skipWhitespace();
            if (peekOrEof() != ':') {
                throw error("expected ':' after the key '" + key + "'");
            }
            pos++;
            skipWhitespace();
            Object value = value();
            String first = firstDefined.get(key);
            if (first != null) {
                // Point at the duplicate key itself, not at the value after it.
                throw errorAt(keyStart, "duplicate key '" + key + "' (first defined at " + first + ")");
            }
            firstDefined.put(key, position(keyStart));
            out.put(key, value);
            skipWhitespace();
            char next = peekOrEof();
            if (next == ',') {
                pos++;
            } else if (next == '}') {
                pos++;
                return out;
            } else {
                throw separatorError(next, '}');
            }
        }
    }

    private List<Object> array() {
        pos++; // '['
        List<Object> out = new ArrayList<>();
        skipWhitespace();
        if (peek() == ']') {
            pos++;
            return out;
        }
        while (true) {
            skipWhitespace();
            if (peek() == ']') {
                throw error("trailing comma (no value follows the last ',')");
            }
            out.add(value());
            skipWhitespace();
            char next = peekOrEof();
            if (next == ',') {
                pos++;
            } else if (next == ']') {
                pos++;
                return out;
            } else {
                throw separatorError(next, ']');
            }
        }
    }

    private String string() {
        pos++; // opening quote
        StringBuilder out = new StringBuilder();
        while (true) {
            if (pos >= text.length()) {
                throw error("unterminated string");
            }
            char c = text.charAt(pos++);
            if (c == '"') {
                return out.toString();
            }
            if (c == '\\') {
                if (pos >= text.length()) {
                    throw error("unterminated escape sequence");
                }
                char escape = text.charAt(pos++);
                switch (escape) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> out.append(unicodeEscape());
                    default -> throw errorAt(pos - 2, "invalid escape '\\" + printable(escape) + "'");
                }
            } else if (c < 0x20) {
                throw errorAt(pos - 1, "unescaped control character in a string");
            } else {
                out.append(c);
            }
        }
    }

    private char unicodeEscape() {
        if (pos + 4 > text.length()) {
            throw error("incomplete \\u escape");
        }
        String hex = text.substring(pos, pos + 4);
        for (int i = 0; i < 4; i++) {
            if (Character.digit(hex.charAt(i), 16) < 0) {
                throw errorAt(pos - 2, "invalid \\u escape '" + hex + "'");
            }
        }
        pos += 4;
        return (char) Integer.parseInt(hex, 16);
    }

    private Object literal(String word, Object value) {
        if (!text.startsWith(word, pos)) {
            throw error("unexpected '" + printable(text.charAt(pos)) + "'");
        }
        pos += word.length();
        return value;
    }

    private BigDecimal number() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        if (peek() == '0') {
            pos++;
        } else {
            digits();
        }
        if (peek() == '.') {
            pos++;
            digits();
        }
        if (peek() == 'e' || peek() == 'E') {
            pos++;
            if (peek() == '+' || peek() == '-') {
                pos++;
            }
            digits();
        }
        return new BigDecimal(text.substring(start, pos));
    }

    private void digits() {
        int start = pos;
        while (peek() >= '0' && peek() <= '9') {
            pos++;
        }
        if (pos == start) {
            throw error("invalid number");
        }
    }

    private String bareWord() {
        int start = pos;
        while (pos < text.length()
                && (Character.isLetterOrDigit(text.charAt(pos)) || text.charAt(pos) == '_')) {
            pos++;
        }
        return text.substring(start, pos);
    }

    private void skipWhitespace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                return;
            }
        }
    }

    private ManifestParseException separatorError(char found, char closing) {
        return found == '/' ? error("unexpected '/' " + COMMENTS)
                : error("expected ',' or '" + closing + "' but found '" + printable(found) + "'");
    }

    /** The current character, or the null char at end of input. */
    private char peek() {
        return pos < text.length() ? text.charAt(pos) : '\0';
    }

    private char peekOrEof() {
        if (pos >= text.length()) {
            throw error("unexpected end of file");
        }
        return text.charAt(pos);
    }

    /** {@code line L column C} of {@code at} (both 1-based). */
    private String position(int at) {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < at && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return "line " + line + " column " + (at - lineStart + 1);
    }

    private ManifestParseException error(String detail) {
        return errorAt(pos, detail);
    }

    private ManifestParseException errorAt(int at, String detail) {
        return new ManifestParseException(fileName + ":" + position(at).replace("line ", "")
                .replace(" column ", ":") + ": " + detail);
    }

    private static String printable(char c) {
        return c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c);
    }
}
