package ink.tuanzi.neomacros.core.module.legacy;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyPackage;
import ink.tuanzi.neomacros.core.module.legacy.LegacyMigrator.Plan;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration of a pre-0.9 package, rule by rule: the manifest is
 * reserialized without the old behavior fields, the code change is
 * semantically equivalent (nothing renamed, no body touched, the
 * registrations the old host did are appended), the effective key follows
 * the player's own choice, and the four cases that cannot be migrated say
 * why.
 */
class LegacyMigratorTest {

    private static final String KEY = "key.keyboard.x";

    private static LegacyPackage legacy(String manifest, String fileName) {
        return LegacyManifestParser.parseText(manifest, fileName);
    }

    private static LegacyPackage keypress(String config) {
        return legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.2.3"
                author: "tuanzi"
                category: keypress
                """ + config, "neomacro.yml");
    }

    private static Plan plan(LegacyPackage legacy, String entry, Function vanilla, Map<String, String> overrides) {
        return LegacyMigrator.plan(legacy, "index.js", entry, vanilla, overrides);
    }

    private interface Function extends java.util.function.Function<String, String> {
    }

    private static final Function NO_VANILLA = name -> null;

    @Test
    void theOfficialKeypressExampleMigratesToTheDocumentedText() {
        // The example of the design, verbatim: manifest before and after, entry after.
        LegacyPackage legacy = legacy("""
                package_id: "tuanzi.quick_kit"
                name: "quick_kit"
                version: "1.0.0"
                author: "tuanzi"
                description: "Shows quick player status on the actionbar when Alt+X is pressed"
                license: "MIT"
                homepage: "https://neomacros.tuanzi.ink"
                supportURL: "https://github.com/tuanzisama/NeoMacros/issues"

                config:
                  keypress:
                    on: keydown
                    key_code: key.keyboard.x
                    modifiers: [alt]
                """, "neomacro.yml");
        String entry = """
                // Official example: Alt+X actionbar status summary
                const { chat, player } = neo;

                export function startup() {
                  const self = player.self;
                  if (!self?.valid) return;
                  const pos = self.pos;
                  const hp = self.health.toFixed(1);
                  chat.actionbar(`HP ${hp} | XYZ ${Math.floor(pos.x)}, ${Math.floor(pos.y)}, ${Math.floor(pos.z)}`);
                }
                """;
        Plan plan = plan(legacy, entry, NO_VANILLA, Map.of());

        assertTrue(plan.applicable(), String.join("; ", plan.notes()));
        assertEquals("""
                {
                  "package_id": "tuanzi.quick_kit",
                  "name": "quick_kit",
                  "version": "1.0.0",
                  "author": "tuanzi",
                  "description": "Shows quick player status on the actionbar when Alt+X is pressed",
                  "license": "MIT",
                  "homepage": "https://neomacros.tuanzi.ink",
                  "supportURL": "https://github.com/tuanzisama/NeoMacros/issues",
                  "lifecycle": "world",
                  "engines": {
                    "neomacros": ">=0.9.0"
                  }
                }
                """, plan.manifestAfter());
        assertEquals(entry.replace("export function startup", "function startup") + """

                // --- migrated by NeoMacros 0.9 ---
                neo.input.bindKey('main', 'key.keyboard.x', startup, { on: 'keydown', modifiers: ['alt'] });
                """, plan.entryAfter());
        assertEquals(ScriptMeta.Lifecycle.WORLD, plan.lifecycle());
        assertEquals("1.0.0", plan.version());
        assertFalse(plan.deactivateAfter());
        assertEquals("neomacro.yml", plan.manifestFileName());
    }

    @Test
    void theManifestIsReserializedWithoutTheOldBehaviorFields() {
        LegacyPackage legacy = legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.2.3"
                author: "tuanzi"
                description: "Counts things"
                license: "MIT"
                homepage: "https://example.com"
                supportURL: "https://example.com/support"
                main: src/main.js
                permissions: [fs, net]
                category: event
                config:
                  event:
                    on: [tick]
                """, "neomacro.yml");
        Plan plan = LegacyMigrator.plan(legacy, "src/main.js",
                "export function startup() {}\n", NO_VANILLA, Map.of());

