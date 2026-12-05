package ink.tuanzi.neomacros.core.module.legacy;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.Kind;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyFacts;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyPackage;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParseException;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the pre-0.9 manifests declared, read for the migrator and the "needs migration" listing. */
class LegacyManifestParserTest {

    private static final String IDENTITY = """
            package_id: tuanzi.demo
            name: demo
            version: 1.2.0
            author: tuanzi
            """;

    private static LegacyPackage parse(String yaml) {
        return LegacyManifestParser.parseText(yaml, "neomacro.yml");
    }

    @Test
    void keypressFactsAreReadWithTheirDefaults() {
        LegacyPackage pkg = parse(IDENTITY + """
                config:
                  keypress:
                    key_code: key.keyboard.j
                    on: keydown
                    modifiers: [ctrl, shift]
                """);
        LegacyFacts facts = pkg.facts();

        assertEquals(Kind.KEYPRESS, facts.kind());
        assertEquals("keydown", facts.on());
        assertEquals("key.keyboard.j", facts.key());
        assertEquals(List.of("ctrl", "shift"), facts.modifiers());
        assertEquals(List.of(), facts.events());
        assertNull(facts.autostart());
        assertEquals(ScriptMeta.Lifecycle.WORLD, facts.lifecycle());
        assertFalse(facts.startsDisabled());

        // Identity only: nothing of the new format is declared by an old manifest.
        assertEquals("tuanzi.demo", pkg.identity().packageId());
        assertEquals("", pkg.identity().main());
        assertEquals(List.of(), pkg.identity().permissions());
        assertEquals("neomacro.yml", pkg.manifestFileName());
        assertTrue(pkg.manifestText().startsWith("package_id: tuanzi.demo"));
    }

