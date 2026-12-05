package ink.tuanzi.neomacros.fabric.marketplace.dependency;

import ink.tuanzi.neomacros.core.config.MarketplaceSettings;
import ink.tuanzi.neomacros.core.marketplace.MarketplaceIndex;
import ink.tuanzi.neomacros.core.marketplace.ScriptVersionCompat;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.version.SemverRange;
import ink.tuanzi.neomacros.fabric.marketplace.MarketplaceSourceStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The install planner: turns a root package's declared dependency closure
 * into ordered steps (dependencies first), reusing installed packages that
 * satisfy every accumulated range (local-first), scheduling installs from
 * the package's own source, and flagging replaces whose new version must
 * still satisfy every other local dependent's range.
 */
public final class DependencyPlanner {

    /** One cached plan: id → plan, 5-minute expiry, 32 entries. */
    private static final long PLAN_TTL_MILLIS = 5 * 60_000;
    private static final int PLAN_CACHE_MAX = 32;

    /** The planner's view of the world (implemented by MarketplaceService, faked in tests). */
    public interface Context {
        /** The local package with the id, when installed and current. */
        LocalPackage local(String packageId);

        /** Every local package (the other-dependents scan). */
        List<LocalPackage> locals();

        /** The marketplace script entry of one source, or null when absent. */
        MarketplaceIndex.ScriptItem scriptOf(String sourceId, String scriptId);

        /** The enabled source with the id, or null. */
        MarketplaceSourceStore.SourceRecord source(String sourceId);

        /** The enabled source whose normalized URL matches, or null. */
        MarketplaceSourceStore.SourceRecord sourceByUrl(String url);

        /** Probes a not-configured source URL for its index; null when unreachable or unparsable. */
        MarketplaceIndex.Index probe(String url);
    }

    /** One local package as the planner sees it: identity plus its manifest. */
    public record LocalPackage(String id, String version, MacroManifest manifest) {
    }

    private final Context context;
    private final Supplier<MarketplaceSettings> settings;
    private final Map<String, ResolvePlan> planCache = new LinkedHashMap<>();

    public DependencyPlanner(Context context, Supplier<MarketplaceSettings> settings) {
        this.context = context;
        this.settings = settings;
    }

    // ---- entry points ---------------------------------------------------------

    /** Plans the install of one marketplace entry (+ its declared closure). */
    public ResolvePlan planRemote(String sourceId, String scriptId, String requestedVersion) {
        MarketplaceIndex.ScriptItem script = context.scriptOf(sourceId, scriptId);
        if (script == null) {
            return failure(sourceId, scriptId, "not_found",
                    "script '" + scriptId + "' was not found in source '" + sourceId + "'");
        }
        MarketplaceIndex.VersionItem version = script.resolveVersion(requestedVersion);
        if (version == null) {
            return failure(sourceId, scriptId, "not_found",
                    "version '" + requestedVersion + "' of '" + scriptId + "' was not found");
        }
        return plan(scriptId, script.title(), version.allDependencies(), sourceId, scriptId,
                version.version(), version.permissions(), sourceNameOf(sourceId), true);
    }

    /** Plans the missing dependencies of one installed package. */
    public ResolvePlan planLocal(String packageId) {
        LocalPackage local = context.local(packageId);
        if (local == null) {
            return failure(null, packageId, "not_found",
                    "no installed package '" + packageId + "'");
        }
        Map<String, MacroManifest.Dependency> declared = local.manifest().dependencies();
        Map<String, String> roots = new LinkedHashMap<>();
        declared.forEach((id, dependency) -> roots.put(id, dependency.range()));
        local.manifest().services().forEach((id, dependency) -> roots.putIfAbsent(id, dependency.range()));
        return plan(packageId, local.manifest().name(), roots, null, packageId,
                local.manifest().version(), local.manifest().permissions(), null, false);
    }

