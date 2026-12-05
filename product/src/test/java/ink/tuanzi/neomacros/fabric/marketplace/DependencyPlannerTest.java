package ink.tuanzi.neomacros.fabric.marketplace;

import ink.tuanzi.neomacros.core.config.MarketplaceSettings;
import ink.tuanzi.neomacros.core.marketplace.MarketplaceIndex;
import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.fabric.marketplace.dependency.DependencyPlanner;
import ink.tuanzi.neomacros.fabric.marketplace.dependency.ResolvePlan;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The planner's decision table over a fake context: local-first reuse,
 * fresh installs in dependency-first order, replace conflicts, the size
 * cap, and stranger-source consent.
 */
class DependencyPlannerTest {

    // ---- the fake context -----------------------------------------------------

    /** In-memory planner world: locals, sources, per-source scripts, probe results. */
    private static final class FakeContext implements DependencyPlanner.Context {
        final Map<String, DependencyPlanner.LocalPackage> locals = new LinkedHashMap<>();
        final Map<String, MarketplaceSourceStore.SourceRecord> sources = new LinkedHashMap<>();
        final Map<String, MarketplaceSourceStore.SourceRecord> sourcesByUrl = new LinkedHashMap<>();
        final Map<String, Map<String, MarketplaceIndex.ScriptItem>> scriptsBySource =
                new LinkedHashMap<>();
        final Map<String, MarketplaceIndex.Index> probes = new LinkedHashMap<>();

        @Override
        public DependencyPlanner.LocalPackage local(String packageId) {
            return locals.get(packageId);
        }

        @Override
        public List<DependencyPlanner.LocalPackage> locals() {
            return List.copyOf(locals.values());
        }

        @Override
        public MarketplaceIndex.ScriptItem scriptOf(String sourceId, String scriptId) {
            Map<String, MarketplaceIndex.ScriptItem> scripts = scriptsBySource.get(sourceId);
            return scripts == null ? null : scripts.get(scriptId);
        }

        @Override
        public MarketplaceSourceStore.SourceRecord source(String sourceId) {
            return sources.get(sourceId);
        }

        @Override
        public MarketplaceSourceStore.SourceRecord sourceByUrl(String url) {
            return sourcesByUrl.get(url);
        }

        @Override
        public MarketplaceIndex.Index probe(String url) {
            return probes.get(url);
        }
    }

    private static MacroManifest manifest(String packageId, String version,
                                          Map<String, MacroManifest.Dependency> dependencies) {
        String author = packageId.substring(0, packageId.indexOf('.'));
        String name = packageId.substring(packageId.indexOf('.') + 1);
        return new MacroManifest(packageId, name, version, author, "", "", "", "", "",
                Map.of(), ScriptMeta.Lifecycle.WORLD, dependencies, Map.of(),
                MacroManifest.Engines.EMPTY, List.of(), List.of());
    }

    private static MarketplaceIndex.VersionItem version(String number, String downloadUrl,
                                                        Map<String, String> dependencies) {
        return new MarketplaceIndex.VersionItem(number, "", "", "", List.of(), List.of(),
                downloadUrl, "a".repeat(64), 100, List.of(), dependencies, Map.of());
    }

    private static MarketplaceIndex.ScriptItem script(String id,
                                                      List<MarketplaceIndex.VersionItem> versions) {
        return new MarketplaceIndex.ScriptItem(id, id, "", id, "", List.of(), "", "", "", "",
                "", null, 0, null, "", versions.get(0).version(), List.of(), versions);
    }

    private static MarketplaceSourceStore.SourceRecord source(String id, String url) {
        return new MarketplaceSourceStore.SourceRecord(id, id, url, true, false, 0,
                Map.of(), 0L);
    }

    private static DependencyPlanner planner(FakeContext context, int maxDependencyCount) {
        MarketplaceSettings settings = new MarketplaceSettings();
        settings.maxDependencyCount = maxDependencyCount;
        return new DependencyPlanner(context, () -> settings);
    }

    private static void putScript(FakeContext context, String sourceId,
                                  MarketplaceIndex.ScriptItem item) {
        context.scriptsBySource.computeIfAbsent(sourceId, key -> new LinkedHashMap<>())
                .put(item.id(), item);
    }

    private static final MarketplaceSourceStore.SourceRecord OFFICIAL =
            source("official", "https://official.example/index.json");

    // ---- cases ----------------------------------------------------------------

    @Test
    void reusesAnInstalledPackageThatSatisfiesTheConstraint() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        context.locals.put("tuanzi.base",
                new DependencyPlanner.LocalPackage("tuanzi.base", "1.2.0",
                        manifest("tuanzi.base", "1.2.0", Map.of())));
        putScript(context, "official", script("tuanzi.app", List.of(version("1.0.0",
                "https://official.example/app.tar.gz", Map.of("tuanzi.base", "^1.0.0")))));

