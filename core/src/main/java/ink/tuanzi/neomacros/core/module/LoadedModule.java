package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver;
import ink.tuanzi.neomacros.core.event.Subscription;
import ink.tuanzi.neomacros.core.runtime.EvalOutcome;
import ink.tuanzi.neomacros.core.runtime.ScriptContext;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptError;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * One loaded package: its discovery entry, execution context, engine
 * session, the lifecycle hooks its entry exports, and every subscription or
 * release hook it acquired while loading or running.
 *
 * <p>Unloading runs the {@code onUnload} hook first — while the package can
 * still use everything it registered — then tears down the tracked
 * resources, then closes the context.</p>
 */
public final class LoadedModule implements AutoCloseable {

    /** Shipped bound on {@code onUnload}; an overrunning hook only delays the unload. */
    public static final Duration DEFAULT_UNLOAD_TIMEOUT = Duration.ofSeconds(5);

    private final ScriptEntry entry;
    private final Path source;
    private final ScriptContext context;
    private volatile ScriptMeta meta;
    private volatile ScriptEngine.EngineSession session;
    private volatile PermissionView permissionView;
    private volatile String contentHash;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final List<Runnable> releaseHooks = new ArrayList<>();
    private volatile Set<LifecycleHook> hooks = EnumSet.noneOf(LifecycleHook.class);
    private volatile long taskId;
    /** The bindKey names this module claimed; a name may be bound once per package. */
    private final Set<String> keybindings = ConcurrentHashMap.newKeySet();
    /** The client command names this module registered, for the runtime registry. */
    private final Set<String> commands = ConcurrentHashMap.newKeySet();
    private volatile Duration unloadTimeout = DEFAULT_UNLOAD_TIMEOUT;
    private volatile Consumer<Throwable> unloadErrorSink = error -> { };
    private volatile Consumer<String> warnSink = message -> { };
    // The registration gate: from import(main) until the entry settles,
    // registrations written in a dependency package's source are ignored
    // (import must not activate — the design's §5.4 host backstop).
    private volatile Set<Path> dependencyFolders = Set.of();
    private volatile boolean entryOpen;

    LoadedModule(ScriptEntry entry, Path source, ScriptContext context) {
        this.entry = entry;
        this.source = source;
        this.context = context;
        this.meta = entry.meta();
    }

    /** Installs the engine session opened for this module (loading step). */
    void sessionInstalled(ScriptEngine.EngineSession session) {
        this.session = session;
    }

    /**
     * Installs the permission resolution of this load: the view the binding
     * tree was built against plus the content hash it was keyed on (loading
     * step, before the tree installs).
     */
    void permissions(PermissionViewResolver.ResolvedPermissions resolved) {
        this.permissionView = resolved.view();
        this.contentHash = resolved.contentHash();
    }

    /** The permission view this load ran under (null before binding install). */
    public PermissionView permissionView() {
        return permissionView;
    }

    /** The content hash of the loaded source (null when hashing failed). */
    public String contentHash() {
        return contentHash;
    }

    /** The discovery entry this module was loaded from. */
    public ScriptEntry entry() {
        return entry;
    }

    /** The runtime key of this module: its package id. */
    public String id() {
        return entry.id();
    }

    /** The module manifest metadata. */
    public ScriptMeta meta() {
        return meta;
    }

    /** The entry source file. */
    public Path source() {
        return source;
    }

    /** The module's execution context (its event loop). */
    public ScriptContext context() {
        return context;
    }

    /** The engine session running this module. */
    public ScriptEngine.EngineSession session() {
        return session;
    }

    /** Whether the context is already closed (an unloaded module). */
    public boolean isClosed() {
        return context.isClosed();
    }

    /** Installs the lifecycle hooks the entry exports (loading step). */
    void hooks(Collection<LifecycleHook> exported) {
        this.hooks = EnumSet.copyOf(exported);
    }

    /** The lifecycle hooks the entry exports. */
    public Set<LifecycleHook> hooks() {
        return EnumSet.copyOf(hooks);
    }

    /** Whether the entry exports the given lifecycle hook. */
    public boolean hasHook(LifecycleHook hook) {
        return hooks.contains(hook);
    }

    /** Bounds how long {@code onUnload} may take before the unload moves on. */
    void unloadTimeout(Duration timeout) {
        this.unloadTimeout = timeout;
    }

    /** Where an {@code onUnload} failure is reported (it never blocks the unload). */
    void unloadErrorSink(Consumer<Throwable> sink) {
        this.unloadErrorSink = sink;
    }

