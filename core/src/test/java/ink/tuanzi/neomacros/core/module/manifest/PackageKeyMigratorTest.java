package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Legacy bare-name keys follow the package id: the enable intent, the key
 * override, and the storage file move on the package's first discovery, an
 * entry already present under the package id wins, and nothing happens once
 * every key is a package id.
 */
class PackageKeyMigratorTest {

    @TempDir
    Path storageDir;

    private final CoreOptions options = new CoreOptions();
    private final List<String> warnings = new ArrayList<>();

    @BeforeEach
    void storageOfLegacyPackage() throws Exception {
        Files.writeString(storageDir.resolve("foo.json"), "{\"n\": 7}\n");
    }

    private PackageKeyMigrator migrator() {
        return new PackageKeyMigrator(options, storageDir, warnings::add);
    }

    @Test
    void movesLegacyKeysOntoThePackageId() throws Exception {
        options.autoload = Map.of("foo", false);
        options.keybinds = Map.of("foo", "key.keyboard.j");

        PackageKeyMigrator.Result result = migrator().move("foo", "tuanzi.foo");

        assertEquals(new PackageKeyMigrator.Result(true, true, true), result);
        assertTrue(result.configChanged());
        // The player's enable choice and rebound key survive the upgrade.
        assertEquals(Map.of("tuanzi.foo", false), options.autoload);
        assertEquals(Map.of("tuanzi.foo", "key.keyboard.j"), options.keybinds);
        // So does the stored data, byte for byte.
        assertEquals("{\"n\": 7}\n", Files.readString(storageDir.resolve("tuanzi.foo.json")));
        assertFalse(Files.exists(storageDir.resolve("foo.json")));
        assertTrue(warnings.isEmpty(), "warnings were: " + warnings);
    }

    @Test
    void entryUnderThePackageIdWinsOverAStaleLegacyCopy() throws Exception {
        options.autoload = new LinkedHashMap<>(Map.of("foo", false, "tuanzi.foo", true));
        options.keybinds = new LinkedHashMap<>(Map.of("foo", "key.keyboard.j", "tuanzi.foo", ""));
        Files.writeString(storageDir.resolve("tuanzi.foo.json"), "{\"n\": 9}\n");

        PackageKeyMigrator.Result result = migrator().move("foo", "tuanzi.foo");

        assertEquals(new PackageKeyMigrator.Result(true, true, false), result);
        assertEquals(Map.of("tuanzi.foo", true), options.autoload);
        assertEquals(Map.of("tuanzi.foo", ""), options.keybinds, "an explicit unbind is kept");
        assertEquals("{\"n\": 9}\n", Files.readString(storageDir.resolve("tuanzi.foo.json")));
        assertTrue(Files.isRegularFile(storageDir.resolve("foo.json")),
                "a leftover legacy file is never deleted");
    }

    @Test
    void nothingMovesWithoutALegacyKey() throws Exception {
        Files.delete(storageDir.resolve("foo.json"));
        Files.writeString(storageDir.resolve("orphan.json"), "{}\n");
        Map<String, Boolean> autoload = Map.of("tuanzi.foo", true, "other.bar", false);
        options.autoload = autoload;

        PackageKeyMigrator.Result result = migrator().move("foo", "tuanzi.foo");

        assertEquals(PackageKeyMigrator.NOTHING, result);
        assertFalse(result.changed());
        // No legacy key and no legacy file: the tables are not even replaced.
        assertSame(autoload, options.autoload);
        // A file no discovered package claims is never touched.
        assertEquals("{}\n", Files.readString(storageDir.resolve("orphan.json")));
    }

    @Test
    void equalKeysAndBlankKeysAreIgnored() {
        options.autoload = Map.of("tuanzi.foo", false);

        assertEquals(PackageKeyMigrator.NOTHING, migrator().move("tuanzi.foo", "tuanzi.foo"));
        assertEquals(PackageKeyMigrator.NOTHING, migrator().move("", "tuanzi.foo"));
        assertEquals(PackageKeyMigrator.NOTHING, migrator().move(null, "tuanzi.foo"));
        assertEquals(Map.of("tuanzi.foo", false), options.autoload);
        assertTrue(Files.isRegularFile(storageDir.resolve("foo.json")));
    }