    /** Plans the dependencies declared by an archive manifest (the direct-URL install path). */
    public ResolvePlan planArchived(String packageId, MacroManifest manifest) {
        Map<String, String> roots = new LinkedHashMap<>();
        manifest.dependencies().forEach((id, dependency) -> roots.put(id, dependency.range()));
        manifest.services().forEach((id, dependency) -> roots.putIfAbsent(id, dependency.range()));
        return plan(packageId, manifest.name(), roots, null, packageId,
                manifest.version(), manifest.permissions(), null, false);
    }

    /** A cached plan by id; a stale or unknown id is null. */
    public synchronized ResolvePlan replay(String planId) {
        ResolvePlan plan = planCache.get(planId);
        if (plan == null || plan.expiresAt() < System.currentTimeMillis()) {
            return null;
        }
        return plan;
    }

    /** Drops a used plan. */
    public synchronized void forget(String planId) {
        planCache.remove(planId);
    }

    // ---- the planner ----------------------------------------------------------

    private record Constraint(String range, String requiredBy) {
    }

    private static final class Working {
        final String packageId;
        final List<Constraint> constraints;
        final String requiredByTop;

        Working(String packageId, List<Constraint> constraints, String requiredByTop) {
            this.packageId = packageId;
            this.constraints = constraints;
            this.requiredByTop = requiredByTop;
        }

        String ranges() {
            StringBuilder out = new StringBuilder();
            for (Constraint constraint : constraints) {
                if (!out.isEmpty()) {
                    out.append(", ");
                }
                out.append(constraint.range);
                if (!constraint.range.equals("*")) {
                    out.append(" (").append(constraint.requiredBy).append(')');
                }
            }
            return out.toString();
        }
    }

    private ResolvePlan plan(String rootId, String rootTitle, Map<String, String> rootDeps,
                             String rootSourceId, String rootScriptId, String rootVersion,
                             List<String> rootPermissions, String rootSourceName,
                             boolean planRoot) {
        List<ResolvePlan.Problem> problems = new ArrayList<>();
        List<ResolvePlan.Warning> warnings = new ArrayList<>();
        Set<String> permissionUnion = new LinkedHashSet<>(rootPermissions);
        Set<String> newSources = new LinkedHashSet<>();
        Map<String, ResolveStepAccumulator> steps = new LinkedHashMap<>();
        // importer package id -> its declared dependency ids (both ends planned);
        // drives the topological order (the depended-upon installs first).
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        List<Working> queue = new ArrayList<>();
        int maxPackages = Math.max(1, settings.get().maxDependencyCount);

        // A remote root is installed by the transaction; a local or archived
        // root is already on disk (or commits directly) and only its closure
        // is planned.
        if (planRoot) {
            queue.add(new Working(rootId, List.of(new Constraint("*", rootId)), rootId));
        }
        for (Map.Entry<String, String> dep : rootDeps.entrySet()) {
            queue.add(new Working(dep.getKey(),
                    List.of(new Constraint(dep.getValue(), rootId)), rootId));
        }

        Set<String> seen = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            Working work = queue.remove(0);
            if (!seen.add(work.packageId)) {
                // Already planned: fold the extra constraint in if the step exists.
                ResolveStepAccumulator existing = steps.get(work.packageId);
                if (existing != null) {
                    existing.requiredBy.addAll(work.constraints.stream()
                            .map(Constraint::requiredBy).toList());
                }
                continue;
            }
            if (steps.size() + 1 > maxPackages) {
                problems.add(new ResolvePlan.Problem("too_many", work.packageId,
                        "the plan exceeds " + maxPackages + " packages"));
                continue;
            }
            planOne(work, rootId, rootSourceId, rootScriptId, steps, edges, queue, problems,
                    warnings, permissionUnion, newSources, seen);
        }

