package ink.tuanzi.neomacros.core.runtime;

import ink.tuanzi.neomacros.core.module.LoadedModule;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The service channel's registry: which loaded packages export a
 * {@code service} object, with what methods, and how many calls went
 * through. {@link #call} hops the invocation onto the target package's own
 * context loop (fully asynchronous, so services calling services never
 * deadlock and no loop blocks), attributes the caller for the duration,
 * and enforces the contract's timeout and in-flight bounds.
 */
public final class ServiceRegistry {

    /** How many calls one caller may keep in flight at once. */
    public static final int MAX_IN_FLIGHT = 64;
    /** The default per-call timeout. */
    public static final long DEFAULT_TIMEOUT_MILLIS = 30_000;

    /** One registered service: the methods it exposes and its call counter. */
    public record ServiceState(String id, List<String> methods, long calls) {
    }

    private static final class Registration {
        final LoadedModule module;
        final List<String> methods;
        /** Settles when the package's onLoad settled (or immediately when it has none). */
        final CompletableFuture<Boolean> onLoadWait;
        final AtomicReference<String> inboundCaller = new AtomicReference<>();
        final AtomicInteger inFlight = new AtomicInteger();
        volatile long calls;

        Registration(LoadedModule module, List<String> methods, CompletableFuture<Boolean> onLoadWait) {
            this.module = module;
            this.methods = methods;
            this.onLoadWait = onLoadWait;
        }
    }

    private final Map<String, Registration> services = new LinkedHashMap<>();
    /** Tells loaded packages apart from the unknown ids (the not_a_service split). */
    private volatile java.util.function.Predicate<String> loadedPackages = id -> false;

    /** Installs the loaded-package lookup (the module manager's loaded table). */
    public ServiceRegistry loadedLookup(java.util.function.Predicate<String> lookup) {
        this.loadedPackages = lookup;
        return this;
    }

    /**
     * Registers one loaded package as a service: its entry must export a
     * {@code service} object with function members. A package without one is
     * simply not a service — registering is unconditional on the load path.
     */
    public void register(LoadedModule module, CompletableFuture<Boolean> onLoadWait) {
        List<Map<String, Object>> members = module.session().listExportMembers("service");
        if (members.isEmpty()) {
            return;
        }
        List<String> functions = new ArrayList<>();
        for (Map<String, Object> member : members) {
            if (Boolean.TRUE.equals(member.get("function"))) {
                functions.add(String.valueOf(member.get("name")));
            }
        }
        if (functions.isEmpty()) {
            return;
        }
        synchronized (services) {
            services.put(module.id(), new Registration(module, List.copyOf(functions), onLoadWait));
        }
    }

    /** Removes one package's registration (the package unloaded). */
    public void unregister(String id) {
        synchronized (services) {
            services.remove(id);
        }
    }

    /** Whether the package is currently registered as a service. */
    public boolean has(String id) {
        synchronized (services) {
            return services.containsKey(id);
        }
    }

    /** Every registered service, in registration order, with its call counts. */
    public List<ServiceState> list() {
        synchronized (services) {
            List<ServiceState> out = new ArrayList<>();
            for (Map.Entry<String, Registration> service : services.entrySet()) {
                out.add(new ServiceState(service.getKey(),
                        service.getValue().methods, service.getValue().calls));
            }
            return List.copyOf(out);
        }
    }

    /** The methods of one registered service, or an empty list when none. */
    public List<String> methodsOf(String id) {
        synchronized (services) {
            Registration registration = services.get(id);
            return registration == null ? List.of() : registration.methods;
        }
    }

    /** The package id currently being served on this service, or null. */
    public String inboundCallerOf(LoadedModule module) {
        Registration registration;
        synchronized (services) {
            registration = services.get(module.id());
        }
        return registration == null ? null : registration.inboundCaller.get();
    }

    /**
     * Calls one service method: waits for the target's readiness (its
     * {@code onLoad} settling, within the timeout; a rejection proceeds
     * anyway), hops onto the service's loop with the caller attributed, and
     * relays the neutral result. The contract's failures come back as
     * {@link ServiceFailure}. Never blocks the calling thread.
     */
    public CompletableFuture<Object> call(String callerId, String service, String method,
                                          Object[] args, long timeoutMillis) {
        Registration registration;
        synchronized (services) {
            registration = services.get(service);
        }
        if (registration == null) {
            if (loadedPackages.test(service)) {
                return failed(new ServiceFailure(ServiceFailure.NOT_A_SERVICE, service, method,
                        "'" + service + "' is running but exports no service object"));
            }
            return failed(new ServiceFailure(ServiceFailure.NOT_RUNNING, service, method,
                    "'" + service + "' is not running (a service is a loaded package that"
                            + " exports a service object)"));
        }
        if (!registration.methods.contains(method)) {
            return failed(new ServiceFailure(ServiceFailure.UNKNOWN_METHOD, service, method,
                    "the service has no method '" + method + "'"));
        }
        if (registration.inFlight.get() >= MAX_IN_FLIGHT) {
            return failed(new ServiceFailure(ServiceFailure.BUSY, service, method,
                    "'" + service + "' has too many calls in flight from this caller"));
        }
        registration.inFlight.incrementAndGet();
        registration.calls++;
        registration.inboundCaller.set(callerId);
        CompletableFuture<Object> done = registration.onLoadWait
                // An onLoad rejection does not block the call (§6.4).
                .handle((settled, ignored) -> settled)
                .thenCompose(settled -> {
                    try {
                        return registration.module.session()
                                .callExportMember("service", method, args);
                    } catch (RuntimeException e) {
                        // The engine session is gone: the package unloaded mid-call.
                        CompletableFuture<Object> dead = new CompletableFuture<>();
                        dead.completeExceptionally(new ServiceFailure(ServiceFailure.NOT_RUNNING,
                                service, method,
                                "'" + service + "' is no longer running: " + e.getMessage()));
                        return dead;
                    }
                })
                .orTimeout(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
                .handle((result, failure) -> {
                    registration.inFlight.decrementAndGet();
                    registration.inboundCaller.compareAndSet(callerId, null);
                    if (failure == null) {
                        return result;
                    }
                    // Re-anchor: the engine only knows the export name; the
                    // contract carries the service package id.
                    Throwable cause = failure;
                    while (cause instanceof java.util.concurrent.CompletionException
                            && cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    if (cause instanceof ServiceFailure serviceFailure) {
                        throw new ServiceFailure(serviceFailure.code(), service, method,
                                serviceFailure.getMessage(), serviceFailure.remoteMessage(),
                                serviceFailure.remoteStack());
                    }
                    if (cause instanceof java.util.concurrent.TimeoutException) {
                        throw new ServiceFailure(ServiceFailure.TIMEOUT, service, method,
                                "the call did not settle within " + timeoutMillis + " ms");
                    }
                    throw new RuntimeException(String.valueOf(cause), cause);
                });
        return done;
    }

    private static CompletableFuture<Object> failed(ServiceFailure failure) {
        CompletableFuture<Object> out = new CompletableFuture<>();
        out.completeExceptionally(failure);
        return out;
    }
}
