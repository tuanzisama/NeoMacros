package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.runtime.ScriptContext;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lifecycle-hook surface of the engine against a real ES module:
 * {@link ScriptEngine.EngineSession#hasExport(String)} sees every export
 * whatever its type, and {@link ScriptEngine.EngineSession#invokeExportAwait(String, Object...)}
 * settles only once the returned promise settled.
 */
class LifecycleExportTest {

    @TempDir
    Path scriptsDir;

    private ScriptThreadPool pool;
    private ScriptRuntime runtime;
    private GraalJsEngine engine;
    private ScriptEngine.EngineSession session;
    private ScriptContext context;

    @BeforeEach
    void setUp() {
        pool = new ScriptThreadPool(2);
        engine = new GraalJsEngine();
        runtime = new ScriptRuntime(engine, null,
                new EventCatalog(), new EventBus(new EventCatalog(), Runnable::run), pool, 500);
        context = runtime.createContext("lifecycle-exports");
        session = engine.openSession(context, scriptsDir);
    }

    @AfterEach
    void tearDown() {
        runtime.close();
        pool.close();
    }

    /** Imports one entry module and returns the session (for chaining). */
    private ScriptEngine.EngineSession load(String source) throws Exception {
        Path entry = Files.writeString(scriptsDir.resolve("index.js"), source);
        session.importModule("index", entry);
        return session;
    }

    @Test
    void hasExportSeesFunctionsAndValuesAlike() throws Exception {
        load("export function onLoad() {}\n"
                + "export const meaning = 42;\n"
                + "export function helper() {}\n");

        assertEquals(ScriptEngine.ExportKind.FUNCTION, session.exportKind("onLoad"));
        assertEquals(ScriptEngine.ExportKind.VALUE, session.exportKind("meaning"),
                "a non-function export is present but not callable");
        assertEquals(ScriptEngine.ExportKind.FUNCTION, session.exportKind("helper"));
        assertEquals(ScriptEngine.ExportKind.MISSING, session.exportKind("startup"));
        assertEquals(ScriptEngine.ExportKind.MISSING, session.exportKind("dispose"));
        assertEquals(ScriptEngine.ExportKind.MISSING, session.exportKind("onUnload"));

        assertTrue(session.hasExport("meaning"), "presence does not depend on the type");
        assertFalse(session.hasExport("startup"));
    }

    @Test
    void aSyncHookSettlesOnceTheCallReturns() throws Exception {
        load("export function onInstall() { globalThis.installs = (globalThis.installs || 0) + 1; }\n");

        assertTrue(session.invokeExportAwait("onInstall").get(5, TimeUnit.SECONDS));
        assertEquals(1, ((Number) session.eval("installs").value().get("v")).intValue());
    }

    @Test
    void anAsyncHookSettlesWhenItsPromiseResolves() throws Exception {
        load("export function onUpdate(previous) {\n"
                + "  return new Promise((resolve) => {\n"
                + "    Promise.resolve().then(() => { globalThis.previous = previous; resolve(); });\n"
                + "  });\n"
                + "}\n");

        assertTrue(session.invokeExportAwait("onUpdate", "1.2.0").get(5, TimeUnit.SECONDS));
        assertEquals("1.2.0", session.eval("previous").value().get("v"));
    }

    @Test
    void aRejectionCompletesTheFutureExceptionally() throws Exception {
        load("export function onUnload() { return Promise.reject(new Error('cleanup failed')); }\n");

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> session.invokeExportAwait("onUnload").get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof ScriptError, String.valueOf(failure.getCause()));
        assertTrue(failure.getCause().getMessage().contains("cleanup failed"),
                failure.getCause().getMessage());
    }

    @Test
    void aSyncThrowCompletesTheFutureExceptionally() throws Exception {
        load("export function onLoad() { throw new Error('sync boom'); }\n");

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> session.invokeExportAwait("onLoad").get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof ScriptError, String.valueOf(failure.getCause()));
        assertTrue(failure.getCause().getMessage().contains("sync boom"),
                failure.getCause().getMessage());
    }

    @Test
    void aNeverSettlingHookLeavesTheFuturePending() throws Exception {
        load("export function onInstall() { return new Promise(() => {}); }\n");

        var pending = session.invokeExportAwait("onInstall");

        assertThrows(TimeoutException.class, () -> pending.get(300, TimeUnit.MILLISECONDS));
        assertFalse(pending.isDone());
    }

    @Test
    void aMissingOrNonFunctionExportAnswersFalse() throws Exception {
        load("export const notAFunction = 1;\n");

        assertFalse(session.invokeExportAwait("missing").get(5, TimeUnit.SECONDS));
        assertFalse(session.invokeExportAwait("notAFunction").get(5, TimeUnit.SECONDS));
    }

    @Test
    void anImportStuckOnTopLevelAwaitFailsWithTheOnloadHint() throws Exception {
        Path stuck = Files.writeString(scriptsDir.resolve("stuck.js"),
                "await new Promise(() => {});\n");
        try (ScriptThreadPool shortPool = new ScriptThreadPool(1);
             ScriptRuntime shortRuntime = new ScriptRuntime(new GraalJsEngine(1), null,
                     new EventCatalog(), new EventBus(new EventCatalog(), Runnable::run), shortPool, 500)) {
            ScriptEngine.EngineSession shortSession = shortRuntime.engine()
                    .openSession(shortRuntime.createContext("stuck"), scriptsDir);

            ScriptError error = assertThrows(ScriptError.class,
                    () -> shortSession.importModule("stuck", stuck));

            assertTrue(error.getMessage().contains("module import did not settle within 1s: " + stuck),
                    error.getMessage());
            assertTrue(error.getMessage().contains("top-level await never finished"), error.getMessage());
            assertTrue(error.getMessage().contains("put it in onLoad(...)"), error.getMessage());
        }
    }
}
