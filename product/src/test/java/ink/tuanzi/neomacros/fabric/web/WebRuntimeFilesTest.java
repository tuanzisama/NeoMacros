package ink.tuanzi.neomacros.fabric.web;

import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.config.ConfigManager;
import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;
import ink.tuanzi.neomacros.fabric.web.auth.Nm1Verifier;
import ink.tuanzi.neomacros.fabric.web.http.ApiError;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import ink.tuanzi.neomacros.fabric.web.sse.SseHub;
import ink.tuanzi.neomacros.core.module.legacy.LegacyMigrator;
import ink.tuanzi.neomacros.fabric.web.v1.FilesResponse;
import ink.tuanzi.neomacros.fabric.web.v1.MacroCompat;
import ink.tuanzi.neomacros.fabric.web.v1.MacroLifecycle;
import ink.tuanzi.neomacros.fabric.web.v1.MacroView;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The file editor API over a real macros root: the sandbox gates (the
 * traversal, drive, UNC, ADS, and symlink matrix), ETag concurrency, the
 * write whitelist, scaffold creation, deletion cleanup, and the SSE
 * announcements. The module manager runs with a disabled autoload filter
 * over a null runtime: discovery and watch scans never reach the engine,
 * so no game context is needed.
 */
class WebRuntimeFilesTest {

    @TempDir
    Path temp;

    private Path root;
    private ModuleManager modules;
    private CoreOptions options;
    private ConfigManager config;
    private PanelEvents events;
    private ByteArrayOutputStream frames;

    @BeforeEach
    void setUp() throws IOException {
        root = temp.resolve("macros");
        Files.createDirectories(root);
        modules = new ModuleManager(null, new BindingRegistry("26.3"),
                PermissionView.ALLOW_ALL, root, message -> { });
        modules.withAutoloadFilter(name -> false);
        events = new PanelEvents();
        SseHub hub = new SseHub(System::currentTimeMillis);
        frames = new ByteArrayOutputStream();
        hub.open(frames, "test");
        events.attach(hub);
        options = new CoreOptions();
        config = new ConfigManager(temp.resolve("config.json"), message -> { });
        config.register(options);
        config.load();
    }

    private WebRuntime backend() {
        WebRuntime runtime = new WebRuntime(
                modules, options, config, root, null, events, "0.0.0-test", "26.3",
                new ink.tuanzi.neomacros.core.task.TaskRegistry());
        modules.onFolderChange(runtime::folderChanged);
        return runtime;
    }

    /** A backend whose vanilla key lookup (the migration's first key source) answers through {@code vanillaKey}. */
    private WebRuntime backendWith(java.util.function.Function<String, String> vanillaKey) {
        WebRuntime runtime = new WebRuntime(modules, options, config, root, null, events, "0.0.0-test",
                "26.3", new ink.tuanzi.neomacros.core.task.TaskRegistry(),
                ink.tuanzi.neomacros.core.api.KeybindRegistryStore.inMemory(), vanillaKey,
                temp.resolve("migration-backup"));
        modules.onFolderChange(runtime::folderChanged);
        return runtime;
    }

    /** The entry source of a fixture package that registers nothing. */
    private static final String IDLE_ENTRY = "// initial\n";

    /** Writes one current package folder ({@code tester.<name>}). */
    private static void writeMacro(Path root, String name) throws IOException {
        writeMacro(root, name, "tester");
    }

    /** Writes one current package folder ({@code <author>.<name>}) with a strict JSON manifest. */
    private static void writeMacro(Path root, String name, String author) throws IOException {
        writeMacro(root, name, author, IDLE_ENTRY);
    }

    private static void writeMacro(Path root, String name, String author, String entry)
            throws IOException {
        String pkgId = author + "." + name;
        Path folder = root.resolve(pkgId);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.json"), manifest(pkgId, name, author));
        Files.writeString(folder.resolve("index.js"), entry);
    }

    private static String manifest(String pkgId, String name, String author) {
        return "{\n  \"package_id\": \"" + pkgId + "\",\n  \"name\": \"" + name
                + "\",\n  \"version\": \"1.0.0\",\n  \"author\": \"" + author + "\"\n}\n";
    }

