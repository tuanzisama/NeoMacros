package ink.tuanzi.neomacros.core.api;

import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.module.LoadedModule;
import ink.tuanzi.neomacros.core.runtime.ServiceFailure;
import ink.tuanzi.neomacros.core.runtime.ServiceRegistry;
import ink.tuanzi.neomacros.doc.api.ApiClass;
import ink.tuanzi.neomacros.doc.api.ApiClassKind;
import ink.tuanzi.neomacros.doc.api.ApiLoader;
import ink.tuanzi.neomacros.doc.api.ApiMC;
import ink.tuanzi.neomacros.doc.api.ApiReadOnly;
import ink.tuanzi.neomacros.doc.api.ApiModule;
import ink.tuanzi.neomacros.doc.api.ApiSince;
import ink.tuanzi.neomacros.doc.api.ApiType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * The {@code neo.services} module: calls into another <em>running</em>
 * package's service object. Import gives every importer a private copy of
 * the dependency's code; the service channel reaches the one running
 * instance instead — shared state, one authority.
 *
 * <p>Methods take and return JSON-shaped data only (primitives, plain
 * objects, arrays); every call resolves asynchronously on the target
 * package's own event loop with {@code neo.services.caller} naming the
 * caller for its duration. {@code use} hands out a facade whose methods are
 * the same calls with a facade-level timeout.</p>
 *
 * @zh {@code neo.services}：调用另一个<em>正在运行</em>的包的服务对象。
 * import 给每个导入方一份私有副本；服务通道直达那份唯一运行的实例——共享
 * 状态、单一权威。方法只收发 JSON 形状的数据（原始值、普通对象、数组）；
 * 每次调用异步投递到目标包自己的事件循环执行，执行期间
 * {@code neo.services.caller} 是调用方的 package_id。{@code use} 返回门面
 * 对象，方法是同样的调用并带门面级超时。
 */
@ApiModule(name = "services", category = "界面")
@ApiSince("0.9.0")
@ApiMC("*")
@ApiLoader("*")
public final class ServicesApi {

    private final ServiceRegistry registry;

    /** Creates the API over the service registry (bootstrap-provided). */
    public ServicesApi(ServiceRegistry registry) {
        this.registry = registry;
    }

    /**
     * Calls one service method; the promise settles with the method's return
     * value (JSON-shaped) or rejects with a {@code ServiceError} carrying
     * {@code code}, {@code service}, {@code method}, and — for
     * {@code remote_error} — the {@code remote} message and stack. Waits at
     * most 30 seconds.
     *
     * @zh 调用一个服务方法；Promise 以方法返回值（JSON 形状）落定，或以携带
     * {@code code}/{@code service}/{@code method}（{@code remote_error} 另带
     * {@code remote}）的 {@code ServiceError} 拒绝。最长等 30 秒。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiType("Promise<unknown>")
    public CompletableFuture<Object> call(@ApiType("string") Object service,
                                          @ApiType("string") Object method,
                                          @ApiType("unknown[]") List<Object> args) {
        LoadedModule owner = LoadTracker.current();
        if (owner == null) {
            throw new IllegalStateException(
                    "neo.services.call must be called from a package, not from the DevTools console");
        }
        return callInternal(owner.id(), service, method, args,
                ServiceRegistry.DEFAULT_TIMEOUT_MILLIS);
    }

    /**
     * The timeout-explicit form the {@code use} facades ride: identical to
     * {@link #call} with the facade's timeout. Not part of the script
     * surface (the glue view hides it).
     */
    public CompletableFuture<Object> callWithTimeout(@ApiType("string") Object service,
                                                     @ApiType("string") Object method,
                                                     @ApiType("unknown[]") List<Object> args,
                                                     @ApiType("number") Object timeoutMillis) {
        LoadedModule owner = LoadTracker.current();
        if (owner == null) {
            throw new IllegalStateException(
                    "neo.services.call must be called from a package, not from the DevTools console");
        }
        long timeout = timeoutMillis instanceof Number number && number.doubleValue() > 0
                ? number.longValue() : ServiceRegistry.DEFAULT_TIMEOUT_MILLIS;
        return callInternal(owner.id(), service, method, args, timeout);
    }

