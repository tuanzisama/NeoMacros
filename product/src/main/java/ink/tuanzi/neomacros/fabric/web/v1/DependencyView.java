package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

/**
 * One dependency a package declares in its manifest: the version range and,
 * when it names one, the source it comes from.
 *
 * @param packageId the dependency's package id
 * @param range     the version range (node-semver syntax)
 * @param url       the source it is installed from, null when the default
 *                  source (the official registry) applies
 */
public record DependencyView(String packageId, String range, @NmNullable String url) {
}
