package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.version.SemverRange;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Resolves one package's declared dependencies to the entries on disk: the
 * full transitive closure, local-first (the folder must sit in the macros
 * root), with every version checked against the declared range. Loading
 * turns the result into the session's import mapping; installing missing
 * pieces is the marketplace's job (Phase 4) — here a gap is a structured
 * load failure.
 */
public final class DependencyResolver {

    /** How deep a dependency chain the host follows. */
    public static final int MAX_DEPTH = 16;

    private DependencyResolver() {
    }

    /**
     * The closure of {@code root}: every package reachable through the
     * manifests' {@code dependencies}, in discovery order, each checked
     * against the range the importer declared. {@code byId} resolves a
     * package id to its entry (the module manager's cached discovery).
     *
     * @throws ScriptError with a {@code dependency_*} code when a dependency
     *                     is missing, too old or too new, or the chain is
     *                     deeper than {@link #MAX_DEPTH}
     */
    public static Map<String, ScriptEntry> closure(ScriptEntry root,
                                                   Function<String, Optional<ScriptEntry>> byId) {
        Map<String, ScriptEntry> resolved = new LinkedHashMap<>();
        collect(root, byId, resolved, 0);
        return resolved;
    }

    private static void collect(ScriptEntry importer, Function<String, Optional<ScriptEntry>> byId,
                                Map<String, ScriptEntry> resolved, int depth) {
        if (depth > MAX_DEPTH) {
            throw new ScriptError("dependency chain of '" + importer.id() + "' is deeper than "
                    + MAX_DEPTH + " levels", null, null, null, null, ScriptError.DEPENDENCY_DEPTH);
        }
        Map<String, MacroManifest.Dependency> declared = importer.manifest().dependencies();
        // Deterministic order: the manifests keep declaration order.
        for (Map.Entry<String, MacroManifest.Dependency> dependency : declared.entrySet()) {
            String id = dependency.getKey();
            if (resolved.containsKey(id)) {
                continue;
            }
            ScriptEntry entry = byId.apply(id)
                    .orElseThrow(() -> new ScriptError("package '" + id + "' (required by '"
                            + importer.id() + "'"
                            + (dependency.getValue().url().isEmpty() ? "" : " from "
                                    + dependency.getValue().url())
                            + ") is not installed; install it, or remove the dependency",
                            null, null, null, null, ScriptError.DEPENDENCY_MISSING));
            if (entry.needsMigration()) {
                throw new ScriptError("package '" + id + "' (required by '" + importer.id()
                        + "') predates NeoMacros 0.9 and must be migrated first",
                        null, null, null, null, ScriptError.DEPENDENCY_MISSING);
            }
            String range = dependency.getValue().range();
            if (!SemverRange.parse(range, "'" + id + "' as required by '" + importer.id() + "'")
                    .matches(entry.manifest().version())) {
                throw new ScriptError("package '" + id + "' is version " + entry.manifest().version()
                        + " but '" + importer.id() + "' requires " + range,
                        null, null, null, null, ScriptError.DEPENDENCY_VERSION);
            }
            resolved.put(id, entry);
            collect(entry, byId, resolved, depth + 1);
        }
    }

    /** The dependency ids of one entry, in declaration order (tests and registries). */
    public static List<String> idsOf(ScriptEntry entry) {
        return List.copyOf(entry.manifest().dependencies().keySet());
    }
}
