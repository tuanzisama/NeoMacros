package ink.tuanzi.neomacros.fabric.web.v1;

import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmNullable;

import java.util.List;
import java.util.Map;

/**
 * Request and response DTO records for {@link MarketplaceApiV1}. Every record
 * carries a globally unique {@code Marketplace*} simple name so the OpenAPI
 * schema mapper never collides with core panel schemas.
 */
public final class MarketplaceDtos {

    private MarketplaceDtos() {
    }

    public record MarketplaceSourceView(
            String id,
            String name,
            String url,
            boolean enabled,
            boolean builtin,
            int priority,
            @NmDesc("Configured custom HTTP header keys (values are never returned)")
            List<String> headerNames,
            long addedAt,
            boolean ok,
            @NmNullable String error,
            int scriptCount,
            long lastFetchedAt,
            boolean supportsRemoteSearch) {
    }

    public record MarketplaceSourcesResponse(List<MarketplaceSourceView> sources) {
    }

    public record MarketplaceAddSourceRequest(
            @NmDesc("Marketplace index.json URL (https:// or loopback http://)") String url,
            @NmDesc("Optional custom display name (defaults to index name)") @NmNullable String name,
            @NmNullable Boolean enabled,
            @NmNullable Integer priority,
            @NmDesc("Optional custom HTTP headers for private sources (same-origin only)")
            @NmNullable Map<String, String> headers,
            @NmDesc("Skip live index.json probe when adding") @NmNullable Boolean skipProbe) {
    }

    public record MarketplaceUpdateSourceRequest(
            @NmNullable String name,
            @NmNullable String url,
            @NmNullable Boolean enabled,
            @NmNullable Integer priority,
            @NmDesc("Headers to add or overwrite; omit to keep existing")
            @NmNullable Map<String, String> headers,
            @NmDesc("Header keys to remove") @NmNullable List<String> removeHeaders) {
    }

    public record MarketplaceRefreshRequest(@NmNullable String sourceId) {
    }

    public record MarketplaceVersionView(
            String version,
            String releasedAt,
            String changelog,
            String minModVersion,
            List<String> mcVersions,
            List<String> permissions,
            String downloadUrl,
            String sha256,
            long size,
            String compatibility,
            String compatibilityReason,
            @NmDesc("Direct dependencies of this version (package id to version range)")
            Map<String, String> dependencies) {
    }

    public record MarketplaceCatalogItem(
            String sourceId,
            String sourceName,
            boolean sourceBuiltin,
            String id,
            String title,
            String summary,
            String author,
            String category,
            List<String> tags,
            String license,
            String homepage,
            String supportURL,
            String icon,
            long downloads,
            @NmNullable Double rating,
            String updatedAt,
            String latestVersion,
            List<String> permissions,
            String compatibility,
            String compatibilityReason,
            boolean installed,
            @NmNullable String installedVersion,
            @NmNullable String installedMacroId,
            @NmNullable String installedSourceId,
            boolean updateAvailable,
            boolean locallyModified,
            @NmDesc("How many packages the latest version depends on") int dependencyCount) {
    }

    public record MarketplaceSourceStatus(
            String id,
            String name,
            boolean ok,
            @NmNullable String error,
            int scriptCount,
            long lastFetchedAt) {
    }

    public record MarketplaceCatalogResponse(
            List<MarketplaceCatalogItem> items,
            int total,
            int page,
            int pageSize,
            List<String> availableTags,
            List<MarketplaceSourceStatus> sources) {
    }

    public record MarketplaceScriptDetail(
            String sourceId,
            String sourceName,
            boolean sourceBuiltin,
            String id,
            String title,
            String summary,
            String author,
            String category,
            List<String> tags,
            String license,
            String homepage,
            String supportURL,
            String icon,
            String readme,
            long downloads,
            @NmNullable Double rating,
            String updatedAt,
            String latestVersion,
            List<MarketplaceVersionView> versions,
            boolean installed,
            @NmNullable String installedVersion,
            @NmNullable String installedMacroId,
            @NmNullable String installedSourceId,
            boolean updateAvailable,
            boolean locallyModified,
            List<String> modifiedFiles,
            @NmDesc("Direct dependencies of the latest version (package id to version range)")
            Map<String, String> dependencies) {
    }

