package ink.tuanzi.neomacros.fabric.web.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService;
import ink.tuanzi.neomacros.fabric.web.api.NmApi;
import ink.tuanzi.neomacros.fabric.web.api.NmBody;
import ink.tuanzi.neomacros.fabric.web.api.NmDelete;
import ink.tuanzi.neomacros.fabric.web.api.NmDesc;
import ink.tuanzi.neomacros.fabric.web.api.NmError;
import ink.tuanzi.neomacros.fabric.web.api.NmGet;
import ink.tuanzi.neomacros.fabric.web.api.NmParam;
import ink.tuanzi.neomacros.fabric.web.api.NmPost;
import ink.tuanzi.neomacros.fabric.web.api.NmPut;
import ink.tuanzi.neomacros.fabric.web.http.ApiContext;
import ink.tuanzi.neomacros.fabric.web.http.ApiError;
import ink.tuanzi.neomacros.fabric.web.json.Jsons;
import ink.tuanzi.neomacros.fabric.web.v1.MarketplaceDtos.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Web panel Marketplace REST API controller: multi-source registry management,
 * aggregated catalog search, pre-install code review, installed provenance,
 * and atomic {@code .tar.gz} install/update/direct-URL/uninstall endpoints.
 * Every endpoint requires NM1 authentication.
 */
public final class MarketplaceApiV1 {

    private final MarketplaceService service;

    public MarketplaceApiV1(MarketplaceService service) {
        this.service = service;
    }

    @NmGet("/api/v1/marketplace/sources")
    @NmApi(tag = "marketplace", summary = "List all configured marketplace sources and cached status")
    @NmError(status = 403, code = "forbidden", desc = "Marketplace is disabled in config")
    public MarketplaceSourcesResponse listSources() {
        return requireService().listSources();
    }

    @NmPost("/api/v1/marketplace/sources")
    @NmApi(tag = "marketplace", summary = "Add a new marketplace source (probes index.json by default)")
    @NmError(status = 409, code = "conflict", desc = "Source URL is already configured")
    @NmError(status = 422, code = "invalid_request", desc = "Invalid URL, headers, or unreachable index")
    public MarketplaceSourceView addSource(@NmBody MarketplaceAddSourceRequest request) {
        return requireService().addSource(request);
    }

    @NmPut("/api/v1/marketplace/sources/{id}")
    @NmApi(tag = "marketplace", summary = "Update a marketplace source (name, url, enabled, priority, headers)")
    @NmError(status = 404, code = "not_found", desc = "Unknown source id")
    @NmError(status = 409, code = "conflict", desc = "Updated URL duplicates another source")
    @NmError(status = 422, code = "invalid_request", desc = "Invalid URL or headers")
    public MarketplaceSourceView updateSource(
            @NmParam("id") @NmDesc("The source id") String id,
            @NmBody MarketplaceUpdateSourceRequest request) {
        return requireService().updateSource(id, request);
    }

    @NmDelete("/api/v1/marketplace/sources/{id}")
    @NmApi(tag = "marketplace", summary = "Remove a custom marketplace source (built-in sources cannot be deleted)")
    @NmError(status = 403, code = "forbidden", desc = "Built-in source cannot be deleted")
    @NmError(status = 404, code = "not_found", desc = "Unknown source id")
    public void deleteSource(@NmParam("id") @NmDesc("The source id") String id) {
        requireService().deleteSource(id);
    }

    @NmPost("/api/v1/marketplace/sources/refresh")
    @NmApi(tag = "marketplace", summary = "Force-refresh one or all enabled marketplace source indexes")
    @NmError(status = 404, code = "not_found", desc = "Unknown sourceId")
    public MarketplaceSourcesResponse refreshSources(ApiContext context) {
        String sourceId = null;
        String text = new String(context.body(), StandardCharsets.UTF_8);
        if (!text.isBlank()) {
            try {
                var parsed = Jsons.parse(text);
                if (parsed.isJsonObject() && parsed.getAsJsonObject().has("sourceId")
                        && !parsed.getAsJsonObject().get("sourceId").isJsonNull()) {
                    sourceId = parsed.getAsJsonObject().get("sourceId").getAsString();
                }
            } catch (RuntimeException e) {
                throw ApiError.invalidRequest("malformed refresh request JSON");
            }
        }
        return requireService().refreshSources(sourceId);
    }

    @NmGet("/api/v1/marketplace/catalog")
    @NmApi(tag = "marketplace", summary = "Search and filter scripts across enabled marketplace sources")
    @NmError(status = 404, code = "not_found", desc = "Requested source filter does not exist or is disabled")
    public MarketplaceCatalogResponse catalog(
            @NmParam("q") @NmDesc("Search keywords (id, title, summary, author, tag)") String q,
            @NmParam("source") @NmDesc("Restrict to one source id") String source,
            @NmParam("category") @NmDesc("Filter by category: keypress, event, or services") String category,
            @NmParam("tag") @NmDesc("Filter by lowercase tag") String tag,
            @NmParam("sort") @NmDesc("Sort order: popular (default), updated, name, rating") String sort,
            @NmParam("view") @NmDesc("View slice: discover (default), installed, updates") String view,
            @NmParam("page") @NmDesc("1-based page number") Integer page,
            @NmParam("pageSize") @NmDesc("Page size (1-100, default 24)") Integer pageSize) {
        return requireService().searchCatalog(
                q, source, category, tag, sort, view,
                page == null ? 1 : page,
                pageSize == null ? 24 : pageSize);
    }

