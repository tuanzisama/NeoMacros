package ink.tuanzi.neomacros.core.module.manifest;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The strict RFC 8259 reader behind {@code neomacro.json} (§3.1, §3.4). */
class StrictJsonTest {

    private static Map<String, Object> parse(String text) {
        return StrictJson.parseObject(text, "neomacro.json");
    }

    private static ManifestParseException rejection(String text) {
        return assertThrows(ManifestParseException.class, () -> parse(text));
    }

    @Test
    void objectsKeepInsertionOrderAndScalarsKeepTheirTypes() {
        Map<String, Object> document = parse("""
                {"b": [1, "x", true, null], "a": {"n": -1.5e2}, "s": "v"}
                """);

        assertEquals(List.of("b", "a", "s"), List.copyOf(document.keySet()));
        assertEquals(java.util.Arrays.asList(new BigDecimal("1"), "x", Boolean.TRUE, null), document.get("b"));
        assertEquals(Map.of("n", new BigDecimal("-1.5e2")), document.get("a"));
        assertEquals("v", document.get("s"));
    }

    @Test
    void lineCommentsAreRejectedAtTheirPosition() {
        assertEquals("neomacro.json:3:5: unexpected '/' (comments are not allowed in the manifest)",
                rejection("{\n  \"name\": \"x\"\n    // note\n}\n").getMessage());
        assertEquals("neomacro.json:1:1: unexpected '#' (comments are not allowed in the manifest)",
                rejection("# comment\n{\n}\n").getMessage());
    }

    @Test
    void blockCommentsAreRejectedAtTheirPosition() {
        assertEquals("neomacro.json:2:3: unexpected '/' (comments are not allowed in the manifest)",
                rejection("{\n  /* note */\"name\": \"x\"\n}\n").getMessage());
    }

    @Test
    void trailingCommasAreRejected() {
        assertEquals("neomacro.json:3:1: trailing comma (no entry follows the last ',')",
                rejection("{\n  \"name\": \"x\",\n}\n").getMessage());
        assertEquals("neomacro.json:1:10: trailing comma (no value follows the last ',')",
                rejection("{\"a\": [1,]}").getMessage());
    }

    @Test
    void unquotedAndSingleQuotedKeysAreRejected() {
        assertEquals("neomacro.json:2:3: unquoted key 'name' (JSON strings need double quotes)",
                rejection("{\n  name: \"x\"\n}\n").getMessage());
        assertEquals("neomacro.json:2:3: unexpected ''' (JSON strings need double quotes)",
                rejection("{\n  'name': \"x\"\n}\n").getMessage());
    }

    @Test
    void duplicateKeysAreRejectedWithTheFirstPosition() {
        assertEquals("neomacro.json:4:3: duplicate key 'name' (first defined at line 2 column 3)",
                rejection("{\n  \"name\": \"x\",\n  \"other\": 1,\n  \"name\": \"y\"\n}\n").getMessage());
    }

    @Test
    void structuralErrorsCarryTheirPosition() {
        assertEquals("neomacro.json:2:10: expected ':' after the key 'name'",
                rejection("{\n  \"name\" \"x\"\n}\n").getMessage());
        assertEquals("neomacro.json:2:15: expected ',' or '}' but found '\"'",
                rejection("{\n  \"name\": \"x\" \"b\": 1\n}\n").getMessage());
        assertEquals("neomacro.json:2:11: expected ',' or ']' but found '2'",
                rejection("{\n  \"a\": [1 2]\n}\n").getMessage());
        assertEquals("neomacro.json:2:11: unexpected end of file (a value was expected)",
                rejection("{\n  \"a\": [1,").getMessage());
        assertEquals("neomacro.json:1:10: unexpected trailing content",
                rejection("{\"a\": 1} garbage").getMessage());
    }

    @Test
    void stringErrorsAreRejected() {
        assertEquals("neomacro.json:1:11: unterminated string",
                rejection("{\"a\": \"abc").getMessage());
        assertEquals("neomacro.json:1:9: invalid escape '\\q'",
                rejection("{\"a\": \"a\\qb\"}").getMessage());
        assertEquals("neomacro.json:1:11: incomplete \\u escape",
                rejection("{\"a\": \"a\\u1").getMessage());
        assertEquals("neomacro.json:1:9: invalid \\u escape '12zz'",
                rejection("{\"a\": \"a\\u12zz\"}").getMessage());
        assertEquals("neomacro.json:1:9: unescaped control character in a string",
                rejection("{\"a\": \"a\nb\"}").getMessage());
    }

    @Test
    void malformedLiteralsAndNumbersAreRejected() {
        assertEquals("neomacro.json:1:7: unexpected 't'",
                rejection("{\"a\": tru}").getMessage());
        assertEquals("neomacro.json:1:9: invalid number",
                rejection("{\"a\": 1.}").getMessage());
        assertEquals("neomacro.json:1:9: invalid number",
                rejection("{\"a\": 1e}").getMessage());
        assertEquals("neomacro.json:1:7: unexpected 'x' (a JSON value was expected)",
                rejection("{\"a\": x}").getMessage());
        assertEquals("neomacro.json:1:7: unexpected end of file (a value was expected)",
                rejection("{\"a\": ").getMessage());
        assertEquals("neomacro.json:1:1: unexpected end of file (a value was expected)",
                rejection("").getMessage());
    }

    @Test
    void theDocumentMustBeAnObject() {
        assertEquals("neomacro.json: the manifest must be a JSON object",
                rejection("[1, 2]").getMessage());
        assertEquals("neomacro.json: the manifest must be a JSON object",
                rejection("\"text\"").getMessage());
    }

    @Test
    void escapesUnicodeAndABomAreAccepted() {
        Map<String, Object> document = parse("\uFEFF{\"a\": \"q\\\"b\\\\c\\/d\\n\\u00e9\\t\"}");

        assertEquals("q\"b\\c/d\né\t", document.get("a"));
    }

    @Test
    void whitespaceBetweenTokensIsFree() {
        assertEquals(Map.of("a", new BigDecimal("1"), "b", List.of()), parse(" \t\r\n{ \"a\" : 1,\r\n\"b\" : [ ] }"));
    }
}
