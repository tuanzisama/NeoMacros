package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dependency closure resolver: declaration order, transitive closure,
 * and the three structured failures (missing, unsatisfied range, chain too
 * deep). Missing and unsatisfied ranges also carry engine-level integration
 * coverage; these unit cases pin the resolver itself.
 */
class DependencyResolverTest {

    private static ScriptEntry entry(String id, String version, String... dependencies) {
        Map<String, MacroManifest.Dependency> deps = new LinkedHashMap<>();
        int dot = id.indexOf('.');
        for (String dependency : dependencies) {
            String range = ">=0.0.0";
            int colon = dependency.indexOf(':');
            if (colon >= 0) {
                range = dependency.substring(colon + 1);
                dependency = dependency.substring(0, colon);
            }
            deps.put(dependency, MacroManifest.Dependency.of(range));
        }
        MacroManifest manifest = new MacroManifest(id, id.substring(dot + 1), version,
                id.substring(0, dot), "", "", "", "", "", Map.of(), null, deps, Map.of(),
                MacroManifest.Engines.EMPTY, java.util.List.of(), java.util.List.of());
        Path folder = Path.of("macros", id);
        return new ScriptEntry(folder, manifest, null, folder.resolve("index.js"));
    }

    @Test
    void theClosureFollowsDeclarationsTransitivelyInOrder() {
        ScriptEntry root = entry("test.app", "1.0.0", "test.lib:*");
        ScriptEntry lib = entry("test.lib", "1.2.0", "test.base:^1.0.0", "test.other:2.x");
        ScriptEntry base = entry("test.base", "1.0.0");
        ScriptEntry other = entry("test.other", "2.3.0");
        Map<String, ScriptEntry> closure = DependencyResolver.closure(root,
                id -> Optional.ofNullable(Map.of(
                        "test.app", root, "test.lib", lib,
                        "test.base", base, "test.other", other).get(id)));
        // Discovery order, self excluded, shared dependencies visited once.
        assertEquals(java.util.List.of("test.lib", "test.base", "test.other"), closure.keySet().stream().toList());
    }

    @Test
    void aMissingDependencyFailsWithItsRequiredBy() {
        ScriptEntry root = entry("test.app", "1.0.0", "test.ghost:^1.0.0");
        ScriptError error = assertThrows(ScriptError.class,
                () -> DependencyResolver.closure(root, id -> Optional.empty()));
        assertEquals(ScriptError.DEPENDENCY_MISSING, error.code());
        assertTrue(error.getMessage().contains("'test.ghost'"), error.getMessage());
        assertTrue(error.getMessage().contains("required by 'test.app'"), error.getMessage());
    }

    @Test
    void anUnsatisfiedRangeFailsWithBothVersions() {
        ScriptEntry root = entry("test.app", "1.0.0", "test.lib:~1.0.0");
        ScriptEntry lib = entry("test.lib", "1.9.0");
        ScriptError error = assertThrows(ScriptError.class,
                () -> DependencyResolver.closure(root, id -> Optional.of(lib)));
        assertEquals(ScriptError.DEPENDENCY_VERSION, error.code());
        assertTrue(error.getMessage().contains("is version 1.9.0"), error.getMessage());
        assertTrue(error.getMessage().contains("requires ~1.0.0"), error.getMessage());
    }

    @Test
    void aChainDeeperThanTheLimitFails() {
        // A straight chain: root -> c01 -> ... -> c20 (one past the limit).
        ScriptEntry root = entry("test.app", "1.0.0", "test.c01:*");
        Map<String, ScriptEntry> world = new LinkedHashMap<>();
        world.put("test.app", root);
        for (int i = 1; i <= 20; i++) {
            String id = String.format("test.c%02d", i);
            String[] dependencies = i < 20
                    ? new String[] {String.format("test.c%02d:*", i + 1)} : new String[0];
            world.put(id, entry(id, "1.0.0", dependencies));
        }
        ScriptError error = assertThrows(ScriptError.class,
                () -> DependencyResolver.closure(root, id -> Optional.ofNullable(world.get(id))));
        assertEquals(ScriptError.DEPENDENCY_DEPTH, error.code());
        assertTrue(error.getMessage().contains("deeper than 16"), error.getMessage());
    }

    @Test
    void aCycleResolvesOnceAndDoesNotRecurse() {
        ScriptEntry root = entry("test.app", "1.0.0", "test.a:*");
        ScriptEntry a = entry("test.a", "1.0.0", "test.b:*");
        ScriptEntry b = entry("test.b", "1.0.0", "test.a:*");
        Map<String, ScriptEntry> closure = DependencyResolver.closure(root,
                id -> Optional.ofNullable(Map.of("test.app", root, "test.a", a,
                        "test.b", b).get(id)));
        assertEquals(java.util.List.of("test.a", "test.b"), closure.keySet().stream().toList());
    }
}