    /** Where registration-gate warnings go (the module manager's warn channel). */
    void warnSink(Consumer<String> sink) {
        this.warnSink = sink;
    }

    /**
     * Opens the registration gate over the given dependency folders (the
     * session's import mapping): until {@link #closeEntryGate}, a
     * registration whose source sits inside one of them is ignored.
     */
    void openEntryGate(java.util.Collection<ink.tuanzi.neomacros.core.runtime.ModulePackage> packages) {
        java.util.LinkedHashSet<Path> folders = new java.util.LinkedHashSet<>();
        for (ink.tuanzi.neomacros.core.runtime.ModulePackage pkg : packages) {
            folders.add(pkg.folder().toAbsolutePath().normalize());
        }
        this.dependencyFolders = Set.copyOf(folders);
        this.entryOpen = true;
    }

    /** Closes the registration gate: the entry has settled. */
    void closeEntryGate() {
        this.entryOpen = false;
        this.dependencyFolders = Set.of();
    }

    /**
     * Whether one registration (@code kind} names the surface for the
     * warning) written by the calling guest code must be ignored: the gate
     * is open, the engine captured a call site, and the file of that call
     * sits inside a dependency package. Ignoring means the caller returns a
     * cancelled handle; the warning carries file and line.
     */
    public boolean suppressRegistration(String kind) {
        if (!entryOpen) {
            return false;
        }
        String site = session() != null ? session().lastGuestCallSite() : null;
        if (site == null) {
            return false;
        }
        java.util.regex.Matcher frame =
                java.util.regex.Pattern.compile("^(.*):(\\d+):(\\d+)$").matcher(site);
        Path file;
        String at;
        if (frame.matches()) {
            try {
                file = frame.group(1).startsWith("file:")
                        ? java.nio.file.Paths.get(java.net.URI.create(frame.group(1)))
                        : java.nio.file.Paths.get(frame.group(1));
                file = file.toAbsolutePath().normalize();
                at = file.getFileName() + ":" + frame.group(2);
            } catch (RuntimeException e) {
                return false;
            }
        } else {
            return false;
        }
        for (Path folder : dependencyFolders) {
            if (file.startsWith(folder)) {
                warnSink.accept("registration ignored: " + kind + " at " + at
                        + " belongs to dependency package '" + folder.getFileName()
                        + "'; a package's imports stay dormant — activate in your own"
                        + " code or onLoad (" + entry.id() + ")");
                return true;
            }
        }
        return false;
    }

    /**
     * Evaluates one DevTools console (REPL) expression in this module's
     * engine session: the expression runs on the module's context loop and
     * sees the module's injected bindings. Returns the formatted outcome, or
     * throws {@link ScriptError} when the engine does not support evaluation
     * or the loop did not answer.
     */
    public EvalOutcome evaluate(String expression) throws ScriptError {
        ScriptEngine.EngineSession current = session;
        if (current == null) {
            throw new ScriptError("module '" + entry.id() + "' has no engine session");
        }
        return current.eval(expression);
    }

    /** Tracks one event subscription for auto-unsubscribe on unload. */
    public void track(Subscription subscription) {
        subscriptions.add(subscription);
    }

    /** Tracks one synchronous subscription for auto-unsubscribe on unload. */
    public void trackSync(Subscription subscription) {
        subscriptions.add(subscription);
    }

    /** Claims one {@code bindKey} name for this module; false when it already bound that name. */
    public boolean claimKeybinding(String name) {
        return keybindings.add(name);
    }

    /** Gives a {@code bindKey} name back (its subscription was cancelled). */
    public void releaseKeybinding(String name) {
        keybindings.remove(name);
    }

    /** Registers a release hook invoked at unload (command/HUD/keybind teardown). */
    public void onRelease(Runnable hook) {
        releaseHooks.add(hook);
    }

    /** The {@code bindKey} names this module bound in its current run. */
    public Set<String> keybindings() {
        return Set.copyOf(keybindings);
    }

    /** The client command names this module registered (the runtime registry's list). */
    public Set<String> commands() {
        return Set.copyOf(commands);
    }

    /** Notes one client command this module registered. */
    public void trackCommand(String name) {
        commands.add(name);
    }

    /** Forgets one client command this module unregistered. */
    public void forgetCommand(String name) {
        commands.remove(name);
    }

    /** The event subscriptions this module still holds (the runtime registry's list). */
    public List<Subscription> eventSubscriptions() {
        return subscriptions.stream().filter(Subscription::isActive).toList();
    }

