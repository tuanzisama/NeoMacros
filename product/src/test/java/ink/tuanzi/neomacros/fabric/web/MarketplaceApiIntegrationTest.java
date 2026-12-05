package ink.tuanzi.neomacros.fabric.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.config.ConfigManager;
import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.marketplace.TarGzPackageExtractor;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.fabric.marketplace.InstalledScriptStore;
import ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService;
import ink.tuanzi.neomacros.fabric.marketplace.MarketplaceSourceStore;
import ink.tuanzi.neomacros.fabric.web.auth.DeviceRegistry;
import ink.tuanzi.neomacros.fabric.web.json.Jsons;
import ink.tuanzi.neomacros.fabric.web.pair.PairingRequests;
import ink.tuanzi.neomacros.fabric.web.pair.PairingService;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration tests for the Marketplace HTTP API over real
 * loopback HTTP servers (remote static sources, private auth source, cross-origin
 * CDN leak check, and the real NM1-authenticated panel WebService + WebRuntime).
 */
class MarketplaceApiIntegrationTest {

    @TempDir
    Path temp;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private Path macrosRoot;
    private CoreOptions options;
    private ConfigManager config;
    private ModuleManager modules;
    private WebRuntime webRuntime;
    private MarketplaceSourceStore sourceStore;
    private InstalledScriptStore installedStore;
    private MarketplaceService marketplaceService;
    private WebService webService;
    private TestKeys.Device device;
    private int panelPort;

    private HttpServer publicRemote;
    private HttpServer privateRemote;
    private HttpServer externalCdn;
    private final AtomicReference<String> cdnReceivedAuth = new AtomicReference<>();

    private byte[] hudV1Tar;
    private String hudV1Sha;
    private byte[] hudV2Tar;
    private String hudV2Sha;
    private byte[] privTar;
    private String privSha;
    private byte[] badIdTar;
    private String badIdSha;
    /** An archive that predates the package model (a neomacro.yml and a startup export). */
    private byte[] oldFormatTar;

    @BeforeEach
    void setUp() throws Exception {
        macrosRoot = temp.resolve("macros");
        Files.createDirectories(macrosRoot.resolve("keypress"));
        Files.createDirectories(macrosRoot.resolve("event"));
        Files.createDirectories(macrosRoot.resolve("services"));

        options = new CoreOptions();
        config = new ConfigManager(temp.resolve("config.json"), m -> { });
        config.register(options);
        config.load();

        modules = new ModuleManager(null, new BindingRegistry("26.3"),
                PermissionView.ALLOW_ALL, macrosRoot, m -> { });
        modules.withAutoloadFilter(name -> false);

        PanelEvents events = new PanelEvents();
        webRuntime = new WebRuntime(modules, options, config, macrosRoot, null, events,
                "0.2.0-dev.5+abc1234", "26.3", new ink.tuanzi.neomacros.core.task.TaskRegistry());
        GameRunner directRunner = new GameRunner() {
            @Override
            public <T> T call(java.util.function.Supplier<T> task) {
                return task.get();
            }
        };

        sourceStore = new MarketplaceSourceStore(temp.resolve("marketplace-sources.json"), m -> { });
        // Disable default internet official source in offline unit tests
        sourceStore.update("official", null, null, false, null, null, null);
        installedStore = new InstalledScriptStore(temp.resolve("marketplace-installed.json"), m -> { });
        marketplaceService = new MarketplaceService(sourceStore, installedStore,
                () -> options.marketplace, temp.resolve(".marketplace-tmp"), webRuntime, directRunner);
        webRuntime.marketplace(marketplaceService);

        DeviceRegistry devices = new DeviceRegistry(temp.resolve("web-devices.json"), m -> { });
        TestKeys.Device rawDevice = TestKeys.ed25519("tmp");
        String clientId = devices.register("test-browser", rawDevice.algo, rawDevice.pubJwk).id();
        device = rawDevice.withId(clientId);
        PairingService pairing = new PairingService(temp.resolve("web-pairing.json"),
                System::currentTimeMillis, () -> 60_000L, m -> { });
        webService = new WebService(webRuntime, directRunner, devices, pairing,
                new PairingRequests(System::currentTimeMillis),
                () -> "127.0.0.1", () -> 0, () -> "https://neomacros-editor.tuanzi.ink",
                () -> List.of("*"), events, null, marketplaceService);
        panelPort = webService.start();

        buildFixturesAndRemoteServers();
    }

    @AfterEach
    void tearDown() {
        if (webService != null) {
            webService.stop();
        }
        if (marketplaceService != null) {
            marketplaceService.close();
        }
        if (publicRemote != null) {
            publicRemote.stop(0);
        }
        if (privateRemote != null) {
            privateRemote.stop(0);
        }
        if (externalCdn != null) {
            externalCdn.stop(0);
        }
    }

