package ink.tuanzi.neomacros.fabric.marketplace.dependency;

import java.util.List;
import java.util.Map;

/**
 * The install plan the planner produces: the root package and the ordered
 * steps (dependencies first) that bring its declared closure up to date.
 * {@code ok} plans carry {@code planId} and can be installed while fresh;
 * {@code ok == false} plans carry the {@code problems} instead.
 */
public record ResolvePlan(
        String planId,
        long expiresAt,
        boolean ok,
        Root root,
        List<ResolveStep> steps,
        List<String> newSources,
        List<String> permissionUnion,
        List<Warning> warnings,
        List<Problem> problems) {

    /** The plan's target package. */
    public record Root(String id, String version, String sourceId, String sourceName) {
    }

    /**
     * One ordered action: reuse an installed package that satisfies every
     * accumulated range ({@code satisfied}), fetch and install one
     * ({@code install}), or replace one whose version does not
     * ({@code replace}).
     */
    public record ResolveStep(
            String packageId,
            String title,
            String range,
            List<String> requiredBy,
            String action,
            String version,
            String installedVersion,
            String sourceId,
            String sourceName,
            long size,
            String sha256,
            boolean locallyModified,
            List<String> permissions,
            Map<String, String> dependencies,
            /** The archive URL the transaction downloads when replaying this step. */
            String downloadUrl) {

        public static final String SATISFIED = "satisfied";
        public static final String INSTALL = "install";
        public static final String REPLACE = "replace";
    }

    /** Why the plan could not be produced. */
    public record Problem(String code, String packageId, String message) {
    }

    /** A caveat the plan carries but can still run with. */
    public record Warning(String code, String packageId, String message) {
    }
}