    /**
     * Writes one package that predates the package model: a {@code neomacro.yml}
     * declaring its type and config block, beside the given entry source.
     */
    private static void writeLegacyMacro(Path root, String name, String author, String category,
                                         String config, String entry) throws IOException {
        String pkgId = author + "." + name;
        Path folder = root.resolve(pkgId);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.yml"),
                "package_id: \"" + pkgId + "\"\nname: \"" + name + "\"\nversion: \"1.0.0\"\nauthor: \""
                        + author + "\"\ncategory: \"" + category + "\"\n" + config);
        Files.writeString(folder.resolve("index.js"), entry);
    }

    /** Asserts the call fails with the given ApiError status. */
    private static ApiError expect(int status, Runnable call) {
        try {
            call.run();
        } catch (ApiError error) {
            assertEquals(status, error.status());
            return error;
        }
        throw new AssertionError("expected ApiError " + status);
    }

    // ---- sandbox ------------------------------------------------------------

    @Test
    void theTraversalMatrixIsRejectedBeforeTouchingDisk() throws IOException {
        Files.writeString(temp.resolve("web-devices.json"), "device credentials");
        WebRuntime backend = backend();
        String[] matrix = {
                "../escape.js",                      // parent escape
                "a/../../escape.js",                 // chained parent escape
                "/etc/passwd",                       // absolute (empty first segment)
                "C:/Windows/win.ini",                // drive letter
                "\\\\server\\share\\secret.js",      // UNC
                "..\\..\\escape.js",                 // backslash traversal
                "index.js:$DATA",                    // alternate data stream
                "index.js.",                         // trailing dot (Windows trimming)
                "index.js ",                         // trailing space
                "a\u0000.js",                        // NUL byte
                "../web-devices.json"                // the sibling credential file
        };
        for (String path : matrix) {
            expect(403, () -> backend.readFile(path));
            expect(403, () -> backend.writeFile(path, "x".getBytes(StandardCharsets.UTF_8), null));
            expect(403, () -> backend.deleteFile(path));
            expect(403, () -> backend.makeDirectory(path));
            expect(403, () -> backend.moveFile(path, "auto-welcome/x.js"));
            expect(403, () -> backend.moveFile("auto-welcome/index.js", path));
        }
        assertFalse(Files.exists(temp.resolve("escape.js")));
        assertFalse(Files.exists(root.resolve("escape.js")));
    }

    @Test
    void aSymlinkInsideTheMacrosRootCannotReadOutward() throws IOException {
        Path outside = temp.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret");
        writeMacro(root, "auto_welcome");
        Path link = root.resolve("tester.auto_welcome").resolve("link.js");
        boolean created = false;
        try {
            Files.createSymbolicLink(link, outside.resolve("secret.txt"));
            Files.createSymbolicLink(
                    root.resolve("tester.auto_welcome").resolve("linkdir"),
                    outside);
            created = true;
        } catch (IOException | UnsupportedOperationException e) {
            // no symlink privilege on this host; the gate is untestable here
        }
        Assumptions.assumeTrue(created, "symbolic links are unavailable");
        WebRuntime backend = backend();
        expect(403, () -> backend.readFile("tester.auto_welcome/link.js"));
        expect(403, () -> backend.writeFile("tester.auto_welcome/link.js",
                "x".getBytes(StandardCharsets.UTF_8), null));
        expect(403, () -> backend.deleteFile("tester.auto_welcome/link.js"));
        FilesResponse listed = backend.listFiles("tester.auto_welcome");
        assertTrue(listed.files().stream().noneMatch(file -> file.contains("link")),
                "an outward symlink must not be listed");
        assertTrue(listed.dirs().stream().noneMatch(dir -> dir.contains("link")),
                "an outward symlink directory must not be listed");
        assertEquals("secret", Files.readString(outside.resolve("secret.txt")));
    }

    // ---- read ----------------------------------------------------------------

    @Test
    void readsServeContentEtagAnd404() throws IOException {
        writeMacro(root, "auto_welcome");
        byte[] content = "chat.log('hello');".getBytes(StandardCharsets.UTF_8);
        Files.write(root.resolve("tester.auto_welcome/index.js"), content);
        WebRuntime backend = backend();
        FileContent file = backend.readFile("tester.auto_welcome/index.js");
        assertEquals("chat.log('hello');",
                new String(file.bytes(), StandardCharsets.UTF_8));
        assertEquals(Nm1Verifier.bodyHash(content), file.etag());
        expect(404, () -> backend.readFile("tester.auto_welcome/missing.js"));
        expect(404, () -> backend.readFile("tester.auto_welcome"));
    }

    @Test
    void oversizedReadsAreRefused() throws IOException {
        WebRuntime backend = backend();
        Path big = root.resolve("huge.txt");
        Files.write(big, new byte[4 * 1024 * 1024 + 1]);
        expect(413, () -> backend.readFile("huge.txt"));
    }

    // ---- listing --------------------------------------------------------------

    @Test
    void listingServesFolderRelativePosixPathsManifestFirst() throws IOException {
        writeMacro(root, "auto_welcome");
        Path folder = root.resolve("tester.auto_welcome");
        Files.createDirectories(folder.resolve("lib/nested"));
        Files.createDirectories(folder.resolve("zz-empty"));
        Files.writeString(folder.resolve("lib/util.mjs"), "export {};\n");
        Files.writeString(folder.resolve("lib/nested/deep.js"), "// deep\n");
        Files.writeString(folder.resolve("zebra.txt"), "z\n");
        Files.writeString(folder.resolve("alpha.md"), "# a\n");
        WebRuntime backend = backend();
        FilesResponse files = backend.listFiles("tester.auto_welcome");
        assertEquals(List.of("neomacro.json", "alpha.md", "index.js",
                "lib/nested/deep.js", "lib/util.mjs", "zebra.txt"), files.files());
        // Empty directories are listed too (the panel's mkdir needs them).
        assertEquals(List.of("lib", "lib/nested", "zz-empty"), files.dirs());

        // Package id and bare names resolve like every other macro endpoint.
        assertEquals(files.files(), backend.listFiles("tester.auto_welcome").files());
        assertEquals(files.files(), backend.listFiles("auto_welcome").files());
        expect(404, () -> backend.listFiles("unknown"));
    }

    @Test
    void listingAScaffoldServesManifestAndEntryOnly() throws IOException {
        writeMacro(root, "bare");
        WebRuntime backend = backend();
        // Directory entries never appear; just the two scaffold files.
        assertEquals(List.of("neomacro.json", "index.js"),
                backend.listFiles("tester.bare").files());
    }

    // ---- write ---------------------------------------------------------------

    @Test
    void writesRoundTripThroughIfMatch() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        byte[] first = "v1".getBytes(StandardCharsets.UTF_8);
        assertNotNull(backend.writeFile("tester.auto_welcome/index.js", first, null));
        String etag = backend.readFile("tester.auto_welcome/index.js").etag();

        // A matching If-Match (even quoted) overwrites.
        assertNullError(backend.writeFile("tester.auto_welcome/index.js",
                "v2".getBytes(StandardCharsets.UTF_8), "\"" + etag + "\""));
        assertEquals("v2", Files.readString(root.resolve("tester.auto_welcome/index.js")));

        // The stale etag conflicts and carries the current text.
        FileWriteResult conflict = backend.writeFile("tester.auto_welcome/index.js",
                "v3".getBytes(StandardCharsets.UTF_8), etag);
        assertTrue(conflict.conflict());
        assertEquals("v2", conflict.conflictContent());
        assertEquals(Nm1Verifier.bodyHash("v2".getBytes(StandardCharsets.UTF_8)),
                conflict.currentEtag());
        assertEquals("v2", Files.readString(root.resolve("tester.auto_welcome/index.js")));

        // An If-Match against a missing file conflicts with empty content.
        FileWriteResult missing = backend.writeFile("tester.auto_welcome/new.js",
                "x".getBytes(StandardCharsets.UTF_8), "stale");
        assertTrue(missing.conflict());
        assertEquals("", missing.conflictContent());

        // No If-Match creates the file (with parent directories).
        assertNullError(backend.writeFile("tester.auto_welcome/deep/nested/notes.md",
                "notes".getBytes(StandardCharsets.UTF_8), null));
        assertEquals("notes",
                Files.readString(root.resolve("tester.auto_welcome/deep/nested/notes.md")));
    }

    @Test
    void writesOutsideTheTextWhitelistAreRefused() throws IOException {
        WebRuntime backend = backend();
        expect(422, () -> backend.writeFile("evil.exe",
                "x".getBytes(StandardCharsets.UTF_8), null));
        expect(422, () -> backend.writeFile("Makefile",
                "x".getBytes(StandardCharsets.UTF_8), null));
        // Upper-case extensions pass the (case-insensitive) whitelist.
        assertNullError(backend.writeFile("UPPER.TXT",
                "x".getBytes(StandardCharsets.UTF_8), null));
        assertFalse(Files.exists(root.resolve("evil.exe")));
    }

    @Test
    void webWritesAnnounceThemselvesAsWebNotDisk() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        assertNullError(backend.writeFile("tester.auto_welcome/index.js",
                "v2".getBytes(StandardCharsets.UTF_8), null));
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("event: file:changed"), announced);
        assertTrue(announced.contains("\"path\":\"tester.auto_welcome/index.js\",\"by\":\"web\""),
                announced);
        assertTrue(announced.contains("event: macro:state"), announced);
        assertFalse(announced.contains("\"by\":\"disk\""), announced);
    }

    @Test
    void diskChangesAreAnnouncedAsDisk() throws IOException {
        writeMacro(root, "auto_welcome");
        backend();
        modules.checkForChanges();
        frames.reset();
        Path file = root.resolve("tester.auto_welcome/index.js");
        Files.writeString(file, "// changed outside");
        // Same-millisecond writes would compare equal; move the stamp.
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(60)));
        modules.checkForChanges();
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("\"by\":\"disk\""), announced);
        assertTrue(announced.contains("\"path\":\"tester.auto_welcome/index.js\""), announced);
        // The structural signal rides along so the panel re-syncs its trees.
        assertTrue(announced.contains("event: macros:changed"), announced);
    }

    @Test
    void anEmptyDirectoryShowsUpInTheWatchAndAnnouncesStructure() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        modules.checkForChanges();
        frames.reset();
        // A freshly created empty folder is fingerprinted too, so its
        // creation (and later deletion) announces the structural change.
        Files.createDirectories(root.resolve("tester.auto_welcome/lib"));
        Files.setLastModifiedTime(root.resolve("tester.auto_welcome/lib"),
                FileTime.from(Instant.now().plusSeconds(60)));
        modules.checkForChanges();
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("event: macros:changed"), announced);
    }

    @Test
    void aVanishedMacroFolderAnnouncesTheStructuralChange() throws IOException {
        writeMacro(root, "doomed");
        backend();
        modules.checkForChanges();
        frames.reset();
        // Deleted outside the panel (even while not loaded): the removal
        // listener announces so the panel drops the ghost entry.
        deleteRecursively(root.resolve("tester.doomed"));
        modules.checkForChanges();
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("event: macros:changed"), announced);
    }

    @Test
    void panelCausedScansDoNotEchoDiskEvents() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        modules.checkForChanges();
        frames.reset();
        // A panel write announces by=web and suppresses the disk echo
        // (including the structural signal) of the follow-up scan.
        backend.writeFile("tester.auto_welcome/index.js",
                "// from panel".getBytes(StandardCharsets.UTF_8), null);
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("\"by\":\"web\""), announced);
        assertFalse(announced.contains("\"by\":\"disk\""), announced);
        assertFalse(announced.contains("event: macros:changed"), announced);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var files = Files.walk(path)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    // ---- tree mutations -------------------------------------------------------

    @Test
    void deleteRemovesSubtreesButProtectsManifestsAndMacroFolders() throws IOException {
        writeMacro(root, "doomed");
        Path folder = root.resolve("tester.doomed");
        Files.createDirectories(folder.resolve("lib/nested"));
        Files.writeString(folder.resolve("lib/old.js"), "// old\n");
        Files.writeString(folder.resolve("lib/nested/deeper.js"), "// deeper\n");
        WebRuntime backend = backend();
        frames.reset();

        backend.deleteFile("tester.doomed/lib");
        assertFalse(Files.exists(folder.resolve("lib")));

        // The manifest, the macro folder itself, and any stray outside macro
        // folders are all protected.
        expect(403, () -> backend.deleteFile("tester.doomed/neomacro.json"));
        expect(403, () -> backend.deleteFile("tester.doomed"));
        Files.createDirectories(root.resolve("stray-dir"));
        expect(403, () -> backend.deleteFile("stray-dir"));
        Files.writeString(root.resolve("stray.txt"), "stray");
        expect(403, () -> backend.deleteFile("stray.txt"));
        expect(404, () -> backend.deleteFile("tester.doomed/missing.js"));

        // The deletion announces itself as a web write, never a disk echo.
        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains("\"path\":\"tester.doomed/lib\",\"by\":\"web\""),
                announced);
        assertFalse(announced.contains("\"by\":\"disk\""), announced);
    }

    @Test
    void moveRenamesFilesAndDirsInsideOneMacroOnly() throws IOException {
        writeMacro(root, "mover");
        writeMacro(root, "other");
        Path folder = root.resolve("tester.mover");
        Files.createDirectories(folder.resolve("lib"));
        Files.writeString(folder.resolve("lib/util.mjs"), "export {};\n");
        WebRuntime backend = backend();
        frames.reset();

        // A file rename passes the whitelist and auto-creates parents.
        backend.moveFile("tester.mover/lib/util.mjs", "tester.mover/deep/renamed.mjs");
        assertTrue(Files.exists(folder.resolve("deep/renamed.mjs")));

        // A directory rename skips the whitelist entirely.
        backend.moveFile("tester.mover/deep", "tester.mover/deep.exe");
        assertTrue(Files.isDirectory(folder.resolve("deep.exe")));

        String announced = frames.toString(StandardCharsets.UTF_8);
        assertTrue(announced.contains(
                "\"path\":\"tester.mover/deep/renamed.mjs\",\"by\":\"web\""), announced);
        assertFalse(announced.contains("\"by\":\"disk\""), announced);

        // Protections: manifests, macro folders, cross-macro, stray targets.
        expect(403, () -> backend.moveFile("tester.mover/neomacro.json", "tester.mover/x.yml"));
        expect(403, () -> backend.moveFile("tester.mover/neomacro.json", "tester.other/x.yml"));
        expect(403, () -> backend.moveFile("tester.mover/index.js", "tester.other/index.js"));
        expect(403, () -> backend.moveFile("tester.mover/index.js", "stray.js"));
        expect(403, () -> backend.moveFile("tester.mover", "tester.mover2"));

        // Missing source, existing target, self-nesting, whitelist, whitespace.
        expect(404, () -> backend.moveFile("tester.mover/missing.js", "tester.mover/x.js"));
        expect(409, () -> backend.moveFile("tester.mover/index.js", "tester.mover/neomacro.json"));
        expect(409, () -> backend.moveFile("tester.mover/index.js", "tester.mover/index.js"));
        expect(422, () -> backend.moveFile("tester.mover/index.js", "tester.mover/evil.exe"));
        expect(422, () -> backend.moveFile("tester.mover/index.js", "tester.mover/bad name.js"));
        expect(422, () -> backend.moveFile("tester.mover/deep.exe", "tester.mover/deep.exe/inner"));
    }

    @Test
    void mkdirCreatesRecursivelyInsideMacrosOnly() throws IOException {
        writeMacro(root, "maker");
        WebRuntime backend = backend();
        backend.makeDirectory("tester.maker/a/b/c");
        assertTrue(Files.isDirectory(root.resolve("tester.maker/a/b/c")));
        assertTrue(backend.listFiles("tester.maker").dirs()
                .containsAll(List.of("a", "a/b", "a/b/c")));

        expect(409, () -> backend.makeDirectory("tester.maker/a"));
        expect(403, () -> backend.makeDirectory("maker-adjacent"));
        expect(403, () -> backend.makeDirectory("event"));
        expect(422, () -> backend.makeDirectory("tester.maker/bad name"));
    }

    // ---- create --------------------------------------------------------------

    @Test
    void createMacroScaffoldsACurrentPackage() throws IOException {
        WebRuntime backend = backend();
        MacroView view = backend.createMacro("tuanzi", "shop_reporter", "Counts shop visits", null);
        assertEquals("tuanzi.shop_reporter", view.id());
        assertEquals("tuanzi.shop_reporter", view.packageId());
        assertEquals("0.0.1", view.version());
        // No lifecycle asked for: the default is world.
        assertEquals(MacroLifecycle.world, view.lifecycle());
        assertEquals(MacroCompat.ok, view.compat());
        Path folder = root.resolve("tuanzi.shop_reporter");
        String manifestText = Files.readString(folder.resolve("neomacro.json"));
        // A strict JSON manifest, and nothing of the old model inside it.
        assertFalse(Files.exists(folder.resolve("neomacro.yml")));
        MacroManifest manifest = ManifestParser.parseText(manifestText, "neomacro.json", message -> { });
        assertEquals("tuanzi.shop_reporter", manifest.packageId());
        assertEquals("shop_reporter", manifest.name());
        assertEquals("0.0.1", manifest.version());
        assertEquals("tuanzi", manifest.author());
        assertEquals("Counts shop visits", manifest.description());
        assertEquals(ink.tuanzi.neomacros.core.module.ScriptMeta.Lifecycle.WORLD,
                manifest.lifecycleOrDefault());
        assertFalse(manifestText.contains("category"));
        assertFalse(manifestText.contains("\"config\""));
        // The entry template carries the lifecycle hooks and no startup.
        String entry = Files.readString(folder.resolve("index.js"));
        assertTrue(entry.contains("export function onLoad()"), entry);
        assertTrue(entry.contains("export function onUnload()"), entry);
        assertFalse(entry.contains("startup"), entry);

        // Package-id duplicates and on-disk collisions.
        expect(409, () -> backend.createMacro("tuanzi", "shop_reporter", null, null));
        Files.createDirectories(root.resolve("tuanzi.ghost"));
        expect(409, () -> backend.createMacro("tuanzi", "ghost", null, null));
        // Another author may reuse the bare name: only the package id is unique.
        MacroView twin = backend.createMacro("otherdev", "shop_reporter", null, "manual");
        assertEquals("otherdev.shop_reporter", twin.packageId());
        assertEquals("shop_reporter", twin.name());
        assertEquals(MacroLifecycle.manual, twin.lifecycle());
        assertEquals(MacroLifecycle.always, backend.createMacro("tuanzi", "always_on", null, "Always")
                .lifecycle());
        expect(422, () -> backend.createMacro("tuanzi", "bad-name", null, null));
        expect(422, () -> backend.createMacro("BadAuthor", "ok_name", null, null));
        expect(422, () -> backend.createMacro("tuanzi", "bad name", null, null));
        expect(422, () -> backend.createMacro("tuanzi", "a/b", null, null));
        expect(422, () -> backend.createMacro("tuanzi", "valid_name", null, "sometimes"));
        expect(422, () -> backend.createMacro("tuanzi", null, null, null));
        expect(422, () -> backend.createMacro(null, "valid_name", null, null));
    }

    // ---- delete --------------------------------------------------------------

    @Test
    void deleteMacroRemovesFolderAndPersistedState() throws IOException {
        writeMacro(root, "doomed");
        WebRuntime backend = backend();
        // Persisted state is keyed by the package id.
        options.autoload = new java.util.LinkedHashMap<>(Map.of("tester.doomed", false));
        options.deactivatedBy = new java.util.LinkedHashMap<>(Map.of("tester.doomed", "user"));
        options.keybinds = new java.util.LinkedHashMap<>(Map.of("tester.doomed", "key.keyboard.j"));
        options.packageVersions = new java.util.LinkedHashMap<>(Map.of("tester.doomed", "1.2.3"));
        config.save();
        backend.deleteMacro("tester.doomed");
        assertFalse(Files.exists(root.resolve("tester.doomed")));
        assertFalse(options.autoload.containsKey("tester.doomed"));
        assertFalse(options.deactivatedBy.containsKey("tester.doomed"));
        assertFalse(options.keybinds.containsKey("tester.doomed"));
        // A deleted package is a fresh install next time: no recorded version.
        assertFalse(options.packageVersions.containsKey("tester.doomed"));
        assertFalse(Files.readString(temp.resolve("config.json")).contains("doomed"));
        expect(404, () -> backend.deleteMacro("tester.doomed"));
        expect(404, () -> backend.deleteMacro("never-existed"));

        // Bare names resolve too.
        writeMacro(root, "doomed2");
        backend.deleteMacro("doomed2");
        assertFalse(Files.exists(root.resolve("tester.doomed2")));
    }

    // ---- macro actions -------------------------------------------------------

    @Test
    void macroActionsAcceptPackageIdsAndBareNames() throws IOException {
        writeMacro(root, "toggler");
        WebRuntime backend = backend();
        // A stop on a never-loaded package is a conflict, not a 404: the id
        // resolves. The pre-flatten category-prefixed spelling is gone with
        // the types: it names nothing.
        expect(409, () -> backend.macroAction("tester.toggler", "stop"));
        expect(404, () -> backend.macroAction("event/tester.toggler", "stop"));
        MacroView enabled = backend.macroAction("tester.toggler", "enable");
        assertTrue(enabled.enabled());
        // Active by default: enabling writes nothing until it was switched off.
        assertTrue(options.autoload.getOrDefault("tester.toggler", true));
        MacroView disabled = backend.macroAction("toggler", "disable");
        assertFalse(disabled.enabled());
        assertFalse(options.autoload.get("tester.toggler"));
        expect(404, () -> backend.macroAction("unknown", "enable"));
    }

    @Test
    void bareNameResolvesOnlyWhileItIdentifiesOneMacro() throws IOException {
        writeMacro(root, "shared");
        WebRuntime backend = backend();
        // One package carries the bare name: it still resolves by it.
        assertTrue(backend.macroAction("shared", "enable").enabled());
        assertEquals("tester.shared", backend.snapshot().macros().get(0).packageId());

        // A second author ships the same bare name: the package id is the key
        // and the shared bare name no longer identifies either package.
        writeMacro(root, "shared", "other");
        assertEquals(2, backend.snapshot().macros().size());
        expect(404, () -> backend.macroAction("shared", "disable"));
        expect(404, () -> backend.macroAction("event/shared", "disable"));
        expect(404, () -> backend.macroAction("event:shared", "disable"));
        // The category-prefixed spellings name nothing any more, for files too.
        expect(404, () -> backend.listFiles("event/tester.shared"));
        // Each package id still addresses exactly its own package.
        assertFalse(backend.macroAction("other.shared", "disable").enabled());
        assertTrue(backend.macroAction("tester.shared", "enable").enabled());
        assertFalse(options.autoload.get("other.shared"));
        assertTrue(options.autoload.getOrDefault("tester.shared", true));
    }

    // ---- reveal ---------------------------------------------------------------

    @Test
    void revealValidatesBeforeTheSandbox() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        // 422 shapes come first: backslash, dot-dot, empty segments, whitespace.
        expect(422, () -> backend.reveal("event\\tester.auto_welcome"));
        expect(422, () -> backend.reveal("../escape"));
        expect(422, () -> backend.reveal("//tester.auto_welcome"));
        expect(422, () -> backend.reveal("auto welcome"));
        // A trailing slash is an empty segment too: it must not silently
        // normalize to the bare directory name.
        expect(422, () -> backend.reveal(""));
        // The sandbox gates still apply (the drive letter is not a 422 shape).
        expect(403, () -> backend.reveal("C:/Windows"));
        expect(422, () -> backend.reveal("../web-devices.json"));
        // Existing targets validate through (the spawn itself is exercised
        // on a live machine only — tests must not open Explorer windows).
        expect(404, () -> backend.reveal("tester.auto_welcome/missing.js"));
        expect(404, () -> backend.reveal("never-existed"));
    }

    // ---- migration -------------------------------------------------------------

    @Test
    void aLegacyPackageIsListedAsNeedingMigrationAndNeverLoads() throws IOException {
        writeLegacyMacro(root, "quick_kit", "tuanzi", "keypress",
                "config:\n  keypress:\n    on: keydown\n    key_code: key.keyboard.x\n    modifiers: [alt]\n",
                "export function startup() {}\n");
        WebRuntime backend = backend();
        MacroView view = backend.snapshot().macros().get(0);
        assertEquals("tuanzi.quick_kit", view.id());
        assertEquals(MacroCompat.legacy_manifest, view.compat());
        // The lifecycle the old runtime applied (keypress defaulted to world).
        assertEquals(MacroLifecycle.world, view.lifecycle());
        assertFalse(view.running());
        assertEquals("keypress", view.legacy().kind());
        assertEquals("keydown", view.legacy().on());
        assertEquals("key.keyboard.x", view.legacy().key());
        assertEquals(List.of("alt"), view.legacy().modifiers());

        // Loading actions refuse; stopping and the file API stay open.
        ApiError enable = expect(409, () -> backend.macroAction("tuanzi.quick_kit", "enable"));
        assertEquals("needs_migration", enable.code());
        expect(409, () -> backend.macroAction("tuanzi.quick_kit", "start"));
        expect(409, () -> backend.macroAction("tuanzi.quick_kit", "reload"));
        expect(409, () -> backend.macroAction("tuanzi.quick_kit", "stop"));
        assertFalse(options.autoload.containsKey("tuanzi.quick_kit"));
        assertNotNull(backend.readFile("tuanzi.quick_kit/index.js"));
        assertEquals(List.of("neomacro.yml", "index.js"),
                backend.listFiles("tuanzi.quick_kit").files());
        // The old manifest stays protected while it is the only one.
        expect(403, () -> backend.deleteFile("tuanzi.quick_kit/neomacro.yml"));

        // A current package is not offered for migration.
        writeMacro(root, "current");
        ApiError notNeeded = expect(409, () -> backend.migrationPlan("tester.current"));
        assertEquals("migration_not_needed", notNeeded.code());
    }

    @Test
    void migrationPlansAndAppliesWithABackupOutsideTheMacrosRoot() throws IOException {
        writeLegacyMacro(root, "quick_kit", "tuanzi", "keypress",
                "config:\n  keypress:\n    on: keydown\n    key_code: key.keyboard.x\n    modifiers: [alt]\n",
                "// Official example\nexport function startup() {\n  neo.chat.log('hi');\n}\n");
        // The player rebound the key in the old controls menu; the pre-0.9 override exists too.
        options.keybinds = new java.util.LinkedHashMap<>(
                Map.of("tuanzi.quick_kit", "key.keyboard.y"));
        config.save();
        // The vanilla controls menu still holds the key the player chose.
        WebRuntime backend = backendWith(name -> name.equals("neomacros.script.tuanzi.quick_kit")
                ? "key.keyboard.vanilla" : null);
        ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan plan = backend.migrationPlan("tuanzi.quick_kit");
        assertTrue(plan.applicable());
        assertEquals("neomacro.yml", plan.manifestFileName());
        assertEquals(MacroLifecycle.world, plan.lifecycle());
        assertEquals("1.0.0", plan.version());
        assertFalse(plan.deactivateAfter());
        assertTrue(plan.manifestAfter().contains("\"package_id\": \"tuanzi.quick_kit\""), plan.manifestAfter());
        assertTrue(plan.manifestAfter().contains("\"engines\""), plan.manifestAfter());
        // The vanilla key wins over the override and the manifest key.
        assertTrue(plan.entryAfter().contains(
                "neo.input.bindKey('main', 'key.keyboard.vanilla', startup, { on: 'keydown', modifiers: ['alt'] });"),
                plan.entryAfter());
        assertFalse(plan.entryAfter().contains("export function startup"), plan.entryAfter());
        // Nothing was written by the plan.
        assertTrue(Files.exists(root.resolve("tuanzi.quick_kit/neomacro.yml")));
        assertEquals("package_id: \"tuanzi.quick_kit\"",
                Files.readString(root.resolve("tuanzi.quick_kit/neomacro.yml")).lines().findFirst().orElse(""));

        ink.tuanzi.neomacros.fabric.web.v1.MigrationResult result = backend.applyMigration("tuanzi.quick_kit");
        Path folder = root.resolve("tuanzi.quick_kit");
        assertFalse(Files.exists(folder.resolve("neomacro.yml")));
        assertTrue(Files.exists(folder.resolve("neomacro.json")));
        assertEquals(plan.entryAfter(), Files.readString(folder.resolve("index.js")));
        assertEquals(MacroCompat.ok, result.macro().compat());
        assertEquals(MacroCompat.ok, backend.snapshot().macros().get(0).compat());
        // The pre-0.9 key override has nothing left to override.
        assertFalse(options.keybinds.containsKey("tuanzi.quick_kit"));
        // The version is recorded, so the first load is no onInstall.
        assertEquals("1.0.0", options.packageVersions.get("tuanzi.quick_kit"));
        // The originals sit outside the macros root, under the package id.
        Path backupDir = Path.of(result.backupDir());
        assertFalse(backupDir.startsWith(root));
        assertEquals("package_id: \"tuanzi.quick_kit\"",
                Files.readString(backupDir.resolve("neomacro.yml")).lines().findFirst().orElse(""));
        assertTrue(Files.readString(backupDir.resolve("index.js")).contains("export function startup"));
        assertTrue(frames.toString(StandardCharsets.UTF_8).contains("event: macros:changed"));
    }

    @Test
    void aServicePackageKeepsItsLifecycleAndStaysOffWhenAutostartWasFalse() throws IOException {
        writeLegacyMacro(root, "coord_hud", "tuanzi", "services",
                "config:\n  service:\n    autostart: false\n",
                "export function startup() {}\nexport function dispose() {}\n");
        WebRuntime backend = backend();
        ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan plan = backend.migrationPlan("tuanzi.coord_hud");
        assertTrue(plan.applicable());
        assertEquals(MacroLifecycle.always, plan.lifecycle());
        assertTrue(plan.deactivateAfter());
        assertTrue(plan.manifestAfter().contains("\"lifecycle\": \"always\""), plan.manifestAfter());
        assertTrue(plan.entryAfter().endsWith(
                "// --- migrated by NeoMacros 0.9 ---\n"
                + "export { startup as onLoad, dispose as onUnload };\n"), plan.entryAfter());
        backend.applyMigration("tuanzi.coord_hud");
        assertEquals(false, options.autoload.get("tuanzi.coord_hud"));
        assertEquals(ink.tuanzi.neomacros.core.module.ActivationTable.USER,
                options.deactivatedBy.get("tuanzi.coord_hud"));
    }

    @Test
    void anEventPackageGainsOneSubscriptionLinePerEvent() throws IOException {
        writeLegacyMacro(root, "greeter", "tuanzi", "event",
                "config:\n  event:\n    on: [world:join, game:start]\n",
                "export function startup(ev) {}\n");
        WebRuntime backend = backend();
        ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan plan = backend.migrationPlan("tuanzi.greeter");
        assertTrue(plan.applicable());
        assertTrue(plan.entryAfter().contains("function startup(ev) {}"), plan.entryAfter());
        assertTrue(plan.entryAfter().contains("neo.events.on('world:join', startup);"), plan.entryAfter());
        assertTrue(plan.entryAfter().contains("neo.events.on('game:start', startup);"), plan.entryAfter());
        // Not applicable: the old entry declares no startup at all.
        Files.writeString(root.resolve("tuanzi.greeter/index.js"), "neo.chat.log('no hooks');\n");
        ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan broken = backend.migrationPlan("tuanzi.greeter");
        assertFalse(broken.applicable());
        assertEquals(LegacyMigrator.STARTUP_NOT_FOUND, broken.reason());
        assertNull(broken.entryAfter());
        ApiError refused = expect(409, () -> backend.applyMigration("tuanzi.greeter"));
        assertEquals("migration_not_applicable", refused.code());
        assertTrue(Files.exists(root.resolve("tuanzi.greeter/neomacro.yml")));
    }

    @Test
    void anEntryThatStillExportsStartupIsMigratedWithoutTouchingItsManifest() throws Exception {
        writeMacro(root, "half_way", "tuanzi", "export function startup() {}\n");
        Path manifest = root.resolve("tuanzi.half_way/neomacro.json");
        String manifestBefore = Files.readString(manifest);
        var adapter = new ink.tuanzi.neomacros.e2e.harness.StubAdapter();
        var catalog = new ink.tuanzi.neomacros.core.event.EventCatalog();
        var pool = new ink.tuanzi.neomacros.core.thread.ScriptThreadPool(2);
        var bus = new ink.tuanzi.neomacros.core.event.EventBus(catalog, Runnable::run);
        var engine = new ink.tuanzi.neomacros.engine.GraalJsEngine();
        var runtime = new ink.tuanzi.neomacros.core.runtime.ScriptRuntime(
                engine, adapter, catalog, bus, pool, 500);
        var liveModules = new ModuleManager(runtime, new BindingRegistry("26.3"),
                PermissionView.ALLOW_ALL, root, message -> { });
        WebRuntime backend = new WebRuntime(
                liveModules, options, config, root, runtime.mainThread(),
                events, "0.0.0-test", "26.3", new ink.tuanzi.neomacros.core.task.TaskRegistry());
        liveModules.onLoad(backend::moduleLoaded);
        liveModules.onUnload(backend::moduleUnloaded);
        liveModules.onLoadError(backend::moduleLoadError);
        try {
            // Discovery cannot look into the entry: a current manifest passes,
            // and the load is what rejects the reserved export.
            assertEquals(MacroCompat.ok, backend.snapshot().macros().get(0).compat());
            assertTrue(liveModules.loadById("tuanzi.half_way").isEmpty());
            assertTrue(liveModules.loaded("tuanzi.half_way").isEmpty(), "a rejected entry is unloaded");
            MacroView rejected = backend.snapshot().macros().get(0);
            assertEquals(MacroCompat.legacy_startup, rejected.compat());
            assertNull(rejected.legacy());
            assertTrue(rejected.error().message().contains("exports startup"), rejected.error().message());
            // One scan primes the watch, as the tick does long before a migration.
            liveModules.checkForChanges();

            // Only the code changes: the manifest is current already.
            ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan plan = backend.migrationPlan("tuanzi.half_way");
            assertTrue(plan.applicable());
            assertNull(plan.manifestFileName());
            assertNull(plan.manifestBefore());
            assertNull(plan.manifestAfter());
            assertTrue(plan.entryAfter().contains("export { startup as onLoad };"), plan.entryAfter());
            ink.tuanzi.neomacros.fabric.web.v1.MigrationResult result = backend.applyMigration("tuanzi.half_way");
            assertEquals(manifestBefore, Files.readString(manifest));
            assertEquals(MacroCompat.ok, result.macro().compat());
            // The scan after the write loads the package like any edited one.
            assertTrue(result.macro().running());
            assertTrue(liveModules.loaded("tuanzi.half_way").isPresent());
        } finally {
            liveModules.close();
            runtime.close();
            pool.close();
        }
    }

    @Test
    void theOldManifestMayGoOnceACurrentOneSitsBesideIt() throws IOException {
        writeLegacyMacro(root, "by_hand", "tuanzi", "services", "", "export function onLoad() {}\n");
        Path folder = root.resolve("tuanzi.by_hand");
        WebRuntime backend = backend();
        // Deleting it first would leave a package without a manifest.
        expect(403, () -> backend.deleteFile("tuanzi.by_hand/neomacro.yml"));
        Files.writeString(folder.resolve("neomacro.json"), manifest("tuanzi.by_hand", "by_hand", "tuanzi"));
        backend.deleteFile("tuanzi.by_hand/neomacro.yml");
        assertFalse(Files.exists(folder.resolve("neomacro.yml")));
        assertEquals(MacroCompat.ok, backend.snapshot().macros().get(0).compat());
    }

    // ---- state & migration ----------------------------------------------------

    @Test
    void snapshotCarriesTheAbsoluteMacrosRoot() throws IOException {
        writeMacro(root, "auto_welcome");
        WebRuntime backend = backend();
        var snapshot = backend.snapshot();
        assertEquals(root.toRealPath().toString(), snapshot.macrosRoot());
        assertEquals(1, snapshot.macros().size());
        assertEquals("tester.auto_welcome", snapshot.macros().get(0).packageId());
    }

    @Test
    void legacyTwoLevelFolderFlattensDuringSnapshotAndWaitsForMigration() throws IOException {
        Path legacy = root.resolve("event/old-welcome");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("neomacro.yml"),
                "name: \"old-welcome\"\nversion: \"1.0.0\"\nauthor: \"Alice Dev\"\n"
                        + "config:\n  event:\n    on: [game:start]\n");
        Files.writeString(legacy.resolve("index.js"), "export function startup() {}\n");

        WebRuntime backend = backend();
        var snapshot = backend.snapshot();
        assertEquals(1, snapshot.macros().size());
        MacroView view = snapshot.macros().get(0);
        assertEquals("alice_dev.old_welcome", view.id());
        assertEquals("alice_dev.old_welcome", view.packageId());
        assertEquals("old_welcome", view.name());
        assertEquals("alice_dev", view.author());
        // Its manifest is still the pre-0.9 one: it is listed, and waits.
        assertEquals(MacroCompat.legacy_manifest, view.compat());
        assertEquals("event", view.legacy().kind());
        assertEquals(List.of("game:start"), view.legacy().events());
        assertTrue(Files.isDirectory(root.resolve("alice_dev.old_welcome")));
        assertFalse(Files.exists(legacy));
    }

    @Test
    void folderChangeSuppressionLeavesNoDiskEcho() {
        WebRuntime backend = backend();
        assertDoesNotThrow(() -> backend.folderChanged(
                root.resolve("auto-welcome").resolve("nonexistent"),
                java.util.List.of("index.js")));
    }

    @Test
    void restartTaskValidatesMissingTaskAndDeletedMacro() {
        var taskRegistry = new ink.tuanzi.neomacros.core.task.TaskRegistry();
        WebRuntime backend = new WebRuntime(
                modules, options, config, root, null, events, "0.0.0-test", "26.3", taskRegistry);

        ApiError missingTask = assertThrows(ApiError.class, () -> backend.restartTask(999L));
        assertEquals(404, missingTask.status());

        // A task whose package no longer has a folder cannot come back.
        var orphan = taskRegistry.start("tester.deleted_macro", "manual");
        ApiError missingMacro = assertThrows(ApiError.class,
                () -> backend.restartTask(orphan.taskId()));
        assertEquals(409, missingMacro.status());
    }

    @Test
    void restartTaskReloadsActiveAndRelaunchesHistoryMacro() throws Exception {
        writeMacro(root, "heartbeat", "tester", "export function onLoad() {}\n");
        var adapter = new ink.tuanzi.neomacros.e2e.harness.StubAdapter();
        var catalog = new ink.tuanzi.neomacros.core.event.EventCatalog();
        var pool = new ink.tuanzi.neomacros.core.thread.ScriptThreadPool(2);
        var bus = new ink.tuanzi.neomacros.core.event.EventBus(catalog, Runnable::run);
        var engine = new ink.tuanzi.neomacros.engine.GraalJsEngine();
        var runtime = new ink.tuanzi.neomacros.core.runtime.ScriptRuntime(
                engine, adapter, catalog, bus, pool, 500);
        var taskRegistry = new ink.tuanzi.neomacros.core.task.TaskRegistry();
        var liveModules = new ModuleManager(runtime, new BindingRegistry("26.3"),
                PermissionView.ALLOW_ALL, root, message -> { });
        liveModules.withTaskRegistry(taskRegistry);
        WebRuntime backend = new WebRuntime(
                liveModules, options, config, root, runtime.mainThread(),
                events, "0.0.0-test", "26.3", taskRegistry);
        liveModules.onLoad(backend::moduleLoaded);
        liveModules.onUnload(backend::moduleUnloaded);
        liveModules.onLoadError(backend::moduleLoadError);

        try {
            var loaded = liveModules.loadById("tester.heartbeat").orElseThrow();
            long firstId = loaded.taskId();
            // The row names the package by its package id.
            assertEquals("tester.heartbeat", taskRegistry.task(firstId).orElseThrow().packageId());

            // Restarting an active task moves the old id into history and starts a fresh task.
            backend.restartTask(firstId);
            var afterActiveRestart = backend.tasks();
            assertEquals(1, afterActiveRestart.active().size());
            assertEquals(1, afterActiveRestart.history().size());
            assertEquals(firstId, afterActiveRestart.history().get(0).id());
            long secondId = afterActiveRestart.active().get(0).id();
            assertTrue(secondId > firstId);
            assertEquals("tester.heartbeat", afterActiveRestart.active().get(0).macro());

            // Stopping and restarting the history task relaunches the macro with a new id.
            backend.stopTask(secondId);
            assertEquals(0, backend.tasks().active().size());
            assertEquals(2, backend.tasks().history().size());

            backend.restartTask(secondId);
            var afterHistoryRestart = backend.tasks();
            assertEquals(1, afterHistoryRestart.active().size());
            assertEquals(2, afterHistoryRestart.history().size());
            long thirdId = afterHistoryRestart.active().get(0).id();
            assertTrue(thirdId > secondId);
            assertEquals("tester.heartbeat", afterHistoryRestart.active().get(0).macro());

            // A broken script surfaces a 409 conflict instead of silently claiming success.
            Files.writeString(root.resolve("tester.heartbeat/index.js"),
                    "export function onLoad( {\n");
            ApiError broken = assertThrows(ApiError.class, () -> backend.restartTask(thirdId));
            assertEquals(409, broken.status());
            assertEquals(0, backend.tasks().active().size());
        } finally {
            liveModules.close();
            runtime.close();
            pool.close();
        }
    }

    private static void assertNullError(FileWriteResult result) {
        assertNotNull(result);
        assertFalse(result.conflict());
    }
}
