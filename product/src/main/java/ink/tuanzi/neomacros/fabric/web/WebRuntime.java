package ink.tuanzi.neomacros.fabric.web;

import ink.tuanzi.neomacros.core.config.ConfigManager;
import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.module.LoadedModule;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.manifest.ScriptCategory;
import ink.tuanzi.neomacros.core.runtime.ScriptError;
import ink.tuanzi.neomacros.core.thread.MainThreadScheduler;
import ink.tuanzi.neomacros.fabric.web.auth.Nm1Verifier;
import ink.tuanzi.neomacros.fabric.web.http.ApiError;
import ink.tuanzi.neomacros.fabric.web.json.Jsons;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import ink.tuanzi.neomacros.fabric.web.v1.FilesResponse;
import ink.tuanzi.neomacros.fabric.web.v1.LocatedError;
import ink.tuanzi.neomacros.fabric.web.v1.MacroCategory;
import ink.tuanzi.neomacros.fabric.web.v1.MacroLifecycle;
import ink.tuanzi.neomacros.fabric.web.v1.MacroView;
import ink.tuanzi.neomacros.fabric.web.v1.Meta;
import ink.tuanzi.neomacros.fabric.web.v1.ServerInfo;
import ink.tuanzi.neomacros.fabric.web.v1.StateSnapshot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The fabric-side {@link PanelBackend}: builds the state snapshot, runs
 * macro actions, and serves the file editor API over the module manager,
 * core options, and the macros root. Mutation methods run on the shared
 * module worker (the {@link GameRunner} call with its five-second budget),
 * serializing with every other module operation and keeping the game main
 * thread free; {@link #readFile} is pure file IO and safe on any thread.
 * Load and runtime script errors are tracked per module so the panel's
 * {@code error} field stays current, and state changes are broadcast to
 * connected panels through {@link PanelEvents}.
 */
public final class WebRuntime implements PanelBackend, GameRunner,
        ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.HostBridge {

    /** The write whitelist: text formats the editor may create or change. */
    private static final Set<String> WRITE_EXTENSIONS =
            Set.of("js", "mjs", "cjs", "yml", "yaml", "json", "md", "txt");

    /** The largest file a read serves (planted huge files must not OOM). */
    private static final long READ_CAP_BYTES = 4L * 1024 * 1024;

    /** The author/name slug rule for the scaffold endpoint. */
    private static final Pattern NAME_PATTERN =
            ink.tuanzi.neomacros.core.module.manifest.MacroManifest.SLUG_PATTERN;

    /** The manifest file that always heads the folder listing. */
    private static final String MANIFEST_FILE = "neomacro.yml";

    private final ModuleManager modules;
    private final CoreOptions options;
    private final ConfigManager configManager;
    private final Path macrosDir;
    private final MainThreadScheduler mainThread;
    private final PanelEvents events;
    private final String modVersion;
    private final String gameVersion;
    private final ink.tuanzi.neomacros.core.task.TaskRegistry tasks;
    private final Map<String, LocatedError> lastErrors = new ConcurrentHashMap<>();
    private volatile Supplier<ServerInfo> serverInfo = () -> new ServerInfo(0, 0, "loopback");
    private volatile ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplaceService;
    private final ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter;
    /** Folders whose watch-scan changes are panel-caused (echo suppression). */
    private final Set<Path> suppressDiskEvents = new HashSet<>();

    /** Creates the backend over the live module manager and options. */
    public WebRuntime(ModuleManager modules, CoreOptions options, ConfigManager configManager,
                      Path macrosDir, MainThreadScheduler mainThread, PanelEvents events,
                      String modVersion, String gameVersion,
                      ink.tuanzi.neomacros.core.task.TaskRegistry tasks) {
        this.modules = modules;
        this.options = options;
        this.configManager = configManager;
        this.macrosDir = macrosDir;
        this.mainThread = mainThread;
        this.events = events;
        this.modVersion = modVersion;
        this.gameVersion = gameVersion;
        this.tasks = tasks;
        this.memoryCenter = new ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter(
                modules, tasks, options);
        // Task feed: every registry change broadcasts to the panel (the
        // events module is no-op while the web service is stopped).
        if (tasks != null) {
            tasks.onTaskEvent((event, snapshot) -> events.broadcast("task:state",
                    Jsons.stringify(ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(snapshot))));
        }
        // A watched folder deleted outside the panel: the panel needs the
        // structural signal or its macro list keeps a ghost entry.
        modules.onFolderRemoved(folder -> {
            if (!suppressDiskEvents.contains(folder)) {
                announceStructureChange();
            }
        });
    }

    /** Wires the server-status source once the service exists. */
    public void serverInfo(Supplier<ServerInfo> serverInfo) {
        this.serverInfo = serverInfo;
    }

    /** Wires the marketplace service so macro move/delete events keep provenance in sync. */
    public void marketplace(ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplace) {
        this.marketplaceService = marketplace;
    }

    /** The memory sampler the web service starts/stops with itself. */
    public ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter() {
        return memoryCenter;
    }

    /** Tracks one module load failure by package id (the panel's error field). */
    public void recordLoadError(String id, ScriptError error) {
        lastErrors.put(id, toLocatedError(error));
    }

    /** Clears a module's error (by package id) after a successful (re)load. */
    public void clearError(String id) {
        lastErrors.remove(id);
    }

    /** Tracks one runtime script error by its source folder. */
    public void recordRuntimeError(Throwable error) {
        if (!(error instanceof ScriptError scriptError) || scriptError.getSourceName() == null) {
            return;
        }
        Path source = Path.of(scriptError.getSourceName());
        Optional<ScriptEntry> owner = modules.discover().stream()
                .filter(entry -> source.normalize().startsWith(entry.folder().normalize()))
                .findFirst();
        owner.ifPresent(entry -> lastErrors.put(entry.id(), toLocatedError(scriptError)));
    }

    /** Load/unload/error notifications for the panel broadcast. */
    public void moduleLoaded(LoadedModule module) {
        clearError(module.id());
        broadcastState(module.entry());
    }

    /** Records a load failure (by package id) and notifies the panel. */
    public void moduleLoadError(String id, ScriptError error) {
        recordLoadError(id, error);
        modules.entries().stream()
                .filter(entry -> entry.id().equals(id))
                .findFirst()
                .ifPresent(this::broadcastState);
    }

    /**
     * Notifies the panel that files or directories inside one macro folder
     * changed on disk. Writes made through the panel itself are suppressed
     * here and announced by {@link #writeFile} with {@code by:"web"}
     * instead. Every batch also carries one structural {@code
     * macros:changed} signal so the panel re-syncs its lists and trees.
     */
    public void folderChanged(Path folder, List<String> files) {
        if (suppressDiskEvents.contains(folder)) {
            return;
        }
        String prefix = relativePath(folder);
        for (String file : files) {
            events.broadcast("file:changed", Jsons.stringify(new FileChanged(
                    prefix.isEmpty() ? file : prefix + "/" + file, "disk")));
        }
        announceStructureChange();
    }

    /**
     * One lightweight structural-change signal: the panel responds with a
     * full state re-sync (debounced), which covers macros appearing or
     * disappearing, folder trees changing, and manifest edits.
     */
    private void announceStructureChange() {
        events.broadcast("macros:changed", "{\"reason\":\"disk\"}");
    }

    /** Notifies the panel that one module stopped running. */
    public void moduleUnloaded(LoadedModule module) {
        broadcastState(module.entry());
    }

    private LocatedError toLocatedError(ScriptError error) {
        String script = relativize(error.getSourceName());
        return new LocatedError(script, error.getLine(), error.getColumn(), error.getMessage());
    }

    /** A macros-root-relative forward-slash path, or the raw text when outside. */
    private String relativize(String sourceName) {
        if (sourceName == null) {
            return "";
        }
        try {
            Path source = Path.of(sourceName).toAbsolutePath().normalize();
            return macrosDir.toAbsolutePath().relativize(source)
                    .toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return sourceName;
        }
    }

    @Override
    public Meta meta() {
        return new Meta(List.of(1), modVersion, gameVersion, channelName());
    }

    /** The build channel (release|dev|canary|local), derived from the stamped version. */
    private String channelName() {
        ink.tuanzi.neomacros.core.update.ChannelVersions.Version version =
                ink.tuanzi.neomacros.core.update.ChannelVersions.parse(modVersion);
        return version == null ? "unknown"
                : version.channel().name().toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public StateSnapshot snapshot() {
        List<MacroView> macros = new ArrayList<>();
        for (ScriptEntry entry : modules.discover()) {
            macros.add(view(entry));
        }
        return new StateSnapshot(macros, serverInfo.get(), macrosRootPath());
    }

    /** The macros root as an absolute machine path (real when it exists). */
    private String macrosRootPath() {
        Path root = macrosDir.toAbsolutePath().normalize();
        Path real = realPath(root);
        return (real == null ? root : real).toString();
    }

    @Override
    public MacroView macroAction(String id, String action) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        String key = entry.id();
        switch (action) {
            case "enable" -> {
                options.autoload = mutable(options.autoload);
                options.autoload.put(key, true);
                configManager.save();
                if (modules.loaded(key).isEmpty()) {
                    modules.loadById(key);
                }
            }
            case "disable" -> {
                options.autoload = mutable(options.autoload);
                options.autoload.put(key, false);
                configManager.save();
                modules.unload(key);
            }
            case "start" -> {
                if (modules.loaded(key).isEmpty() && modules.loadById(key).isEmpty()) {
                    throw ApiError.conflict(
                            "cannot start '" + key + "': it is disabled or failed to load");
                }
            }
            case "stop" -> {
                if (modules.loaded(key).isEmpty()) {
                    throw ApiError.conflict("'" + key + "' is not running");
                }
                modules.unload(key);
            }
            case "reload" -> modules.reload(key);
            default -> throw ApiError.notFound("unknown action: " + action);
        }
        broadcastState(entry);
        return view(entry);
    }

    @Override
    public ink.tuanzi.neomacros.fabric.web.v1.TasksResponse tasks() {
        if (tasks == null) {
            return new ink.tuanzi.neomacros.fabric.web.v1.TasksResponse(java.util.List.of(),
                    java.util.List.of());
        }
        return new ink.tuanzi.neomacros.fabric.web.v1.TasksResponse(
                tasks.activeTasks().stream()
                        .map(t -> ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(
                                ink.tuanzi.neomacros.core.task.ScriptTask.Snapshot.of(t)))
                        .toList(),
                tasks.historyTasks().stream()
                        .map(t -> ink.tuanzi.neomacros.fabric.web.v1.TaskEntry.of(
                                ink.tuanzi.neomacros.core.task.ScriptTask.Snapshot.of(t)))
                        .toList());
    }

    @Override
    public void stopTask(long taskId) {
        if (tasks == null) {
            throw ApiError.notFound("unknown task: " + taskId);
        }
        var task = tasks.task(taskId)
                .orElseThrow(() -> ApiError.notFound("unknown task: " + taskId));
        if (task.status() == ink.tuanzi.neomacros.core.task.ScriptTask.Status.STOPPED) {
            throw ApiError.conflict("task " + taskId + " is already stopped");
        }
        modules.unload(task.packageId());
    }

    @Override
    public void restartTask(long taskId) {
        if (tasks == null) {
            throw ApiError.notFound("unknown task: " + taskId);
        }
        var task = tasks.task(taskId)
                .orElseThrow(() -> ApiError.notFound("unknown task: " + taskId));
        String packageId = task.packageId();
        ScriptEntry entry = modules.discover().stream()
                .filter(e -> e.id().equals(packageId))
                .findFirst()
                .orElseThrow(() -> ApiError.conflict(
                        "cannot restart '" + packageId + "': macro no longer exists"));
        modules.reload(packageId);
        broadcastState(entry);
        if (modules.loaded(packageId).isEmpty()) {
            LocatedError err = lastErrors.get(packageId);
            String reason = err != null && err.message() != null && !err.message().isBlank()
                    ? err.message() : "failed to load";
            throw ApiError.conflict("cannot restart '" + packageId + "': " + reason);
        }
    }

    @Override
    public ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse eventCatalog() {
        var catalog = modules.eventCatalog();
        if (catalog == null) {
            return new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse(List.of());
        }
        return new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse(
                catalog.all().stream()
                        .map(d -> new ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse
                                .Entry(d.name(), d.cancellable(),
                                        d.direction().name().toLowerCase(),
                                        d.mutable()))
                        .toList());
    }

    /** The pseudo macro name the shared devtools session reports. */
    private static final String DEVTOOLS_TARGET = "devtools";

    @Override
    public EvalExecution evaluateConsole(String target, String expression) {
        try {
            if (DEVTOOLS_TARGET.equals(target)) {
                return new EvalExecution(DEVTOOLS_TARGET,
                        modules.devToolsSession().eval(expression));
            }
            LoadedModule module = modules.loaded(target)
                    .orElseThrow(() -> ApiError.notFound("the macro '" + target + "' is not loaded"));
            return new EvalExecution(module.meta().name(), module.evaluate(expression));
        } catch (ink.tuanzi.neomacros.core.runtime.EvalTimeoutError e) {
            throw new ApiError(504, "eval_timeout", e.getMessage());
        } catch (ScriptError e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "eval failed: " + e.getMessage());
        }
    }

    @Override
    public FileContent readFile(String path) {
        Path target = resolveSandbox(path);
        if (!Files.isRegularFile(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        try {
            if (Files.size(target) > READ_CAP_BYTES) {
                throw new ApiError(413, ApiError.INVALID_REQUEST,
                        "the file exceeds the read cap of 4 MiB");
            }
            byte[] bytes = Files.readAllBytes(target);
            return new FileContent(bytes, Nm1Verifier.bodyHash(bytes));
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot read the file: " + e.getMessage());
        }
    }

    @Override
    public FilesResponse listFiles(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        Path realRoot = realPath(root);
        Path realFolder = realPath(folder);
        if (realRoot == null || realFolder == null || !realFolder.startsWith(realRoot)) {
            throw ApiError.forbidden("refusing to list outside the macros root");
        }
        List<String> files = new ArrayList<>();
        List<String> dirs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(folder)) {
            // No-follow: an outward symlink is neither listed as a file nor
            // as a directory (reading through it is a 403 anyway, so the
            // listing must not advertise it).
            walk.filter(node -> !node.equals(folder)).forEach(node -> {
                String relative = folder.relativize(node).toString().replace('\\', '/');
                if (Files.isDirectory(node, LinkOption.NOFOLLOW_LINKS)) {
                    dirs.add(relative);
                } else if (Files.isRegularFile(node, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(relative);
                }
            });
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot list the macro folder: " + e.getMessage());
        }
        files.sort(Comparator.comparing((String file) -> !file.equals(MANIFEST_FILE))
                .thenComparing(Comparator.naturalOrder()));
        dirs.sort(Comparator.naturalOrder());
        return new FilesResponse(List.copyOf(files), List.copyOf(dirs));
    }

    @Override
    public void deleteFile(String path) {
        Path target = resolveSandbox(path);
        if (!Files.exists(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        ScriptEntry owner = ownedEntry(target);
        Path folder = owner.folder().toAbsolutePath().normalize();
        Path normalized = target.normalize();
        if (normalized.equals(folder)) {
            throw ApiError.forbidden(
                    "refusing to delete a macro folder (use the macro endpoint)");
        }
        rejectManifestPath(normalized, folder, "delete");
        deleteTree(target);
        hotReload(owner);
        events.broadcast("file:changed",
                Jsons.stringify(new FileChanged(relativePath(target), "web")));
    }

    @Override
    public void moveFile(String from, String to) {
        Path source = resolveSandbox(from);
        Path target = resolveSandbox(to);
        rejectWhitespace(to);
        ScriptEntry owner = ownedEntry(source);
        ScriptEntry targetOwner = ownedEntry(target);
        if (!targetOwner.id().equals(owner.id())) {
            throw ApiError.forbidden("refusing to move across macro folders");
        }
        if (!Files.exists(source)) {
            throw ApiError.notFound("no such file: " + from);
        }
        if (Files.exists(target)) {
            throw ApiError.conflict("target already exists: " + to);
        }
        Path folder = owner.folder().toAbsolutePath().normalize();
        Path sourceNorm = source.normalize();
        Path targetNorm = target.normalize();
        if (sourceNorm.equals(folder)) {
            throw ApiError.forbidden("refusing to move a macro folder");
        }
        rejectManifestPath(sourceNorm, folder, "move");
        rejectManifestPath(targetNorm, folder, "move");
        if (Files.isRegularFile(source)) {
            if (!WRITE_EXTENSIONS.contains(extensionOf(target.getFileName().toString()))) {
                throw ApiError.unprocessable(
                        "the file extension must be one of " + WRITE_EXTENSIONS);
            }
        } else if (targetNorm.startsWith(sourceNorm)) {
            throw ApiError.unprocessable("cannot move a directory into itself");
        }
        try {
            Path parent = target.getParent();
            if (Files.isRegularFile(parent)) {
                throw ApiError.conflict("the parent path is an existing file: " + to);
            }
            Files.createDirectories(parent);
            Files.move(source, target);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot move: " + e.getMessage());
        }
        hotReload(owner);
        events.broadcast("file:changed",
                Jsons.stringify(new FileChanged(relativePath(target), "web")));
    }

    @Override
    public void makeDirectory(String path) {
        Path target = resolveSandbox(path);
        rejectWhitespace(path);
        ownedEntry(target);
        if (Files.exists(target)) {
            throw ApiError.conflict("already exists: " + path);
        }
        try {
            Path parent = target.getParent();
            if (Files.isRegularFile(parent)) {
                throw ApiError.conflict("the parent path is an existing file: " + path);
            }
            // mkdir -p: the target and every missing parent in one call.
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot create the directory: " + e.getMessage());
        }
    }

    @Override
    public void reveal(String path) {
        // The 422 shapes come before the sandbox's 403 gates: the panel
        // surfaces "illegal path" distinctly from "outside the macros root".
        // The -1 limit keeps trailing empties: "dir/" carries an empty
        // segment and must not silently normalize to "dir".
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || segment.indexOf('\\') >= 0) {
                throw ApiError.unprocessable("malformed reveal path: " + path);
            }
        }
        rejectWhitespace(path);
        Path target = resolveSandbox(path);
        if (!Files.exists(target)) {
            throw ApiError.notFound("no such file: " + path);
        }
        openInFileManager(target);
    }

    /**
     * Opens the path in the platform file manager. Arguments go to the
     * builder in list form — there is no shell anywhere in the chain — and
     * the commands are fixed binaries, so the only variable is a path that
     * already passed the sandbox. On Windows {@code /select,} and the path
     * go out as two arguments: as one argument, a path containing a space
     * gets quoted whole and Explorer no longer recognizes the flag, falling
     * back to opening the Documents folder instead.
     */
    private static void openInFileManager(Path target) {
        Path absolute = target.toAbsolutePath().normalize();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> command;
        if (os.contains("win")) {
            command = Files.isRegularFile(target)
                    ? List.of("explorer.exe", "/select,", absolute.toString())
                    : List.of("explorer.exe", absolute.toString());
        } else if (os.contains("mac") || os.contains("darwin")) {
            command = List.of("open", "-R", absolute.toString());
        } else {
            Path focus = Files.isRegularFile(target) ? absolute.getParent() : absolute;
            command = List.of("xdg-open", focus.toString());
        }
        try {
            new ProcessBuilder(command).start();
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot open the file manager: " + e.getMessage());
        }
    }

    /** The macro folder owning the target; the tree API never leaves one. */
    private ScriptEntry ownedEntry(Path target) {
        return ownerOf(target).orElseThrow(() -> ApiError.forbidden(
                "refusing to operate outside a macro folder"));
    }

    /** Rejects the macro's manifest as a delete or move source/target. */
    private static void rejectManifestPath(Path target, Path folder, String action) {
        if (target.equals(folder.resolve(MANIFEST_FILE))) {
            throw ApiError.forbidden("the macro manifest is protected (cannot " + action + ")");
        }
    }

    /** Created names must stay whitespace-free (NM1 signs the raw path). */
    private static void rejectWhitespace(String path) {
        for (int i = 0; i < path.length(); i++) {
            if (Character.isWhitespace(path.charAt(i))) {
                throw ApiError.unprocessable("path must not contain whitespace: " + path);
            }
        }
    }

    /**
     * Reloads the owner after a disk mutation: one watch scan reloads and
     * refreshes the fingerprint atomically while the disk echo is
     * suppressed (the caller announces by=web instead).
     */
    private LocatedError hotReload(ScriptEntry owner) {
        return runScanSuppressing(owner.folder(), () -> {
            LocatedError error = lastErrors.get(owner.id());
            broadcastState(owner);
            return error;
        });
    }

    /**
     * Runs one watch scan with the disk echo of the given folders
     * suppressed (panel-caused mutations announce themselves instead); a
     * reload that fails still clears the suppression.
     */
    private <T> T runScanSuppressing(Path folder, Supplier<T> action) {
        suppressDiskEvents.add(folder);
        try {
            modules.checkForChanges();
            return action.get();
        } finally {
            suppressDiskEvents.remove(folder);
        }
    }

    @Override
    public FileWriteResult writeFile(String path, byte[] content, String ifMatch) {
        Path target = resolveSandbox(path);
        if (!WRITE_EXTENSIONS.contains(extensionOf(target.getFileName().toString()))) {
            throw ApiError.unprocessable(
                    "the file extension must be one of " + WRITE_EXTENSIONS);
        }
        byte[] current = null;
        if (Files.isRegularFile(target)) {
            try {
                current = Files.readAllBytes(target);
            } catch (IOException e) {
                throw new ApiError(500, ApiError.INTERNAL,
                        "cannot read the current file: " + e.getMessage());
            }
        }
        if (ifMatch != null && !ifMatch.isBlank()) {
            String currentHash = Nm1Verifier.bodyHash(current == null ? new byte[0] : current);
            if (!normalizeEtag(ifMatch).equals(currentHash)) {
                return FileWriteResult.conflict(current == null ? ""
                        : new String(current, StandardCharsets.UTF_8), currentHash);
            }
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content);
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot write the file: " + e.getMessage());
        }
        LocatedError error = null;
        Optional<ScriptEntry> owner = ownerOf(target);
        if (owner.isPresent()) {
            // The suppressed folder change becomes the by=web announcement
            // below instead of a by=disk echo.
            error = hotReload(owner.get());
        }
        events.broadcast("file:changed", Jsons.stringify(
                new FileChanged(relativePath(target), "web")));
        return FileWriteResult.saved(error);
    }

    @Override
    public MacroView createMacro(String category, String author, String name, String description) {
        ScriptCategory parsed = ScriptCategory.fromDirName(category == null ? "" : category);
        if (parsed == null) {
            throw ApiError.unprocessable(
                    "unknown category '" + category + "' (keypress, event, services)");
        }
        if (author == null || !NAME_PATTERN.matcher(author).matches()) {
            throw ApiError.unprocessable(
                    "the macro author must be 1-64 characters of [a-z0-9_]");
        }
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw ApiError.unprocessable(
                    "the macro name must be 1-64 characters of [a-z0-9_]");
        }
        String packageId = ink.tuanzi.neomacros.core.module.manifest.MacroManifest
                .expectedPackageId(author, name);
        // The package id is the only uniqueness key: another author may
        // already ship a package with the same bare name.
        boolean duplicate = modules.discover().stream()
                .anyMatch(entry -> entry.packageId().equals(packageId));
        Path folder = macrosDir.toAbsolutePath().normalize()
                .resolve(packageId).normalize();
        if (duplicate || Files.exists(folder)) {
            throw ApiError.conflict("a package '" + packageId + "' already exists");
        }
        try {
            Files.createDirectories(folder);
            StringBuilder manifest = new StringBuilder();
            manifest.append("package_id: ").append(yamlQuote(packageId)).append('\n');
            manifest.append("name: ").append(yamlQuote(name)).append('\n');
            manifest.append("version: ").append(yamlQuote("0.0.1")).append('\n');
            manifest.append("author: ").append(yamlQuote(author)).append('\n');
            manifest.append("category: ").append(yamlQuote(parsed.dirName())).append('\n');
            if (description != null && !description.isBlank()) {
                manifest.append("description: ").append(yamlQuote(oneLine(description)))
                        .append('\n');
            }
            manifest.append(scaffoldConfig(parsed));
            Files.writeString(folder.resolve("neomacro.yml"), manifest.toString());
            Files.writeString(folder.resolve("index.js"), String.join("\n",
                    "// Entry script: NeoMacros invokes startup(...) per trigger -",
                    "// once at activation for services, and once per key press /",
                    "// event occurrence for the other categories.",
                    "",
                    "export function startup(ev) {",
                    "  neo.chat.log('" + name + " started', ev);",
                    "}",
                    ""));
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot create the macro folder: " + e.getMessage());
        }
        return runScanSuppressing(folder, () -> modules.discover().stream()
                .filter(entry -> entry.packageId().equals(packageId))
                .findFirst()
                .map(this::view)
                .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                        "the scaffold was written but the macro did not parse")));
    }

    @Override
    public MacroView moveMacro(String from, String to) {
        ScriptCategory target = ScriptCategory.fromDirName(to == null ? "" : to);
        if (target == null) {
            throw ApiError.unprocessable(
                    "unknown category '" + to + "' (keypress, event, services)");
        }
        ScriptEntry entry = resolve(from)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + from));
        if (entry.category() == target) {
            return view(entry);
        }
        String id = entry.id();
        String packageId = entry.packageId();
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        if (!folder.getParent().normalize().equals(root.normalize())) {
            throw ApiError.forbidden("refusing to rewrite outside the macros root");
        }
        if (modules.loaded(id).isPresent()) {
            modules.unload(id);
        }
        try {
            // A type change is a manifest rewrite: the flat folder stays in
            // place and the config block regenerates for the target type.
            Files.writeString(folder.resolve("neomacro.yml"),
                    rewriteManifestFor(entry.manifest(), target));
            Files.deleteIfExists(folder.resolve("neomacro.json"));
        } catch (IOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot rewrite the macro manifest: " + e.getMessage());
        }
        // The package-id-keyed autoload/keybinds state is unaffected; the scan
        // re-parses the manifest with its new category.
        MacroView moved = runScanSuppressing(folder, () -> modules.discover().stream()
                .filter(fresh -> fresh.packageId().equals(packageId))
                .findFirst()
                .map(this::view)
                .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                        "the macro type changed but it did not re-parse as '" + to + "'")));
        var market = marketplaceService;
        if (market != null) {
            market.onMacroMoved(packageId, target.dirName());
        }
        return moved;
    }

    @Override
    public void deleteMacro(String id) {
        ScriptEntry entry = resolve(id)
                .orElseThrow(() -> ApiError.notFound("unknown macro: " + id));
        String key = entry.id();
        String packageId = entry.packageId();
        Path root = macrosDir.toAbsolutePath().normalize();
        Path folder = entry.folder().toAbsolutePath().normalize();
        if (!folder.getParent().normalize().equals(root.normalize())) {
            throw ApiError.forbidden("refusing to delete outside the macros root");
        }
        Path realFolder = realPath(folder);
        Path realRoot = realPath(root);
        if (realRoot == null || realFolder == null || !realFolder.startsWith(realRoot)) {
            throw ApiError.forbidden("refusing to delete outside the macros root");
        }
        if (modules.loaded(key).isPresent()) {
            modules.unload(key);
        }
        deleteTree(folder);
        options.autoload = mutable(options.autoload);
        options.autoload.remove(key);
        options.keybinds = mutable(options.keybinds);
        options.keybinds.remove(key);
        configManager.save();
        clearError(key);
        runScanSuppressing(folder, () -> null);
        var market = marketplaceService;
        if (market != null) {
            market.onMacroDeleted(packageId);
        }
    }

    /**
     * Finds the entry a request id refers to. The package id wins; the bare
     * manifest name and the pre-flatten category-prefixed spellings still
     * resolve, but a bare-name spelling only while it identifies exactly one
     * macro (two authors may share a bare name).
     */
    private Optional<ScriptEntry> resolve(String id) {
        List<ScriptEntry> entries = modules.discover();
        Optional<ScriptEntry> exact = entries.stream()
                .filter(entry -> entry.id().equals(id) || entry.packageId().equals(id))
                .findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        List<ScriptEntry> legacy = entries.stream()
                .filter(entry -> legacyMatches(entry, id))
                .toList();
        return legacy.size() == 1 ? Optional.of(legacy.get(0)) : Optional.empty();
    }

    /**
     * Whether the entry matches a non-canonical request spelling: the bare
     * manifest name or the pre-flatten category-prefixed forms.
     */
    private static boolean legacyMatches(ScriptEntry entry, String id) {
        String category = entry.category().dirName();
        return entry.manifest().name().equals(id)
                || (category + "/" + entry.packageId()).equals(id)
                || (category + "/" + entry.manifest().name()).equals(id)
                || (category + ":" + entry.manifest().name()).equals(id);
    }

    /** The macro folder whose directory tree contains the target, if any. */
    private Optional<ScriptEntry> ownerOf(Path target) {
        return modules.discover().stream()
                .filter(entry -> target.normalize().startsWith(entry.folder().normalize()))
                .findFirst();
    }

    /**
     * Resolves a request path against the macros root behind three gates:
     * a conservative per-segment charset, lexical containment (normalize
     * plus prefix), and real-path containment (the symlink, junction, and
     * alternate-data-stream defense). Every rejection is 403.
     */
    private Path resolveSandbox(String path) {
        String[] segments = path.split("/");
        for (String segment : segments) {
            rejectBadSegment(segment);
        }
        Path root = macrosDir.toAbsolutePath().normalize();
        Path target;
        try {
            target = root.resolve(String.join("/", segments)).normalize();
        } catch (InvalidPathException e) {
            throw ApiError.forbidden("path rejected: " + path);
        }
        if (!target.startsWith(root)) {
            throw ApiError.forbidden("path escapes the macros root: " + path);
        }
        Path realRoot = realPath(root);
        if (realRoot != null) {
            // Climb to the nearest existing ancestor (new files have none of
            // their own) and verify that one against the real root.
            Path verified = nearestExistingReal(target);
            if (verified == null || !verified.startsWith(realRoot)) {
                throw ApiError.forbidden("path escapes the macros root: " + path);
            }
        }
        return target;
    }

    /** The real path of the nearest existing ancestor (the target included). */
    private static Path nearestExistingReal(Path target) {
        Path current = target;
        while (current != null) {
            Path real = realPath(current);
            if (real != null) {
                return real;
            }
            current = current.getParent();
        }
        return null;
    }

    /** Rejects empty, dot, and Windows-hostile segments outright. */
    private static void rejectBadSegment(String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                || segment.endsWith(".") || segment.endsWith(" ")) {
            throw ApiError.forbidden("path rejected");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 0x20 || c == 0x7F || ":*?\"<>|\\".indexOf(c) >= 0) {
                throw ApiError.forbidden("path rejected");
            }
        }
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The lower-case extension without the dot, or the empty string. */
    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Strips the weakness marker and quotes browsers may add to an ETag. */
    private static String normalizeEtag(String value) {
        String etag = value.strip();
        if (etag.startsWith("W/")) {
            etag = etag.substring(2);
        }
        return etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"")
                ? etag.substring(1, etag.length() - 1) : etag;
    }

    /** A config map that accepts mutation (defaults are immutable). */
    private static <K, V> Map<K, V> mutable(Map<K, V> map) {
        return map instanceof LinkedHashMap<K, V> ? map : new LinkedHashMap<>(map);
    }

    /** Collapses control characters so a description stays one YAML line. */
    private static String oneLine(String value) {
        return value.replaceAll("\\p{Cntrl}", " ");
    }

    /** Double-quotes a YAML scalar with backslash and quote escaping. */
    private static String yamlQuote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** The per-category {@code config:} block of a scaffolded manifest. */
    private static String scaffoldConfig(ScriptCategory category) {
        return switch (category) {
            case KEYPRESS -> "config:\n  keypress:\n    on: keypress\n";
            case EVENT -> "config:\n  event:\n    on: [game:start]\n";
            case SERVICES -> "config:\n  service:\n    lifecycle: always\n";
        };
    }

    /**
     * Regenerates a manifest for its new category after a type change:
     * identity fields carry over, the declared {@code category} and the
     * config block are rebuilt for the target type (existing values of the
     * matching section are kept).
     */
    private static String rewriteManifestFor(ink.tuanzi.neomacros.core.module.manifest.MacroManifest manifest,
                                             ScriptCategory target) {
        StringBuilder out = new StringBuilder();
        out.append("package_id: ").append(yamlQuote(manifest.packageId())).append('\n');
        out.append("name: ").append(yamlQuote(manifest.name())).append('\n');
        out.append("version: ").append(yamlQuote(manifest.version())).append('\n');
        out.append("author: ").append(yamlQuote(manifest.author())).append('\n');
        out.append("category: ").append(yamlQuote(target.dirName())).append('\n');
        if (!manifest.description().isEmpty()) {
            out.append("description: ").append(yamlQuote(manifest.description())).append('\n');
        }
        if (!manifest.license().isEmpty()) {
            out.append("license: ").append(yamlQuote(manifest.license())).append('\n');
        }
        if (!manifest.homepage().isEmpty()) {
            out.append("homepage: ").append(yamlQuote(manifest.homepage())).append('\n');
        }
        if (!manifest.supportURL().isEmpty()) {
            out.append("supportURL: ").append(yamlQuote(manifest.supportURL())).append('\n');
        }
        if (!manifest.main().isEmpty()) {
            out.append("main: ").append(yamlQuote(manifest.main())).append('\n');
        }
        if (!manifest.permissions().isEmpty()) {
            out.append("permissions:\n");
            for (String permission : manifest.permissions()) {
                out.append("  - ").append(yamlQuote(permission)).append('\n');
            }
        }
        var cfg = manifest.configOrEmpty();
        out.append("config:\n");
        switch (target) {
            case KEYPRESS -> {
                var keypress = cfg.keypress();
                out.append("  keypress:\n");
                out.append("    on: ").append(keypress == null ? "keypress" : keypress.onOrDefault())
                        .append('\n');
                if (keypress != null && !keypress.keyCodeOrEmpty().isEmpty()) {
                    out.append("    key_code: ").append(yamlQuote(keypress.keyCodeOrEmpty()))
                            .append('\n');
                }
                if (keypress != null && !keypress.modifiersOrEmpty().isEmpty()) {
                    out.append("    modifiers: [")
                            .append(String.join(", ", keypress.modifiersOrEmpty())).append("]\n");
                }
            }
            case EVENT -> {
                var event = cfg.event();
                java.util.List<String> on = event == null || event.onOrEmpty().isEmpty()
                        ? java.util.List.of("game:start") : event.onOrEmpty();
                out.append("  event:\n    on: [").append(String.join(", ", on)).append("]\n");
            }
            case SERVICES -> {
                var service = cfg.service();
                out.append("  service:\n    lifecycle: ").append(service == null || service.lifecycle() == null
                        ? target.defaultLifecycle().name().toLowerCase(java.util.Locale.ROOT)
                        : service.lifecycle().name().toLowerCase(java.util.Locale.ROOT)).append('\n');
                if (service != null && service.autostart() != null) {
                    out.append("    autostart: ").append(service.autostart()).append('\n');
                }
            }
        }
        return out.toString();
    }

    /** A macros-root-relative forward-slash path. */
    private String relativePath(Path path) {
        return macrosDir.toAbsolutePath().normalize()
                .relativize(path.toAbsolutePath().normalize())
                .toString().replace('\\', '/');
    }

    /** Deletes a folder tree depth-first without following links. */
    private static void deleteTree(Path folder) {
        try (Stream<Path> walk = Files.walk(folder)) {
            walk.sorted(Comparator.reverseOrder()).forEach(file -> {
                try {
                    Files.delete(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot delete the macro folder: " + e.getMessage());
        }
    }

    private void broadcastState(ScriptEntry entry) {
        MacroView snapshot = view(entry);
        events.broadcast("macro:state", Jsons.stringify(new MacroState(
                snapshot.id(), snapshot.enabled(), snapshot.running(), snapshot.error())));
    }

    private MacroView view(ScriptEntry entry) {
        String key = entry.id();
        String binding = entry.effectiveKey(options.keybinds);
        MacroCategory category = MacroCategory.valueOf(entry.category().dirName());
        MacroLifecycle lifecycle = MacroLifecycle.valueOf(
                entry.meta().lifecycle().name().toLowerCase(Locale.ROOT));
        var config = entry.manifest().configOrEmpty();
        java.util.List<String> on = new ArrayList<>();
        java.util.List<String> modifiers = new ArrayList<>();
        if (entry.category() == ScriptCategory.KEYPRESS && config.keypress() != null) {
            on.add(config.keypress().onOrDefault());
            modifiers.addAll(config.keypress().modifiersOrEmpty());
        } else if (config.event() != null) {
            on.addAll(config.event().onOrEmpty());
        }
        return new MacroView(
                entry.id(),
                entry.packageId(),
                category,
                entry.manifest().name(),
                entry.manifest().version(),
                entry.manifest().author(),
                lifecycle,
                options.autoload.getOrDefault(key, true),
                modules.loaded(key).isPresent(),
                binding.isEmpty() ? null : binding,
                on,
                modifiers,
                entry.manifest().permissions(),
                lastErrors.get(key));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T call(Supplier<T> task) {
        // Module mutations serialize on the shared module worker, so a panel
        // write never blocks the game main thread; the caller (HTTP thread)
        // still waits within the same budget.
        try {
            return (T) ink.tuanzi.neomacros.fabric.ModuleWorker.submit(task::get);
        } catch (TimeoutException e) {
            throw ApiError.gameThreadTimeout();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiError.gameThreadTimeout();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ApiError apiError) {
                throw apiError;
            }
            if (cause instanceof ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.ConflictException conflict) {
                throw conflict;
            }
            throw new ApiError(500, ApiError.INTERNAL,
                    cause == null ? "module worker task failed" : cause.toString());
        }
    }

    // ---- MarketplaceService.HostBridge --------------------------------------

    @Override
    public String modVersion() {
        return modVersion;
    }

    @Override
    public String gameVersion() {
        return gameVersion;
    }

    @Override
    public List<ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro> localMacros() {
        return modules.discover().stream()
                .map(entry -> new ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro(
                        entry.id(), entry.packageId(), entry.manifest().name(),
                        entry.category().dirName(), entry.folder()))
                .toList();
    }

    /** The local macro with the given package id (the package id is the only identity key). */
    @Override
    public Optional<ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro> findLocalMacro(
            String packageId) {
        return modules.discover().stream()
                .filter(entry -> entry.packageId().equals(packageId))
                .findFirst()
                .map(entry -> new ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro(
                        entry.id(), entry.packageId(), entry.manifest().name(),
                        entry.category().dirName(), entry.folder()));
    }

    @Override
    public MacroView commitStagedPackage(
            Path stagingDir,
            ScriptCategory category,
            ink.tuanzi.neomacros.core.module.manifest.MacroManifest manifest,
            boolean enabled,
            boolean isUpdate,
            ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.LocalMacro replacing) {
        String packageId = manifest.packageId();
        Path root = macrosDir.toAbsolutePath().normalize();
        Path targetFolder = root.resolve(packageId).normalize();
        if (!targetFolder.startsWith(root)) {
            throw ApiError.forbidden("target folder escapes macros root");
        }

        if (replacing != null && modules.loaded(replacing.id()).isPresent()) {
            modules.unload(replacing.id());
        }
        if (modules.loaded(packageId).isPresent()) {
            modules.unload(packageId);
        }

        Path backupFolder = null;
        Path oldFolderToReplace = replacing != null ? replacing.folder().toAbsolutePath().normalize()
                : (Files.exists(targetFolder) ? targetFolder : null);
        try {
            Files.createDirectories(root);
            if (oldFolderToReplace != null && Files.exists(oldFolderToReplace)) {
                backupFolder = stagingDir.resolveSibling("backup-" + java.util.UUID.randomUUID());
                Files.move(oldFolderToReplace, backupFolder);
            }
            if (Files.exists(targetFolder) && (oldFolderToReplace == null || !targetFolder.equals(oldFolderToReplace))) {
                deleteTree(targetFolder);
            }
            Files.move(stagingDir, targetFolder);
            if (backupFolder != null && Files.exists(backupFolder)) {
                deleteTree(backupFolder);
            }
        } catch (IOException e) {
            if (backupFolder != null && Files.exists(backupFolder) && oldFolderToReplace != null
                    && !Files.exists(oldFolderToReplace)) {
                try {
                    Files.move(backupFolder, oldFolderToReplace);
                } catch (IOException ignored) {
                }
            }
            throw new ApiError(500, ApiError.INTERNAL,
                    "cannot commit installed script package: " + e.getMessage());
        }

        // Fresh install respects requested enable flag; updates preserve user's
        // persisted autoload & keybinds. Never touches options.trust.
        if (!isUpdate) {
            options.autoload = mutable(options.autoload);
            options.autoload.put(packageId, enabled);
            configManager.save();
        }
        clearError(packageId);

        MacroView view = runScanSuppressing(targetFolder, () -> {
            ScriptEntry installed = modules.discover().stream()
                    .filter(entry -> entry.packageId().equals(packageId))
                    .findFirst()
                    .orElseThrow(() -> new ApiError(500, ApiError.INTERNAL,
                            "package was written but failed discovery"));
            boolean shouldLoad = options.autoload.getOrDefault(packageId, true);
            if (shouldLoad && modules.loaded(packageId).isEmpty()) {
                modules.loadById(packageId);
            }
            return view(installed);
        });
        events.broadcast("macros:changed", "{\"reason\":\"marketplace\"}");
        return view;
    }

    @Override
    public void announceMarketplaceChanged() {
        events.broadcast("marketplace:changed", "{\"reason\":\"marketplace\"}");
    }

    /** The macro:state SSE payload. */
    public record MacroState(String id, boolean enabled, boolean running, LocatedError error) {
    }

    /** The file:changed SSE payload. */
    public record FileChanged(String path, String by) {
    }
}