    /** The task-manager id of this activation; 0 when no task registry is wired. */
    public long taskId() {
        return taskId;
    }

    /** Assigns the task-manager id (loading step). */
    void taskId(long taskId) {
        this.taskId = taskId;
    }

    /** An unload (hook + release) slower than this is called out in the warn channel. */
    private static final long SLOW_UNLOAD_WARN_MILLIS = 1_000;

    /**
     * Unloads: runs {@code onUnload} (bounded), then the release hooks on
     * the context loop, unsubscribes everything, then closes the context.
     * Idempotent. Both waits are bounded; timeouts and slow unloads surface
     * in the warn channel with the package id, so a wedged teardown is
     * visible in the log instead of a silent multi-second stall.
     */
    @Override
    public void close() {
        if (context.isClosed()) {
            return;
        }
        long start = System.currentTimeMillis();
        runUnloadHook();
        long afterHook = System.currentTimeMillis();
        var done = new java.util.concurrent.CompletableFuture<Void>();
        context.loop().execute(() -> {
            try {
                for (Runnable hook : releaseHooks) {
                    try {
                        hook.run();
                    } catch (Throwable t) {
                        // hook failures must not block teardown of later hooks
                    }
                }
                releaseHooks.clear();
            } finally {
                done.complete(null);
            }
        });
        boolean releaseTimedOut = false;
        try {
            done.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException e) {
            releaseTimedOut = true;
            unloadErrorSink.accept(releaseTimeoutError());
        } catch (ExecutionException e) {
            // per-hook failures are already swallowed above; teardown proceeds
        }
        subscriptions.forEach(Subscription::unsubscribe);
        subscriptions.clear();
        keybindings.clear();
        commands.clear();
        context.close();
        // Release the engine session too: without this the polyglot context
        // (and its heap) would stay reachable in the engine until shutdown.
        ScriptEngine.EngineSession engineSession = session;
        if (engineSession != null) {
            try {
                engineSession.close();
            } catch (Throwable ignored) {
                // unload must not fail because the engine session is already gone
            }
        }
        long elapsed = System.currentTimeMillis() - start;
        if (releaseTimedOut || elapsed >= SLOW_UNLOAD_WARN_MILLIS) {
            warnSink.accept("unload of '" + id() + "' took " + elapsed + "ms (onUnload hook "
                    + (afterHook - start) + "ms, release hooks " + (System.currentTimeMillis() - afterHook)
                    + "ms)" + (releaseTimedOut ? "; release hooks did not settle within 5s" : ""));
        }
    }

    /**
     * {@code onUnload} runs before anything the package registered is torn
     * down. A failure or a timeout is reported and the unload continues.
     * Called from the context loop itself it fires without waiting.
     */
    private void runUnloadHook() {
        ScriptEngine.EngineSession current = session;
        if (!hooks.contains(LifecycleHook.ON_UNLOAD) || current == null) {
            return;
        }
        var settled = current.invokeExportAwait(LifecycleHook.ON_UNLOAD.export());
        if (context.loop().isOnLoop()) {
            settled.exceptionally(error -> {
                unloadErrorSink.accept(unloadFailure(error));
                return null;
            });
            return;
        }
        try {
            settled.get(unloadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            unloadErrorSink.accept(unloadTimeoutError());
        } catch (ExecutionException e) {
            unloadErrorSink.accept(unloadFailure(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ScriptError unloadTimeoutError() {
        return new ScriptError("lifecycle hook 'onUnload' of '" + id() + "' did not settle within "
                + describe(unloadTimeout) + "; unloading anyway", null, source.toString(),
                null, null, ScriptError.HOOK_FAILED);
    }

    private ScriptError releaseTimeoutError() {
        return new ScriptError("release hooks of '" + id()
                + "' did not settle within 5s; unloading anyway", null, source.toString(),
                null, null, ScriptError.HOOK_FAILED);
    }

    /** A timeout in the unit a reader expects: seconds, or milliseconds below one second. */
    static String describe(Duration timeout) {
        return timeout.toSeconds() > 0 ? timeout.toSeconds() + "s" : timeout.toMillis() + "ms";
    }

    private ScriptError unloadFailure(Throwable cause) {
        return new ScriptError("lifecycle hook 'onUnload' of '" + id() + "' failed: "
                + (cause == null ? "unknown error" : cause.getMessage()), cause, source.toString(),
                null, null, ScriptError.HOOK_FAILED);
    }
}