        // The entry file is the manifest's main; identity and needs carry over.
        assertEquals("src/main.js", plan.entryFile());
        MacroManifest manifest = ManifestParser.parseText(plan.manifestAfter(), "neomacro.json", m -> { });
        assertEquals("tuanzi.sample", manifest.packageId());
        assertEquals("sample", manifest.name());
        assertEquals("1.2.3", manifest.version());
        assertEquals("tuanzi", manifest.author());
        assertEquals("Counts things", manifest.description());
        assertEquals("MIT", manifest.license());
        assertEquals("https://example.com", manifest.homepage());
        assertEquals("https://example.com/support", manifest.supportURL());
        assertEquals("src/main.js", manifest.main());
        assertEquals(List.of("fs", "net"), manifest.permissions());
        assertEquals(">=0.9.0", manifest.enginesOrEmpty().neomacros());
        assertEquals(ScriptMeta.Lifecycle.WORLD, manifest.lifecycleOrDefault());
        // Nothing of the old model survives in the text.
        assertFalse(plan.manifestAfter().contains("category"));
        assertFalse(plan.manifestAfter().contains("config"));
        assertFalse(LegacyManifestParser.hasLegacyFields(
                ManifestParser.readDocument(plan.manifestAfter(), "neomacro.json")));
    }

    @Test
    void lifecycleFollowsTheServiceOverrideElseTheTypeDefault() {
        // Keypress and event default to world; services to always.
        assertEquals(ScriptMeta.Lifecycle.WORLD, plan(keypress("config:\n  keypress: {}\n"),
                "export function startup() {}\n", NO_VANILLA, Map.of()).lifecycle());
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, plan(legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                """, "neomacro.yml"), "export function startup() {}\n", NO_VANILLA, Map.of()).lifecycle());
        // The old override applies whatever the type was.
        assertEquals(ScriptMeta.Lifecycle.MANUAL, plan(legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                category: keypress
                config:
                  keypress:
                    key_code: key.keyboard.x
                  service:
                    lifecycle: manual
                """, "neomacro.yml"), "export function startup() {}\n", NO_VANILLA, Map.of()).lifecycle());
    }

    @Test
    void anEventPackageGainsOneSubscriptionLinePerEvent() {
        LegacyPackage legacy = legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                category: event
                config:
                  event:
                    on: [world:join, game:start]
                """, "neomacro.yml");
        String entry = """
                // greets
                export async function startup(ev) {
                  neo.chat.log('hi ' + ev.name);
                }
                """;
        Plan plan = plan(legacy, entry, NO_VANILLA, Map.of());

        assertEquals(entry.replace("export async function startup", "async function startup") + """

                // --- migrated by NeoMacros 0.9 ---
                neo.events.on('world:join', startup);
                neo.events.on('game:start', startup);
                """, plan.entryAfter());
        // The declaration keeps its async form minus the export; the body is untouched.
        assertTrue(plan.entryAfter().contains("async function startup(ev) {"));
        assertFalse(plan.entryAfter().contains("export async function startup"));
    }

    @Test
    void aServicePackageRenamesNothingAndExportsTheHooks() {
        // The design's services example: startup and dispose, only two exports appended.
        String entry = """
                // Official example: coordinates HUD
                export function startup() {
                  createLayer();
                  neo.events.on('tick', draw);
                }
                export function dispose() {
                  removeLayer();
                }
                """;
        Plan plan = plan(legacy("""
                package_id: "tuanzi.coord_hud"
                name: "coord_hud"
                version: "2.0.0"
                author: "tuanzi"
                category: services
                """, "neomacro.yml"), entry, NO_VANILLA, Map.of());
        assertTrue(plan.entryAfter().endsWith("""
                // --- migrated by NeoMacros 0.9 ---
                export { startup as onLoad, dispose as onUnload };
                """), plan.entryAfter());
        assertTrue(plan.entryAfter().contains("function startup() {"));
        assertTrue(plan.entryAfter().contains("function dispose() {"));
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, plan.lifecycle());

        // Without dispose there is nothing to map onto onUnload.
        Plan bare = plan(legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                """, "neomacro.yml"), "export const startup = () => {};\n", NO_VANILLA, Map.of());
        assertTrue(bare.entryAfter().endsWith(
                "export { startup as onLoad };\n"), bare.entryAfter());
        assertTrue(bare.entryAfter().contains("const startup = () => {};"));
    }

    @Test
    void disposeOfAKeypressPackageBecomesOnUnload() {
        LegacyPackage legacy = keypress("config:\n  keypress:\n    key_code: key.keyboard.x\n");
        Plan plan = plan(legacy, "export function startup() {}\nexport function dispose() {}\n",
                NO_VANILLA, Map.of());
        assertTrue(plan.entryAfter().endsWith("""
                // --- migrated by NeoMacros 0.9 ---
                neo.input.bindKey('main', 'key.keyboard.x', startup, { on: 'keypress', modifiers: [] });
                export { dispose as onUnload };
                """), plan.entryAfter());
    }

    @Test
    void registerCallsBecomeBindKeyLines() {
        LegacyPackage legacy = keypress("config:\n  keypress: {}\n");
        String entry = """
                function onR() {}
                const toggle = () => {};
                function main() {}
                neo.input.registerKeybind('key.keyboard.r', onR);
                neo.input.registerKeyPress("key.keyboard.f9", toggle);
                neo.input.registerKeybind('key.keyboard.g', main);
                neo.input.registerKeybind('key.keyboard.h', onR);
                export function startup() {}
                """;
        Plan plan = plan(legacy, entry, NO_VANILLA, Map.of());

        // The handler's identifier names the binding; a taken one gets a
        // sequence number, and `main` stays reserved for the manifest key.
        assertTrue(plan.entryAfter().contains("neo.input.bindKey('onr', 'key.keyboard.r', onR);"), plan.entryAfter());
        assertTrue(plan.entryAfter().contains("neo.input.bindKey('toggle', \"key.keyboard.f9\", toggle);"),
                plan.entryAfter());
        assertTrue(plan.entryAfter().contains("neo.input.bindKey('main_2', 'key.keyboard.g', main);"),
                plan.entryAfter());
        assertTrue(plan.entryAfter().contains("neo.input.bindKey('onr_2', 'key.keyboard.h', onR);"),
                plan.entryAfter());
        assertFalse(plan.entryAfter().contains("registerKeybind("));
        assertFalse(plan.entryAfter().contains("registerKeyPress("));
        // Each rewrite is reported with its line.
        assertTrue(plan.notes().stream().anyMatch(note ->
                note.equals("registerKeybind on line 4 is now bindKey('onr', ...)")), String.join("; ", plan.notes()));
        assertTrue(plan.notes().stream().anyMatch(note ->
                note.equals("registerKeyPress on line 5 is now bindKey('toggle', ...)")), String.join("; ", plan.notes()));
        // A keypress package without a manifest key writes no `main` binding.
        assertFalse(plan.entryAfter().contains("bindKey('main',"), plan.entryAfter());
    }

    @Test
    void anUnnamedHandlerFallsBackToTheLineNumber() {
        LegacyPackage legacy = keypress("config:\n  keypress: {}\n");
        // A handler that is a plain arrow function in a variable with an unusable name.
        Plan plan = plan(legacy, """
                const $ = () => {};
                neo.input.registerKeybind('key.keyboard.r', $);
                export function startup() {}
                """, NO_VANILLA, Map.of());
        // `$` slugs to an underscore-only name, which is usable as is.
        assertTrue(plan.applicable());
        assertTrue(plan.entryAfter().contains("neo.input.bindKey('_', 'key.keyboard.r', $);"), plan.entryAfter());
    }

    @Test
    void theEffectiveKeyPrefersTheVanillaValueThenTheOverrideThenTheManifest() {
        LegacyPackage legacy = keypress("config:\n  keypress:\n    key_code: key.keyboard.x\n");
        String entry = "export function startup() {}\n";

        // The vanilla controls menu holds the player's key: it wins over everything.
        Plan vanilla = plan(legacy, entry, name -> name.equals("neomacros.script.tuanzi.sample")
                ? "key.keyboard.v" : null, Map.of("tuanzi.sample", "key.keyboard.o"));
        assertTrue(vanilla.entryAfter().contains("bindKey('main', 'key.keyboard.v', startup"), vanilla.entryAfter());
        assertTrue(vanilla.notes().stream().noneMatch(note -> note.contains("could not be read")), String.join("; ", vanilla.notes()));

        // Nothing to read in vanilla: the pre-0.9 override is the default, with a note.
        Plan override = plan(legacy, entry, NO_VANILLA, Map.of("tuanzi.sample", "key.keyboard.o"));
        assertTrue(override.entryAfter().contains("bindKey('main', 'key.keyboard.o', startup"), override.entryAfter());
        assertTrue(override.notes().stream().anyMatch(note -> note.contains("core.keybinds override was written")),
                String.join("; ", override.notes()));

        // Neither: the manifest key, with a note.
        Plan manifest = plan(legacy, entry, NO_VANILLA, Map.of());
        assertTrue(manifest.entryAfter().contains("bindKey('main', 'key.keyboard.x', startup"), manifest.entryAfter());
        assertTrue(manifest.notes().stream().anyMatch(note -> note.contains("old manifest key is the default")),
                String.join("; ", manifest.notes()));

        // An unbound vanilla mapping (the "unknown" key) counts as unread.
        Plan unknown = plan(legacy, entry, name -> "key.keyboard.unknown", Map.of());
        assertTrue(unknown.entryAfter().contains("bindKey('main', 'key.keyboard.x', startup"), unknown.entryAfter());
    }

    @Test
    void aKeypressPackageWithoutAKeyGetsNoBindLineAndANote() {
        Plan plan = plan(keypress("config:\n  keypress:\n    on: keyup\n"), "export function startup() {}\n",
                NO_VANILLA, Map.of());
        assertTrue(plan.applicable());
        assertFalse(plan.entryAfter().contains("bindKey('main'"), plan.entryAfter());
        assertTrue(plan.notes().stream().anyMatch(note -> note.startsWith("the old manifest declared no key")),
                String.join("; ", plan.notes()));
    }

    @Test
    void aMigratedKeypressPackageIsToldAboutItsControlsEntry() {
        Plan plan = plan(keypress("config:\n  keypress:\n    key_code: key.keyboard.x\n"),
                "export function startup() {}\n", NO_VANILLA, Map.of());
        assertTrue(plan.notes().stream().anyMatch(note ->
                note.endsWith("the vanilla controls entry is neomacros.key.tuanzi.sample.main")), String.join("; ", plan.notes()));
    }

    @Test
    void aSwitchedOffPackageIsReportedAndStaysOff() {
        Plan plan = plan(legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                config:
                  service:
                    autostart: false
                """, "neomacro.yml"), "export function startup() {}\n", NO_VANILLA, Map.of());
        assertTrue(plan.deactivateAfter());
        assertTrue(plan.notes().stream().anyMatch(note -> note.contains("stays off after the migration")),
                String.join("; ", plan.notes()));
        // autostart: true (or absent) is no switch-off.
        assertFalse(plan(legacy("""
                package_id: "tuanzi.sample"
                name: "sample"
                version: "1.0.0"
                author: "tuanzi"
                config:
                  service:
                    autostart: true
                """, "neomacro.yml"), "export function startup() {}\n", NO_VANILLA, Map.of()).deactivateAfter());
    }

    // ---- cannot be migrated -------------------------------------------------

    @Test
    void aMissingStartupCannotBeMigrated() {
        for (String entry : List.of("// nothing\n", "module.exports.startup = () => {};\n",
                "neo.chat.log('startup');\n")) {
            Plan plan = plan(keypress("config:\n  keypress: {}\n"), entry, NO_VANILLA, Map.of());
            assertFalse(plan.applicable(), entry);
            assertEquals(LegacyMigrator.STARTUP_NOT_FOUND, plan.reason());
            // The plan says why and shows the files unchanged.
            assertEquals(entry, plan.entryAfter());
            assertNull(plan.reason() == null ? "x" : null);
        }
    }

    @Test
    void anAmbiguousStartupCannotBeMigrated() {
        Plan plan = plan(keypress("config:\n  keypress: {}\n"), """
                export function startup() {}
                if (false) {
                  export const startup = () => {};
                }
                """, NO_VANILLA, Map.of());
        assertFalse(plan.applicable());
        assertEquals(LegacyMigrator.STARTUP_AMBIGUOUS, plan.reason());
    }

    @Test
    void aRegisterCallWithNestedArgumentsCannotBeMigrated() {
        // The key is a call: a rewrite by pattern is not safe, so nothing is touched.
        Plan call = plan(keypress("config:\n  keypress: {}\n"), """
                export function startup() {}
                neo.input.registerKeybind(keyName('r'), onR);
                """, NO_VANILLA, Map.of());
        assertFalse(call.applicable());
        assertEquals(LegacyMigrator.REGISTER_UNSUPPORTED, call.reason());
        assertEquals(1, call.notes().size(), String.join("; ", call.notes()));
        assertTrue(call.notes().get(0).startsWith("line 2: the arguments of registerKeybind"), String.join("; ", call.notes()));
        assertTrue(call.notes().get(0).endsWith("rewrite it as neo.input.bindKey('<name>', key, handler) by hand"));

        // Extra arguments and inline functions are not a key and a named handler either.
        for (String line : List.of(
                "neo.input.registerKeybind('key.keyboard.r', onR, { on: 'keydown' });",
                "neo.input.registerKeybind('key.keyboard.r', () => {});",
                "neo.input.registerKeybind('key.keyboard.r', obj.onR);")) {
            Plan plan = plan(keypress("config:\n  keypress: {}\n"),
                    "export function startup() {}\n" + line + "\n", NO_VANILLA, Map.of());
            assertFalse(plan.applicable(), line);
            assertEquals(LegacyMigrator.REGISTER_UNSUPPORTED, plan.reason(), line);
        }
    }

    @Test
    void anUnreadableManifestCannotBeMigrated() {
        // Such a package normally lands in the error list; the migrator still refuses it.
        MacroManifest broken = new MacroManifest("Not A Slug", "sample", "1.0.0", "tuanzi",
                "", "", "", "", "", Map.of(), null, Map.of(), Map.of(),
                MacroManifest.Engines.EMPTY, List.of(), List.of());
        LegacyPackage legacy = new LegacyPackage(java.nio.file.Path.of("neomacro.yml"), "…", broken,
                new LegacyManifestParser.LegacyFacts(LegacyManifestParser.Kind.SERVICES, "keypress", "",
                        List.of(), List.of(), null, ScriptMeta.Lifecycle.ALWAYS));
        Plan plan = plan(legacy, "export function startup() {}\n", NO_VANILLA, Map.of());
        assertFalse(plan.applicable());
        assertEquals(LegacyMigrator.MANIFEST_UNREADABLE, plan.reason());
    }

    // ---- what the rewrite must not touch --------------------------------------

    @Test
    void commentsAndStringsAreNotDeclarations() {
        LegacyPackage legacy = keypress("config:\n  keypress:\n    key_code: key.keyboard.x\n");
        String entry = """
                // the old entry had `export function startup() {}` on one line
                const doc = "export function startup(ev) {}";
                /* export function dispose() {} */
                export function startup() {
                  neo.chat.log('export function dispose() {}');
                }
                """;
        Plan plan = plan(legacy, entry, NO_VANILLA, Map.of());

        assertTrue(plan.applicable(), String.join("; ", plan.notes()));
        // Exactly one declaration was found and rewritten; the rest is verbatim.
        long exports = plan.entryAfter().lines()
                .filter(line -> line.contains("export function")).count();
        // The comment line, the string, the block comment, and the log line keep theirs.
        assertEquals(4, exports, plan.entryAfter());
        assertTrue(plan.entryAfter().contains("function startup() {\n  neo.chat.log('export function dispose() {}');"),
                plan.entryAfter());
        assertTrue(plan.entryAfter().contains("bindKey('main', 'key.keyboard.x', startup"), plan.entryAfter());
        assertFalse(plan.entryAfter().contains("onUnload"), plan.entryAfter());
    }

    @Test
    void anOldJsonManifestMigratesToo() {
        // The old runtime also accepted neomacro.json with the behavior fields.
        LegacyPackage legacy = legacy("""
                {
                  "package_id": "tuanzi.sample",
                  "name": "sample",
                  "version": "1.0.0",
                  "author": "tuanzi",
                  "category": "event",
                  "config": { "event": { "on": ["tick"] } }
                }
                """, "neomacro.json");
        Plan plan = plan(legacy, "export function startup() {}\n", NO_VANILLA, Map.of());
        assertEquals("neomacro.json", plan.manifestFileName());
        assertNotNull(plan.manifestAfter());
        assertTrue(plan.entryAfter().contains("neo.events.on('tick', startup);"), plan.entryAfter());
    }

    @Test
    void aPlanThatCannotBeAppliedStillDescribesThePackage() {
        Plan plan = plan(keypress("config:\n  keypress:\n    key_code: key.keyboard.x\n"),
                "// no startup\n", NO_VANILLA, Map.of());
        assertEquals("tuanzi.sample", plan.packageId());
        assertEquals("1.2.3", plan.version());
        assertEquals(ScriptMeta.Lifecycle.WORLD, plan.lifecycle());
        assertEquals("index.js", plan.entryFile());
        assertEquals("// no startup\n", plan.entryBefore());
        // The manifest it would have written is still shown, for the diff preview.
        assertNotNull(plan.manifestAfter());
    }
}
