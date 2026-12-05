package ink.tuanzi.neomacros.fabric.marketplace;

import ink.tuanzi.neomacros.core.config.MarketplaceSettings;
import ink.tuanzi.neomacros.core.marketplace.MarketplaceIndex;
import ink.tuanzi.neomacros.core.marketplace.ScriptVersionCompat;
import ink.tuanzi.neomacros.core.marketplace.TarGzPackageExtractor;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.version.Semver;
import ink.tuanzi.neomacros.core.version.SemverRange;
import ink.tuanzi.neomacros.fabric.marketplace.dependency.DependencyPlanner;
import ink.tuanzi.neomacros.fabric.marketplace.dependency.ResolvePlan;
import ink.tuanzi.neomacros.fabric.marketplace.dependency.SourceUrls;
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
import java.util.Set;
import java.util.TreeMap;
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
public final class MarketplaceService implements AutoCloseable, DependencyPlanner.Context {

    private static final Logger LOG = LoggerFactory.getLogger("neomacros.marketplace");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration INDEX_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_README_BYTES = 512 * 1024;
    private static final int MAX_PREVIEW_FILE_BYTES = 256 * 1024;
    private static final int ARCHIVE_LRU_CAP = 6;
    private static final int DEFAULT_PAGE_SIZE = 24;
    private static final int MAX_PAGE_SIZE = 100;

    /** Structured 409 conflict surfaced to the API controller on install/update/uninstall. */
    public static final class ConflictException extends RuntimeException {
        private final String reason;
        private final String existingMacroId;
        private final List<String> modifiedFiles;
        private final List<String> dependents;

        public ConflictException(String reason, String message, String existingMacroId,
                                 List<String> modifiedFiles) {
            this(reason, message, existingMacroId, modifiedFiles, List.of());
        }

        public ConflictException(String reason, String message, String existingMacroId,
                                 List<String> modifiedFiles, List<String> dependents) {
            super(message);
            this.reason = reason;
            this.existingMacroId = existingMacroId;
            this.modifiedFiles = modifiedFiles == null ? List.of() : List.copyOf(modifiedFiles);
            this.dependents = dependents == null ? List.of() : List.copyOf(dependents);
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

        /** The local packages that still declare this one ({@code in_use}). */
        public List<String> dependents() {
            return dependents;
        }
    }

    /** Lightweight snapshot of one locally present macro folder for reconciliation. */
    public record LocalMacro(String id, String packageId, String name, Path folder,
                             MacroManifest manifest) {
    }

    /** Host operations implemented by {@link ink.tuanzi.neomacros.fabric.web.WebRuntime}. */
    public interface HostBridge {
        String modVersion();

        String gameVersion();

        List<LocalMacro> localMacros();

        /** The local macro with the given package id (the package id is the only identity key). */
        Optional<LocalMacro> findLocalMacro(String packageId);

        /** The panel view of the installed package, when present (plan replays with no root commit). */
        Optional<MacroView> viewOfPackage(String packageId);

        /**
         * Atomically installs or replaces a staged package folder under
         * {@code macros/<packageId>}, refreshes the module manager,
         * and returns the resulting {@link MacroView}. Runs on {@link GameRunner}.
         * When {@code backupDir} is non-null, a replaced folder moves into
         * {@code <backupDir>/<packageId>} and survives the commit (the install
         * transaction deletes it only after every step succeeded); null keeps
         * the single-package behavior (temporary backup, dropped on success).
         */
        MacroView commitStagedPackage(Path stagingDir, MacroManifest manifest,
                                      boolean enabled, boolean isUpdate, LocalMacro replacing,
                                      Path backupDir);

        /**
         * Moves the replaced folders of an aborted transaction back out of
         * {@code backupDir/<packageId>} and re-discovers them. Runs on {@link GameRunner}.
         */
        void restoreReplaced(Path backupDir, List<String> packageIds);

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
    private final DependencyPlanner planner;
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
        this.planner = new DependencyPlanner(this, settingsSupplier);
    }

