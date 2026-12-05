package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slug derivation, legacy YAML/JSON migration, collision rejection, and strict folder matching. */
class PackageIdMigratorTest {

    @Test
    void slugNormalizesCasePunctuationAndKeepsDigits() {
        assertEquals("hello_key", PackageIdMigrator.slug("hello-key"));
        assertEquals("fish4gold", PackageIdMigrator.slug("Fish4Gold"));
        assertEquals("your_name", PackageIdMigrator.slug("  Your---Name!!  "));
        assertEquals("neomacros", PackageIdMigrator.slug("NeoMacros"));
        assertEquals("macro", PackageIdMigrator.slug("___---"));
        assertEquals("macro", PackageIdMigrator.slug(""));
        assertEquals("macro", PackageIdMigrator.slug(null));
        assertEquals(64, PackageIdMigrator.slug("a".repeat(80)).length());
    }

    @Test
    void migratesLegacyYamlPreservingCommentsAndUnknownFields(@TempDir Path root) throws Exception {
        Path legacy = root.resolve("keypress").resolve("hello-key");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("neomacro.yml"), """
                # Top comment must survive
                name: hello-key # inline comment
                version: 2.0.0
                author: NeoMacros
                customFlag: keep-me
                config:
                  keypress:
                    on: keypress
                    key_code: key.keyboard.j
                """);
        Files.writeString(legacy.resolve("index.js"), "export function startup() {}\n");

        List<String> events = new ArrayList<>();
        var result = PackageIdMigrator.migrateIfNeeded(legacy, m -> { },
                (oldName, newName, pkgId, oldDir, newDir) ->
                        events.add(oldName + "->" + newName + ":" + pkgId));

        assertTrue(result.migrated());
        assertEquals("neomacros.hello_key", result.packageId());
        assertEquals("hello-key", result.oldName());
        assertEquals("hello_key", result.newName());
        assertEquals(List.of("hello-key->hello_key:neomacros.hello_key"), events);

        Path migrated = root.resolve("keypress").resolve("neomacros.hello_key");
        assertTrue(Files.isDirectory(migrated));
        assertFalse(Files.exists(legacy));

        String text = Files.readString(migrated.resolve("neomacro.yml"));
        assertTrue(text.contains("# Top comment must survive"), text);
        assertTrue(text.contains("# inline comment"), text);
        assertTrue(text.contains("customFlag: keep-me"), text);
        assertTrue(text.contains("package_id: \"neomacros.hello_key\""), text);

        // The YAML manifest is a legacy one afterwards: the key migration
        // only adds the identity, the package model is the migrator's business.
        var old = ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.read(migrated);
        MacroManifest parsed = old.identity();
        assertEquals("neomacros.hello_key", parsed.packageId());
        assertEquals("hello_key", parsed.name());
        assertEquals("neomacros", parsed.author());
        assertEquals("key.keyboard.j", old.facts().key());

        // Idempotent second pass does nothing
        var second = PackageIdMigrator.migrateIfNeeded(migrated, m -> { }, null);
        assertFalse(second.migrated());
    }

    @Test
    void migratesLegacyJsonManifest(@TempDir Path root) throws Exception {
        Path legacy = root.resolve("services").resolve("my-svc");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("neomacro.json"),
                "{\"name\": \"My-Svc2\", \"version\": \"1.0.0\", \"author\": \"Alice Dev\", \"license\": \"MIT\"}");
        Files.writeString(legacy.resolve("index.js"), "export function startup() {}\n");

        var result = PackageIdMigrator.migrateIfNeeded(legacy, m -> { }, null);
        assertTrue(result.migrated());
        assertEquals("alice_dev.my_svc2", result.packageId());

        Path migrated = root.resolve("services").resolve("alice_dev.my_svc2");
        MacroManifest parsed = ManifestParser.parseText(
                Files.readString(migrated.resolve("neomacro.json")), "neomacro.json", m -> { });
        assertEquals("alice_dev.my_svc2", parsed.packageId());
        assertEquals("my_svc2", parsed.name());
        assertEquals("alice_dev", parsed.author());
        assertEquals("MIT", parsed.license());
    }

    @Test
    void legacyMigrationRejectsTargetFolderCollisionWithoutClobbering(@TempDir Path root) throws Exception {
        Path existing = root.resolve("services").resolve("alice.demo");
        Files.createDirectories(existing);
        Files.writeString(existing.resolve("neomacro.yml"),
                "package_id: alice.demo\nname: demo\nversion: 2.0.0\nauthor: alice\n");
        Files.writeString(existing.resolve("index.js"), "export function startup() {}\n");

        Path legacy = root.resolve("services").resolve("old-demo");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("neomacro.yml"),
                "name: Demo\nversion: 1.0.0\nauthor: Alice\n");
        Files.writeString(legacy.resolve("index.js"), "export function startup() {}\n");

        ManifestParseException e = assertThrows(ManifestParseException.class,
                () -> PackageIdMigrator.migrateIfNeeded(legacy, m -> { }, null));
        assertTrue(e.getMessage().contains("already exists"), e.getMessage());
        // Original existing folder is untouched
        assertEquals("2.0.0",
                ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.read(existing)
                        .identity().version());
    }

    @Test
    void newFormatFolderMismatchIsRejectedNotAutoRenamed(@TempDir Path root) throws Exception {
        Path wrongDir = root.resolve("wrong_folder");
        Files.createDirectories(wrongDir);
        Files.writeString(wrongDir.resolve("neomacro.yml"),
                "package_id: alice.right_name\nname: right_name\nversion: 1.0.0\nauthor: alice\n");
        Files.writeString(wrongDir.resolve("index.js"), "export function startup() {}\n");

        var pool = new ScriptThreadPool(1);
        var rt = new ScriptRuntime(null, null, new EventCatalog(),
                new EventBus(new EventCatalog(), Runnable::run), pool, 500);
        try (var manager = new ModuleManager(rt, new BindingRegistry("26.3"),
                PermissionView.ALLOW_ALL, root, m -> { })) {
            List<ScriptEntry> entries = manager.discover();
            assertTrue(entries.isEmpty());
            assertEquals(1, manager.errors().size());
            assertTrue(manager.errors().get(0).message().contains("does not match package_id"),
                    manager.errors().get(0).message());
            assertTrue(Files.isDirectory(wrongDir), "new-format mismatched folder must not be auto-renamed");
        } finally {
            pool.close();
        }
    }
}
