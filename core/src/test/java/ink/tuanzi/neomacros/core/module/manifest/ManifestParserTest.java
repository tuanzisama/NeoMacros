package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Manifest discovery, package_id identity rules, format priority, config block validation. */
class ManifestParserTest {

    @Test
    void parsesYamlManifestWithConfigBlock(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.2.0
                author: tuanzi
                description: does things
                license: MIT
                homepage: https://example.com
                supportURL: https://example.com/support
                main: src/main.js
                permissions:
                  - fs
                  - net
                config:
                  keypress:
                    key_code: key.keyboard.j
                    on: keydown
                    modifiers: [ctrl, shift]
                  service:
                    lifecycle: always
                    autostart: false
                """);

        MacroManifest manifest = ManifestParser.parse(dir, m -> { });

        assertEquals("tuanzi.demo", manifest.packageId());
        assertEquals("demo", manifest.name());
        assertEquals("1.2.0", manifest.version());
        assertEquals("tuanzi", manifest.author());
        assertEquals("does things", manifest.description());
        assertEquals("MIT", manifest.license());
        assertEquals("https://example.com", manifest.homepage());
        assertEquals("https://example.com/support", manifest.supportURL());
        assertEquals("src/main.js", manifest.main());
        assertEquals(List.of("fs", "net"), manifest.permissions());

        MacroConfig.Keypress keypress = manifest.configOrEmpty().keypress();
        assertEquals("keydown", keypress.on());
        assertEquals("key.keyboard.j", keypress.keyCode());
        assertEquals(List.of("ctrl", "shift"), keypress.modifiers());
        assertEquals("keydown", keypress.onOrDefault());

        MacroConfig.Service service = manifest.configOrEmpty().service();
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, service.lifecycle());
        assertEquals(Boolean.FALSE, service.autostart());
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, manifest.lifecycleOr(ScriptCategory.KEYPRESS));
    }

    @Test
    void parsesJsonManifest(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.json"), """
                {"package_id": "a.j", "name": "j", "version": "1.0.0", "author": "a"}
                """);
        MacroManifest json = ManifestParser.parse(dir, m -> { });
        assertEquals("a.j", json.packageId());
        assertEquals("j", json.name());
        assertEquals(MacroConfig.EMPTY, json.configOrEmpty());
    }

    @Test
    void parsesDeclaredCategoryField(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: a.declared
                name: declared
                version: 1.0.0
                author: a
                category: keypress
                config:
                  keypress: {}
                """);
        MacroManifest manifest = ManifestParser.parse(dir, m -> { });
        assertEquals(ScriptCategory.KEYPRESS, manifest.category());
    }

    @Test
    void categoryIsInferredFromTheConfigBlockWhenAbsent(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: a.inferred
                name: inferred
                version: 1.0.0
                author: a
                config:
                  event:
                    on: [tick]
                """);
        MacroManifest manifest = ManifestParser.parse(dir, m -> { });
        assertEquals(ScriptCategory.EVENT, manifest.category());

        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: a.plain
                name: plain
                version: 1.0.0
                author: a
                """);
        assertEquals(ScriptCategory.SERVICES, ManifestParser.parse(dir, m -> { }).category());
    }

    @Test
    void invalidCategoryTokenIsRejected(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: a.bad
                name: bad
                version: 1.0.0
                author: a
                category: bogus
                """);
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("must be one of keypress, event, services"));
    }

    @Test
    void priorityIsYamlThenJson(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: a.from_yaml\nname: from_yaml\nversion: 1.0.0\nauthor: a\n");
        Files.writeString(dir.resolve("neomacro.json"),
                "{\"package_id\": \"a.from_json\", \"name\": \"from_json\", \"version\": \"1.0.0\", \"author\": \"a\"}");
        List<String> warnings = new ArrayList<>();

        MacroManifest manifest = ManifestParser.parse(dir, warnings::add);

        assertEquals("from_yaml", manifest.name());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("multiple manifests"));
        assertTrue(warnings.get(0).contains("neomacro.yml"));
    }

    @Test
    void missingManifestThrows(@TempDir Path dir) {
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("no neomacro"));
    }

    @Test
    void requiredFieldsAreEnforced(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), "name: only_name\n");
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("'package_id'"));
        assertTrue(e.getMessage().contains("'version'"));
        assertTrue(e.getMessage().contains("'author'"));
    }

    @Test
    void authorNameAndPackageIdEnforceSlugGrammarAndConsistency(@TempDir Path dir) throws IOException {
        // Uppercase/hyphen rejected in name
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: a.bad-name\nname: bad-name\nversion: 1.0.0\nauthor: a\n");
        assertThrows(ManifestParseException.class, () -> ManifestParser.parse(dir, m -> { }));

        // Uppercase rejected in author
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: Alice.demo\nname: demo\nversion: 1.0.0\nauthor: Alice\n");
        assertThrows(ManifestParseException.class, () -> ManifestParser.parse(dir, m -> { }));

        // Digits and underscores are allowed
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: user_01.fish4gold\nname: fish4gold\nversion: 1.0.0\nauthor: user_01\n");
        MacroManifest ok = ManifestParser.parse(dir, m -> { });
        assertEquals("user_01.fish4gold", ok.packageId());

        // package_id mismatch with author.name rejected
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: other.demo\nname: demo\nversion: 1.0.0\nauthor: alice\n");
        ManifestParseException mismatch = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(mismatch.getMessage().contains("alice.demo"), mismatch.getMessage());
    }

    @Test
    void unknownFieldsWarnButDoNotReject(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: a.x\nname: x\nversion: 1.0.0\nauthor: a\ntypoFiled: oops\n");
        List<String> warnings = new ArrayList<>();

        MacroManifest manifest = ManifestParser.parse(dir, warnings::add);

        assertEquals("x", manifest.name());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("typoFiled"));
    }

    @Test
    void invalidSyntaxIsReported(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.json"), "{not json");
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("invalid JSON"));
    }

    @Test
    void categoryDefaultsResolveThroughLifecycleOr() {
        MacroManifest without = new MacroManifest("a.n", "n", "1", "a", "", "", "", "", "",
                List.of(), MacroConfig.EMPTY, ScriptCategory.SERVICES);
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, without.lifecycleOr(ScriptCategory.SERVICES));
        assertEquals(ScriptMeta.Lifecycle.WORLD, without.lifecycleOr(ScriptCategory.EVENT));
        assertEquals(ScriptMeta.Lifecycle.WORLD, without.lifecycleOr(ScriptCategory.KEYPRESS));

        MacroConfig.Service manual = new MacroConfig.Service(ScriptMeta.Lifecycle.MANUAL, null);
        MacroManifest with = new MacroManifest("a.n", "n", "1", "a", "", "", "", "", "",
                List.of(), new MacroConfig(null, null, manual), ScriptCategory.SERVICES);
        assertEquals(ScriptMeta.Lifecycle.MANUAL, with.lifecycleOr(ScriptCategory.SERVICES));
    }

    @Test
    void eventOnAcceptsScalarAndList(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  event:
                    on: player:join
                """);
        MacroManifest scalar = ManifestParser.parse(dir, m -> { });
        assertEquals(List.of("player:join"), scalar.configOrEmpty().event().on());

        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  event:
                    on: [chat:receive, world:join]
                """);
        MacroManifest list = ManifestParser.parse(dir, m -> { });
        assertEquals(List.of("chat:receive", "world:join"), list.configOrEmpty().event().on());
    }

    @Test
    void keypressDefaultsAreApplied(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  keypress: {}
                """);
        MacroConfig.Keypress keypress = ManifestParser.parse(dir, m -> { }).configOrEmpty().keypress();
        assertEquals("keypress", keypress.onOrDefault());
        assertEquals("", keypress.keyCodeOrEmpty());
        assertEquals(List.of(), keypress.modifiersOrEmpty());
    }

    @Test
    void legacyTopLevelBehaviorFieldsRejectWithMigrationHint(@TempDir Path dir) throws IOException {
        for (String legacy : List.of("key: key.keyboard.j", "lifecycle: always",
                "autostart: false", "on: keydown", "modifiers: [ctrl]",
                "events: [chat:receive]")) {
            Files.writeString(dir.resolve("neomacro.yml"),
                    "package_id: a.demo\nname: demo\nversion: 1.0.0\nauthor: a\n" + legacy + "\n");
            ManifestParseException e = assertThrows(ManifestParseException.class,
                    () -> ManifestParser.parse(dir, m -> { }),
                    "legacy field should reject: " + legacy);
            assertTrue(e.getMessage().contains("migration guide"), e.getMessage());
        }
    }

    @Test
    void legacyKeypressKeyFieldsInsideConfigReject(@TempDir Path dir) throws IOException {
        for (String legacy : List.of("key: key.keyboard.j", "default-key: key.keyboard.j")) {
            Files.writeString(dir.resolve("neomacro.yml"), """
                    package_id: tuanzi.demo
                    name: demo
                    version: 1.0.0
                    author: tuanzi
                    config:
                      keypress:
                        %s
                    """.formatted(legacy));
            ManifestParseException e = assertThrows(ManifestParseException.class,
                    () -> ManifestParser.parse(dir, m -> { }),
                    "legacy field should reject: " + legacy);
            assertTrue(e.getMessage().contains("key_code"), e.getMessage());
        }
    }

    @Test
    void unknownTriggerEdgeRejects(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  keypress:
                    on: keyleft
                """);
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("config.keypress.on"), e.getMessage());
    }

    @Test
    void unknownModifierRejects(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  keypress:
                    modifiers: [ctrl, hyper]
                """);
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("modifiers"), e.getMessage());
    }

    @Test
    void typedAutostartRejects(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  service:
                    autostart: maybe
                """);
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("autostart"), e.getMessage());
    }

    @Test
    void configMustBeAMapping(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: a.demo\nname: demo\nversion: 1.0.0\nauthor: a\nconfig: nope\n");
        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> ManifestParser.parse(dir, m -> { }));
        assertTrue(e.getMessage().contains("'config' must be a mapping"), e.getMessage());
    }

    @Test
    void validateForRequiresTheCategorySection(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"),
                "package_id: a.demo\nname: demo\nversion: 1.0.0\nauthor: a\n");
        MacroManifest identity = ManifestParser.parse(dir, m -> { });

        ManifestParseException keypress = assertThrows(ManifestParseException.class,
                () -> identity.validateFor(ScriptCategory.KEYPRESS, m -> { }));
        assertTrue(keypress.getMessage().contains("config.keypress"));
        ManifestParseException event = assertThrows(ManifestParseException.class,
                () -> identity.validateFor(ScriptCategory.EVENT, m -> { }));
        assertTrue(event.getMessage().contains("config.event"));
        identity.validateFor(ScriptCategory.SERVICES, m -> { });
    }

    @Test
    void validateForWarnsOnForeignSections(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("neomacro.yml"), """
                package_id: tuanzi.demo
                name: demo
                version: 1.0.0
                author: tuanzi
                config:
                  keypress:
                    on: keydown
                  service:
                    lifecycle: always
                """);
        MacroManifest manifest = ManifestParser.parse(dir, m -> { });
        List<String> warnings = new ArrayList<>();
        manifest.validateFor(ScriptCategory.SERVICES, warnings::add);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("config.keypress"));
    }

    @Test
    void categoryDirectoryNamesRoundTrip() {
        assertEquals("keypress", ScriptCategory.KEYPRESS.dirName());
        assertEquals("event", ScriptCategory.EVENT.dirName());
        assertEquals("services", ScriptCategory.SERVICES.dirName());
        assertEquals(ScriptCategory.SERVICES, ScriptCategory.fromDirName("services"));
        assertNull(ScriptCategory.fromDirName("nope"));
    }
}
