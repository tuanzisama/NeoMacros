package ink.tuanzi.neomacros.core.marketplace;

import ink.tuanzi.neomacros.core.module.PackageCompat;
import ink.tuanzi.neomacros.core.module.ScriptMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for MarketplaceIndex, ScriptVersionCompat, and TarGzPackageExtractor. */
class MarketplaceCoreTest {

    private static final String VALID_SHA = "a".repeat(64);

    /** The minimal current manifest of {@code a.b}. */
    private static final String MANIFEST =
            "{\"package_id\": \"a.b\", \"name\": \"b\", \"version\": \"1.0.0\", \"author\": \"a\"}";

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void indexParsesSchemaV1ResolvesRelativeUrlsAndSkipsBadEntries() {
        String json = """
                {
                  "schema": 1,
                  "id": "official",
                  "name": "NeoMacros Official",
                  "description": "Curated scripts",
                  "homepage": "https://neomacros.tuanzi.ink/marketplace",
                  "icon": "icon.png",
                  "updated": "2026-12-02T00:00:00Z",
                  "unknownRootField": true,
                  "capabilities": {
                    "searchEndpoint": "api/search?q={q}&page={page}",
                    "scriptEndpoint": "api/scripts/{id}"
                  },
                  "scripts": [
                    {
                      "id": "tuanzi.coord_hud",
                      "title": "Coord HUD",
                      "summary": "Live coordinates",
                      "author": "tuanzi",
                      "category": "services",
                      "tags": ["HUD", "utility"],
                      "license": "MIT",
                      "readmeUrl": "src/tuanzi.coord_hud/1.1.0/README.md",
                      "downloads": 420,
                      "rating": 4.9,
                      "versions": [
                        {
                          "version": "1.0.0",
                          "releasedAt": "2026-11-01T00:00:00Z",
                          "downloadUrl": "packages/tuanzi.coord_hud-1.0.0.tar.gz",
                          "sha256": "sha256:%s",
                          "size": 1024
                        },
                        {
                          "version": "1.1.0",
                          "releasedAt": "2026-12-01T00:00:00Z",
                          "minModVersion": "0.1.0",
                          "mcVersions": ["26.*"],
                          "permissions": ["NET"],
                          "downloadUrl": "packages/tuanzi.coord_hud-1.1.0.tar.gz",
                          "sha256": "%s",
                          "size": 2048,
                          "previewFiles": [
                            {"path": "neomacro.json", "url": "src/tuanzi.coord_hud/1.1.0/neomacro.json"}
                          ]
                        }
                      ]
                    },
                    {
                      "id": "Bad-Id",
                      "category": "services",
                      "versions": [{"version": "1.0.0", "downloadUrl": "x.tar.gz"}]
                    },
                    {
                      "id": "tuanzi.free_form",
                      "category": "Whatever The Source Likes",
                      "versions": [{"version": "1.0.0", "downloadUrl": "x.tar.gz"}]
                    }
                  ]
                }
                """.formatted(VALID_SHA, VALID_SHA);

        List<String> warnings = new ArrayList<>();
        var index = MarketplaceIndex.parse(json,
                "https://neomacros.tuanzi.ink/marketplace/index.json", warnings::add);

        assertEquals(1, index.schema());
        assertEquals("NeoMacros Official", index.name());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/icon.png", index.icon());
        assertTrue(index.capabilities().supportsRemoteSearch());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/api/search?q={q}&page={page}",
                index.capabilities().searchEndpoint());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/api/scripts/{id}",
                index.capabilities().scriptEndpoint());

        // Only the malformed id is skipped; a source's own category label is
        // passed through for display, never validated.
        assertEquals(2, index.scripts().size());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("Bad-Id"), warnings.get(0));

        var script = index.scripts().get(0);
        assertEquals("tuanzi.coord_hud", script.id());
        assertEquals("services", script.category());
        assertEquals("1.1.0", script.latestVersion());
        assertEquals(List.of("hud", "utility"), script.tags());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/src/tuanzi.coord_hud/1.1.0/README.md",
                script.readmeUrl());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/packages/tuanzi.coord_hud-1.1.0.tar.gz",
                script.resolveVersion(null).downloadUrl());
        assertEquals(List.of("net"), script.resolveVersion("1.1.0").permissions());
        assertEquals(VALID_SHA, script.resolveVersion("1.0.0").sha256());
        assertEquals("https://neomacros.tuanzi.ink/marketplace/src/tuanzi.coord_hud/1.1.0/neomacro.json",
                script.resolveVersion("1.1.0").previewFiles().get(0).url());
        assertEquals("whatever the source likes", index.scripts().get(1).category());
        assertEquals("", MarketplaceIndex.parse("{\"schema\": 1, \"scripts\": [{\"id\": \"a.b\","
                + "\"versions\": [{\"version\": \"1.0.0\", \"downloadUrl\": \"https://a.test/x.tar.gz\"}]}]}",
                "https://a.test/i.json", null).scripts().get(0).category(), "absent = empty");
    }

    @Test
    void indexRejectsUnsupportedSchema() {
        assertThrows(IllegalArgumentException.class,
                () -> MarketplaceIndex.parse("{\"schema\": 99, \"scripts\": []}", "https://a.test/i.json", null));
    }

    @Test
    void semverAndCompatibilityEvaluateCorrectly() {
        assertTrue(ScriptVersionCompat.isNewer("1.2.0", "1.1.9"));
        assertTrue(ScriptVersionCompat.isNewer("1.0.0", "1.0.0-beta.2"));
        assertTrue(ScriptVersionCompat.isNewer("1.0.0-beta.10", "1.0.0-beta.2"));
        assertFalse(ScriptVersionCompat.isNewer("1.0.0", "1.0.0"));

        assertEquals(ScriptVersionCompat.Status.COMPATIBLE,
                ScriptVersionCompat.evaluate("0.1.0", List.of("26.*"), "0.1.0-dev.42+abc1234", "26.3").status());
        assertEquals(ScriptVersionCompat.Status.INCOMPATIBLE_MOD,
                ScriptVersionCompat.evaluate("0.9.0", List.of("*"), "0.1.0", "26.3").status());
        assertEquals(ScriptVersionCompat.Status.INCOMPATIBLE_MC,
                ScriptVersionCompat.evaluate("0.1.0", List.of("1.21.6"), "0.2.0", "26.3").status());
        assertEquals(ScriptVersionCompat.Status.COMPATIBLE,
                ScriptVersionCompat.evaluate("", List.of(), "0.1.0", "26.3").status());
    }

    @Test
    void tarGzExtractsFlatAndWrappedPackagesWithPaxLongPaths(@TempDir Path temp) throws Exception {
        String longSubPath = "tuanzi.coord_hud/lib/" + "nested_module_segment_".repeat(5) + "helper.mjs";
        byte[] manifest = utf8("{\"package_id\": \"tuanzi.coord_hud\", \"name\": \"coord_hud\","
                + "\"version\": \"1.0.0\", \"author\": \"tuanzi\", \"lifecycle\": \"always\"}");
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("tuanzi.coord_hud/neomacro.json", manifest);
        files.put("tuanzi.coord_hud/index.js", utf8("export function onLoad() {}\n"));
        files.put(longSubPath, utf8("export const x = 1;\n"));
        files.put("tuanzi.coord_hud/assets/icon.png", new byte[]{(byte) 0x89, 'P', 'N', 'G'});

        byte[] archive = TarGzPackageExtractor.createTarGz(files);
        var pkg = TarGzPackageExtractor.inspect(archive, "tuanzi.coord_hud", 10 * 1024 * 1024L, 200, null);

        assertEquals("tuanzi.coord_hud", pkg.manifest().packageId());
        assertEquals(ScriptMeta.Lifecycle.ALWAYS, pkg.manifest().lifecycleOrDefault());
        assertEquals(PackageCompat.OK, pkg.compat());
        assertFalse(pkg.needsMigration());
        assertTrue(pkg.files().containsKey("neomacro.json"));
        assertTrue(pkg.files().containsKey("index.js"));
        String expectedLong = longSubPath.substring("tuanzi.coord_hud/".length());
        assertTrue(pkg.files().containsKey(expectedLong));
        assertTrue(pkg.files().containsKey("assets/icon.png"));
        assertFalse(TarGzPackageExtractor.isTextFile("assets/icon.png"));
        assertTrue(TarGzPackageExtractor.isTextFile("index.js"));
        // Installing rewrites nothing: the hashes cover the bytes as packed.
        assertEquals(TarGzPackageExtractor.sha256Hex(manifest), pkg.fileHashes().get("neomacro.json"));
        assertEquals(TarGzPackageExtractor.sha256Hex(utf8("export function onLoad() {}\n")),
                pkg.fileHashes().get("index.js"));

        Path out = temp.resolve("extracted");
        TarGzPackageExtractor.extractToDirectory(pkg, out);
        assertTrue(Files.isRegularFile(out.resolve(expectedLong)));
        assertArrayEquals(manifest, Files.readAllBytes(out.resolve("neomacro.json")));
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        assertTrue(java.util.Arrays.equals(expected, actual), "bytes differ");
    }

    @Test
    void aLegacyPackageInstallsAsItIsAndIsFlaggedForMigration() throws Exception {
        String yaml = "package_id: tuanzi.quick_kit\nname: quick_kit\nversion: 1.0.0\nauthor: tuanzi\n"
                + "config:\n  keypress:\n    key_code: key.keyboard.x\n    on: keydown\n    modifiers: [alt]\n";
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("neomacro.yml", utf8(yaml));
        files.put("index.js", utf8("export function startup() {}\n"));
        var pkg = TarGzPackageExtractor.inspect(TarGzPackageExtractor.createTarGz(files),
                "tuanzi.quick_kit", 1024 * 1024, 50, null);

        assertEquals(PackageCompat.LEGACY_MANIFEST, pkg.compat());
        assertTrue(pkg.needsMigration());
        assertEquals("1.0.0", pkg.manifest().version());
        assertEquals("", pkg.manifest().main());
        // No byte is touched: the migration is the user's decision, with a diff.
        assertEquals(yaml, new String(pkg.files().get("neomacro.yml"), StandardCharsets.UTF_8));
        assertFalse(pkg.files().containsKey("neomacro.json"), "no manifest is invented for the package");

        // The old behavior fields inside a JSON manifest count as legacy too.
        Map<String, byte[]> jsonLegacy = Map.of("neomacro.json", utf8(
                "{\"package_id\": \"a.b\", \"name\": \"b\", \"version\": \"1.0.0\", \"author\": \"a\","
                        + " \"config\": {\"event\": {\"on\": [\"tick\"]}}}"), "index.js", utf8("// old\n"));
        assertEquals(PackageCompat.LEGACY_MANIFEST, TarGzPackageExtractor
                .inspect(TarGzPackageExtractor.createTarGz(jsonLegacy), null, 1024 * 1024, 50, null).compat());
    }

    @Test
    void theEntryIsTheDeclaredMainOrTheIndex() throws Exception {
        // B29: a declared main wins over a coexisting index.js and must exist.
        String withMain = "{\"package_id\": \"a.b\", \"name\": \"b\", \"version\": \"1.0.0\","
                + " \"author\": \"a\", \"main\": \"src/entry.js\"}";
        var pkg = TarGzPackageExtractor.inspect(TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8(withMain), "index.js", utf8("// not the entry\n"),
                "src/entry.js", utf8("// the entry\n"))), "a.b", 1024 * 1024, 50, null);
        assertEquals("src/entry.js", pkg.manifest().main());
        assertEquals(PackageCompat.OK, pkg.compat());

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(TarGzPackageExtractor.createTarGz(Map.of(
                        "neomacro.json", utf8(withMain), "index.js", utf8("// not the entry\n"))),
                        "a.b", 1024 * 1024, 50, null));
        assertEquals("package is missing entry file (index.js or manifest main)", missing.getMessage());

        // Without a main, the entry is index.js; no entry at all is rejected.
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(TarGzPackageExtractor.createTarGz(Map.of(
                        "neomacro.json", utf8(MANIFEST), "lib.js", utf8("// a library\n"))),
                        "a.b", 1024 * 1024, 50, null));
        assertEquals("package is missing entry file (index.js or manifest main)", none.getMessage());
    }

    @Test
    void tarGzRejectsSymlinksTraversalDisallowedExtensionsBombsAndIdMismatch() throws Exception {
        // 1. Disallowed extension (.jar)
        byte[] withJar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8(MANIFEST),
                "index.js", utf8("export function onLoad() {}\n"),
                "payload.jar", new byte[]{1, 2, 3}));
        assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(withJar, "a.b", 1024 * 1024, 50, null));

        // 2. Tar-Slip path traversal
        byte[] traversal = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8(MANIFEST),
                "../escape.js", utf8("evil")));
        assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(traversal, "a.b", 1024 * 1024, 50, null));

        // 3. Expected package_id mismatch
        byte[] mismatch = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8("{\"package_id\": \"a.other\", \"name\": \"other\","
                        + "\"version\": \"1.0.0\", \"author\": \"a\"}"),
                "index.js", utf8("export function onLoad() {}\n")));
        IllegalArgumentException idErr = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(mismatch, "a.expected", 1024 * 1024, 50, null));
        assertTrue(idErr.getMessage().contains("does not match expected"), idErr.getMessage());

        // 4. Symlink entry rejected
        byte[] withSymlink = craftRawTarGzWithType("link.js", (byte) '2', new byte[0]);
        IllegalArgumentException symErr = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(withSymlink, null, 1024 * 1024, 50, null));
        assertTrue(symErr.getMessage().contains("symlinks"), symErr.getMessage());

        // 5. Decompressed size cap (gzip bomb defense)
        byte[] bigText = utf8("a".repeat(20_000));
        byte[] bomb = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8(MANIFEST),
                "index.js", bigText));
        assertTrue(bomb.length < 4096, "compressed size is small");
        assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(bomb, "a.b", 4096, 50, null));

        // 6. Entry count cap
        Map<String, byte[]> many = new LinkedHashMap<>();
        many.put("neomacro.json", utf8(MANIFEST));
        many.put("index.js", utf8("export function onLoad() {}\n"));
        for (int i = 0; i < 15; i++) {
            many.put("f" + i + ".js", utf8("export {};\n"));
        }
        byte[] manyTar = TarGzPackageExtractor.createTarGz(many);
        assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(manyTar, "a.b", 1024 * 1024, 10, null));
    }

    @Test
    void aBrokenManifestIsRejectedBeforeAnythingTouchesDisk() throws Exception {
        // A syntax error is not a legacy package: it is an invalid package.
        byte[] commented = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8("{\n  // a note\n  \"package_id\": \"a.b\"\n}\n"),
                "index.js", utf8("export function onLoad() {}\n")));
        IllegalArgumentException syntax = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(commented, null, 1024 * 1024, 50, null));
        assertEquals("invalid package manifest: neomacro.json:2:3: unexpected '/'"
                + " (comments are not allowed in the manifest)", syntax.getMessage());

        // Neither is a field that does not validate.
        byte[] badRange = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", utf8("{\"package_id\": \"a.b\", \"name\": \"b\", \"version\": \"1.0.0\","
                        + " \"author\": \"a\", \"dependencies\": {\"x.y\": \"abc\"}}"),
                "index.js", utf8("export function onLoad() {}\n")));
        IllegalArgumentException range = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(badRange, null, 1024 * 1024, 50, null));
        assertTrue(range.getMessage().contains("'x.y': 'abc' is not a valid range"), range.getMessage());

        // No manifest at all.
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class,
                () -> TarGzPackageExtractor.inspect(TarGzPackageExtractor.createTarGz(Map.of(
                        "index.js", utf8("export function onLoad() {}\n"))), null, 1024 * 1024, 50, null));
        assertEquals("package is missing neomacro.json at its root", none.getMessage());
    }

    @Test
    void tarGzSupportsGnuLongLinkHeader() throws Exception {
        String longPath = "lib/" + "gnu_long_segment_".repeat(7) + "util.js";
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
            writeRawTarEntry(gzip, "neomacro.json", (byte) '0', utf8(MANIFEST));
            writeRawTarEntry(gzip, "index.js", (byte) '0', utf8("export function onLoad() {}\n"));
            writeRawTarEntry(gzip, "././@LongLink", (byte) 'L', (longPath + "\0").getBytes(StandardCharsets.UTF_8));
            writeRawTarEntry(gzip, "truncated", (byte) '0', utf8("export const v = 42;\n"));
            gzip.write(new byte[1024]);
        }
        var pkg = TarGzPackageExtractor.inspect(gzOut.toByteArray(), null, 1024 * 1024, 50, null);
        assertEquals(PackageCompat.OK, pkg.compat());
        assertNotNull(pkg.files().get(longPath));
    }

    private static byte[] craftRawTarGzWithType(String name, byte typeFlag, byte[] data) throws IOException {
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
            writeRawTarEntry(gzip, name, typeFlag, data);
            gzip.write(new byte[1024]);
        }
        return gzOut.toByteArray();
    }

    private static void writeRawTarEntry(GZIPOutputStream out, String name, byte typeFlag, byte[] data)
            throws IOException {
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(nameBytes.length, 100));
        System.arraycopy("0000644\0".getBytes(StandardCharsets.US_ASCII), 0, header, 100, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 108, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 116, 8);
        System.arraycopy(String.format(Locale.ROOT, "%011o\0", data.length).getBytes(StandardCharsets.US_ASCII),
                0, header, 124, 12);
        System.arraycopy("00000000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 136, 12);
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        header[156] = typeFlag;
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
        System.arraycopy("00".getBytes(StandardCharsets.US_ASCII), 0, header, 263, 2);
        long sum = 0;
        for (byte b : header) {
            sum += (b & 0xFF);
        }
        System.arraycopy(String.format(Locale.ROOT, "%06o\0 ", sum).getBytes(StandardCharsets.US_ASCII),
                0, header, 148, 8);
        out.write(header);
        out.write(data);
        int rem = data.length % 512;
        if (rem != 0) {
            out.write(new byte[512 - rem]);
        }
    }
}