        ResolvePlan plan = planner(context, 32).planRemote("official", "tuanzi.app", null);
        assertTrue(plan.ok(), String.valueOf(plan.problems()));
        assertEquals(2, plan.steps().size());
        ResolvePlan.ResolveStep base = plan.steps().stream()
                .filter(step -> step.packageId().equals("tuanzi.base"))
                .findFirst().orElseThrow();
        assertEquals(ResolvePlan.ResolveStep.SATISFIED, base.action());
        assertEquals("1.2.0", base.installedVersion());
        assertEquals("tuanzi.app", base.requiredBy().get(0));
        assertNull(base.downloadUrl(), "a satisfied step downloads nothing");
    }

    @Test
    void installsFreshDependenciesBeforeTheirImporters() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        putScript(context, "official", script("tuanzi.app", List.of(version("1.0.0",
                "https://official.example/app.tar.gz", Map.of("tuanzi.mid", "^1.0.0")))));
        putScript(context, "official", script("tuanzi.mid", List.of(version("1.4.0",
                "https://official.example/mid.tar.gz", Map.of("tuanzi.base", "^2.0.0")))));
        putScript(context, "official", script("tuanzi.base", List.of(
                version("2.1.0", "https://official.example/base-2.tar.gz", Map.of()),
                version("1.9.0", "https://official.example/base-1.tar.gz", Map.of()))));

        ResolvePlan plan = planner(context, 32).planRemote("official", "tuanzi.app", null);
        assertTrue(plan.ok(), String.valueOf(plan.problems()));
        List<String> order = plan.steps().stream()
                .map(ResolvePlan.ResolveStep::packageId)
                .collect(Collectors.toList());
        // The depended-upon installs first, the root last.
        assertEquals(List.of("tuanzi.base", "tuanzi.mid", "tuanzi.app"), order);
        assertEquals(ResolvePlan.ResolveStep.INSTALL, plan.steps().get(0).action());
        assertEquals("2.1.0", plan.steps().get(0).version(), "highest satisfying semver wins");
        assertNotNull(plan.planId());
        assertTrue(plan.expiresAt() > System.currentTimeMillis());
    }

    @Test
    void theRootOfARemotePlanComesFromTheRequestedSource() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        context.sources.put("private", source("private", "https://private.example/index.json"));
        // The root exists only in the private source; a dependency names no url,
        // so it still resolves from the official one.
        putScript(context, "private", script("tuanzi.app", List.of(version("1.0.0",
                "https://private.example/app.tar.gz", Map.of("tuanzi.base", "^1.0.0")))));
        putScript(context, "official", script("tuanzi.base", List.of(version("1.2.0",
                "https://official.example/base.tar.gz", Map.of()))));

        ResolvePlan plan = planner(context, 32).planRemote("private", "tuanzi.app", null);
        assertTrue(plan.ok(), String.valueOf(plan.problems()));
        assertEquals("tuanzi.base", plan.steps().get(0).packageId());
        assertEquals("official", plan.steps().get(0).sourceId());
        assertEquals("private", plan.steps().get(1).sourceId());
        assertEquals("https://private.example/app.tar.gz", plan.steps().get(1).downloadUrl());
    }

    @Test
    void aReplaceThatBreaksAnotherLocalDependentIsAConflict() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        context.locals.put("tuanzi.lib",
                new DependencyPlanner.LocalPackage("tuanzi.lib", "1.0.0",
                        manifest("tuanzi.lib", "1.0.0", Map.of())));
        context.locals.put("other.vendor_app",
                new DependencyPlanner.LocalPackage("other.vendor_app", "1.0.0",
                        manifest("other.vendor_app", "1.0.0",
                                Map.of("tuanzi.lib", MacroManifest.Dependency.of("^1.0.0")))));
        putScript(context, "official", script("tuanzi.consumer", List.of(version("1.0.0",
                "https://official.example/consumer.tar.gz",
                Map.of("tuanzi.lib", "^2.0.0")))));
        putScript(context, "official", script("tuanzi.lib", List.of(version("2.0.0",
                "https://official.example/lib-2.tar.gz", Map.of()))));

        ResolvePlan plan = planner(context, 32).planRemote("official", "tuanzi.consumer", null);
        assertFalse(plan.ok());
        assertEquals(1, plan.problems().size());
        ResolvePlan.Problem problem = plan.problems().get(0);
        assertEquals("dependency_conflict", problem.code());
        assertEquals("tuanzi.lib", problem.packageId());
        assertTrue(problem.message().contains("other.vendor_app"), problem.message());
        assertNull(plan.planId());
    }

    @Test
    void aReplaceWithNoOtherDependentSchedulesTheReplacement() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        context.locals.put("tuanzi.lib",
                new DependencyPlanner.LocalPackage("tuanzi.lib", "1.0.0",
                        manifest("tuanzi.lib", "1.0.0", Map.of())));
        putScript(context, "official", script("tuanzi.consumer", List.of(version("1.0.0",
                "https://official.example/consumer.tar.gz",
                Map.of("tuanzi.lib", "^2.0.0")))));
        putScript(context, "official", script("tuanzi.lib", List.of(version("2.0.0",
                "https://official.example/lib-2.tar.gz", Map.of()))));

        ResolvePlan plan = planner(context, 32).planRemote("official", "tuanzi.consumer", null);
        assertTrue(plan.ok(), String.valueOf(plan.problems()));
        ResolvePlan.ResolveStep lib = plan.steps().get(0);
        assertEquals(ResolvePlan.ResolveStep.REPLACE, lib.action());
        assertEquals("1.0.0", lib.installedVersion());
        assertEquals("2.0.0", lib.version());
        assertTrue(plan.warnings().stream()
                .anyMatch(warning -> "replaced".equals(warning.code())
                        && warning.packageId().equals("tuanzi.lib")));
    }

    @Test
    void plansBeyondTheDependencyCapAreRefused() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        putScript(context, "official", script("tuanzi.app", List.of(version("1.0.0",
                "https://official.example/app.tar.gz",
                Map.of("a.one", "^1.0.0", "b.two", "^1.0.0")))));
        putScript(context, "official", script("a.one", List.of(version("1.0.0",
                "https://official.example/one.tar.gz", Map.of()))));
        putScript(context, "official", script("b.two", List.of(version("1.0.0",
                "https://official.example/two.tar.gz", Map.of()))));

        ResolvePlan plan = planner(context, 1).planRemote("official", "tuanzi.app", null);
        assertFalse(plan.ok());
        assertTrue(plan.problems().stream().anyMatch(problem -> "too_many".equals(problem.code())));
    }

    @Test
    void aStrangerSourceIsProbedAndNeedsConsent() {
        FakeContext context = new FakeContext();
        String strangerUrl = "http://127.0.0.1:9/index.json";
        context.locals.put("tuanzi.app",
                new DependencyPlanner.LocalPackage("tuanzi.app", "1.0.0",
                        manifest("tuanzi.app", "1.0.0",
                                Map.of("stranger.lib",
                                        new MacroManifest.Dependency("^1.0.0", strangerUrl)))));
        context.probes.put(strangerUrl, new MarketplaceIndex.Index(1, "stranger", "Stranger",
                "", "", "", "", MarketplaceIndex.Capabilities.STATIC_ONLY,
                List.of(script("stranger.lib", List.of(version("1.5.0",
                        "http://127.0.0.1:9/lib.tar.gz", Map.of()))))));

        ResolvePlan plan = planner(context, 32).planLocal("tuanzi.app");
        assertTrue(plan.ok(), String.valueOf(plan.problems()));
        assertEquals(List.of(strangerUrl), plan.newSources());
        ResolvePlan.ResolveStep step = plan.steps().get(0);
        assertEquals(ResolvePlan.ResolveStep.INSTALL, step.action());
        assertNull(step.sourceId(), "a stranger source has no configured source id");
        assertEquals("1.5.0", step.version());
        assertEquals("http://127.0.0.1:9/lib.tar.gz", step.downloadUrl());
    }

    @Test
    void anUnreachableStrangerSourceFailsThePlan() {
        FakeContext context = new FakeContext();
        String strangerUrl = "http://127.0.0.1:9/index.json";
        context.locals.put("tuanzi.app",
                new DependencyPlanner.LocalPackage("tuanzi.app", "1.0.0",
                        manifest("tuanzi.app", "1.0.0",
                                Map.of("stranger.lib",
                                        new MacroManifest.Dependency("^1.0.0", strangerUrl)))));

        ResolvePlan plan = planner(context, 32).planLocal("tuanzi.app");
        assertFalse(plan.ok());
        assertEquals("source_unavailable", plan.problems().get(0).code());
        assertEquals(List.of(strangerUrl), plan.newSources(),
                "the source still needs consent once it is reachable");
    }

    @Test
    void replayReturnsCachedPlansOnlyWhileKnown() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        putScript(context, "official", script("tuanzi.solo", List.of(version("1.0.0",
                "https://official.example/solo.tar.gz", Map.of()))));
        DependencyPlanner planner = planner(context, 32);
        ResolvePlan plan = planner.planRemote("official", "tuanzi.solo", null);
        assertTrue(plan.ok());
        assertEquals(plan, planner.replay(plan.planId()));
        planner.forget(plan.planId());
        assertNull(planner.replay(plan.planId()));
        assertNull(planner.replay("missing"));
    }

    @Test
    void anUnknownScriptOrLocalFailsThePlan() {
        FakeContext context = new FakeContext();
        ResolvePlan remote = planner(context, 32).planRemote("official", "ghost.script", null);
        assertFalse(remote.ok());
        assertEquals("not_found", remote.problems().get(0).code());

        ResolvePlan local = planner(context, 32).planLocal("ghost.local");
        assertFalse(local.ok());
        assertEquals("not_found", local.problems().get(0).code());
    }

    @Test
    void planIdsAreUniquePerResolve() {
        FakeContext context = new FakeContext();
        context.sources.put("official", OFFICIAL);
        putScript(context, "official", script("tuanzi.solo", List.of(version("1.0.0",
                "https://official.example/solo.tar.gz", Map.of()))));
        DependencyPlanner planner = planner(context, 32);
        ResolvePlan first = planner.planRemote("official", "tuanzi.solo", null);
        ResolvePlan second = planner.planRemote("official", "tuanzi.solo", null);
        assertNotEquals(first.planId(), second.planId());
    }
}