    /** The install planner over this service's sources and local packages. */
    DependencyPlanner planner() {
        return planner;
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

    // ---- DependencyPlanner.Context -------------------------------------------

    @Override
    public DependencyPlanner.LocalPackage local(String packageId) {
        return game.call(() -> host.findLocalMacro(packageId))
                .map(MarketplaceService::toLocalPackage)
                .orElse(null);
    }

    @Override
    public List<DependencyPlanner.LocalPackage> locals() {
        return game.call(host::localMacros).stream()
                .map(MarketplaceService::toLocalPackage)
                .toList();
    }

    private static DependencyPlanner.LocalPackage toLocalPackage(LocalMacro macro) {
        return new DependencyPlanner.LocalPackage(
                macro.packageId(), macro.manifest().version(), macro.manifest());
    }

    @Override
    public MarketplaceIndex.ScriptItem scriptOf(String sourceId, String scriptId) {
        MarketplaceSourceStore.SourceRecord source = sourceStore.get(sourceId);
        if (source == null || !source.enabled()) {
            return null;
        }
        CachedSource cached = fetchSourceIndex(source, false);
        if (cached.index() == null) {
            return null;
        }
        return findScriptInSource(source, cached.index(), scriptId);
    }

    @Override
    public MarketplaceSourceStore.SourceRecord source(String sourceId) {
        MarketplaceSourceStore.SourceRecord source = sourceStore.get(sourceId);
        return source != null && source.enabled() ? source : null;
    }

    @Override
    public MarketplaceSourceStore.SourceRecord sourceByUrl(String url) {
        String normalized = SourceUrls.normalize(url);
        if (normalized == null) {
            return null;
        }
        for (MarketplaceSourceStore.SourceRecord source : sourceStore.enabledSources()) {
            if (normalized.equals(SourceUrls.normalize(source.url()))) {
                return source;
            }
        }
        return null;
    }

    @Override
    public MarketplaceIndex.Index probe(String url) {
        MarketplaceSettings cfg = settings();
        try {
            MarketplaceSourceStore.validateHttpUrl(url, cfg.allowHttpSources);
        } catch (IllegalArgumentException e) {
            return null;
        }
        MarketplaceSourceStore.SourceRecord temp = new MarketplaceSourceStore.SourceRecord(
                "__probe__", "", url.trim(), true, false, 0, Map.of(), 0L);
        return fetchSourceIndex(temp, true).index();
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
        MarketplaceIndex.VersionItem latestItem = script.resolveVersion(null);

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
                updateAvailable, !modifiedFiles.isEmpty(), modifiedFiles,
                latestItem == null ? Map.of() : latestItem.allDependencies());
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
                    archive.bytes(), script.id(), maxBytes, cfg.maxArchiveEntries,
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
        Map<String, List<String>> dependentsByPkg = dependentsIndex();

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
            List<String> dependents = dependentsByPkg.getOrDefault(rec.packageId(), List.of());
            items.add(new MarketplaceInstalledItem(
                    rec.packageId(), rec.name(), local.id(),
                    rec.sourceId(), sourceName, rec.installedVersion(), latest,
                    updateAvailable, !modified.isEmpty(), modified,
                    rec.installedAt(), rec.updatedAt(), rec.directUrl(),
                    dependents, dependents.size()));
        }
        return new MarketplaceInstalledResponse(List.copyOf(items), updatable);
    }