    private void buildFixturesAndRemoteServers() throws Exception {
        hudV1Tar = TarGzPackageExtractor.createTarGz(Map.of(
                "tuanzi.coord_hud/neomacro.json", """
                        {
                          "package_id": "tuanzi.coord_hud",
                          "name": "coord_hud",
                          "version": "1.0.0",
                          "author": "tuanzi",
                          "description": "Shows coordinates on the HUD",
                          "permissions": ["net"],
                          "lifecycle": "always"
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "tuanzi.coord_hud/index.js", "export function onLoad() { neo.chat.log('v1'); }\n"
                        .getBytes(StandardCharsets.UTF_8),
                "tuanzi.coord_hud/README.md", "# Coord HUD\nShows coordinates.\n"
                        .getBytes(StandardCharsets.UTF_8)));
        hudV1Sha = TarGzPackageExtractor.sha256Hex(hudV1Tar);

        hudV2Tar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "tuanzi.coord_hud",
                          "name": "coord_hud",
                          "version": "1.2.0",
                          "author": "tuanzi",
                          "description": "Shows coordinates on the HUD",
                          "permissions": ["net"],
                          "lifecycle": "always"
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() { neo.chat.log('v2'); }\n"
                        .getBytes(StandardCharsets.UTF_8)));
        hudV2Sha = TarGzPackageExtractor.sha256Hex(hudV2Tar);

        privTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "corp.helper",
                          "name": "helper",
                          "version": "1.0.0",
                          "author": "corp",
                          "lifecycle": "world"
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() {}\n".getBytes(StandardCharsets.UTF_8)));
        privSha = TarGzPackageExtractor.sha256Hex(privTar);

        badIdTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "evil.wrong_id",
                          "name": "wrong_id",
                          "version": "1.0.0",
                          "author": "evil"
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() {}\n".getBytes(StandardCharsets.UTF_8)));
        badIdSha = TarGzPackageExtractor.sha256Hex(badIdTar);

        // External CDN server on a DIFFERENT port (different origin) to prove private headers do NOT leak.
        oldFormatTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.yml", """
                        package_id: old.format
                        name: format
                        version: 1.0.0
                        author: old
                        category: keypress
                        config:
                          keypress:
                            key_code: key.keyboard.k
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function startup() {}\n".getBytes(StandardCharsets.UTF_8)));

        externalCdn = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        externalCdn.createContext("/cdn/corp.helper-1.0.0.tar.gz", ex -> {
            cdnReceivedAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            ex.getResponseHeaders().set("Content-Type", "application/gzip");
            ex.sendResponseHeaders(200, privTar.length);
            ex.getResponseBody().write(privTar);
            ex.close();
        });
        externalCdn.createContext("/cdn/old.format-1.0.0.tar.gz", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/gzip");
            ex.sendResponseHeaders(200, oldFormatTar.length);
            ex.getResponseBody().write(oldFormatTar);
            ex.close();
        });
        externalCdn.start();
        int cdnPort = externalCdn.getAddress().getPort();

        // Public static marketplace source
        publicRemote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        String publicIndex = """
                {
                  "schema": 1,
                  "id": "pub-market",
                  "name": "Public Demo Market",
                  "updated": "2026-12-02T00:00:00Z",
                  "scripts": [
                    {
                      "id": "tuanzi.coord_hud",
                      "title": "坐标 HUD",
                      "summary": "实时显示坐标",
                      "author": "tuanzi",
                      "category": "services",
                      "tags": ["hud", "utility"],
                      "license": "MIT",
                      "readmeUrl": "readme/coord_hud.md",
                      "downloads": 500,
                      "rating": 4.9,
                      "latestVersion": "1.2.0",
                      "versions": [
                        {
                          "version": "1.2.0",
                          "releasedAt": "2026-12-01T00:00:00Z",
                          "changelog": "v2 upgrade",
                          "minModVersion": "0.1.0",
                          "mcVersions": ["26.*"],
                          "permissions": ["net"],
                          "downloadUrl": "packages/coord_hud-1.2.0.tar.gz",
                          "sha256": "%s",
                          "size": %d
                        },
                        {
                          "version": "1.0.0",
                          "releasedAt": "2026-11-01T00:00:00Z",
                          "changelog": "initial",
                          "minModVersion": "0.1.0",
                          "mcVersions": ["26.*"],
                          "permissions": ["net"],
                          "downloadUrl": "packages/coord_hud-1.0.0.tar.gz",
                          "sha256": "%s",
                          "size": %d
                        }
                      ]
                    },
                    {
                      "id": "evil.tampered_sha",
                      "title": "Tampered",
                      "summary": "bad sha",
                      "author": "evil",
                      "category": "services",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/coord_hud-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": 100
                      }]
                    },
                    {
                      "id": "evil.mismatched_manifest",
                      "title": "Bad Manifest Id",
                      "summary": "manifest id differs from index",
                      "author": "evil",
                      "category": "services",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/bad_id.tar.gz",
                        "sha256": "%s",
                        "size": %d
                      }]
                    }
                  ]
                }
                """.formatted(hudV2Sha, hudV2Tar.length, hudV1Sha, hudV1Tar.length,
                "0".repeat(64), badIdSha, badIdTar.length);

        publicRemote.createContext("/index.json", ex -> respondBytes(ex, 200, "application/json",
                publicIndex.getBytes(StandardCharsets.UTF_8)));
        publicRemote.createContext("/readme/coord_hud.md", ex -> respondBytes(ex, 200, "text/markdown",
                "# Coord HUD\n\nLive coordinates overlay.".getBytes(StandardCharsets.UTF_8)));
        publicRemote.createContext("/packages/coord_hud-1.0.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", hudV1Tar));
        publicRemote.createContext("/packages/coord_hud-1.2.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", hudV2Tar));
        publicRemote.createContext("/packages/bad_id.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", badIdTar));
        publicRemote.start();

        // Private source requiring Bearer token; downloadUrl points to externalCdn (cross-origin!)
        privateRemote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        String privateIndex = """
                {
                  "schema": 1,
                  "id": "corp-private",
                  "name": "Private Corp Source",
                  "scripts": [
                    {
                      "id": "corp.helper",
                      "title": "Corp Helper",
                      "summary": "Private keypress helper",
                      "author": "corp",
                      "category": "keypress",
                      "tags": ["private"],
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "http://127.0.0.1:%d/cdn/corp.helper-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": %d
                      }]
                    }
                  ]
                }
                """.formatted(cdnPort, privSha, privTar.length);

        privateRemote.createContext("/index.json", ex -> {
            if (!"Bearer secret-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                respondBytes(ex, 401, "application/json", "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            respondBytes(ex, 200, "application/json", privateIndex.getBytes(StandardCharsets.UTF_8));
        });
        privateRemote.start();
    }

    @Test
    void endToEndMultiSourcePreviewInstallLocalEditConflictUpdateAndUninstall() throws Exception {
        String pubUrl = "http://127.0.0.1:" + publicRemote.getAddress().getPort() + "/index.json";
        String privUrl = "http://127.0.0.1:" + privateRemote.getAddress().getPort() + "/index.json";

        // 1. Built-in source cannot be deleted (403)
        assertEquals(403, signed("DELETE", "/api/v1/marketplace/sources/official", new byte[0]).statusCode());

        // 2. Add public source (probed automatically -> adopts index name)
        HttpResponse<String> addedPub = signed("POST", "/api/v1/marketplace/sources",
                jsonBytes(Map.of("url", pubUrl)));
        assertEquals(200, addedPub.statusCode(), addedPub.body());
        JsonObject pubSource = JsonParser.parseString(addedPub.body()).getAsJsonObject();
        String pubId = pubSource.get("id").getAsString();
        assertEquals("Public Demo Market", pubSource.get("name").getAsString());

        // 3. Add private source with Bearer header; verify secret value is NEVER echoed back
        HttpResponse<String> addedPriv = signed("POST", "/api/v1/marketplace/sources",
                jsonBytes(Map.of("url", privUrl, "headers", Map.of("Authorization", "Bearer secret-token"))));
        assertEquals(200, addedPriv.statusCode(), addedPriv.body());
        assertFalse(addedPriv.body().contains("secret-token"), "secret header value must never be returned");
        JsonObject privSource = JsonParser.parseString(addedPriv.body()).getAsJsonObject();
        String privId = privSource.get("id").getAsString();
        assertEquals("Authorization", privSource.getAsJsonArray("headerNames").get(0).getAsString());

        // 4. Add a broken source (skipProbe) to verify partial-source failure resilience
        HttpResponse<String> addedBroken = signed("POST", "/api/v1/marketplace/sources",
                jsonBytes(Map.of("url", "http://127.0.0.1:1/unreachable.json", "name", "Broken", "skipProbe", true)));
        assertEquals(200, addedBroken.statusCode());
        String brokenId = JsonParser.parseString(addedBroken.body()).getAsJsonObject().get("id").getAsString();

        // 5. Catalog aggregates both healthy sources despite the broken one
        HttpResponse<String> catalogResp = signed("GET", "/api/v1/marketplace/catalog", new byte[0]);
        assertEquals(200, catalogResp.statusCode(), catalogResp.body());
        JsonObject catalog = JsonParser.parseString(catalogResp.body()).getAsJsonObject();
        assertEquals(4, catalog.get("total").getAsInt());
        assertEquals(3, catalog.getAsJsonArray("sources").size());

        // 6. Pre-install code review unpacks .tar.gz in memory without writing to macros/
        HttpResponse<String> previewResp = signed("GET",
                "/api/v1/marketplace/scripts/" + pubId + "/tuanzi.coord_hud/files?version=1.0.0", new byte[0]);
        assertEquals(200, previewResp.statusCode(), previewResp.body());
        JsonObject preview = JsonParser.parseString(previewResp.body()).getAsJsonObject();
        assertTrue(preview.get("verified").getAsBoolean());
        assertEquals(hudV1Sha, preview.get("sha256").getAsString());
        assertEquals(3, preview.getAsJsonArray("files").size());
        assertFalse(Files.exists(macrosRoot.resolve("tuanzi.coord_hud")),
                "code preview must never touch macros/");

        // 7. SHA-256 mismatch & manifest package_id mismatch are rejected (422)
        assertEquals(422, signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", pubId, "scriptId", "evil.tampered_sha"))).statusCode());
        assertEquals(422, signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", pubId, "scriptId", "evil.mismatched_manifest"))).statusCode());

        // 8. Install v1.0.0 of tuanzi.coord_hud -> lands under macros/tuanzi.coord_hud,
        // requiresTrust == true, options.trust stays untouched
        HttpResponse<String> installV1 = signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", pubId, "scriptId", "tuanzi.coord_hud", "version", "1.0.0")));
        assertEquals(200, installV1.statusCode(), installV1.body());
        JsonObject v1Result = JsonParser.parseString(installV1.body()).getAsJsonObject();
        assertTrue(v1Result.get("requiresTrust").getAsBoolean());
        assertEquals("tuanzi.coord_hud", v1Result.getAsJsonObject("macro").get("id").getAsString());
        assertTrue(options.trust.isEmpty(), "marketplace install must never silently grant trust");
        assertTrue(Files.isRegularFile(macrosRoot.resolve("tuanzi.coord_hud/index.js")));

        // 9. Installed endpoint detects available upgrade (1.0.0 -> 1.2.0)
        HttpResponse<String> installedResp = signed("GET", "/api/v1/marketplace/installed", new byte[0]);
        assertEquals(200, installedResp.statusCode());
        JsonObject installedJson = JsonParser.parseString(installedResp.body()).getAsJsonObject();
        assertEquals(1, installedJson.get("updatableCount").getAsInt());

        // 10. Simulate user editing index.js locally -> update returns 409 local_modified
        Files.writeString(macrosRoot.resolve("tuanzi.coord_hud/index.js"),
                "export function onLoad() { neo.chat.log('local edit'); }\n");
        options.autoload = new LinkedHashMap<>(Map.of("tuanzi.coord_hud", false));
        config.save();

        HttpResponse<String> blockedUpdate = signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", pubId, "scriptId", "tuanzi.coord_hud", "version", "1.2.0")));
        assertEquals(409, blockedUpdate.statusCode(), blockedUpdate.body());
        JsonObject conflictBody = JsonParser.parseString(blockedUpdate.body()).getAsJsonObject();
        assertEquals("local_modified", conflictBody.get("reason").getAsString());
        JsonArray modFiles = conflictBody.getAsJsonArray("modifiedFiles");
        assertEquals(1, modFiles.size());
        assertEquals("index.js", modFiles.get(0).getAsString());

        // 11. Force update succeeds and preserves user's autoload=false
        HttpResponse<String> forcedUpdate = signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", pubId, "scriptId", "tuanzi.coord_hud",
                        "version", "1.2.0", "force", true)));
        assertEquals(200, forcedUpdate.statusCode(), forcedUpdate.body());
        assertTrue(Files.readString(macrosRoot.resolve("tuanzi.coord_hud/index.js")).contains("v2"));
        assertFalse(options.autoload.get("tuanzi.coord_hud"), "updates must preserve persisted autoload preference");

        // 12. Install from private source whose tarball lives on cross-origin CDN -> Auth header NOT leaked
        cdnReceivedAuth.set("SENTINEL");
        HttpResponse<String> installPriv = signed("POST", "/api/v1/marketplace/install",
                jsonBytes(Map.of("sourceId", privId, "scriptId", "corp.helper")));
        assertEquals(200, installPriv.statusCode(), installPriv.body());
        assertNull(cdnReceivedAuth.get(), "private source Authorization header must never leak cross-origin");
        assertTrue(Files.isDirectory(macrosRoot.resolve("corp.helper")));

        // 13. Uninstall removes folder + provenance (and requires confirm:true)
        assertEquals(422, signed("POST", "/api/v1/marketplace/uninstall/corp.helper", new byte[0]).statusCode());
        assertEquals(204, signed("POST", "/api/v1/marketplace/uninstall/corp.helper",
                jsonBytes(Map.of("confirm", true))).statusCode());
        assertFalse(Files.exists(macrosRoot.resolve("corp.helper")));

        // 14. Direct URL install detects unmanaged local package_conflict (409) and allows overwrite
        Path unmanaged = macrosRoot.resolve("corp.helper");
        Files.createDirectories(unmanaged);
        Files.writeString(unmanaged.resolve("neomacro.json"), """
                {
                  "package_id": "corp.helper",
                  "name": "helper",
                  "version": "0.1.0",
                  "author": "corp"
                }
                """);
        Files.writeString(unmanaged.resolve("index.js"), "export function onLoad() {}\n");

        String directUrl = "http://127.0.0.1:" + externalCdn.getAddress().getPort()
                + "/cdn/corp.helper-1.0.0.tar.gz";
        HttpResponse<String> directConflict = signed("POST", "/api/v1/marketplace/install-url",
                jsonBytes(Map.of("url", directUrl, "sha256", privSha)));
        assertEquals(409, directConflict.statusCode(), directConflict.body());
        assertEquals("package_conflict",
                JsonParser.parseString(directConflict.body()).getAsJsonObject().get("reason").getAsString());

        HttpResponse<String> directOk = signed("POST", "/api/v1/marketplace/install-url",
                jsonBytes(Map.of("url", directUrl, "sha256", privSha, "overwrite", true)));
        assertEquals(200, directOk.statusCode(), directOk.body());

        // 15. Delete broken custom source succeeds (204)
        assertEquals(204, signed("DELETE", "/api/v1/marketplace/sources/" + brokenId, new byte[0]).statusCode());

        // 16. An old-format archive installs, is listed as needing migration, and never loads
        String oldUrl = "http://127.0.0.1:" + externalCdn.getAddress().getPort()
                + "/cdn/old.format-1.0.0.tar.gz";
        HttpResponse<String> oldInstall = signed("POST", "/api/v1/marketplace/install-url",
                jsonBytes(Map.of("url", oldUrl, "sha256",
                        TarGzPackageExtractor.sha256Hex(oldFormatTar))));
        assertEquals(200, oldInstall.statusCode(), oldInstall.body());
        JsonObject oldView = JsonParser.parseString(oldInstall.body()).getAsJsonObject()
                .getAsJsonObject("macro");
        assertEquals("old.format", oldView.get("id").getAsString());
        assertEquals("legacy_manifest", oldView.get("compat").getAsString());
        assertFalse(oldView.get("running").getAsBoolean(),
                "a package that predates the package model is never loaded");
        assertEquals("keypress", oldView.getAsJsonObject("legacy").get("kind").getAsString());
        // The installer wrote the archive as it is: no silent rewrite.
        assertTrue(Files.exists(macrosRoot.resolve("old.format/neomacro.yml")));
        assertFalse(Files.exists(macrosRoot.resolve("old.format/neomacro.json")));
        assertEquals(409, signed("POST", "/api/v1/macros/old.format/enable", new byte[0]).statusCode());
    }

    @Test
    void dependencyPlanInstallRollbackInUseLocateValidateAndMacroDependencyEndpoints() throws Exception {
        // ---- fixtures: a source with a dependency chain, plus a stranger source.
        byte[] libTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "tuanzi.sample_lib",
                          "name": "sample_lib",
                          "version": "1.0.0",
                          "author": "tuanzi",
                          "engines": { "neomacros": ">=0.1.0" }
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() {}\n".getBytes(StandardCharsets.UTF_8)));
        String libSha = TarGzPackageExtractor.sha256Hex(libTar);

        byte[] appTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "tuanzi.dep_app",
                          "name": "dep_app",
                          "version": "1.0.0",
                          "author": "tuanzi",
                          "dependencies": { "tuanzi.sample_lib": "^1.0.0" },
                          "engines": { "neomacros": ">=0.1.0" }
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() {}\n".getBytes(StandardCharsets.UTF_8)));
        String appSha = TarGzPackageExtractor.sha256Hex(appTar);

        byte[] heavyTar = TarGzPackageExtractor.createTarGz(Map.of(
                "neomacro.json", """
                        {
                          "package_id": "tuanzi.heavy_pkg",
                          "name": "heavy_pkg",
                          "version": "1.0.0",
                          "author": "tuanzi",
                          "engines": { "neomacros": ">=99.0.0" }
                        }
                        """.getBytes(StandardCharsets.UTF_8),
                "index.js", "export function onLoad() {}\n".getBytes(StandardCharsets.UTF_8)));
        String heavySha = TarGzPackageExtractor.sha256Hex(heavyTar);

        HttpServer depRemote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        String depIndexJson = """
                {
                  "schema": 1,
                  "id": "deps-market",
                  "name": "Deps Market",
                  "scripts": [
                    {
                      "id": "tuanzi.dep_app",
                      "title": "Dependent App",
                      "author": "tuanzi",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/dep_app-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": %d,
                        "dependencies": { "tuanzi.sample_lib": "^1.0.0" }
                      }]
                    },
                    {
                      "id": "tuanzi.sample_lib",
                      "title": "Sample Lib",
                      "author": "tuanzi",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/sample_lib-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": %d
                      }]
                    },
                    {
                      "id": "tuanzi.heavy_pkg",
                      "title": "Heavy",
                      "author": "tuanzi",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/heavy-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": %d
                      }]
                    }
                  ]
                }
                """.formatted(appSha, appTar.length, libSha, libTar.length,
                heavySha, heavyTar.length);
        depRemote.createContext("/index.json", ex -> respondBytes(ex, 200, "application/json",
                depIndexJson.getBytes(StandardCharsets.UTF_8)));
        depRemote.createContext("/packages/dep_app-1.0.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", appTar));
        depRemote.createContext("/packages/sample_lib-1.0.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", libTar));
        depRemote.createContext("/packages/heavy-1.0.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", heavyTar));
        depRemote.start();

        String strangerUrl = null;
        HttpServer strangerRemote = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        String strangerIndexJson = """
                {
                  "schema": 1,
                  "id": "stranger",
                  "name": "Stranger Source",
                  "scripts": [
                    {
                      "id": "tuanzi.sample_lib",
                      "title": "Sample Lib (stranger)",
                      "author": "tuanzi",
                      "versions": [{
                        "version": "1.0.0",
                        "downloadUrl": "packages/sample_lib-1.0.0.tar.gz",
                        "sha256": "%s",
                        "size": %d
                      }]
                    }
                  ]
                }
                """.formatted(libSha, libTar.length);
        strangerRemote.createContext("/index.json", ex -> respondBytes(ex, 200, "application/json",
                strangerIndexJson.getBytes(StandardCharsets.UTF_8)));
        strangerRemote.createContext("/packages/sample_lib-1.0.0.tar.gz",
                ex -> respondBytes(ex, 200, "application/gzip", libTar));
        strangerRemote.start();
        strangerUrl = "http://127.0.0.1:" + strangerRemote.getAddress().getPort() + "/index.json";

        try {
            // The builtin official source is repointed at the fixture server and
            // re-enabled: index-declared dependencies carry no source url, so
            // the planner resolves them from the official default — exactly the
            // path this test exercises.
            String depUrl = "http://127.0.0.1:" + depRemote.getAddress().getPort() + "/index.json";
            sourceStore.update("official", "Deps Market", depUrl, true, null, null, null);
            String sourceId = "official";

            // 1. Resolve plans the dependency first, the root last.
            HttpResponse<String> resolved = signed("POST", "/api/v1/marketplace/resolve",
                    jsonBytes(Map.of("sourceId", sourceId, "scriptId", "tuanzi.dep_app")));
            assertEquals(200, resolved.statusCode(), resolved.body());
            JsonObject plan = JsonParser.parseString(resolved.body()).getAsJsonObject();
            assertTrue(plan.get("ok").getAsBoolean());
            String planId = plan.get("planId").getAsString();
            var steps = plan.getAsJsonArray("steps");
            assertEquals(2, steps.size());
            assertEquals("tuanzi.sample_lib", steps.get(0).getAsJsonObject().get("packageId").getAsString());
            assertEquals("tuanzi.dep_app", steps.get(1).getAsJsonObject().get("packageId").getAsString());

            // 2. A collision at the root commit rolls the committed dependency back.
            Path unmanaged = macrosRoot.resolve("tuanzi.dep_app");
            Files.createDirectories(unmanaged);
            Files.writeString(unmanaged.resolve("neomacro.json"), """
                    {
                      "package_id": "tuanzi.dep_app",
                      "name": "dep_app",
                      "version": "0.1.0",
                      "author": "tuanzi"
                    }
                    """);
            Files.writeString(unmanaged.resolve("index.js"), "export function onLoad() {}\n");
            HttpResponse<String> rolledBack = signed("POST", "/api/v1/marketplace/install",
                    jsonBytes(Map.of("planId", planId)));
            assertEquals(409, rolledBack.statusCode(), rolledBack.body());
            assertEquals("package_conflict",
                    JsonParser.parseString(rolledBack.body()).getAsJsonObject().get("reason").getAsString());
            assertFalse(Files.exists(macrosRoot.resolve("tuanzi.sample_lib")),
                    "the transaction must roll back the dependency it already committed");

            // 3. Clean slate: resolve again and install the whole plan.
            deleteTree(unmanaged);
            HttpResponse<String> resolvedAgain = signed("POST", "/api/v1/marketplace/resolve",
                    jsonBytes(Map.of("sourceId", sourceId, "scriptId", "tuanzi.dep_app")));
            String planId2 = JsonParser.parseString(resolvedAgain.body()).getAsJsonObject()
                    .get("planId").getAsString();
            HttpResponse<String> installed = signed("POST", "/api/v1/marketplace/install",
                    jsonBytes(Map.of("planId", planId2)));
            assertEquals(200, installed.statusCode(), installed.body());
            JsonObject installBody = JsonParser.parseString(installed.body()).getAsJsonObject();
            assertEquals("tuanzi.dep_app", installBody.getAsJsonObject("macro").get("id").getAsString());
            assertEquals(1, installBody.getAsJsonArray("dependencies").size());
            assertEquals("tuanzi.sample_lib", installBody.getAsJsonArray("dependencies").get(0)
                    .getAsJsonObject().get("packageId").getAsString());
            assertTrue(Files.isDirectory(macrosRoot.resolve("tuanzi.sample_lib")));
            assertTrue(Files.isDirectory(macrosRoot.resolve("tuanzi.dep_app")));

            // 4. Installed entries carry the dependents index.
            HttpResponse<String> installedResp = signed("GET", "/api/v1/marketplace/installed", new byte[0]);
            assertEquals(200, installedResp.statusCode());
            var installedItems = JsonParser.parseString(installedResp.body()).getAsJsonObject()
                    .getAsJsonArray("items");
            JsonObject libItem = null;
            for (var element : installedItems) {
                JsonObject item = element.getAsJsonObject();
                if (item.get("packageId").getAsString().equals("tuanzi.sample_lib")) {
                    libItem = item;
                }
            }
            assertNotNull(libItem, "the installed lib must be listed");
            assertEquals(1, libItem.get("usedByCount").getAsInt());
            assertEquals("tuanzi.dep_app", libItem.getAsJsonArray("dependents").get(0).getAsString());

            // 5. Catalog entries expose the latest version's dependency count.
            HttpResponse<String> catalogResp = signed("GET", "/api/v1/marketplace/catalog", new byte[0]);
            assertEquals(200, catalogResp.statusCode());
            int depCount = 0;
            for (var element : JsonParser.parseString(catalogResp.body()).getAsJsonObject()
                    .getAsJsonArray("items")) {
                JsonObject item = element.getAsJsonObject();
                if (item.get("id").getAsString().equals("tuanzi.dep_app")) {
                    depCount = item.get("dependencyCount").getAsInt();
                }
            }
            assertEquals(1, depCount);

            // 6. Detail carries the dependency map on itself and each version.
            HttpResponse<String> detailResp = signed("GET",
                    "/api/v1/marketplace/scripts/" + sourceId + "/tuanzi.dep_app", new byte[0]);
            assertEquals(200, detailResp.statusCode(), detailResp.body());
            JsonObject detail = JsonParser.parseString(detailResp.body()).getAsJsonObject();
            assertEquals("^1.0.0", detail.getAsJsonObject("dependencies")
                    .get("tuanzi.sample_lib").getAsString());
            assertEquals("^1.0.0", detail.getAsJsonArray("versions").get(0).getAsJsonObject()
                    .getAsJsonObject("dependencies").get("tuanzi.sample_lib").getAsString());

            // 7. The local package reports satisfied dependencies and an empty plan.
            HttpResponse<String> depsResp = signed("GET",
                    "/api/v1/macros/tuanzi.dep_app/dependencies", new byte[0]);
            assertEquals(200, depsResp.statusCode(), depsResp.body());
            var depList = JsonParser.parseString(depsResp.body()).getAsJsonObject()
                    .getAsJsonArray("dependencies");
            assertEquals(1, depList.size());
            assertEquals("ok", depList.get(0).getAsJsonObject().get("status").getAsString());
            assertEquals("1.0.0", depList.get(0).getAsJsonObject().get("installedVersion").getAsString());

            HttpResponse<String> planResp = signed("POST",
                    "/api/v1/macros/tuanzi.dep_app/dependencies/plan", new byte[0]);
            assertEquals(200, planResp.statusCode(), planResp.body());
            assertTrue(JsonParser.parseString(planResp.body()).getAsJsonObject()
                    .get("ok").getAsBoolean());

            // 8. Uninstalling a package in use needs force.
            HttpResponse<String> inUse = signed("POST", "/api/v1/marketplace/uninstall/tuanzi.sample_lib",
                    jsonBytes(Map.of("confirm", true)));
            assertEquals(409, inUse.statusCode(), inUse.body());
            JsonObject inUseBody = JsonParser.parseString(inUse.body()).getAsJsonObject();
            assertEquals("in_use", inUseBody.get("reason").getAsString());
            assertEquals("tuanzi.dep_app", inUseBody.getAsJsonArray("dependents").get(0).getAsString());
            assertTrue(Files.exists(macrosRoot.resolve("tuanzi.sample_lib")),
                    "an in_use refusal must leave the package installed");
            assertEquals(204, signed("POST", "/api/v1/marketplace/uninstall/tuanzi.sample_lib",
                    jsonBytes(Map.of("confirm", true, "force", true))).statusCode());

            // 9. Locate finds the package across enabled sources.
            HttpResponse<String> located = signed("GET",
                    "/api/v1/marketplace/locate?id=tuanzi.dep_app", new byte[0]);
            assertEquals(200, located.statusCode(), located.body());
            assertEquals(sourceId, JsonParser.parseString(located.body()).getAsJsonObject()
                    .get("sourceId").getAsString());
            assertEquals(404, signed("GET", "/api/v1/marketplace/locate?id=ghost.none", new byte[0])
                    .statusCode());

            // 10. Field validation for the manifest dependency form.
            HttpResponse<String> valid = signed("GET",
                    "/api/v1/dependencies/validate?name=ok.name&version=*&url=https://mods.example/index.json",
                    new byte[0]);
            assertEquals(200, valid.statusCode());
            assertTrue(JsonParser.parseString(valid.body()).getAsJsonObject().get("ok").getAsBoolean());
            HttpResponse<String> invalid = signed("GET",
                    "/api/v1/dependencies/validate?name=Bad&version=abc&url=http://evil.example/x",
                    new byte[0]);
            assertEquals(200, invalid.statusCode());
            JsonObject invalidBody = JsonParser.parseString(invalid.body()).getAsJsonObject();
            assertFalse(invalidBody.get("ok").getAsBoolean());
            var problems = invalidBody.getAsJsonArray("problems");
            assertTrue(problems.contains(new com.google.gson.JsonPrimitive("invalid_name")));
            assertTrue(problems.contains(new com.google.gson.JsonPrimitive("invalid_version")));
            assertTrue(problems.contains(new com.google.gson.JsonPrimitive("invalid_url")));

            // 11. An engines range excluding this build is a 422 engines_unsatisfied.
            HttpResponse<String> heavy = signed("POST", "/api/v1/marketplace/install",
                    jsonBytes(Map.of("sourceId", sourceId, "scriptId", "tuanzi.heavy_pkg")));
            assertEquals(422, heavy.statusCode(), heavy.body());
            assertTrue(heavy.body().contains("engines_unsatisfied"), heavy.body());

            // 12. A bogus plan id is plan_stale.
            HttpResponse<String> stale = signed("POST", "/api/v1/marketplace/install",
                    jsonBytes(Map.of("planId", "no-such-plan")));
            assertEquals(409, stale.statusCode());
            assertEquals("plan_stale",
                    JsonParser.parseString(stale.body()).getAsJsonObject().get("reason").getAsString());

            // 13. A local package whose dependency names a stranger source needs consent.
            Path strangerApp = macrosRoot.resolve("tuanzi.stranger_app");
            Files.createDirectories(strangerApp);
            Files.writeString(strangerApp.resolve("neomacro.json"), """
                    {
                      "package_id": "tuanzi.stranger_app",
                      "name": "stranger_app",
                      "version": "1.0.0",
                      "author": "tuanzi",
                      "dependencies": {
                        "tuanzi.sample_lib": { "version": "^1.0.0", "url": "%s" }
                      }
                    }
                    """.formatted(strangerUrl));
            Files.writeString(strangerApp.resolve("index.js"), "export function onLoad() {}\n");

            HttpResponse<String> strangerPlan = signed("POST",
                    "/api/v1/macros/tuanzi.stranger_app/dependencies/plan", new byte[0]);
            assertEquals(200, strangerPlan.statusCode(), strangerPlan.body());
            JsonObject strangerPlanBody = JsonParser.parseString(strangerPlan.body()).getAsJsonObject();
            assertTrue(strangerPlanBody.get("ok").getAsBoolean());
            String strangerPlanId = strangerPlanBody.get("planId").getAsString();
            assertEquals(strangerUrl, strangerPlanBody.getAsJsonArray("newSources").get(0).getAsString());

            HttpResponse<String> noConsent = signed("POST",
                    "/api/v1/macros/tuanzi.stranger_app/dependencies/install",
                    jsonBytes(Map.of("planId", strangerPlanId)));
            assertEquals(409, noConsent.statusCode(), noConsent.body());
            assertEquals("source_consent_required",
                    JsonParser.parseString(noConsent.body()).getAsJsonObject().get("reason").getAsString());

            HttpResponse<String> withConsent = signed("POST",
                    "/api/v1/macros/tuanzi.stranger_app/dependencies/install",
                    jsonBytes(Map.of("planId", strangerPlanId, "acceptSources", List.of(strangerUrl))));
            assertEquals(200, withConsent.statusCode(), withConsent.body());
            assertEquals(1, JsonParser.parseString(withConsent.body()).getAsJsonObject()
                    .getAsJsonArray("installed").size());
            assertTrue(Files.isDirectory(macrosRoot.resolve("tuanzi.sample_lib")),
                    "the stranger-source dependency installed");
        } finally {
            depRemote.stop(0);
            strangerRemote.stop(0);
        }
    }

    /** Deletes a folder tree (test fixture cleanup). */
    private static void deleteTree(Path folder) throws java.io.IOException {
        try (var walk = Files.walk(folder)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                }
            });
        }
    }

    private HttpResponse<String> signed(String method, String pathWithQuery, byte[] body) throws Exception {
        String rawPath = pathWithQuery;
        String rawQuery = "";
        int q = pathWithQuery.indexOf('?');
        if (q >= 0) {
            rawPath = pathWithQuery.substring(0, q);
            rawQuery = pathWithQuery.substring(q + 1);
        }
        byte[] nonceRaw = new byte[12];
        RANDOM.nextBytes(nonceRaw);
        String nonce = B64.encodeToString(nonceRaw);
        long ts = System.currentTimeMillis() / 1000L;
        String auth = device.authorize(method, rawPath, rawQuery, body, ts, nonce);
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + panelPort + pathWithQuery))
                .header("Authorization", auth)
                .timeout(Duration.ofSeconds(15));
        if (method.equals("GET")) {
            req.GET();
        } else if (method.equals("DELETE")) {
            req.method("DELETE", HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            req.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        }
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static byte[] jsonBytes(Object obj) {
        return Jsons.stringify(obj).getBytes(StandardCharsets.UTF_8);
    }

    private static void respondBytes(com.sun.net.httpserver.HttpExchange ex, int status,
                                     String contentType, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
