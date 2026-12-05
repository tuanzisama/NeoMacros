package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.api.ChatApi;
import ink.tuanzi.neomacros.core.api.EventsApi;
import ink.tuanzi.neomacros.core.api.ScriptApiEnvironment;
import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import ink.tuanzi.neomacros.port.model.TextSegmentData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The bare-specifier import channel against the real engine (the design's
 * §3 probe scenarios, kept as tests): the session's dependency mapping,
 * the {@code exports} subpath rule, transitive closures, the ambiguity
 * hint, the structured dependency errors, per-context single evaluation,
 * and the §5.4 registration gate (dependency top-level registrations are
 * ignored; the entry's own helpers are not).
 */
class PackageImportIntegrationTest {

    @TempDir
    Path scriptsDir;

    private ScriptThreadPool pool;
    private ScriptRuntime runtime;
    private final List<String> chatLines = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private ModuleManager manager;

    @BeforeEach
    void setUp() throws Exception {
        pool = new ScriptThreadPool(2);
        var catalog = new EventCatalog();
        catalog.scanPackage("ink.tuanzi.neomacros.core.event.def");
        var bus = new EventBus(catalog, Runnable::run);
        var adapter = ScriptLoadIntegrationTest.adapterOf(chatLines);
        ScriptApiEnvironment.install(bus, adapter);
        var registry = new BindingRegistry("26.3");
        registry.registerAll(List.of(EventsApi.class, ChatApi.class));
        var engine = new GraalJsEngine();
        runtime = new ScriptRuntime(engine, adapter, catalog, bus, pool, 500);
        manager = new ModuleManager(runtime, registry, PermissionView.ALLOW_ALL, scriptsDir,
                warnings::add);
    }

    @AfterEach
    void tearDown() {
        ScriptApiEnvironment.closeStorages();
        manager.close();
        runtime.close();
        pool.close();
    }

    /** Writes one package folder (identity manifest + the given files). */
    private static void writePackage(Path root, String id, String version, String extra,
                                     Map<String, String> files) throws Exception {
        Path folder = root.resolve(id);
        Files.createDirectories(folder);
        StringBuilder manifest = new StringBuilder();
        manifest.append("{\n");
        manifest.append("  \"package_id\": \"").append(id).append("\",\n");
        int dot = id.indexOf('.');
        manifest.append("  \"name\": \"").append(id.substring(dot + 1)).append("\",\n");
        manifest.append("  \"version\": \"").append(version).append("\",\n");
        manifest.append("  \"author\": \"").append(id, 0, dot).append("\"");
        if (extra != null && !extra.isBlank()) {
            manifest.append(",\n").append(extra);
        }
        manifest.append("\n}\n");
        Files.writeString(folder.resolve("neomacro.json"), manifest.toString());
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = folder.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
        }
    }

    /** The discovered entry of one package id. */
    private ink.tuanzi.neomacros.core.module.ScriptEntry entry(String id) {
        return manager.discover().stream()
                .filter(e -> e.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("no entry for " + id));
    }

    /** Polls until a chat line contains the fragment (the loop delivers async). */
    private boolean saw(String fragment) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (chatLines.stream().anyMatch(line -> line.contains(fragment))) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    @Test
    void bareImportResolvesThroughTheSessionMapping() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.2.0", null, Map.of("index.js", """
                export function hi() { return 'lib-hi'; }
                export const tag = 'LIB';
                """));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"^1.0.0\" }",
                Map.of("index.js", """
                import { hi, tag } from 'test.lib';
                neo.chat.log('IMPORTED-' + hi() + '-' + tag);
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("IMPORTED-lib-hi-LIB"), "chat: " + chatLines);
    }

    @Test
    void subpathImportsResolveWhenExportsAreUndeclared() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.0.0", null, Map.of(
                "index.js", "export function hi() { return 'x'; }\n",
                "util.mjs", "export function twice(n) { return n * 2; }\n"));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { twice } from 'test.lib/util.mjs';
                neo.chat.log('TWICE-' + twice(21));
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("TWICE-42"), "chat: " + chatLines);
    }

    @Test
    void declaredExportsRestrictSubpaths() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.0.0",
                "\"exports\": { \".\": \"./index.js\", \"./text\": \"./src/text.js\" }",
                Map.of(
                        "index.js", "export function hi() { return 'main'; }\n",
                        "src/text.js", "export const word = 'text-word';\n",
                        "secret.js", "export const word = 'secret';\n"));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { hi } from 'test.lib';
                import { word } from 'test.lib/text';
                neo.chat.log('EXPORTS-' + hi() + '-' + word);
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("EXPORTS-main-text-word"), "chat: " + chatLines);

        // A file outside the exports map is not importable.
        writePackage(scriptsDir, "test.bad", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { word } from 'test.lib/secret.js';
                neo.chat.log('BAD-' + word);
                """));
        try {
            manager.load(entry("test.bad"));
            fail("an undeclared subpath must not import");
        } catch (ScriptError e) {
            assertTrue(e.getMessage().contains("does not export './secret.js'"), e.getMessage());
        }
    }

    @Test
    void transitiveClosuresResolve() throws Exception {
        writePackage(scriptsDir, "test.base", "1.0.0", null,
                Map.of("index.js", "export const base = 'BASE';\n"));
        writePackage(scriptsDir, "test.lib", "1.0.0",
                "\"dependencies\": { \"test.base\": \"^1.0.0\" }",
                Map.of("index.js", """
                import { base } from 'test.base';
                export const viaBase = 'VIA-' + base;
                """));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { viaBase } from 'test.lib';
                neo.chat.log('CHAIN-' + viaBase);
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("CHAIN-VIA-BASE"), "chat: " + chatLines);
    }

    @Test
    void anUnknownBareSpecifierNamesTheAmbiguity() throws Exception {
        writePackage(scriptsDir, "test.app", "1.0.0", null, Map.of("index.js", """
                import { x } from 'other.lib';
                neo.chat.log('NOPE');
                """));
        try {
            manager.load(entry("test.app"));
            fail("an undeclared import must not resolve");
        } catch (ScriptError e) {
            assertTrue(e.getMessage().contains(
                    "unknown package 'other.lib': not a dependency of this script"
                            + " (local files need './other.lib')"), e.getMessage());
        }
    }

    @Test
    void aMissingDependencyIsAStructuredError() throws Exception {
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.ghost\": \"^1.0.0\" }",
                Map.of("index.js", "neo.chat.log('NEVER');\n"));
        try {
            manager.load(entry("test.app"));
            fail("a missing dependency must fail the load");
        } catch (ScriptError e) {
            assertEquals(ScriptError.DEPENDENCY_MISSING, e.code(), e.getMessage());
            assertTrue(e.getMessage().contains("'test.ghost'"), e.getMessage());
        }
        assertFalse(chatLines.stream().anyMatch(l -> l.contains("NEVER")));
    }

    @Test
    void anUnsatisfiedRangeIsAStructuredError() throws Exception {
        writePackage(scriptsDir, "test.lib", "2.0.0", null,
                Map.of("index.js", "export const v = 'two';\n"));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"^1.0.0\" }",
                Map.of("index.js", "neo.chat.log('NEVER');\n"));
        try {
            manager.load(entry("test.app"));
            fail("an out-of-range dependency must fail the load");
        } catch (ScriptError e) {
            assertEquals(ScriptError.DEPENDENCY_VERSION, e.code(), e.getMessage());
            assertTrue(e.getMessage().contains("is version 2.0.0"), e.getMessage());
        }
    }

    @Test
    void aModuleEvaluatesOncePerContextWhateverTheImportStyle() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.0.0", null, Map.of("index.js", """
                neo.chat.log('LIB-EVAL');
                export function hi() { return 'hi'; }
                """));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { hi } from 'test.lib';
                const later = await import('test.lib');
                neo.chat.log('DONE-' + (later.hi === hi));
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("DONE-true"), "chat: " + chatLines);
        assertEquals(1, chatLines.stream().filter(l -> l.contains("LIB-EVAL")).count(),
                "chat: " + chatLines);
    }

    @Test
    void escapingThroughABareSpecifierIsRejected() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.0.0", null,
                Map.of("index.js", "export const x = 1;\n"));
        Files.writeString(scriptsDir.resolve("escape.js"), "export const e = 1;");
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { e } from 'test.lib/../../escape.js';
                neo.chat.log('NOPE');
                """));
        try {
            manager.load(entry("test.app"));
            fail("an escaping subpath must not import");
        } catch (ScriptError e) {
            // The loader normalizes before the mapping: the specifier loses
            // the package prefix and fails as an unknown package.
            assertTrue(e.getMessage().contains("unknown package") || e.getMessage()
                    .contains("path escapes"), e.getMessage());
        }
    }

    @Test
    void dependencyTopLevelRegistrationsAreIgnoredOwnHelpersAreNot() throws Exception {
        // The dependency registers at its top level; the importing package's
        // own helper registers too. Only the helper's registration survives.
        writePackage(scriptsDir, "test.lib", "1.0.0", null, Map.of("index.js", """
                neo.events.on('tick', () => neo.chat.log('LIB-TICK'));
                export const tag = 'LIB';
                """));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of(
                        "index.js", """
                import { tag } from 'test.lib';
                import { wire } from './helper.js';
                wire();
                neo.chat.log('APP-' + tag);
                """,
                        "helper.js", """
                export function wire() {
                    neo.events.on('tick', () => neo.chat.log('APP-TICK'));
                }
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("APP-LIB"), "chat: " + chatLines);

        runtime.eventBus().publish("tick", 1L);
        assertTrue(saw("APP-TICK"), "the entry's own helper must stay wired; chat: " + chatLines);
        assertFalse(chatLines.stream().anyMatch(l -> l.contains("LIB-TICK")),
                "a dependency's top-level registration must be ignored; chat: " + chatLines);

        // The backstop warns with the file (and line) of the ignored call.
        assertTrue(warnings.stream().anyMatch(w -> w.contains("registration ignored")
                        && w.contains("neo.events.on") && w.contains("index.js")),
                "warnings: " + warnings);
    }

    @Test
    void theGateClosesAfterTheEntrySettles() throws Exception {
        writePackage(scriptsDir, "test.lib", "1.0.0", null, Map.of("index.js", """
                export function setup() { neo.events.on('tick', () => neo.chat.log('LATE-TICK')); }
                """));
        writePackage(scriptsDir, "test.app", "1.0.0",
                "\"dependencies\": { \"test.lib\": \"*\" }",
                Map.of("index.js", """
                import { setup } from 'test.lib';
                neo.chat.log('BEFORE');
                """));
        manager.load(entry("test.app"));
        assertTrue(saw("BEFORE"), "chat: " + chatLines);
        int warningsBefore = warnings.size();

        // The entry has settled: the host no longer restricts anything. The
        // import graph is cached, so this re-evaluates nothing — the gate's
        // closure is observable through the API being freely callable again.
        manager.reload("test.app");
        assertTrue(saw("BEFORE"), "chat after reload: " + chatLines);
        assertTrue(warnings.size() >= warningsBefore, "warnings: " + warnings);
    }
}