        if (!problems.isEmpty()) {
            return new ResolvePlan(null, 0L, false,
                    new ResolvePlan.Root(rootId, rootVersion, rootSourceId, rootSourceName),
                    List.of(), List.copyOf(newSources), List.copyOf(permissionUnion),
                    List.copyOf(warnings), List.copyOf(problems));
        }
        ResolvePlan plan = new ResolvePlan(UUID.randomUUID().toString(),
                System.currentTimeMillis() + PLAN_TTL_MILLIS, true,
                new ResolvePlan.Root(rootId, rootVersion, rootSourceId, rootSourceName),
                orderedSteps(steps, edges), List.copyOf(newSources), List.copyOf(permissionUnion),
                List.copyOf(warnings), List.of());
        cache(plan);
        return plan;
    }

    /** Plans one package: reuse, install, or replace. */
    private void planOne(Working work, String rootId, String rootSourceId, String rootScriptId,
                         Map<String, ResolveStepAccumulator> steps,
                         Map<String, Set<String>> edges, List<Working> queue,
                         List<ResolvePlan.Problem> problems, List<ResolvePlan.Warning> warnings,
                         Set<String> permissionUnion, Set<String> newSources, Set<String> seen) {
        String id = work.packageId;

        // 1. Local-first: an installed package satisfying every constraint is reused.
        LocalPackage local = context.local(id);
        if (local != null && satisfiesAll(local.manifest().version(), work.constraints)) {
            permissionUnion.addAll(local.manifest().permissions());
            steps.put(id, ResolveStepAccumulator.satisfied(id, local.manifest().name(),
                    work.ranges(), work.requiredByTop, local.manifest().version()));
            enqueueDependencies(id, ranges(local.manifest().dependencies(), local.manifest().services()),
                    steps, edges, queue, seen);
            return;
        }

        // 2. Locate the source: the requested source for the root, the
        // dependency's own url, else the official source.
        MacroManifest.Dependency declared = findDeclaredDependency(work);
        String url = declared != null ? declared.url() : "";
        MarketplaceSourceStore.SourceRecord source;
        MarketplaceIndex.Index probed = null;
        if (id.equals(rootScriptId) && rootSourceId != null) {
            source = context.source(rootSourceId);
            if (source == null) {
                problems.add(new ResolvePlan.Problem("source_unavailable", id,
                        "the source '" + rootSourceId + "' is not configured or disabled"));
                return;
            }
        } else if (url.isEmpty()) {
            source = context.source(MarketplaceSourceStore.BUILTIN_OFFICIAL_ID);
            if (source == null) {
                problems.add(new ResolvePlan.Problem("source_unavailable", id,
                        "the official source is not configured or disabled"));
                return;
            }
        } else {
            source = context.sourceByUrl(url);
            if (source == null) {
                // A stranger source: it needs the user's consent to install from.
                newSources.add(url);
                probed = context.probe(url);
                if (probed == null) {
                    problems.add(new ResolvePlan.Problem("source_unavailable", id,
                            "the source " + url + " could not be read"));
                    return;
                }
            }
        }
        String sourceId = source != null ? source.id() : null;
        String sourceName = source != null ? source.name() : url;

        // 3. Version selection in that source.
        MarketplaceIndex.ScriptItem script = source != null
                ? context.scriptOf(sourceId, id)
                : probed.scripts().stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
        if (script == null) {
            problems.add(new ResolvePlan.Problem(local != null ? "version_unsatisfied" : "not_found",
                    id, local != null
                            ? "no version of '" + id + "' satisfies " + work.ranges() + " in "
                                    + sourceName
                            : "'" + id + "' was not found in " + sourceName));
            return;
        }
        MarketplaceIndex.VersionItem chosen = chooseVersion(script, work.constraints);
        if (chosen == null) {
            problems.add(new ResolvePlan.Problem("version_unsatisfied", id,
                    "no version of '" + id + "' satisfies " + work.ranges() + " in "
                            + sourceName));
            return;
        }
        permissionUnion.addAll(chosen.permissions());
        if (chosen.sha256() == null || chosen.sha256().isBlank()) {
            warnings.add(new ResolvePlan.Warning("unverified", id,
                    "'" + id + "' " + chosen.version() + " has no sha256 in the index"));
        }

        String action = local != null ? ResolvePlan.ResolveStep.REPLACE : ResolvePlan.ResolveStep.INSTALL;
        if (ResolvePlan.ResolveStep.REPLACE.equals(action)) {
            // The new version must satisfy every OTHER local dependent's range.
            List<String> conflicting = new ArrayList<>();
            for (LocalPackage other : context.locals()) {
                if (other.id().equals(id)) {
                    continue;
                }
                MacroManifest.Dependency needed = other.manifest().dependencies().get(id);
                if (needed == null) {
                    needed = other.manifest().services().get(id);
                }
                if (needed != null && !SemverRange.parse(needed.range(),
                        "'" + id + "' as required by '" + other.id() + "'")
                        .matches(chosen.version())) {
                    conflicting.add(other.id() + " requires " + needed.range());
                }
            }
            if (!conflicting.isEmpty()) {
                problems.add(new ResolvePlan.Problem("dependency_conflict", id,
                        "replacing '" + id + "' with " + chosen.version() + " breaks: "
                                + String.join("; ", conflicting)));
                return;
            }
            warnings.add(new ResolvePlan.Warning("replaced", id,
                    "'" + id + "' " + local.manifest().version() + " -> " + chosen.version()
                            + " (dependents reload after the install)"));
        }

        ResolveStepAccumulator accumulator = new ResolveStepAccumulator(id, script.title(),
                work.ranges(), work.requiredByTop, action, chosen.version(),
                local != null ? local.manifest().version() : null, sourceId, sourceName,
                chosen.size(), chosen.sha256(), chosen.permissions(),
                chosen.allDependencies(), chosen.downloadUrl());
        steps.put(id, accumulator);
        enqueueDependencies(id, chosen.allDependencies(), steps, edges, queue, seen);
    }

    /** The ranges of a manifest's dependencies and services merged (declaration order). */
    private static Map<String, String> ranges(Map<String, MacroManifest.Dependency> code,
                                              Map<String, MacroManifest.Dependency> services) {
        Map<String, String> out = new LinkedHashMap<>();
        code.forEach((id, dependency) -> out.put(id, dependency.range()));
        services.forEach((id, dependency) -> out.putIfAbsent(id, dependency.range()));
        return out;
    }

    /**
     * The dependency declaration for one package, read from the manifest of the
     * package that required it (the long form carries the source URL).
     */
    private MacroManifest.Dependency findDeclaredDependency(Working work) {
        if (work.requiredByTop == null) {
            return null;
        }
        LocalPackage importer = context.local(work.requiredByTop);
        if (importer == null) {
            return null;
        }
        MacroManifest.Dependency declared = importer.manifest().dependencies().get(work.packageId);
        return declared != null ? declared : importer.manifest().services().get(work.packageId);
    }

    private void enqueueDependencies(String importer, Map<String, String> ranges,
                                     Map<String, ResolveStepAccumulator> steps,
                                     Map<String, Set<String>> edges, List<Working> queue,
                                     Set<String> seen) {
        edges.computeIfAbsent(importer, key -> new LinkedHashSet<>()).addAll(ranges.keySet());
        for (Map.Entry<String, String> dependency : ranges.entrySet()) {
            if (seen.contains(dependency.getKey())) {
                ResolveStepAccumulator existing = steps.get(dependency.getKey());
                if (existing != null) {
                    existing.requiredBy.add(importer);
                }
                continue;
            }
            queue.add(new Working(dependency.getKey(),
                    List.of(new Constraint(dependency.getValue(), importer)), importer));
        }
    }

    /**
     * The steps in install order: every step's declared dependencies come
     * before it (post-order); a dependency cycle keeps declaration order.
     */
    private static List<ResolvePlan.ResolveStep> orderedSteps(
            Map<String, ResolveStepAccumulator> steps, Map<String, Set<String>> edges) {
        List<ResolvePlan.ResolveStep> ordered = new ArrayList<>(steps.size());
        Set<String> emitted = new HashSet<>();
        Map<String, ResolveStepAccumulator> remaining = new LinkedHashMap<>(steps);
        while (!remaining.isEmpty()) {
            boolean progress = false;
            Iterator<Map.Entry<String, ResolveStepAccumulator>> it = remaining.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ResolveStepAccumulator> entry = it.next();
                Set<String> needs = edges.getOrDefault(entry.getKey(), Set.of());
                if (emitted.containsAll(needs)) {
                    ordered.add(entry.getValue().toStep());
                    emitted.add(entry.getKey());
                    it.remove();
                    progress = true;
                }
            }
            if (!progress) {
                // A cycle: nothing else can be ordered; keep the rest as declared.
                for (ResolveStepAccumulator accumulator : remaining.values()) {
                    ordered.add(accumulator.toStep());
                }
                break;
            }
        }
        return List.copyOf(ordered);
    }

    /** The version satisfying every accumulated range, highest semver first. */
    private static MarketplaceIndex.VersionItem chooseVersion(MarketplaceIndex.ScriptItem script,
                                                              List<Constraint> constraints) {
        MarketplaceIndex.VersionItem best = null;
        for (MarketplaceIndex.VersionItem version : script.versions()) {
            if (satisfiesAll(version.version(), constraints)) {
                if (best == null || ScriptVersionCompat.isNewer(version.version(), best.version())) {
                    best = version;
                }
            }
        }
        return best;
    }

    private static boolean satisfiesAll(String version, List<Constraint> constraints) {
        for (Constraint constraint : constraints) {
            if (!SemverRange.parse(constraint.range(), "dependency constraint")
                    .matches(version)) {
                return false;
            }
        }
        return true;
    }

    private String sourceNameOf(String sourceId) {
        MarketplaceSourceStore.SourceRecord source = context.source(sourceId);
        return source != null ? source.name() : sourceId;
    }

    private ResolvePlan failure(String sourceId, String scriptId, String code, String message) {
        return new ResolvePlan(null, 0L, false,
                new ResolvePlan.Root(scriptId, null, sourceId, null),
                List.of(), List.of(), List.of(), List.of(),
                List.of(new ResolvePlan.Problem(code, scriptId, message)));
    }

    private synchronized void cache(ResolvePlan plan) {
        planCache.put(plan.planId(), plan);
        while (planCache.size() > PLAN_CACHE_MAX) {
            planCache.remove(planCache.keySet().iterator().next());
        }
    }

    /** One mutable step: constraints accumulate as more importers name the package. */
    private static final class ResolveStepAccumulator {
        final String packageId;
        final String title;
        final String range;
        final List<String> requiredBy = new ArrayList<>();
        final String action;
        final String version;
        final String installedVersion;
        final String sourceId;
        final String sourceName;
        final long size;
        final String sha256;
        final List<String> permissions;
        final Map<String, String> dependencies;
        final String downloadUrl;

        ResolveStepAccumulator(String packageId, String title, String range, String requiredBy,
                               String action, String version, String installedVersion,
                               String sourceId, String sourceName, long size, String sha256,
                               List<String> permissions, Map<String, String> dependencies,
                               String downloadUrl) {
            this.packageId = packageId;
            this.title = title;
            this.range = range;
            this.requiredBy.add(requiredBy);
            this.action = action;
            this.version = version;
            this.installedVersion = installedVersion;
            this.sourceId = sourceId;
            this.sourceName = sourceName;
            this.size = size;
            this.sha256 = sha256;
            this.permissions = permissions;
            this.dependencies = dependencies;
            this.downloadUrl = downloadUrl;
        }

        static ResolveStepAccumulator satisfied(String packageId, String title, String range,
                                                String requiredBy, String installedVersion) {
            return new ResolveStepAccumulator(packageId, title, range, requiredBy,
                    ResolvePlan.ResolveStep.SATISFIED, installedVersion, installedVersion,
                    null, null, 0, null, List.of(), Map.of(), null);
        }

        ResolvePlan.ResolveStep toStep() {
            return new ResolvePlan.ResolveStep(packageId, title, range,
                    List.copyOf(requiredBy), action, version, installedVersion, sourceId,
                    sourceName, size, sha256, false, permissions, dependencies, downloadUrl);
        }
    }
}