    /**
     * The facade form of {@link #call}: resolves the service up front
     * (rejecting immediately when it is not running). The engine's glue
     * turns the returned descriptor into a facade object with one method
     * per service method.
     *
     * @zh {@link #call} 的门面形式：先解析服务（不在运行立即拒绝）。引擎的
     * glue 把返回的描述转成带每个服务方法的对象。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiType("Record<string, (...args: unknown[]) => Promise<unknown>>")
    public Object use(@ApiType("string") Object service, @ApiType("UseOptions") Object options) {
        LoadedModule owner = LoadTracker.current();
        if (owner == null) {
            throw new IllegalStateException(
                    "neo.services.use must be called from a package, not from the DevTools console");
        }
        String id = String.valueOf(service);
        long timeout = ServiceRegistry.DEFAULT_TIMEOUT_MILLIS;
        if (options instanceof Map<?, ?> map && map.get("timeout") instanceof Number number) {
            timeout = number.longValue();
        }
        if (!registry.has(id)) {
            throw new ServiceFailure(ServiceFailure.NOT_RUNNING, id, null,
                    "'" + id + "' is not running (a service is a loaded package that"
                            + " exports a service object)");
        }
        Map<String, Object> descriptor = new LinkedHashMap<>();
        descriptor.put("__neoServiceFacade", id);
        descriptor.put("__neoTimeout", timeout);
        descriptor.put("methods", registry.methodsOf(id));
        return descriptor;
    }

    /**
     * Whether the package is running and exports a service right now.
     *
     * @zh 该包当前是否在运行且导出了服务。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public boolean has(@ApiType("string") Object service) {
        return registry.has(String.valueOf(service));
    }

    /**
     * Every running service with its method names.
     *
     * @zh 在运行的服务及其方法名。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    @ApiType("Array<{ id: string, methods: string[] }>")
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ServiceRegistry.ServiceState state : registry.list()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", state.id());
            row.put("methods", state.methods());
            out.add(row);
        }
        return out;
    }

    /**
     * The package id of the caller during an inbound service call, null
     * otherwise. The context loop is single-threaded, so the value cannot
     * interleave between concurrent calls on one service.
     *
     * @zh 入站服务调用期间是调用方的 package_id，其余时候是 null。上下文循环
     * 单线程，并发调用不会串值。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    @ApiType("string | null")
    public Object caller() {
        LoadedModule owner = LoadTracker.current();
        return owner == null ? null : registry.inboundCallerOf(owner);
    }

    private CompletableFuture<Object> callInternal(String callerId, Object service,
                                                   Object method, List<Object> args,
                                                   long timeoutMillis) {
        String id = String.valueOf(service);
        String name = String.valueOf(method);
        Object[] payload = (args == null ? List.of() : args).toArray();
        for (int i = 0; i < payload.length; i++) {
            checkTransferable(id, name, "argument " + i, payload[i], 0);
        }
        return registry.call(callerId, id, name, payload, timeoutMillis);
    }

    /**
     * The transferable check: JSON-shaped data only — null, booleans,
     * strings, numbers, plain maps, and lists. Handles, functions (adapted
     * consumers), engine values, anything else fails with
     * {@code not_transferable}.
     */
    private static void checkTransferable(String service, String method, String what,
                                          Object value, int depth) {
        if (depth > 16) {
            throw new ServiceFailure(ServiceFailure.NOT_TRANSFERABLE, service, method,
                    what + " nests deeper than 16 levels");
        }
        if (value == null || value instanceof Boolean || value instanceof String
                || value instanceof Number) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                checkTransferable(service, method, what, entry.getValue(), depth + 1);
            }
            return;
        }
        if (value instanceof List<?> list) {
            if (list.size() > 10_000) {
                throw new ServiceFailure(ServiceFailure.NOT_TRANSFERABLE, service, method,
                        what + " carries more than 10000 elements");
            }
            for (Object item : list) {
                checkTransferable(service, method, what, item, depth + 1);
            }
            return;
        }
        throw new ServiceFailure(ServiceFailure.NOT_TRANSFERABLE, service, method,
                what + " is not transferable (services carry JSON-shaped data:"
                        + " primitives, plain objects, arrays)");
    }

    /** The facade options type shown in the reference. */
    @ApiClass(name = "UseOptions", kind = ApiClassKind.DATA)
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    public record UseOptions(java.lang.Double timeout) {
    }
}
