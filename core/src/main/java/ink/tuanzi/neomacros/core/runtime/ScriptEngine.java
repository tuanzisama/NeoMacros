package ink.tuanzi.neomacros.core.runtime;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Engine SPI implemented by the engine module (the only GraalJS
 * implementation). The interface exists so the runtime is testable with a
 * stub engine; engine dependencies stay isolated behind it.
 *
 * <p>Contract: ES module loading for entry files and in-folder imports,
 * binding-tree injection, promise settlement scheduled onto the context
 * loop, engine exceptions translated to {@link ScriptError} (with source
 * location), and deterministic disposal.</p>
 */
public interface ScriptEngine extends AutoCloseable {

    /** The shape of one export of the last imported module. */
    enum ExportKind {
        /** No such export. */
        MISSING,
        /** An exported function. */
        FUNCTION,
        /** An exported value that is not callable. */
        VALUE
    }

    /**
     * Opens an execution session for one script context. {@code moduleRoot}
     * is the script folder the session's module files must stay inside: the
     * engine confines real module resolution to that tree, so imports cannot
     * escape the loading module's folder.
     */
    EngineSession openSession(ScriptContext context, Path moduleRoot) throws ScriptError;

    /**
     * Opens an execution session that can also import the given dependency
     * packages: bare specifiers ({@code <id>}, {@code <id>/<sub>}) resolve
     * onto these folders behind the same sandbox, everything else stays
     * confined to {@code moduleRoot}. The default ignores the packages —
     * stub engines need no change; the real engine maps them.
     */
    default EngineSession openSession(ScriptContext context, Path moduleRoot,
                                      Map<String, ModulePackage> packages) throws ScriptError {
        return openSession(context, moduleRoot);
    }

    /** Drops the module cache; the next import re-executes every module (reload semantics). */
    void clearModuleCache();

    /** Closes the engine and all sessions opened through it. */
    @Override
    void close();

    /**
     * Per-context execution surface. Every method runs on the context's event
     * loop thread (callers funnel through {@link ScriptContext#loop()});
     * promise settlements the engine schedules must go through the same
     * loop's executor.
     */
    interface EngineSession extends AutoCloseable {

        /** Injects the binding tree (the {@code neo.*} roots) into the engine context. */
        void installBindings(Map<String, Object> bindings) throws ScriptError;

        /** Imports one ES module and runs its top-level code. */
        void importModule(String moduleName, Path sourceFile) throws ScriptError;

        /**
         * Reads one object-valued export of the last imported module as a
         * neutral map. Engines that cannot read exports return an empty map.
         */
        default Map<String, Object> readExportedData(String exportName) throws ScriptError {
            return Map.of();
        }

        /**
         * What the last imported module exports under one name. Reserved-name
         * checks care about presence whatever the type; lifecycle hooks must
         * be functions, so a present non-function is told apart from an
         * absent export.
         */
        default ExportKind exportKind(String exportName) throws ScriptError {
            return ExportKind.MISSING;
        }

        /** Whether the last imported module exports a member with this name, whatever its value. */
        default boolean hasExport(String exportName) throws ScriptError {
            return exportKind(exportName) != ExportKind.MISSING;
        }

        /**
         * Invokes one function-valued export of the last imported module with
         * the given arguments, and settles once the call and the promise it
         * returned (if any) have settled. Completes with false when the
         * module does not export an executable member of that name; completes
         * exceptionally with {@link ScriptError} when the call throws or the
         * promise rejects. The future itself never times out: the caller
         * bounds the wait.
         */
        default java.util.concurrent.CompletableFuture<Boolean> invokeExportAwait(
                String exportName, Object... args) {
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        }

        /**
         * The guest file:line:column of the most recent call into the host
         * that crossed a registration shim ({@code neo.events.on} and
         * friends), or null when none was captured. The registration gate
         * uses it to tell which file a registration was written in. Engines
         * without call-site capture return null.
         */
        default String lastGuestCallSite() {
            return null;
        }

        /**
         * Invokes one member of the last imported module's {@code export}
         * object (the service channel's target), waiting for the returned
         * promise. The arguments are neutral data (as produced by the
         * binding layer's snapshot); the result completes with neutral data
         * — plain maps, lists, strings, numbers, booleans, null. A failure
         * completes exceptionally with {@link ServiceFailure}
         * ({@code remote_error} carrying the service-side message and stack;
         * {@code unknown_method} when the member is missing or not callable;
         * {@code not_transferable} when an argument or the result cannot
         * cross). The future itself never times out: the caller bounds the
         * wait.
         */
        default java.util.concurrent.CompletableFuture<Object> callExportMember(
                String export, String member, Object[] args) {
            java.util.concurrent.CompletableFuture<Object> failed =
                    new java.util.concurrent.CompletableFuture<>();
            failed.completeExceptionally(new ScriptError(
                    "this engine does not support service calls"));
            return failed;
        }

        /**
         * The members of the last imported module's {@code export} object as
         * neutral descriptors ({@code {name, function}} entries, function
         * telling whether the member is callable); engines without export
         * inspection return an empty list.
         */
        default java.util.List<Map<String, Object>> listExportMembers(String export) {
            return java.util.List.of();
        }

        /**
         * Evaluates one REPL expression in the session's global scope with
         * script semantics: top-level {@code let/const/function} persist in
         * the global lexical environment across evaluations, and a promise
         * completion value is awaited before the outcome is returned.
         * Guest-level failures (the expression threw) are reported through
         * {@link EvalOutcome}; engine or transport failures (busy loop,
         * unsupported engine) throw {@link ScriptError}.
         */
        default EvalOutcome eval(String expression) throws ScriptError {
            throw new ScriptError("this engine does not support REPL evaluation");
        }
    }
}