    @Test
    void anUndeclaredConfigMeansAServicePackage() {
        LegacyFacts facts = parse(IDENTITY).facts();

        assertEquals(Kind.SERVICES, facts.kind());
        assertEquals("keypress", facts.on());
        assertEquals("", facts.key());
        assertEquals(List.of(), facts.modifiers());
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, facts.lifecycle());
    }

    @Test
    void aDeclaredCategoryWinsOverTheConfigBlock() {
        assertEquals(Kind.EVENT,
                parse(IDENTITY + "category: event\nconfig:\n  keypress: { key_code: key.keyboard.j }\n")
                        .facts().kind());
        assertEquals(Kind.KEYPRESS,
                parse(IDENTITY + "category: KEYPRESS\n").facts().kind());
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> parse(IDENTITY + "category: bogus\n"));
        assertTrue(e.getMessage().contains("must be one of keypress, event, services"), e.getMessage());
    }

    @Test
    void eventOnAcceptsAScalarAndAList() {
        assertEquals(List.of("player:join"),
                parse(IDENTITY + "config:\n  event:\n    on: player:join\n").facts().events());
        assertEquals(List.of("chat:receive", "world:join"),
                parse(IDENTITY + "config:\n  event:\n    on: [chat:receive, world:join]\n").facts().events());
        assertEquals(Kind.EVENT,
                parse(IDENTITY + "config:\n  event:\n    on: [tick]\n").facts().kind());
    }

    @Test
    void serviceLifecycleAndAutostartAreRead() {
        LegacyFacts manual = parse(IDENTITY + "config:\n  service:\n    lifecycle: manual\n    autostart: false\n")
                .facts();

        assertEquals(ScriptMeta.Lifecycle.MANUAL, manual.lifecycle());
        assertTrue(manual.startsDisabled());

        // A lifecycle override also applies to the other kinds: it is the old effective value.
        assertEquals(ScriptMeta.Lifecycle.ALWAYS,
                parse(IDENTITY + "config:\n  keypress: { key_code: key.keyboard.j }\n"
                        + "  service:\n    lifecycle: always\n").facts().lifecycle());
        // An unknown token fell back to the type default in the old runtime.
        assertEquals(ScriptMeta.Lifecycle.WORLD,
                parse(IDENTITY + "config:\n  event:\n    on: [tick]\n  service:\n    lifecycle: someday\n")
                        .facts().lifecycle());
    }

    @Test
    void thePreFlattenTopLevelSpellingsMeanTheSameThing() {
        LegacyFacts keypress = parse(IDENTITY + "key: key.keyboard.x\nmodifiers: [alt]\non: keyup\n").facts();

        assertEquals(Kind.KEYPRESS, keypress.kind());
        assertEquals("key.keyboard.x", keypress.key());
        assertEquals(List.of("alt"), keypress.modifiers());
        assertEquals("keyup", keypress.on());

        assertEquals(List.of("tick", "chat:receive"),
                parse(IDENTITY + "events: [tick, chat:receive]\n").facts().events());
        assertEquals(List.of("world:join"), parse(IDENTITY + "on: world:join\n").facts().events());
    }

    @Test
    void invalidFactsAreRejectedWithTheFieldNamed() {
        assertTrue(assertThrows(ManifestParseException.class,
                () -> parse(IDENTITY + "config:\n  keypress:\n    on: keyleft\n")).getMessage()
                .contains("config.keypress.on must be one of keydown, keyup, keypress"));
        assertTrue(assertThrows(ManifestParseException.class,
                () -> parse(IDENTITY + "config:\n  keypress:\n    modifiers: [ctrl, hyper]\n")).getMessage()
                .contains("modifiers must be a subset of ctrl, shift, alt"));
        assertTrue(assertThrows(ManifestParseException.class,
                () -> parse(IDENTITY + "config: nope\n")).getMessage().contains("'config' must be a mapping"));
        assertTrue(assertThrows(ManifestParseException.class,
                () -> parse(IDENTITY + "config:\n  event:\n    on: 5\n")).getMessage()
                .contains("config.event.on must be an event name or a list of them"));
    }

    @Test
    void identityFollowsTheSameRulesAsACurrentManifest() {
        ManifestParseException missing = assertThrows(ManifestParseException.class,
                () -> parse("name: only_name\n"));
        assertTrue(missing.getMessage().contains("'package_id'"), missing.getMessage());

        ManifestParseException mismatch = assertThrows(ManifestParseException.class,
                () -> parse("package_id: other.demo\nname: demo\nversion: 1.0.0\nauthor: alice\n"));
        assertTrue(mismatch.getMessage().contains("alice.demo"), mismatch.getMessage());

        ManifestParseException slug = assertThrows(ManifestParseException.class,
                () -> parse("package_id: Alice.demo\nname: demo\nversion: 1.0.0\nauthor: Alice\n"));
        assertTrue(slug.getMessage().contains("'author'"), slug.getMessage());

        ManifestParseException yaml = assertThrows(ManifestParseException.class,
                () -> parse("package_id: [\n"));
        assertTrue(yaml.getMessage().contains("invalid YAML"), yaml.getMessage());
    }

    @Test
    void anOldJsonManifestIsReadToo() {
        LegacyPackage pkg = LegacyManifestParser.parseText("""
                {"package_id": "a.b", "name": "b", "version": "1.0.0", "author": "a",
                 "category": "keypress",
                 "config": {"keypress": {"key_code": "key.keyboard.x", "on": "keydown", "modifiers": ["alt"]}},
                 "main": "src/entry.js", "permissions": ["net"]}
                """, "neomacro.json");

        assertEquals(Kind.KEYPRESS, pkg.facts().kind());
        assertEquals("keydown", pkg.facts().on());
        assertEquals(List.of("alt"), pkg.facts().modifiers());
        assertEquals("src/entry.js", pkg.identity().main());
        assertEquals(List.of("net"), pkg.identity().permissions());
        assertEquals(ScriptMeta.Lifecycle.WORLD, pkg.facts().lifecycle());
    }

    @Test
    void theMarkersOfALegacyFolder(@TempDir Path dir) throws Exception {
        assertFalse(LegacyManifestParser.hasLegacyYaml(dir));
        Files.writeString(dir.resolve("neomacro.json"), "{}");
        assertFalse(LegacyManifestParser.hasLegacyYaml(dir));

        Files.writeString(dir.resolve("neomacro.yml"), IDENTITY);
        assertTrue(LegacyManifestParser.hasLegacyYaml(dir));

        // The YAML file wins over a JSON beside it, as the old runtime resolved them.
        LegacyPackage read = LegacyManifestParser.read(dir);
        assertEquals("neomacro.yml", read.manifestFileName());
        assertEquals("tuanzi.demo", read.identity().packageId());
    }

    @Test
    void oldBehaviorFieldsAreRecognizedInADocument() {
        for (String field : LegacyManifestParser.LEGACY_FIELDS) {
            assertTrue(LegacyManifestParser.hasLegacyFields(Map.of(field, 1)), field);
        }
        assertFalse(LegacyManifestParser.hasLegacyFields(Map.of("lifecycle", "always", "main", "index.js")));
        assertFalse(LegacyManifestParser.hasLegacyFields(Map.of()));
    }

    @Test
    void yamlOnKeysAreNormalizedBackToTheirWrittenForm() {
        // YAML 1.1 reads a bare `on` key as the boolean true.
        LegacyPackage pkg = parse(IDENTITY + "on: [tick]\n");

        assertEquals(List.of("tick"), pkg.facts().events());
    }

    @Test
    void manifestFileNamesAreFixed() {
        assertEquals("neomacro.json", ManifestParser.FILE_NAME);
        assertEquals("neomacro.yml", ManifestParser.LEGACY_FILE_NAME);
    }
}
