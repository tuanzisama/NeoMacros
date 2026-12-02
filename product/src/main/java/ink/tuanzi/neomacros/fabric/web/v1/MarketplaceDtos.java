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
            String compatibilityReason) {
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
            boolean locallyModified) {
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
            List<String> modifiedFiles) {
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
            String category,
            String sourceId,
            String sourceName,
            String installedVersion,
            @NmNullable String latestVersion,
            boolean updateAvailable,
            boolean locallyModified,
            List<String> modifiedFiles,
            long installedAt,
            long updatedAt,
            @NmNullable String directUrl) {
    }

    public record MarketplaceInstalledResponse(
            List<MarketplaceInstalledItem> items,
            int updatableCount) {
    }

    public record MarketplaceInstallRequest(
            String sourceId,
            String scriptId,
            @NmNullable String version,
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
            @NmNullable Boolean enabled,
            @NmNullable Boolean overwrite) {
    }

    public record MarketplaceInstallResponse(
            MacroView macro,
            MarketplaceInstalledItem record,
            @NmDesc("True when the package declares permissions that still require in-game trust")
            boolean requiresTrust) {
    }
}