    @Test
    void twoAuthorsSharingABareNameDoNotBothInheritTheLegacyState() {
        // Only one package could carry the bare name before the upgrade; the
        // first discovery claims the legacy key and the second finds nothing.
        options.autoload = Map.of("utils", false);
        PackageKeyMigrator migrator = migrator();

        assertTrue(migrator.move("utils", "alice.utils").configChanged());
        assertEquals(PackageKeyMigrator.NOTHING, migrator.move("utils", "bob.utils"));
        assertEquals(Map.of("alice.utils", false), options.autoload);
    }

    @Test
    void missingTablesAreTolerated() {
        options.autoload = null;
        options.keybinds = null;

        PackageKeyMigrator.Result result = migrator().move("foo", "tuanzi.foo");

        assertEquals(new PackageKeyMigrator.Result(false, false, true), result);
        assertFalse(result.configChanged());
    }

    @Test
    void discoveryMovesEachPackageOncePerSession() {
        options.autoload = new LinkedHashMap<>(Map.of("foo", false, "bar", true));
        PackageKeyMigrator migrator = migrator();
        List<ScriptEntry> entries = List.of(entry("tuanzi.foo", "foo"), entry("tuanzi.baz", "baz"));

        assertTrue(migrator.onDiscovered(entries), "the first discovery moved config keys");
        assertEquals(Map.of("tuanzi.foo", false, "bar", true), options.autoload);

        // A later scan that plants a legacy key again is not re-processed for
        // an already visited package (the move is once per session).
        options.autoload = new LinkedHashMap<>(Map.of("tuanzi.foo", true, "foo", false));
        assertFalse(migrator.onDiscovered(entries));
        assertEquals(Map.of("tuanzi.foo", true, "foo", false), options.autoload);
    }

    @Test
    void folderMigrationCoversTheRawAndTheSluggedName() throws Exception {
        // A legacy folder with name "my script!" may have left its state under
        // the raw name (its file is the sanitized "my_script_.json") and/or
        // under the slug the folder migration derives. The two differ by more
        // than case, so the fixture also holds on case-insensitive filesystems.
        Files.writeString(storageDir.resolve("my_script_.json"), "{\"raw\": 1}\n");
        Files.writeString(storageDir.resolve("my_script.json"), "{\"slug\": 1}\n");
        options.autoload = new LinkedHashMap<>(Map.of("my script!", false));
        options.keybinds = new LinkedHashMap<>(Map.of("my_script", "key.keyboard.k"));

        boolean configChanged = migrator().onFolderMigrated(
                "my script!", "my_script", "tuanzi.my_script");

        assertTrue(configChanged);
        assertEquals(Map.of("tuanzi.my_script", false), options.autoload);
        assertEquals(Map.of("tuanzi.my_script", "key.keyboard.k"), options.keybinds);
        // The raw-name file moves first; the slugged one is a leftover of the
        // same package and is kept (its target already exists).
        assertEquals("{\"raw\": 1}\n", Files.readString(storageDir.resolve("tuanzi.my_script.json")));
        assertTrue(Files.isRegularFile(storageDir.resolve("my_script.json")));
    }

    /** One valid entry: {@code <author>.<name>} with the bare name {@code name}. */
    private static ScriptEntry entry(String packageId, String name) {
        String author = packageId.substring(0, packageId.indexOf('.'));
        MacroManifest manifest = MacroManifest.from(new LinkedHashMap<>(Map.of(
                "package_id", packageId, "name", name, "version", "1.0.0", "author", author)),
                packageId + "/neomacro.yml", m -> { });
        return new ScriptEntry(ScriptCategory.SERVICES, Path.of(packageId), manifest,
                Path.of(packageId, "index.js"));
    }
}