    public record MarketplacePreviewFile(
            String path,
            String content,
            long size,
            boolean binary,
            boolean truncated) {
    }

    public record MarketplacePreviewResponse(
            String sourceId,
            String scriptId,
            String version,
            String sha256,
            boolean verified,
            List<MarketplacePreviewFile> files) {
    }

    public record MarketplaceInstalledItem(
            String packageId,
            String name,
            String macroId,
            String sourceId,
            String sourceName,
            String installedVersion,
            @NmNullable String latestVersion,
            boolean updateAvailable,
            boolean locallyModified,
            List<String> modifiedFiles,
            long installedAt,
            long updatedAt,
            @NmNullable String directUrl,
            @NmDesc("Local packages that declare this one as a dependency or service")
            List<String> dependents,
            @NmDesc("How many local packages use this one") int usedByCount) {
    }

    public record MarketplaceInstalledResponse(
            List<MarketplaceInstalledItem> items,
            int updatableCount) {
    }

    public record MarketplaceInstallRequest(
            @NmNullable String sourceId,
            @NmNullable String scriptId,
            @NmNullable String version,
            @NmDesc("Install from a previously resolved plan instead of sourceId+scriptId")
            @NmNullable String planId,
            @NmDesc("Install the plan's dependencies too (defaults to true)")
            @NmNullable Boolean installDependencies,
            @NmDesc("Source URLs from the plan's newSources the user accepted")
            @NmNullable List<String> acceptSources,
            @NmDesc("Enable macro after fresh install (defaults to true; updates preserve current state)")
            @NmNullable Boolean enabled,
            @NmDesc("Force update even when local modifications were detected")
            @NmNullable Boolean force,
            @NmDesc("Overwrite an existing unmanaged macro with the same package_id")
            @NmNullable Boolean overwrite) {
    }

    public record MarketplaceInstallUrlRequest(
            @NmDesc("Direct .tar.gz download URL") String url,
            @NmDesc("Optional expected SHA-256 hex digest") @NmNullable String sha256,
            @NmDesc("Install the archive manifest's dependencies from a previously resolved plan")
            @NmNullable String planId,
            @NmDesc("Install the plan's dependencies too (defaults to true)")
            @NmNullable Boolean installDependencies,
            @NmDesc("Source URLs from the plan's newSources the user accepted")
            @NmNullable List<String> acceptSources,
            @NmNullable Boolean enabled,
            @NmNullable Boolean overwrite) {
    }

    public record MarketplaceInstallResponse(
            @NmNullable MacroView macro,
            @NmNullable MarketplaceInstalledItem record,
            @NmDesc("True when the package declares permissions that still require in-game trust")
            boolean requiresTrust,
            @NmDesc("Provenance records of the dependencies installed by this request")
            List<MarketplaceInstalledItem> dependencies,
            @NmDesc("The dependency plan that can be confirmed later (direct-URL installs)")
            @NmNullable String planId) {
    }

    public record MarketplaceResolveRequest(
            @NmDesc("The source to plan against (with scriptId)") @NmNullable String sourceId,
            @NmDesc("The script package_id to plan (with sourceId)") @NmNullable String scriptId,
            @NmDesc("Optional version to pin (defaults to latest)") @NmNullable String version,
            @NmDesc("Plan the missing dependencies of an installed package") @NmNullable String packageId) {
    }

    public record MarketplaceLocateResponse(
            String sourceId,
            String sourceName,
            String scriptId) {
    }

    public record MacroDependencyView(
            String name,
            String range,
            @NmDesc("ok, missing, unsatisfied, or unknown") String status,
            @NmNullable String installedVersion) {
    }

    public record MacroDependenciesResponse(
            String packageId,
            List<MacroDependencyView> dependencies) {
    }

    public record MarketplaceDependencyInstallRequest(
            @NmDesc("The planId from a dependencies/plan call") String planId,
            @NmDesc("Source URLs from the plan's newSources the user accepted")
            @NmNullable List<String> acceptSources,
            @NmDesc("Replace dependency packages even when locally modified")
            @NmNullable Boolean force) {
    }

    public record MarketplaceDependencyInstallResponse(
            List<MarketplaceInstalledItem> installed) {
    }

    public record MarketplaceDependencyValidation(
            boolean ok,
            List<String> problems) {
    }
}