    @NmGet("/api/v1/marketplace/scripts/{sourceId}/{scriptId}")
    @NmApi(tag = "marketplace", summary = "Get full details, README, versions, and install status for one script")
    @NmError(status = 404, code = "not_found", desc = "Unknown source or script id")
    public MarketplaceScriptDetail scriptDetail(
            @NmParam("sourceId") @NmDesc("The marketplace source id") String sourceId,
            @NmParam("scriptId") @NmDesc("The canonical script package_id") String scriptId) {
        return requireService().getScriptDetail(sourceId, scriptId);
    }

    @NmGet("/api/v1/marketplace/scripts/{sourceId}/{scriptId}/files")
    @NmApi(tag = "marketplace", summary = "Inspect package files for pre-install code review without writing to disk")
    @NmError(status = 404, code = "not_found", desc = "Unknown source, script, or version")
    @NmError(status = 422, code = "invalid_request", desc = "Archive integrity or manifest validation failed")
    public MarketplacePreviewResponse previewFiles(
            @NmParam("sourceId") @NmDesc("The marketplace source id") String sourceId,
            @NmParam("scriptId") @NmDesc("The canonical script package_id") String scriptId,
            @NmParam("version") @NmDesc("Optional version (defaults to latest)") String version) {
        return requireService().previewFiles(sourceId, scriptId, version);
    }

    @NmGet("/api/v1/marketplace/installed")
    @NmApi(tag = "marketplace", summary = "List scripts installed through the marketplace with update & local-edit status")
    public MarketplaceInstalledResponse installed() {
        return requireService().listInstalled();
    }

    @NmPost("/api/v1/marketplace/install")
    @NmApi(tag = "marketplace", summary = "Install or update a script from a configured marketplace source")
    @NmError(status = 404, code = "not_found", desc = "Unknown source, script, or version")
    @NmError(status = 409, code = "conflict",
            desc = "Existing macro conflict (reason=package_conflict) or local edits detected (reason=local_modified)")
    @NmError(status = 422, code = "invalid_request", desc = "Invalid archive, SHA-256 mismatch, or invalid manifest")
    @NmError(status = 504, code = "game_thread_timeout", desc = "Module worker did not answer within 5 seconds")
    public MarketplaceInstallResponse install(@NmBody MarketplaceInstallRequest request,
                                              ApiContext context) throws IOException {
        try {
            return requireService().install(request);
        } catch (MarketplaceService.ConflictException conflict) {
            respondConflict(context, conflict);
            return null;
        }
    }

    @NmPost("/api/v1/marketplace/install-url")
    @NmApi(tag = "marketplace", summary = "Install a script directly from a .tar.gz download URL")
    @NmError(status = 409, code = "conflict",
            desc = "Existing macro conflict (reason=package_conflict)")
    @NmError(status = 422, code = "invalid_request", desc = "Invalid URL, archive, SHA-256 mismatch, or manifest")
    @NmError(status = 504, code = "game_thread_timeout", desc = "Module worker did not answer within 5 seconds")
    public MarketplaceInstallResponse installFromUrl(@NmBody MarketplaceInstallUrlRequest request,
                                                     ApiContext context) throws IOException {
        try {
            return requireService().installFromUrl(request);
        } catch (MarketplaceService.ConflictException conflict) {
            respondConflict(context, conflict);
            return null;
        }
    }

    @NmPost("/api/v1/marketplace/uninstall/{packageId}")
    @NmApi(tag = "marketplace", summary = "Uninstall a marketplace script (removes folder, persisted state, and provenance)")
    @NmError(status = 404, code = "not_found", desc = "Unknown installed macro")
    @NmError(status = 422, code = "invalid_request", desc = "Body must be {\"confirm\":true}")
    @NmError(status = 504, code = "game_thread_timeout", desc = "Module worker did not answer within 5 seconds")
    public void uninstall(
            @NmParam("packageId") @NmDesc("The canonical script package_id") String packageId,
            ApiContext context) {
        if (!confirmed(context)) {
            throw ApiError.unprocessable("uninstall needs a body of {\"confirm\":true}");
        }
        requireService().uninstall(packageId);
    }

    private MarketplaceService requireService() {
        if (service == null) {
            throw ApiError.notFound("marketplace service is not available");
        }
        return service;
    }

    private static void respondConflict(ApiContext context,
                                        MarketplaceService.ConflictException conflict) throws IOException {
        ApiError error = ApiError.conflict(conflict.getMessage());
        JsonObject body = Jsons.valueOf(ApiErrorBody.of(error)).getAsJsonObject();
        body.addProperty("reason", conflict.reason());
        if (conflict.existingMacroId() != null) {
            body.addProperty("existingMacroId", conflict.existingMacroId());
        }
        JsonArray files = new JsonArray();
        for (String f : conflict.modifiedFiles()) {
            files.add(f);
        }
        body.add("modifiedFiles", files);
        ApiContext.respond(context.exchange(), 409, "application/json; charset=utf-8",
                Jsons.stringify(body).getBytes(StandardCharsets.UTF_8));
        context.markHandled();
    }

    private static boolean confirmed(ApiContext context) {
        String text = new String(context.body(), StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return false;
        }
        try {
            var json = Jsons.parse(text);
            return json.isJsonObject()
                    && Boolean.TRUE.equals(Jsons.plain(json.getAsJsonObject().get("confirm")));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
