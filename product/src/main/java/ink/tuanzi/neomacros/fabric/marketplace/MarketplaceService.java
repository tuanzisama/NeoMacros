package ink.tuanzi.neomacros.fabric.marketplace;

import ink.tuanzi.neomacros.core.config.MarketplaceSettings;
import ink.tuanzi.neomacros.core.marketplace.MarketplaceIndex;
import ink.tuanzi.neomacros.core.marketplace.ScriptVersionCompat;
import ink.tuanzi.neomacros.core.marketplace.TarGzPackageExtractor;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ScriptCategory;
import ink.tuanzi.neomacros.fabric.web.GameRunner;
import ink.tuanzi.neomacros.fabric.web.http.ApiError;
import ink.tuanzi.neomacros.fabric.web.v1.MacroView;
import ink.tuanzi.neomacros.fabric.web.v1.MarketplaceDtos.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Orchestrates multi-source marketplace discovery, TTL + ETag caching,
 * dynamic endpoint adaptation, pre-install in-memory {@code .tar.gz} code
 * review, SHA-256 integrity verification, local-modification detection, and
 * atomic install/update/uninstall commits onto the macros directory.
 */
public final class MarketplaceService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger("neomacros.marketplace");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration INDEX_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_README_BYTES = 512 * 1024;
    private static final int MAX_PREVIEW_FILE_BYTES = 256 * 1024;
    private static final int ARCHIVE_LRU_CAP = 6;
    private static final int DEFAULT_PAGE_SIZE = 24;
    private static final int MAX_PAGE_SIZE = 100;

    /** Structured 409 conflict surfaced to the API controller on install/update. */
    public static final class ConflictException extends RuntimeException {
        private final String reason;
        private final String existingMacroId;
        private final List<String> modifiedFiles;

        public ConflictException(String reason, String message, String existingMacroId,
                                 List<String> modifiedFiles) {
            super(message);
            this.reason = reason;
            this.existingMacroId = existingMacroId;
            this.modifiedFiles = modifiedFiles == null ? List.of() : List.copyOf(modifiedFiles);
        }

        public String reason() {
            return reason;
        }

        public String existingMacroId() {
            return existingMacroId;
        }

        public List<String> modifiedFiles() {
            return modifiedFiles;
        }
    }

    /** Lightweight snapshot of one locally present macro folder for reconciliation. */
    public record LocalMacro(String id, String packageId, String name, String category, Path folder) {
    }

    /** Host operations implemented by {@link ink.tuanzi.neomacros.fabric.web.WebRuntime}. */
    public interface HostBridge {
        String modVersion();

        String gameVersion();

        List<LocalMacro> localMacros();

        /** The local macro with the given package id (the package id is the only identity key). */
        Optional<LocalMacro> findLocalMacro(String packageId);

        /**
         * Atomically installs or replaces a staged package folder under
         * {@code macros/<packageId>}, refreshes the module manager,
         * and returns the resulting {@link MacroView}. Runs on {@link GameRunner}.
         */
        MacroView commitStagedPackage(Path stagingDir, ScriptCategory category, MacroManifest manifest,
                                      boolean enabled, boolean isUpdate, LocalMacro replacing);

        void deleteMacro(String idOrPackageId);

        void announceMarketplaceChanged();
    }

    private record CachedSource(
            MarketplaceIndex.Index index,
            String etag,
            String lastModified,
            long fetchedAt,
            String error) {
    }

    private record CachedArchive(byte[] bytes, String sha256, long fetchedAt) {
    }

    private record CachedReadme(String text, long fetchedAt) {
    }

    private final MarketplaceSourceStore sourceStore;
    private final InstalledScriptStore installedStore;
    private final Supplier<MarketplaceSettings> settingsSupplier;
    private final Path stagingRoot;
    private final HostBridge host;
    private final GameRunner game;
    private final HttpClient http;
    private final ExecutorService fetchPool;
    private final Map<String, CachedSource> indexCache = new ConcurrentHashMap<>();
    private final Map<String, CachedReadme> readmeCache = new ConcurrentHashMap<>();
    private final Map<String, CachedArchive> archiveLru = new LinkedHashMap<>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedArchive> eldest) {
            return size() > ARCHIVE_LRU_CAP;
        }
    };

    public MarketplaceService(MarketplaceSourceStore sourceStore,
                              InstalledScriptStore installedStore,
                              Supplier<MarketplaceSettings> settingsSupplier,
                              Path stagingRoot,
                              HostBridge host,
                              GameRunner game) {
        this.sourceStore = sourceStore;
        this.installedStore = installedStore;
        this.settingsSupplier = settingsSupplier;
        this.stagingRoot = stagingRoot;
        this.host = host;
        this.game = game;
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.fetchPool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "neomacros-market-io");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public void close() {
        fetchPool.shutdownNow();
    }

    /** Called by WebRuntime when a macro is deleted outside MarketplaceService. */
    public void onMacroDeleted(String packageId) {
        if (installedStore.remove(packageId)) {
            host.announceMarketplaceChanged();
        }
    }

    /** Called by WebRuntime when a macro moves to another category. */
    public void onMacroMoved(String packageId, String newCategory) {
        installedStore.updateCategory(packageId, newCategory);
        host.announceMarketplaceChanged();
    }

    // ---- sources ------------------------------------------------------------

    public MarketplaceSourcesResponse listSources() {
        ensureEnabled();
        List<MarketplaceSourceView> views = sourceStore.all().stream()
                .map(this::toSourceView)
                .toList();
        return new MarketplaceSourcesResponse(views);
    }

    public MarketplaceSourceView addSource(MarketplaceAddSourceRequest req) {
        ensureEnabled();
        if (req == null || req.url() == null || req.url().isBlank()) {
            throw ApiError.unprocessable("source url is required");
        }
        MarketplaceSettings cfg = settings();
        try {
            MarketplaceSourceStore.validateHttpUrl(req.url(), cfg.allowHttpSources);
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable(e.getMessage());
        }
        boolean enabled = req.enabled() == null || req.enabled();
        boolean skipProbe = Boolean.TRUE.equals(req.skipProbe());
        String resolvedName = req.name();
        CachedSource probed = null;

        if (!skipProbe) {
            var tempRecord = new MarketplaceSourceStore.SourceRecord(
                    "__probe__", resolvedName == null ? "" : resolvedName, req.url().trim(),
                    true, false, 0,
                    req.headers() == null ? Map.of() : req.headers(), 0L);
            probed = fetchSourceIndex(tempRecord, true);
            if (probed.index() == null) {
                throw ApiError.unprocessable("cannot reach or parse marketplace source: "
                        + (probed.error() == null ? "unknown error" : probed.error()));
            }
            if ((resolvedName == null || resolvedName.isBlank()) && !probed.index().name().isBlank()) {
                resolvedName = probed.index().name();
            }
        }

        MarketplaceSourceStore.SourceRecord saved;
        try {
            saved = sourceStore.add(resolvedName, req.url(), enabled, req.priority(), req.headers());
        } catch (IllegalStateException e) {
            throw ApiError.conflict(e.getMessage());
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable(e.getMessage());
        }
        if (probed != null) {
            indexCache.put(saved.id(), probed);
        }
        host.announceMarketplaceChanged();
        return toSourceView(saved);
    }

    public MarketplaceSourceView updateSource(String id, MarketplaceUpdateSourceRequest req) {
        ensureEnabled();
        if (req == null) {
            throw ApiError.invalidRequest("update body is required");
        }
        MarketplaceSettings cfg = settings();
        if (req.url() != null && !req.url().isBlank()) {
            try {
                MarketplaceSourceStore.validateHttpUrl(req.url(), cfg.allowHttpSources);
            } catch (IllegalArgumentException e) {
                throw ApiError.unprocessable(e.getMessage());
            }
        }
        MarketplaceSourceStore.SourceRecord updated;
        try {
            updated = sourceStore.update(id, req.name(), req.url(), req.enabled(),
                    req.priority(), req.headers(), req.removeHeaders());
        } catch (IllegalStateException e) {
            throw ApiError.conflict(e.getMessage());
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable(e.getMessage());
        }
        if (updated == null) {
            throw ApiError.notFound("unknown marketplace source: " + id);
        }
        indexCache.remove(id);
        host.announceMarketplaceChanged();
        return toSourceView(updated);
    }

    public void deleteSource(String id) {
        ensureEnabled();
        try {
            if (!sourceStore.remove(id)) {
                throw ApiError.notFound("unknown marketplace source: " + id);
            }
        } catch (SecurityException e) {
            throw ApiError.forbidden(e.getMessage());
        }
        indexCache.remove(id);
        host.announceMarketplaceChanged();
    }

    public MarketplaceSourcesResponse refreshSources(String sourceId) {
        ensureEnabled();
        List<MarketplaceSourceStore.SourceRecord> targets;
        if (sourceId != null && !sourceId.isBlank()) {
            var one = sourceStore.get(sourceId);
            if (one == null) {
                throw ApiError.notFound("unknown marketplace source: " + sourceId);
            }
            targets = List.of(one);
        } else {
            targets = sourceStore.enabledSources();
        }
        fetchAllParallel(targets, true);
        readmeCache.clear();
        host.announceMarketplaceChanged();
        return listSources();
    }

    // ---- catalog & detail ---------------------------------------------------

    public MarketplaceCatalogResponse searchCatalog(String q, String sourceFilter, String categoryFilter,
                                                    String tagFilter, String sort, String view,
                                                    int page, int pageSize) {
        ensureEnabled();
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(MAX_PAGE_SIZE, Math.max(1, pageSize <= 0 ? DEFAULT_PAGE_SIZE : pageSize));
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String cat = categoryFilter == null ? "" : categoryFilter.trim().toLowerCase(Locale.ROOT);
        String tag = tagFilter == null ? "" : tagFilter.trim().toLowerCase(Locale.ROOT);
        String viewMode = view == null || view.isBlank() ? "discover" : view.trim().toLowerCase(Locale.ROOT);
        String sortBy = sort == null || sort.isBlank() ? "popular" : sort.trim().toLowerCase(Locale.ROOT);

        List<MarketplaceSourceStore.SourceRecord> targetSources = sourceStore.enabledSources();
        if (sourceFilter != null && !sourceFilter.isBlank()) {
            targetSources = targetSources.stream()
                    .filter(s -> s.id().equals(sourceFilter))
                    .toList();
            if (targetSources.isEmpty()) {
                throw ApiError.notFound("unknown or disabled marketplace source: " + sourceFilter);
            }
        }

        Map<String, CachedSource> fetched = fetchAllParallel(targetSources, false);
        Map<String, LocalMacro> localByPkg = snapshotLocalMacros();
        pruneStaleInstalledRecords(localByPkg);

        List<MarketplaceSourceStatus> statuses = new ArrayList<>();
        TreeSet<String> allTags = new TreeSet<>();
        List<MarketplaceCatalogItem> matched = new ArrayList<>();

        for (MarketplaceSourceStore.SourceRecord src : targetSources) {
            CachedSource cached = fetched.get(src.id());
            boolean ok = cached != null && cached.index() != null && cached.error() == null;
            int count = cached != null && cached.index() != null ? cached.index().scripts().size() : 0;
            statuses.add(new MarketplaceSourceStatus(
                    src.id(), src.name(), ok,
                    cached == null ? "not fetched" : cached.error(),
                    count, cached == null ? 0L : cached.fetchedAt()));
            if (cached == null || cached.index() == null) {
                continue;
            }
            List<MarketplaceIndex.ScriptItem> scripts = resolveScriptsForQuery(
                    src, cached.index(), query, cat, tag, sortBy, safePage, safePageSize);
            for (MarketplaceIndex.ScriptItem script : scripts) {
                allTags.addAll(script.tags());
                MarketplaceCatalogItem item = toCatalogItem(src, script, localByPkg);
                if (!matchesView(item, viewMode)) {
                    continue;
                }
                if (!cat.isEmpty() && !cat.equals(item.category())) {
                    continue;
                }
                if (!tag.isEmpty() && !item.tags().contains(tag)) {
                    continue;
                }
                if (!query.isEmpty() && !matchesQuery(item, query)) {
                    continue;
                }
                matched.add(item);
            }
        }

        sortCatalog(matched, sortBy);

        int total = matched.size();
        int from = Math.min((safePage - 1) * safePageSize, total);
        int to = Math.min(from + safePageSize, total);
        return new MarketplaceCatalogResponse(
                List.copyOf(matched.subList(from, to)),
                total, safePage, safePageSize,
                List.copyOf(allTags), List.copyOf(statuses));
    }

    public MarketplaceScriptDetail getScriptDetail(String sourceId, String scriptId) {
        ensureEnabled();
        MarketplaceSourceStore.SourceRecord source = requireSource(sourceId);
        CachedSource cached = fetchSourceIndex(source, false);
        if (cached.index() == null) {
            throw new ApiError(502, "source_unavailable",
                    "marketplace source '" + sourceId + "' is unavailable: " + cached.error());
        }
        MarketplaceIndex.ScriptItem script = findScriptInSource(source, cached.index(), scriptId);
        if (script == null) {
            throw ApiError.notFound("script '" + scriptId + "' not found in source '" + sourceId + "'");
        }
        String readme = resolveReadme(source, script);
        Map<String, LocalMacro> localByPkg = snapshotLocalMacros();
        pruneStaleInstalledRecords(localByPkg);

        InstalledScriptStore.InstalledRecord installed = installedStore.get(script.id());
        LocalMacro local = localByPkg.get(script.id());
        boolean isInstalled = local != null;
        String installedVersion = installed != null ? installed.installedVersion() : null;
        boolean updateAvailable = installed != null && isInstalled
                && ScriptVersionCompat.isNewer(script.latestVersion(), installed.installedVersion());
        List<String> modifiedFiles = (installed != null && isInstalled)
                ? InstalledScriptStore.detectLocalModifications(installed, local.folder())
                : List.of();

        List<MarketplaceVersionView> versions = script.versions().stream()
                .map(this::toVersionView)
                .toList();

        return new MarketplaceScriptDetail(
                source.id(), source.name(), source.builtin(),
                script.id(), script.title(), script.summary(), script.author(),
                script.category(), script.tags(), script.license(),
                script.homepage(), script.supportURL(), script.icon(),
                readme, script.downloads(), script.rating(),
                script.updatedAt(), script.latestVersion(), versions,
                isInstalled, installedVersion,
                local != null ? local.id() : null,
                installed != null ? installed.sourceId() : null,
                updateAvailable, !modifiedFiles.isEmpty(), modifiedFiles);
    }

    /**
     * Returns all previewable files for a script version BEFORE installation.
     * Prefers explicit {@code previewFiles} URLs when declared; otherwise downloads
     * the {@code .tar.gz} into the bounded in-memory LRU cache, verifies SHA-256,
     * and inspects its contents completely in memory (never touching {@code macros/}).
     */
    public MarketplacePreviewResponse previewFiles(String sourceId, String scriptId, String requestedVersion) {
        ensureEnabled();
        MarketplaceSourceStore.SourceRecord source = requireSource(sourceId);
        CachedSource cached = fetchSourceIndex(source, false);
        if (cached.index() == null) {
            throw new ApiError(502, "source_unavailable",
                    "marketplace source '" + sourceId + "' is unavailable: " + cached.error());
        }
        MarketplaceIndex.ScriptItem script = findScriptInSource(source, cached.index(), scriptId);
        if (script == null) {
            throw ApiError.notFound("script '" + scriptId + "' not found in source '" + sourceId + "'");
        }
        MarketplaceIndex.VersionItem version = script.resolveVersion(requestedVersion);
        if (version == null) {
            throw ApiError.notFound("version '" + requestedVersion + "' not found for '" + scriptId + "'");
        }

        MarketplaceSettings cfg = settings();
        if (!version.previewFiles().isEmpty()) {
            List<MarketplacePreviewFile> files = new ArrayList<>();
            for (MarketplaceIndex.PreviewFile pf : version.previewFiles()) {
                try {
                    MarketplaceSourceStore.validateHttpUrl(pf.url(), cfg.allowHttpSources);
                    byte[] raw = downloadBytes(pf.url(), headersFor(source, pf.url()),
                            INDEX_TIMEOUT, MAX_PREVIEW_FILE_BYTES + 1);
                    boolean truncated = raw.length > MAX_PREVIEW_FILE_BYTES;
                    int len = truncated ? MAX_PREVIEW_FILE_BYTES : raw.length;
                    boolean binary = !TarGzPackageExtractor.isTextFile(pf.path());
                    String text = binary ? "" : new String(raw, 0, len, StandardCharsets.UTF_8);
                    files.add(new MarketplacePreviewFile(pf.path(), text, raw.length, binary, truncated));
                } catch (RuntimeException | IOException e) {
                    LOG.debug("preview file fetch failed ({}): {}", pf.url(), e.toString());
                }
            }
            if (!files.isEmpty()) {
                return new MarketplacePreviewResponse(
                        source.id(), script.id(), version.version(),
                        version.sha256(), !version.sha256().isEmpty(), List.copyOf(files));
            }
        }

        // Fallback (standard path for any .tar.gz source): download to bounded memory LRU and inspect.
        CachedArchive archive = fetchAndVerifyArchive(source, version.downloadUrl(), version.sha256());
        long maxBytes = (long) cfg.maxPackageSizeMb * 1024L * 1024L;
        TarGzPackageExtractor.ExtractedPackage pkg;
        try {
            pkg = TarGzPackageExtractor.inspect(
                    archive.bytes(), ScriptCategory.fromDirName(script.category()),
                    script.id(), maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.debug("preview manifest warning: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid package archive: " + e.getMessage());
        }

        List<MarketplacePreviewFile> files = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : pkg.files().entrySet()) {
            String path = entry.getKey();
            byte[] data = entry.getValue();
            boolean binary = !TarGzPackageExtractor.isTextFile(path);
            boolean truncated = !binary && data.length > MAX_PREVIEW_FILE_BYTES;
            int len = truncated ? MAX_PREVIEW_FILE_BYTES : data.length;
            String text = binary ? "" : new String(data, 0, len, StandardCharsets.UTF_8);
            files.add(new MarketplacePreviewFile(path, text, data.length, binary, truncated));
        }
        return new MarketplacePreviewResponse(
                source.id(), script.id(), version.version(),
                archive.sha256(), !version.sha256().isEmpty(), List.copyOf(files));
    }

    public MarketplaceInstalledResponse listInstalled() {
        ensureEnabled();
        Map<String, LocalMacro> localByPkg = snapshotLocalMacros();
        pruneStaleInstalledRecords(localByPkg);

        List<MarketplaceSourceStore.SourceRecord> enabled = sourceStore.enabledSources();
        Map<String, CachedSource> fetched = fetchAllParallel(enabled, false);

        List<MarketplaceInstalledItem> items = new ArrayList<>();
        int updatable = 0;
        for (InstalledScriptStore.InstalledRecord rec : installedStore.all()) {
            LocalMacro local = localByPkg.get(rec.packageId());
            if (local == null) {
                continue;
            }
            MarketplaceSourceStore.SourceRecord src = sourceStore.get(rec.sourceId());
            String sourceName = src != null ? src.name()
                    : ("direct-url".equals(rec.sourceId()) ? "Direct URL" : rec.sourceId());
            String latest = null;
            CachedSource cached = fetched.get(rec.sourceId());
            if (cached != null && cached.index() != null) {
                for (MarketplaceIndex.ScriptItem s : cached.index().scripts()) {
                    if (s.id().equals(rec.packageId())) {
                        latest = s.latestVersion();
                        break;
                    }
                }
            }
            boolean updateAvailable = latest != null
                    && ScriptVersionCompat.isNewer(latest, rec.installedVersion());
            if (updateAvailable) {
                updatable++;
            }
            List<String> modified = InstalledScriptStore.detectLocalModifications(rec, local.folder());
            items.add(new MarketplaceInstalledItem(
                    rec.packageId(), rec.name(), local.id(), local.category(),
                    rec.sourceId(), sourceName, rec.installedVersion(), latest,
                    updateAvailable, !modified.isEmpty(), modified,
                    rec.installedAt(), rec.updatedAt(), rec.directUrl()));
        }
        return new MarketplaceInstalledResponse(List.copyOf(items), updatable);
    }

    // ---- install / update / uninstall ---------------------------------------

    public MarketplaceInstallResponse install(MarketplaceInstallRequest req) {
        ensureEnabled();
        if (req == null || req.sourceId() == null || req.sourceId().isBlank()
                || req.scriptId() == null || req.scriptId().isBlank()) {
            throw ApiError.unprocessable("sourceId and scriptId are required");
        }
        MarketplaceSourceStore.SourceRecord source = requireSource(req.sourceId());
        CachedSource cached = fetchSourceIndex(source, false);
        if (cached.index() == null) {
            throw new ApiError(502, "source_unavailable",
                    "marketplace source '" + req.sourceId() + "' is unavailable: " + cached.error());
        }
        MarketplaceIndex.ScriptItem script = findScriptInSource(source, cached.index(), req.scriptId());
        if (script == null) {
            throw ApiError.notFound("script '" + req.scriptId() + "' not found in source '" + req.sourceId() + "'");
        }
        MarketplaceIndex.VersionItem version = script.resolveVersion(req.version());
        if (version == null) {
            throw ApiError.notFound("version '" + req.version() + "' not found for '" + req.scriptId() + "'");
        }

        // Download, verify SHA-256, and unpack completely off the game/module thread.
        CachedArchive archive = fetchAndVerifyArchive(source, version.downloadUrl(), version.sha256());
        MarketplaceSettings cfg = settings();
        long maxBytes = (long) cfg.maxPackageSizeMb * 1024L * 1024L;
        TarGzPackageExtractor.ExtractedPackage pkg;
        try {
            pkg = TarGzPackageExtractor.inspect(
                    archive.bytes(), ScriptCategory.fromDirName(script.category()),
                    script.id(), maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.warn("neomacros marketplace: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid package archive: " + e.getMessage());
        }

        boolean enabled = req.enabled() == null || req.enabled();
        boolean force = Boolean.TRUE.equals(req.force());
        boolean overwrite = Boolean.TRUE.equals(req.overwrite());
        return commitExtractedPackage(pkg, archive.sha256(), source.id(), source.name(),
                source.url(), null, version.version(), enabled, force, overwrite);
    }

    public MarketplaceInstallResponse installFromUrl(MarketplaceInstallUrlRequest req) {
        ensureEnabled();
        if (req == null || req.url() == null || req.url().isBlank()) {
            throw ApiError.unprocessable("url is required");
        }
        MarketplaceSettings cfg = settings();
        String url = req.url().trim();
        try {
            MarketplaceSourceStore.validateHttpUrl(url, cfg.allowHttpSources);
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable(e.getMessage());
        }
        String expectedSha = MarketplaceIndex.normalizeSha256(req.sha256());
        CachedArchive archive = fetchAndVerifyArchive(null, url, expectedSha);
        long maxBytes = (long) cfg.maxPackageSizeMb * 1024L * 1024L;
        TarGzPackageExtractor.ExtractedPackage pkg;
        try {
            pkg = TarGzPackageExtractor.inspect(
                    archive.bytes(), null, null, maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.warn("neomacros marketplace: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid tar.gz script package: " + e.getMessage());
        }

        boolean enabled = req.enabled() == null || req.enabled();
        boolean overwrite = Boolean.TRUE.equals(req.overwrite());
        return commitExtractedPackage(pkg, archive.sha256(), "direct-url", "Direct URL",
                url, url, pkg.manifest().version(), enabled, overwrite, overwrite);
    }

    public void uninstall(String packageId) {
        ensureEnabled();
        if (packageId == null || packageId.isBlank()) {
            throw ApiError.unprocessable("packageId is required");
        }
        game.call(() -> {
            host.deleteMacro(packageId);
            installedStore.remove(packageId);
            return null;
        });
        host.announceMarketplaceChanged();
    }

    // ---- commit pipeline ----------------------------------------------------

    private MarketplaceInstallResponse commitExtractedPackage(
            TarGzPackageExtractor.ExtractedPackage pkg,
            String archiveSha256,
            String sourceId,
            String sourceName,
            String sourceUrl,
            String directUrl,
            String installedVersion,
            boolean enabled,
            boolean force,
            boolean overwrite) {

        MacroManifest manifest = pkg.manifest();
        String packageId = manifest.packageId();

        // Write files to staging off the game/module thread.
        Path stagingDir = stagingRoot.resolve("stage-" + UUID.randomUUID());
        try {
            TarGzPackageExtractor.extractToDirectory(pkg, stagingDir);
        } catch (IOException e) {
            deleteQuietly(stagingDir);
            throw new ApiError(500, ApiError.INTERNAL, "cannot stage script package: " + e.getMessage());
        }

        try {
            return game.call(() -> {
                InstalledScriptStore.InstalledRecord existingRec = installedStore.get(packageId);
                Optional<LocalMacro> existingMacroOpt = host.findLocalMacro(packageId);
                LocalMacro existingMacro = existingMacroOpt.orElse(null);
                boolean isUpdate = false;

                if (existingMacro != null) {
                    boolean managedSamePackage = existingRec != null
                            && existingMacro.packageId().equals(packageId);
                    if (managedSamePackage) {
                        List<String> modified = InstalledScriptStore.detectLocalModifications(
                                existingRec, existingMacro.folder());
                        if (!modified.isEmpty() && !force) {
                            throw new ConflictException(
                                    "local_modified",
                                    "local modifications detected in '" + packageId + "'",
                                    existingMacro.id(),
                                    modified);
                        }
                        isUpdate = true;
                    } else if (!overwrite) {
                        throw new ConflictException(
                                "package_conflict",
                                "a local macro '" + existingMacro.id() + "' already uses package_id '"
                                        + packageId + "'",
                                existingMacro.id(),
                                List.of());
                    }
                }

                MacroView macroView = host.commitStagedPackage(
                        stagingDir, pkg.category(), manifest, enabled, isUpdate, existingMacro);

                long now = System.currentTimeMillis();
                long installedAt = existingRec != null ? existingRec.installedAt() : now;
                InstalledScriptStore.InstalledRecord record = new InstalledScriptStore.InstalledRecord(
                        packageId, manifest.name(), pkg.category().dirName(),
                        sourceId, sourceUrl, installedVersion,
                        installedAt, now, archiveSha256, pkg.fileHashes(), directUrl);
                installedStore.put(record);
                host.announceMarketplaceChanged();

                MarketplaceInstalledItem item = new MarketplaceInstalledItem(
                        record.packageId(), record.name(), macroView.id(), record.category(),
                        record.sourceId(), sourceName, record.installedVersion(), installedVersion,
                        false, false, List.of(), record.installedAt(), record.updatedAt(),
                        record.directUrl());
                boolean requiresTrust = !manifest.permissions().isEmpty();
                return new MarketplaceInstallResponse(macroView, item, requiresTrust);
            });
        } finally {
            deleteQuietly(stagingDir);
        }
    }

    // ---- fetching & caching -------------------------------------------------

    private Map<String, CachedSource> fetchAllParallel(List<MarketplaceSourceStore.SourceRecord> sources,
                                                       boolean forceRefresh) {
        if (sources.isEmpty()) {
            return Map.of();
        }
        Map<String, CompletableFuture<CachedSource>> futures = new LinkedHashMap<>();
        for (MarketplaceSourceStore.SourceRecord src : sources) {
            futures.put(src.id(), CompletableFuture.supplyAsync(
                    () -> fetchSourceIndex(src, forceRefresh), fetchPool));
        }
        Map<String, CachedSource> out = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<CachedSource>> e : futures.entrySet()) {
            try {
                out.put(e.getKey(), e.getValue().join());
            } catch (RuntimeException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                out.put(e.getKey(), new CachedSource(null, null, null,
                        System.currentTimeMillis(), cause.getMessage()));
            }
        }
        return out;
    }

    private CachedSource fetchSourceIndex(MarketplaceSourceStore.SourceRecord source, boolean forceRefresh) {
        MarketplaceSettings cfg = settings();
        long ttlMs = Math.max(1, cfg.cacheTtlMinutes) * 60_000L;
        long now = System.currentTimeMillis();
        CachedSource existing = indexCache.get(source.id());
        if (!forceRefresh && existing != null && existing.index() != null
                && (now - existing.fetchedAt()) < ttlMs) {
            return existing;
        }
        try {
            URI uri = MarketplaceSourceStore.validateHttpUrl(source.url(), cfg.allowHttpSources);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .header("Accept", "application/json")
                    .header("User-Agent", "NeoMacros/" + host.modVersion())
                    .timeout(INDEX_TIMEOUT)
                    .GET();
            if (existing != null && existing.index() != null) {
                if (existing.etag() != null) {
                    req.header("If-None-Match", existing.etag());
                }
                if (existing.lastModified() != null) {
                    req.header("If-Modified-Since", existing.lastModified());
                }
            }
            applyHeaders(req, source.headers());
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 304 && existing != null && existing.index() != null) {
                CachedSource refreshed = new CachedSource(existing.index(), existing.etag(),
                        existing.lastModified(), now, null);
                putCacheIfPersisted(source.id(), refreshed);
                return refreshed;
            }
            if (resp.statusCode() != 200) {
                String err = "HTTP " + resp.statusCode();
                CachedSource failed = new CachedSource(existing != null ? existing.index() : null,
                        existing != null ? existing.etag() : null,
                        existing != null ? existing.lastModified() : null, now, err);
                putCacheIfPersisted(source.id(), failed);
                return failed;
            }
            MarketplaceIndex.Index index = MarketplaceIndex.parse(resp.body(), source.url(),
                    msg -> LOG.debug("marketplace source {}: {}", source.id(), msg));
            String etag = resp.headers().firstValue("ETag").orElse(null);
            String lastMod = resp.headers().firstValue("Last-Modified").orElse(null);
            CachedSource fresh = new CachedSource(index, etag, lastMod, now, null);
            putCacheIfPersisted(source.id(), fresh);
            return fresh;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CachedSource(existing != null ? existing.index() : null, null, null,
                    now, "interrupted");
        } catch (RuntimeException | IOException e) {
            String err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            CachedSource failed = new CachedSource(existing != null ? existing.index() : null,
                    existing != null ? existing.etag() : null,
                    existing != null ? existing.lastModified() : null, now, err);
            putCacheIfPersisted(source.id(), failed);
            return failed;
        }
    }

    private void putCacheIfPersisted(String id, CachedSource cached) {
        if (!"__probe__".equals(id)) {
            indexCache.put(id, cached);
        }
    }

    private List<MarketplaceIndex.ScriptItem> resolveScriptsForQuery(
            MarketplaceSourceStore.SourceRecord source, MarketplaceIndex.Index index,
            String query, String category, String tag, String sort, int page, int pageSize) {
        if (index.capabilities().supportsRemoteSearch()
                && (!query.isEmpty() || !category.isEmpty() || !tag.isEmpty())) {
            try {
                String url = expandTemplate(index.capabilities().searchEndpoint(), Map.of(
                        "q", query,
                        "category", category,
                        "tag", tag,
                        "sort", sort,
                        "page", String.valueOf(page),
                        "pageSize", String.valueOf(pageSize)));
                MarketplaceSourceStore.validateHttpUrl(url, settings().allowHttpSources);
                byte[] body = downloadBytes(url, headersFor(source, url), INDEX_TIMEOUT, 2 * 1024 * 1024);
                return MarketplaceIndex.parseRemoteSearch(
                        new String(body, StandardCharsets.UTF_8), source.url(),
                        msg -> LOG.debug("remote search {}: {}", source.id(), msg)).scripts();
            } catch (RuntimeException | IOException e) {
                LOG.debug("remote search failed for {} (falling back to index): {}", source.id(), e.toString());
            }
        }
        return index.scripts();
    }

    private MarketplaceIndex.ScriptItem findScriptInSource(MarketplaceSourceStore.SourceRecord source,
                                                           MarketplaceIndex.Index index,
                                                           String scriptId) {
        if (index.capabilities().supportsRemoteScript()) {
            try {
                String url = expandTemplate(index.capabilities().scriptEndpoint(), Map.of("id", scriptId));
                MarketplaceSourceStore.validateHttpUrl(url, settings().allowHttpSources);
                byte[] body = downloadBytes(url, headersFor(source, url), INDEX_TIMEOUT, 2 * 1024 * 1024);
                MarketplaceIndex.ScriptItem remote = MarketplaceIndex.parseRemoteScript(
                        new String(body, StandardCharsets.UTF_8), source.url(),
                        msg -> LOG.debug("remote script {}: {}", source.id(), msg));
                if (remote != null) {
                    return remote;
                }
            } catch (RuntimeException | IOException e) {
                LOG.debug("remote script lookup failed for {}/{}: {}", source.id(), scriptId, e.toString());
            }
        }
        for (MarketplaceIndex.ScriptItem item : index.scripts()) {
            if (item.id().equals(scriptId)) {
                return item;
            }
        }
        return null;
    }

    private String resolveReadme(MarketplaceSourceStore.SourceRecord source,
                                 MarketplaceIndex.ScriptItem script) {
        if (script.readme() != null && !script.readme().isBlank()) {
            return script.readme();
        }
        if (script.readmeUrl() == null || script.readmeUrl().isBlank()) {
            return "";
        }
        long ttlMs = Math.max(1, settings().cacheTtlMinutes) * 60_000L;
        long now = System.currentTimeMillis();
        CachedReadme cached = readmeCache.get(script.readmeUrl());
        if (cached != null && (now - cached.fetchedAt()) < ttlMs) {
            return cached.text();
        }
        try {
            MarketplaceSourceStore.validateHttpUrl(script.readmeUrl(), settings().allowHttpSources);
            byte[] bytes = downloadBytes(script.readmeUrl(), headersFor(source, script.readmeUrl()),
                    INDEX_TIMEOUT, MAX_README_BYTES);
            String text = new String(bytes, StandardCharsets.UTF_8);
            readmeCache.put(script.readmeUrl(), new CachedReadme(text, now));
            return text;
        } catch (RuntimeException | IOException e) {
            LOG.debug("readme fetch failed ({}): {}", script.readmeUrl(), e.toString());
            return "";
        }
    }

    private CachedArchive fetchAndVerifyArchive(MarketplaceSourceStore.SourceRecord source,
                                                String downloadUrl, String expectedSha256) {
        MarketplaceSettings cfg = settings();
        try {
            MarketplaceSourceStore.validateHttpUrl(downloadUrl, cfg.allowHttpSources);
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable(e.getMessage());
        }
        String cacheKey = downloadUrl + "#" + (expectedSha256 == null ? "" : expectedSha256);
        long ttlMs = Math.max(1, cfg.cacheTtlMinutes) * 60_000L;
        long now = System.currentTimeMillis();
        synchronized (archiveLru) {
            CachedArchive hit = archiveLru.get(cacheKey);
            if (hit != null && (now - hit.fetchedAt()) < ttlMs) {
                return hit;
            }
        }
        long maxBytes = (long) cfg.maxPackageSizeMb * 1024L * 1024L;
        byte[] bytes;
        try {
            bytes = downloadBytes(downloadUrl, headersFor(source, downloadUrl), DOWNLOAD_TIMEOUT, maxBytes);
        } catch (IOException e) {
            throw new ApiError(502, "download_failed",
                    "cannot download package from " + downloadUrl + ": " + e.getMessage());
        }
        String actualSha = TarGzPackageExtractor.sha256Hex(bytes);
        if (expectedSha256 != null && !expectedSha256.isBlank()
                && !expectedSha256.equalsIgnoreCase(actualSha)) {
            throw ApiError.unprocessable("package SHA-256 mismatch: expected "
                    + expectedSha256 + " but got " + actualSha);
        }
        CachedArchive fresh = new CachedArchive(bytes, actualSha, now);
        synchronized (archiveLru) {
            archiveLru.put(cacheKey, fresh);
        }
        return fresh;
    }

    private byte[] downloadBytes(String url, Map<String, String> headers,
                                 Duration timeout, long maxBytes) throws IOException {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "NeoMacros/" + host.modVersion())
                .timeout(timeout)
                .GET();
        applyHeaders(req, headers);
        HttpResponse<InputStream> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (resp.statusCode() != 200) {
            try (InputStream ignored = resp.body()) {
                throw new IOException("HTTP " + resp.statusCode());
            }
        }
        try (InputStream in = resp.body()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("response exceeds size cap of " + maxBytes + " bytes");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /**
     * Same-origin header isolation: custom auth headers from a private source
     * are ONLY sent to URLs sharing the exact {@code (scheme, host, port)}
     * origin of that source's index URL.
     */
    private static Map<String, String> headersFor(MarketplaceSourceStore.SourceRecord source, String targetUrl) {
        if (source == null || source.headers().isEmpty()) {
            return Map.of();
        }
        return MarketplaceSourceStore.sameOrigin(source.url(), targetUrl)
                ? source.headers() : Map.of();
    }

    private static void applyHeaders(HttpRequest.Builder builder, Map<String, String> headers) {
        if (headers != null) {
            headers.forEach(builder::header);
        }
    }

    private static String expandTemplate(String template, Map<String, String> params) {
        String out = template;
        for (Map.Entry<String, String> e : params.entrySet()) {
            String encoded = URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8);
            out = out.replace("{" + e.getKey() + "}", encoded);
        }
        return out;
    }

    // ---- view builders & filtering ------------------------------------------

    private MarketplaceSourceView toSourceView(MarketplaceSourceStore.SourceRecord src) {
        CachedSource cached = indexCache.get(src.id());
        boolean ok = cached == null || (cached.index() != null && cached.error() == null);
        int count = cached != null && cached.index() != null ? cached.index().scripts().size() : 0;
        boolean remote = cached != null && cached.index() != null
                && cached.index().capabilities().supportsRemoteSearch();
        return new MarketplaceSourceView(
                src.id(), src.name(), src.url(), src.enabled(), src.builtin(),
                src.priority(), src.headerNames(), src.addedAt(),
                ok, cached == null ? null : cached.error(),
                count, cached == null ? 0L : cached.fetchedAt(), remote);
    }

    private MarketplaceVersionView toVersionView(MarketplaceIndex.VersionItem v) {
        ScriptVersionCompat.Result compat = ScriptVersionCompat.evaluate(
                v.minModVersion(), v.mcVersions(), host.modVersion(), host.gameVersion());
        return new MarketplaceVersionView(
                v.version(), v.releasedAt(), v.changelog(), v.minModVersion(),
                v.mcVersions(), v.permissions(), v.downloadUrl(), v.sha256(),
                v.size(), compat.code(), compat.reason());
    }

    private MarketplaceCatalogItem toCatalogItem(MarketplaceSourceStore.SourceRecord src,
                                                 MarketplaceIndex.ScriptItem script,
                                                 Map<String, LocalMacro> localByPkg) {
        MarketplaceIndex.VersionItem latest = script.resolveVersion(null);
        ScriptVersionCompat.Result compat = latest == null
                ? ScriptVersionCompat.Result.UNKNOWN_RES
                : ScriptVersionCompat.evaluate(latest.minModVersion(), latest.mcVersions(),
                        host.modVersion(), host.gameVersion());
        InstalledScriptStore.InstalledRecord rec = installedStore.get(script.id());
        LocalMacro local = localByPkg.get(script.id());
        boolean isInstalled = local != null;
        boolean updateAvailable = rec != null && isInstalled
                && ScriptVersionCompat.isNewer(script.latestVersion(), rec.installedVersion());
        boolean locallyModified = rec != null && isInstalled
                && !InstalledScriptStore.detectLocalModifications(rec, local.folder()).isEmpty();
        return new MarketplaceCatalogItem(
                src.id(), src.name(), src.builtin(),
                script.id(), script.title(), script.summary(), script.author(),
                script.category(), script.tags(), script.license(),
                script.homepage(), script.supportURL(), script.icon(),
                script.downloads(), script.rating(), script.updatedAt(),
                script.latestVersion(),
                latest == null ? List.of() : latest.permissions(),
                compat.code(), compat.reason(),
                isInstalled, rec != null ? rec.installedVersion() : null,
                local != null ? local.id() : null,
                rec != null ? rec.sourceId() : null,
                updateAvailable, locallyModified);
    }

    private static boolean matchesView(MarketplaceCatalogItem item, String view) {
        return switch (view) {
            case "installed" -> item.installed();
            case "updates" -> item.installed() && item.updateAvailable();
            default -> true;
        };
    }

    private static boolean matchesQuery(MarketplaceCatalogItem item, String q) {
        if (item.id().toLowerCase(Locale.ROOT).contains(q)
                || item.title().toLowerCase(Locale.ROOT).contains(q)
                || item.summary().toLowerCase(Locale.ROOT).contains(q)
                || item.author().toLowerCase(Locale.ROOT).contains(q)) {
            return true;
        }
        for (String t : item.tags()) {
            if (t.toLowerCase(Locale.ROOT).contains(q)) {
                return true;
            }
        }
        return false;
    }

    private static void sortCatalog(List<MarketplaceCatalogItem> items, String sortBy) {
        Comparator<MarketplaceCatalogItem> cmp = switch (sortBy) {
            case "updated" -> Comparator.comparing(MarketplaceCatalogItem::updatedAt, Comparator.reverseOrder());
            case "name" -> Comparator.comparing(item -> item.title().toLowerCase(Locale.ROOT));
            case "rating" -> Comparator.comparingDouble(
                    (MarketplaceCatalogItem i) -> i.rating() == null ? -1.0 : i.rating()).reversed();
            default -> Comparator.comparingLong(MarketplaceCatalogItem::downloads).reversed();
        };
        items.sort(cmp.thenComparing(MarketplaceCatalogItem::id));
    }

    private Map<String, LocalMacro> snapshotLocalMacros() {
        List<LocalMacro> list = game.call(host::localMacros);
        Map<String, LocalMacro> map = new LinkedHashMap<>();
        for (LocalMacro m : list) {
            map.put(m.packageId(), m);
        }
        return map;
    }

    private void pruneStaleInstalledRecords(Map<String, LocalMacro> localByPkg) {
        for (InstalledScriptStore.InstalledRecord rec : installedStore.all()) {
            if (!localByPkg.containsKey(rec.packageId())) {
                installedStore.remove(rec.packageId());
            }
        }
    }

    private MarketplaceSourceStore.SourceRecord requireSource(String sourceId) {
        MarketplaceSourceStore.SourceRecord src = sourceStore.get(sourceId);
        if (src == null) {
            throw ApiError.notFound("unknown marketplace source: " + sourceId);
        }
        return src;
    }

    private MarketplaceSettings settings() {
        MarketplaceSettings s = settingsSupplier.get();
        return s != null ? s : new MarketplaceSettings();
    }

    private void ensureEnabled() {
        if (!settings().enabled) {
            throw ApiError.forbidden("marketplace is disabled in config.json (core.marketplace.enabled)");
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