    /**
     * Which local packages depend on which: package id → the sorted ids of the
     * packages whose dependencies or services name it (direct references only).
     */
    private Map<String, List<String>> dependentsIndex() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        List<LocalMacro> locals = game.call(host::localMacros);
        for (LocalMacro consumer : locals) {
            Set<String> declared = new java.util.LinkedHashSet<>();
            declared.addAll(consumer.manifest().dependencies().keySet());
            declared.addAll(consumer.manifest().services().keySet());
            for (String dependencyId : declared) {
                out.computeIfAbsent(dependencyId, key -> new ArrayList<>()).add(consumer.packageId());
            }
        }
        for (Map.Entry<String, List<String>> entry : out.entrySet()) {
            entry.setValue(List.copyOf(entry.getValue()));
        }
        return out;
    }

    // ---- install / update / uninstall ---------------------------------------

    public MarketplaceInstallResponse install(MarketplaceInstallRequest req) {
        ensureEnabled();
        if (req == null) {
            throw ApiError.unprocessable("sourceId and scriptId are required");
        }
        if (req.planId() != null && !req.planId().isBlank()) {
            return installWithPlan(req);
        }
        if (req.sourceId() == null || req.sourceId().isBlank()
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
                    archive.bytes(), script.id(), maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.warn("neomacros marketplace: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid package archive: " + e.getMessage());
        }
        checkEngines(pkg.manifest());

        boolean enabled = req.enabled() == null || req.enabled();
        boolean force = Boolean.TRUE.equals(req.force());
        boolean overwrite = Boolean.TRUE.equals(req.overwrite());
        return commitExtractedPackage(pkg, archive.sha256(), source.id(), source.name(),
                source.url(), null, version.version(), enabled, force, overwrite);
    }

    /**
     * Replays a cached plan and runs it as one transaction: every new source
     * must be in {@code acceptSources}, the involved installed versions must
     * be unchanged since the plan, and the steps commit in order (dependencies
     * first) with a shared backup; any failure rolls the whole thing back.
     */
    private MarketplaceInstallResponse installWithPlan(MarketplaceInstallRequest req) {
        ResolvePlan plan = planner.replay(req.planId());
        if (plan == null || !plan.ok()) {
            throw new ConflictException("plan_stale",
                    "the install plan is unknown or expired; resolve again", null, List.of());
        }
        requireConsent(plan, req.acceptSources());
        List<ResolvePlan.ResolveStep> steps = installableSteps(plan, req.installDependencies(), false);
        boolean force = Boolean.TRUE.equals(req.force());
        boolean enabled = req.enabled() == null || req.enabled();
        return executePlan(plan, steps, force, enabled, null);
    }

    /** The plan steps that move files: install and replace (satisfied steps re-check staleness only). */
    private static List<ResolvePlan.ResolveStep> installableSteps(ResolvePlan plan,
                                                                  Boolean installDependencies,
                                                                  boolean dependenciesOnly) {
        String rootId = plan.root().id();
        List<ResolvePlan.ResolveStep> moving = plan.steps().stream()
                .filter(step -> !ResolvePlan.ResolveStep.SATISFIED.equals(step.action()))
                .toList();
        boolean withDependencies = installDependencies == null || installDependencies;
        List<ResolvePlan.ResolveStep> steps = new ArrayList<>();
        for (ResolvePlan.ResolveStep step : moving) {
            boolean isRoot = step.packageId().equals(rootId);
            if (isRoot && dependenciesOnly) {
                continue;
            }
            if (!isRoot && !withDependencies) {
                continue;
            }
            steps.add(step);
        }
        return steps;
    }

    /** 409 source_consent_required unless every plan source was explicitly accepted. */
    private static void requireConsent(ResolvePlan plan, List<String> acceptSources) {
        if (plan.newSources().isEmpty()) {
            return;
        }
        Set<String> accepted = new java.util.LinkedHashSet<>();
        if (acceptSources != null) {
            for (String url : acceptSources) {
                String normalized = SourceUrls.normalize(url);
                if (normalized != null) {
                    accepted.add(normalized);
                }
            }
        }
        for (String url : plan.newSources()) {
            if (!accepted.contains(SourceUrls.normalize(url))) {
                throw new ConflictException("source_consent_required",
                        "the plan installs from a source that was not accepted: " + url,
                        null, List.of());
            }
        }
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
                    archive.bytes(), null, maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.warn("neomacros marketplace: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid tar.gz script package: " + e.getMessage());
        }
        checkEngines(pkg.manifest());

        boolean enabled = req.enabled() == null || req.enabled();
        boolean overwrite = Boolean.TRUE.equals(req.overwrite());

        // The archive manifest's dependencies go through the same planner; a
        // plan rides along in the response so the editor can consent to it.
        ResolvePlan plan = null;
        if (!pkg.manifest().dependencies().isEmpty() || !pkg.manifest().services().isEmpty()) {
            plan = planner.planArchived(pkg.manifest().packageId(), pkg.manifest());
            if (!plan.ok()) {
                ResolvePlan.Problem problem = plan.problems().get(0);
                throw new ApiError(422, problem.code(),
                        "dependency plan for '" + pkg.manifest().packageId()
                                + "' failed: " + problem.message());
            }
        }

        if (req.planId() != null && !req.planId().isBlank()) {
            if (plan == null || !plan.planId().equals(req.planId())) {
                ResolvePlan replayed = planner.replay(req.planId());
                if (replayed == null || !replayed.ok()
                        || !replayed.root().id().equals(pkg.manifest().packageId())) {
                    throw new ConflictException("plan_stale",
                            "the install plan is unknown or expired; resolve again", null, List.of());
                }
                plan = replayed;
            }
            requireConsent(plan, req.acceptSources());
            List<ResolvePlan.ResolveStep> steps = installableSteps(plan, req.installDependencies(), true);
            StagedStep stagedRoot = new StagedStep(
                    new ResolvePlan.ResolveStep(pkg.manifest().packageId(), pkg.manifest().name(),
                            "*", List.of(pkg.manifest().packageId()), ResolvePlan.ResolveStep.INSTALL,
                            pkg.manifest().version(), null, "direct-url", "Direct URL",
                            archive.bytes().length, archive.sha256(), false,
                            pkg.manifest().permissions(), Map.of(), url),
                    null, pkg, archive.sha256());
            return executePlan(plan, steps, Boolean.TRUE.equals(req.overwrite()), enabled, stagedRoot);
        }

        MarketplaceInstallResponse response = commitExtractedPackage(pkg, archive.sha256(),
                "direct-url", "Direct URL", url, url, pkg.manifest().version(),
                enabled, overwrite, overwrite);
        if (plan != null && plan.steps().stream()
                .anyMatch(step -> !ResolvePlan.ResolveStep.SATISFIED.equals(step.action()))) {
            return new MarketplaceInstallResponse(response.macro(), response.record(),
                    response.requiresTrust(), response.dependencies(), plan.planId());
        }
        return response;
    }

    public void uninstall(String packageId, boolean force) {
        ensureEnabled();
        if (packageId == null || packageId.isBlank()) {
            throw ApiError.unprocessable("packageId is required");
        }
        List<String> dependents = findDependents(packageId);
        if (!dependents.isEmpty() && !force) {
            throw new ConflictException("in_use",
                    "'" + packageId + "' is still required by: " + String.join(", ", dependents),
                    null, List.of(), dependents);
        }
        game.call(() -> {
            host.deleteMacro(packageId);
            installedStore.remove(packageId);
            return null;
        });
        host.announceMarketplaceChanged();
    }

    /** The local packages whose dependencies or services name {@code packageId}. */
    private List<String> findDependents(String packageId) {
        return game.call(() -> host.localMacros().stream()
                .filter(macro -> !macro.packageId().equals(packageId))
                .filter(macro -> macro.manifest().dependencies().containsKey(packageId)
                        || macro.manifest().services().containsKey(packageId))
                .map(LocalMacro::packageId)
                .toList());
    }

    // ---- dependency planning & local status ----------------------------------

    /** Plans the install of one marketplace entry ({@code sourceId+scriptId}) or local package ({@code packageId}). */
    public ResolvePlan resolve(MarketplaceResolveRequest req) {
        ensureEnabled();
        if (req == null) {
            throw ApiError.unprocessable("provide sourceId and scriptId, or packageId");
        }
        if (req.packageId() != null && !req.packageId().isBlank()) {
            return planner.planLocal(req.packageId().trim());
        }
        if (req.sourceId() != null && !req.sourceId().isBlank()
                && req.scriptId() != null && !req.scriptId().isBlank()) {
            return planner.planRemote(req.sourceId().trim(), req.scriptId().trim(), req.version());
        }
        throw ApiError.unprocessable("provide sourceId and scriptId, or packageId");
    }

    /** Finds the script across enabled sources by package id (first source in priority order wins). */
    public MarketplaceLocateResponse locate(String id) {
        ensureEnabled();
        if (id == null || id.isBlank()) {
            throw ApiError.unprocessable("id is required");
        }
        for (MarketplaceSourceStore.SourceRecord source : sourceStore.enabledSources()) {
            CachedSource cached = fetchSourceIndex(source, false);
            if (cached.index() == null) {
                continue;
            }
            for (MarketplaceIndex.ScriptItem script : cached.index().scripts()) {
                if (script.id().equals(id)) {
                    return new MarketplaceLocateResponse(source.id(), source.name(), script.id());
                }
            }
        }
        throw ApiError.notFound("no enabled source lists '" + id + "'");
    }

    /** The declared dependencies of one local package with their local status. */
    public MacroDependenciesResponse macroDependencies(String id) {
        LocalMacro owner = findLocal(id);
        if (owner == null) {
            throw ApiError.notFound("unknown macro: " + id);
        }
        Map<String, LocalMacro> byPackage = new TreeMap<>();
        for (LocalMacro macro : game.call(host::localMacros)) {
            byPackage.put(macro.packageId(), macro);
        }
        Map<String, MacroManifest.Dependency> declared = new TreeMap<>();
        declared.putAll(owner.manifest().dependencies());
        declared.putAll(owner.manifest().services());
        List<MacroDependencyView> views = new ArrayList<>();
        for (Map.Entry<String, MacroManifest.Dependency> entry : declared.entrySet()) {
            LocalMacro found = byPackage.get(entry.getKey());
            views.add(dependencyStatus(entry.getKey(), entry.getValue().range(),
                    found == null ? null : found.manifest().version()));
        }
        return new MacroDependenciesResponse(owner.packageId(), List.copyOf(views));
    }

    /** Plans the missing dependencies of one local package (macro id or package id). */
    public ResolvePlan planLocalDependencies(String id) {
        ensureEnabled();
        LocalMacro owner = findLocal(id);
        if (owner == null) {
            throw ApiError.notFound("unknown macro: " + id);
        }
        return planner.planLocal(owner.packageId());
    }

    /**
     * Runs a dependency plan for one local package as a transaction: the
     * dependency steps only (the root stays as it is), consent and freshness
     * checked like any plan install.
     */
    public MarketplaceDependencyInstallResponse installDependencyPlan(
            String id, MarketplaceDependencyInstallRequest req) {
        ensureEnabled();
        if (req == null || req.planId() == null || req.planId().isBlank()) {
            throw ApiError.unprocessable("planId is required");
        }
        LocalMacro owner = findLocal(id);
        if (owner == null) {
            throw ApiError.notFound("unknown macro: " + id);
        }
        ResolvePlan plan = planner.replay(req.planId());
        if (plan == null || !plan.ok() || !plan.root().id().equals(owner.packageId())) {
            throw new ConflictException("plan_stale",
                    "the install plan is unknown or expired; resolve again", null, List.of());
        }
        requireConsent(plan, req.acceptSources());
        List<ResolvePlan.ResolveStep> steps = installableSteps(plan, true, true);
        MarketplaceInstallResponse executed = executePlan(plan, steps,
                Boolean.TRUE.equals(req.force()), false, null);
        return new MarketplaceDependencyInstallResponse(executed.dependencies());
    }

    /** The local package with the macro id or package id, or null. */
    private LocalMacro findLocal(String id) {
        return game.call(() -> host.localMacros().stream()
                .filter(macro -> macro.id().equals(id) || macro.packageId().equals(id))
                .findFirst()
                .orElse(null));
    }

    /**
     * The status of one declared dependency against the locally installed
     * version: {@code ok}, {@code missing}, {@code unsatisfied}, or
     * {@code unknown} (either side does not parse).
     */
    public static MacroDependencyView dependencyStatus(String name, String range,
                                                       String installedVersion) {
        if (installedVersion == null) {
            return new MacroDependencyView(name, range, "missing", null);
        }
        Semver version;
        try {
            version = Semver.parse(installedVersion);
        } catch (IllegalArgumentException e) {
            return new MacroDependencyView(name, range, "unknown", installedVersion);
        }
        boolean ok;
        try {
            ok = SemverRange.parse(range).matches(version);
        } catch (IllegalArgumentException e) {
            return new MacroDependencyView(name, range, "unknown", installedVersion);
        }
        return new MacroDependencyView(name, range, ok ? "ok" : "unsatisfied", installedVersion);
    }

    /**
     * Form-field validation for one dependency declaration: {@code name} must
     * be a package id, {@code version} a semver range (or {@code *}), and
     * {@code url} empty or https (plain http only for loopback). Returns every
     * problem found; an empty list means the values are usable.
     */
    public static MarketplaceDependencyValidation validateDependencyFields(String name,
                                                                           String version,
                                                                           String url) {
        List<String> problems = new ArrayList<>();
        if (name == null || name.isBlank() || !MacroManifest.isValidPackageId(name.trim())) {
            problems.add("invalid_name");
        }
        if (version == null || version.isBlank()
                || SemverRange.tryParse(version.trim()).isEmpty()) {
            problems.add("invalid_version");
        }
        if (url != null && !url.isBlank() && !isAcceptableDependencyUrl(url.trim())) {
            problems.add("invalid_url");
        }
        return new MarketplaceDependencyValidation(problems.isEmpty(), List.copyOf(problems));
    }

    /** https anywhere; plain http only for loopback hosts (local development). */
    private static boolean isAcceptableDependencyUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (scheme.equals("https") && !host.isEmpty()) {
            return true;
        }
        if (!scheme.equals("http") || host.isEmpty()) {
            return false;
        }
        return host.equals("localhost") || host.equals("::1") || host.equals("[::1]")
                || host.startsWith("127.");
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
            CommitResult result = game.call(() -> commitOne(pkg, archiveSha256, stagingDir,
                    sourceId, sourceName, sourceUrl, directUrl, installedVersion,
                    enabled, force, overwrite, null));
            boolean requiresTrust = !manifest.permissions().isEmpty();
            return new MarketplaceInstallResponse(result.view(), result.item(), requiresTrust,
                    List.of(), null);
        } finally {
            deleteQuietly(stagingDir);
        }
    }

    /** One committed package: the panel view plus the persisted provenance item. */
    private record CommitResult(MacroView view, MarketplaceInstalledItem item) {
    }

    /**
     * The commit of one staged package on the module worker: the conflict
     * gates (local edits, unmanaged id collision), the atomic folder swap
     * (with the transaction's shared backup when given), and the provenance
     * write. {@code backupDir} null means the single-package behavior.
     */
    private CommitResult commitOne(TarGzPackageExtractor.ExtractedPackage pkg,
                                   String archiveSha256, Path stagingDir,
                                   String sourceId, String sourceName, String sourceUrl,
                                   String directUrl, String installedVersion,
                                   boolean enabled, boolean force, boolean overwrite,
                                   Path backupDir) {
        MacroManifest manifest = pkg.manifest();
        String packageId = manifest.packageId();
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
                stagingDir, manifest, enabled, isUpdate, existingMacro, backupDir);

        long now = System.currentTimeMillis();
        long installedAt = existingRec != null ? existingRec.installedAt() : now;
        InstalledScriptStore.InstalledRecord record = new InstalledScriptStore.InstalledRecord(
                packageId, manifest.name(),
                sourceId, sourceUrl, installedVersion,
                installedAt, now, archiveSha256, pkg.fileHashes(), directUrl);
        installedStore.put(record);
        host.announceMarketplaceChanged();

        MarketplaceInstalledItem item = new MarketplaceInstalledItem(
                record.packageId(), record.name(), macroView.id(),
                record.sourceId(), sourceName, record.installedVersion(), installedVersion,
                false, false, List.of(), record.installedAt(), record.updatedAt(),
                record.directUrl(), List.of(), 0);
        return new CommitResult(macroView, item);
    }

    // ---- dependency install transaction --------------------------------------

    /** One verified, extracted package awaiting its commit inside a transaction. */
    private record StagedStep(ResolvePlan.ResolveStep step, Path stagingDir,
                              TarGzPackageExtractor.ExtractedPackage pkg, String archiveSha256) {
    }

    /**
     * Runs the transaction: prefetch (download, verify, inspect, stage) every
     * step first — nothing is on disk yet — then commits the staged packages
     * in order (dependencies before their importers; an in-hand root archive
     * goes last). Any failure rolls the already-committed packages back: fresh
     * installs are deleted (reverse order), replaced folders move back out of
     * the shared backup, and the provenance store is restored from its
     * snapshot; the error then propagates unchanged.
     */
    private MarketplaceInstallResponse executePlan(ResolvePlan plan,
                                                   List<ResolvePlan.ResolveStep> steps,
                                                   boolean force, boolean rootEnabled,
                                                   StagedStep stagedRoot) {
        String rootId = plan.root().id();
        checkPlanFreshness(plan);

        List<StagedStep> staged = new ArrayList<>();
        try {
            for (ResolvePlan.ResolveStep step : steps) {
                staged.add(prefetchStep(step));
            }
            if (stagedRoot != null) {
                staged.add(stagedRoot);
            }
        } catch (RuntimeException e) {
            for (StagedStep step : staged) {
                deleteQuietly(step.stagingDir());
            }
            throw e;
        }

        Map<String, InstalledScriptStore.InstalledRecord> snapshot = installedStore.snapshot();
        Path backupDir = stagingRoot.resolve("tx-" + UUID.randomUUID());
        List<String> freshInstalled = new ArrayList<>();
        List<String> replaced = new ArrayList<>();
        CommitResult rootResult = null;
        List<MarketplaceInstalledItem> dependencyItems = new ArrayList<>();
        try {
            for (StagedStep current : staged) {
                ResolvePlan.ResolveStep step = current.step();
                boolean isRoot = stagedRoot != null && current == stagedRoot
                        || rootId.equals(step.packageId());
                // A planned replace was consented to (overwrite); an in-hand
                // direct-URL root likewise. Everything else stays gated.
                boolean overwrite = ResolvePlan.ResolveStep.REPLACE.equals(step.action())
                        || (stagedRoot != null && current == stagedRoot);
                MarketplaceSourceStore.SourceRecord stepSource =
                        step.sourceId() != null ? sourceStore.get(step.sourceId()) : null;
                String provenanceUrl = stepSource != null ? stepSource.url() : step.downloadUrl();
                CommitResult result = game.call(() -> commitOne(current.pkg(), current.archiveSha256(),
                        current.stagingDir(), step.sourceId() != null ? step.sourceId() : "direct-url",
                        step.sourceName(), provenanceUrl,
                        step.sourceId() != null ? null : step.downloadUrl(), step.version(),
                        isRoot ? rootEnabled : false, force, overwrite, backupDir));
                if (ResolvePlan.ResolveStep.REPLACE.equals(step.action())) {
                    replaced.add(step.packageId());
                } else if (!ResolvePlan.ResolveStep.SATISFIED.equals(step.action())) {
                    freshInstalled.add(step.packageId());
                }
                if (isRoot) {
                    rootResult = result;
                } else {
                    dependencyItems.add(result.item());
                }
            }
        } catch (RuntimeException e) {
            rollback(snapshot, backupDir, freshInstalled, replaced);
            throw e;
        }

        for (StagedStep current : staged) {
            deleteQuietly(current.stagingDir());
        }
        deleteQuietly(backupDir);
        planner.forget(plan.planId());

        MacroView rootView = rootResult != null ? rootResult.view()
                : game.call(() -> host.viewOfPackage(rootId)).orElse(null);
        MarketplaceInstalledItem rootItem = rootResult != null ? rootResult.item() : null;
        boolean requiresTrust = !plan.permissionUnion().isEmpty();
        return new MarketplaceInstallResponse(rootView, rootItem, requiresTrust,
                List.copyOf(dependencyItems), null);
    }

    /**
     * 409 plan_stale when any installed package the plan leaned on (a
     * satisfied reuse or a replace baseline) changed version since planning.
     */
    private void checkPlanFreshness(ResolvePlan plan) {
        for (ResolvePlan.ResolveStep step : plan.steps()) {
            if (step.installedVersion() == null) {
                continue;
            }
            LocalMacro local = game.call(() -> host.findLocalMacro(step.packageId())).orElse(null);
            String current = local != null ? local.manifest().version() : null;
            if (!step.installedVersion().equals(current)) {
                throw new ConflictException("plan_stale",
                        "'" + step.packageId() + "' changed on disk since the plan"
                                + " (planned against " + step.installedVersion() + ", found "
                                + current + "); resolve again",
                        null, List.of());
            }
        }
    }

    /** Download + SHA-256 + inspect + engines check + staging for one step. */
    private StagedStep prefetchStep(ResolvePlan.ResolveStep step) {
        MarketplaceSourceStore.SourceRecord source = step.sourceId() != null
                ? sourceStore.get(step.sourceId()) : null;
        CachedArchive archive = fetchAndVerifyArchive(source, step.downloadUrl(), step.sha256());
        MarketplaceSettings cfg = settings();
        long maxBytes = (long) cfg.maxPackageSizeMb * 1024L * 1024L;
        TarGzPackageExtractor.ExtractedPackage pkg;
        try {
            pkg = TarGzPackageExtractor.inspect(archive.bytes(), step.packageId(),
                    maxBytes, cfg.maxArchiveEntries,
                    msg -> LOG.warn("neomacros marketplace: {}", msg));
        } catch (IllegalArgumentException e) {
            throw ApiError.unprocessable("invalid package archive for '"
                    + step.packageId() + "': " + e.getMessage());
        }
        if (!pkg.manifest().packageId().equals(step.packageId())) {
            throw ApiError.unprocessable("package archive '" + step.packageId()
                    + "' carries manifest package_id '" + pkg.manifest().packageId() + "'");
        }
        checkEngines(pkg.manifest());
        Path stagingDir = stagingRoot.resolve("stage-" + UUID.randomUUID());
        try {
            TarGzPackageExtractor.extractToDirectory(pkg, stagingDir);
        } catch (IOException e) {
            deleteQuietly(stagingDir);
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot stage '" + step.packageId() + "': " + e.getMessage());
        }
        return new StagedStep(step, stagingDir, pkg, archive.sha256());
    }

    /** The inverse of the transaction: undo every committed step, then rethrow upstream. */
    private void rollback(Map<String, InstalledScriptStore.InstalledRecord> snapshot,
                          Path backupDir, List<String> freshInstalled, List<String> replaced) {
        for (int i = freshInstalled.size() - 1; i >= 0; i--) {
            String packageId = freshInstalled.get(i);
            try {
                game.call(() -> {
                    host.deleteMacro(packageId);
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.warn("neomacros marketplace: rollback could not delete '{}': {}",
                        packageId, e.toString());
            }
        }
        if (!replaced.isEmpty()) {
            try {
                game.call(() -> {
                    host.restoreReplaced(backupDir, replaced);
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.warn("neomacros marketplace: rollback could not restore {}: {}",
                        replaced, e.toString());
            }
        }
        installedStore.restore(snapshot);
        deleteQuietly(backupDir);
        host.announceMarketplaceChanged();
    }

    /**
     * 422 {@code engines_unsatisfied} when the manifest's
     * {@code engines.neomacros} range excludes this mod build. Dev builds
     * compare by their {@code major.minor.patch} core, so a
     * {@code 0.9.0-dev…} build satisfies {@code >=0.9.0}.
     */
    private void checkEngines(MacroManifest manifest) {
        String range = manifest.enginesOrEmpty().neomacros();
        if (range == null || range.isBlank()) {
            return;
        }
        Semver current;
        try {
            current = Semver.parse(host.modVersion());
        } catch (IllegalArgumentException e) {
            return;
        }
        boolean satisfied;
        try {
            satisfied = SemverRange.parse(range).matches(Semver.parse(current.core()));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!satisfied) {
            throw new ApiError(422, "engines_unsatisfied",
                    "package '" + manifest.packageId() + "' requires NeoMacros " + range
                            + " but this mod is " + host.modVersion());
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
                v.size(), compat.code(), compat.reason(), v.allDependencies());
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
                updateAvailable, locallyModified,
                latest == null ? 0 : latest.allDependencies().size());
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
