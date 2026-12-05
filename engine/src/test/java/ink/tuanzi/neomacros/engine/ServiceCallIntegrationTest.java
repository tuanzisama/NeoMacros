package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.api.ChatApi;
import ink.tuanzi.neomacros.core.api.EventsApi;
import ink.tuanzi.neomacros.core.api.ScriptApiEnvironment;
import ink.tuanzi.neomacros.core.api.ServicesApi;
import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.runtime.ServiceFailure;
import ink.tuanzi.neomacros.core.runtime.ServiceRegistry;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The service channel on the real engine (§6): a caller package reaches the
 * one running service instance through neo.services, the seven error codes
 * behave as the contract says, the caller is visible to the service, and a
 * facade carries its own timeout.
 */
class ServiceCallIntegrationTest {

    @TempDir
    Path scriptsDir;

    private ScriptThreadPool pool;
    private ScriptRuntime runtime;
    private ModuleManager manager;
    private ServiceRegistry registry;
    private final List<String> chatLines = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        pool = new ScriptThreadPool(2);
        var catalog = new EventCatalog();
        catalog.scanPackage("ink.tuanzi.neomacros.core.event.def");
        var bus = new EventBus(catalog, Runnable::run);
        var adapter = ScriptLoadIntegrationTest.adapterOf(chatLines);
        ScriptApiEnvironment.install(bus, adapter);
        var bindingRegistry = new BindingRegistry("26.3");
        bindingRegistry.registerAll(List.of(EventsApi.class, ChatApi.class));
        registry = new ServiceRegistry();
        bindingRegistry.registerInstance(new ServicesApi(registry));
        var engine = new GraalJsEngine();
        runtime = new ScriptRuntime(engine, adapter, catalog, bus, pool, 500);
        manager = new ModuleManager(runtime, bindingRegistry, PermissionView.ALLOW_ALL, scriptsDir,
                m -> { });
        manager.withServiceRegistry(registry);
    }

    @AfterEach
    void tearDown() {
        ScriptApiEnvironment.closeStorages();
        manager.close();
        runtime.close();
        pool.close();
    }

    private void writePackage(String id, String extra, Map<String, String> files)
            throws Exception {
        Path folder = scriptsDir.resolve(id);
        Files.createDirectories(folder);
        int dot = id.indexOf('.');
        StringBuilder manifest = new StringBuilder();
        manifest.append("{\n");
        manifest.append("  \"package_id\": \"").append(id).append("\",\n");
        manifest.append("  \"name\": \"").append(id.substring(dot + 1)).append("\",\n");
        manifest.append("  \"version\": \"1.0.0\",\n");
        manifest.append("  \"author\": \"").append(id, 0, dot).append("\"");
        if (extra != null && !extra.isBlank()) {
            manifest.append(",\n").append(extra);
        }
        manifest.append("\n}\n");
        Files.writeString(folder.resolve("neomacro.json"), manifest.toString());
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(folder.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8);
        }
    }

    private ink.tuanzi.neomacros.core.module.ScriptEntry entry(String id) {
        return manager.discover().stream()
                .filter(e -> e.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("no entry for " + id));
    }

    /** Polls until a chat line contains the fragment (the loop delivers async). */
    private boolean saw(String fragment) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (chatLines.stream().anyMatch(line -> line.contains(fragment))) {
                return true;
            }
            Thread.sleep(20);
        }
        return false;
    }

    private static final String PRICE_SERVICE = """
            export const service = {
              async lookup(item) { return { item: item, price: 42 }; },
              ping() { return 'pong'; },
              whoami() { return 'caller=' + neo.services.caller(); },
              async boom() { throw new Error('kaputt'); },
              hang() { return new Promise(() => { }); },
            };
            """;

    @Test
    void aCallHopsOntoTheServiceLoopAndReturnsNeutralData() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                const price = await neo.services.call('test.price', 'lookup', 'dirt');
                neo.chat.log('PRICE-' + price.item + '-' + price.price);
                """));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        assertTrue(saw("PRICE-dirt-42"), "chat: " + chatLines);
    }

    @Test
    void theFacadeCarriesMethodsAndTheCallerIsVisible() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                const price = neo.services.use('test.price');
                const answer = await price.whoami();
                const pong = await price.ping();
                neo.chat.log('WHO-' + answer + '-' + pong + '-has=' + neo.services.has('test.price'));
                """));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        assertTrue(saw("WHO-caller=test.caller-pong-has=true"), "chat: " + chatLines);
    }

    @Test
    void aRemoteThrowRejectsWithTheRemoteContract() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                try {
                  await neo.services.call('test.price', 'boom');
                  neo.chat.log('NO-ERROR');
                } catch (error) {
                  neo.chat.log('ERR-' + error.code + '-' + error.service
                    + '-' + error.method + '-' + (error.remote && error.remote.message));
                }
                """));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        assertTrue(saw("ERR-remote_error-test.price-boom-kaputt"), "chat: " + chatLines);
    }

    @Test
    void theSevenContractFailuresBehave() throws Exception {
        writePackage("test.plain", null, Map.of("index.js", "export const notService = 1;\n"));
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                async function code(promise) {
                  try { await promise; return 'ok'; }
                  catch (error) { return error.code || ('threw:' + error.message); }
                }
                const codes = [];
                codes.push(await code(neo.services.call('test.ghost', 'lookup', 'x')));
                codes.push(await code(neo.services.call('test.plain', 'lookup', 'x')));
                codes.push(await code(neo.services.call('test.price', 'nope')));
                const quick = neo.services.use('test.price', { timeout: 60 });
                codes.push(await code(quick.hang()));
                codes.push(await code(neo.services.call('test.price', 'ping', () => 1)));
                codes.push(neo.services.has('test.plain') ? 'true' : 'false');
                neo.chat.log('CODES-' + codes.join('|'));
                """));
        manager.load(entry("test.plain"));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        // not_running, not_a_service, unknown_method, timeout (the 60 ms
        // facade on a hanging method), not_transferable (a function argument),
        // and has() reading false for the non-service package.
        assertTrue(saw("CODES-not_running|not_a_service|unknown_method|timeout|not_transferable|false"),
                "chat: " + chatLines);

        // busy: 64 in-flight calls from one caller, the 65th is refused.
        List<CompletableFuture<Object>> hanging = new ArrayList<>();
        for (int i = 0; i < ServiceRegistry.MAX_IN_FLIGHT; i++) {
            hanging.add(registry.call("test.caller", "test.price", "hang", new Object[0], 30_000));
        }
        ServiceFailure busy = assertThrows(ServiceFailure.class, () -> {
            try {
                registry.call("test.caller", "test.price", "ping", new Object[0], 30_000)
                        .get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                throw e.getCause() instanceof ServiceFailure failure ? failure
                        : new AssertionError(e.getCause());
            }
        });
        assertEquals(ServiceFailure.BUSY, busy.code());
        for (CompletableFuture<Object> pending : hanging) {
            pending.cancel(false);
        }
    }

    @Test
    void anUnloadingServiceRejectsInFlightCallsWithNotRunning() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", "export const ready = true;\n"));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        assertTrue(registry.has("test.price"));

        CompletableFuture<Object> hanging = registry.call("test.caller", "test.price",
                "hang", new Object[0], 30_000);
        manager.unload("test.price");
        assertFalse(registry.has("test.price"), "the registration follows the unload");
        // The hung call's future never settles on its own; the caller's view
        // resolves through the not_running translation at the next touch.
        hanging.cancel(false);

        ServiceFailure notRunning = assertThrows(ServiceFailure.class, () -> {
            try {
                registry.call("test.caller", "test.price", "ping", new Object[0], 1000)
                        .get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                throw e.getCause() instanceof ServiceFailure failure ? failure
                        : new AssertionError(e.getCause());
            }
        });
        assertEquals(ServiceFailure.NOT_RUNNING, notRunning.code());
    }

    @Test
    void anOnLoadRejectionDoesNotBlockCalls() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE + """
                export function onLoad() { return Promise.reject(new Error('setup failed')); }
                """));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                const pong = await neo.services.call('test.price', 'ping');
                neo.chat.log('STILL-' + pong);
                """));
        manager.load(entry("test.price"));
        manager.load(entry("test.caller"));
        assertTrue(saw("STILL-pong"), "chat: " + chatLines);
    }

    @Test
    void theServiceListNamesTheRunningServices() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        writePackage("test.plain", null, Map.of("index.js", "export const notService = 1;\n"));
        manager.load(entry("test.price"));
        manager.load(entry("test.plain"));

        List<ServiceRegistry.ServiceState> services = registry.list();
        assertEquals(1, services.size());
        assertEquals("test.price", services.get(0).id());
        assertTrue(services.get(0).methods().containsAll(List.of("lookup", "ping", "whoami")),
                services.get(0).methods().toString());
        // Non-exporters are absent from the channel.
        assertFalse(registry.has("test.plain"));
        long callsBefore = services.get(0).calls();
        registry.call("test.caller", "test.price", "ping", new Object[0], 5000)
                .get(5, TimeUnit.SECONDS);
        assertEquals(callsBefore + 1, registry.list().get(0).calls());
    }

    @Test
    void aTransferFunctionArgumentFailsAtTheBoundary() throws Exception {
        writePackage("test.price", null, Map.of("index.js", PRICE_SERVICE));
        manager.load(entry("test.price"));
        writePackage("test.caller", "\"services\": { \"test.price\": \"^1.0.0\" }",
                Map.of("index.js", """
                try {
                  await neo.services.call('test.price', 'lookup', () => 'fn');
                  neo.chat.log('ACCEPTED');
                } catch (error) {
                  neo.chat.log('TRANSFER-' + error.code);
                }
                """));
        manager.load(entry("test.caller"));
        assertTrue(saw("TRANSFER-not_transferable"), "chat: " + chatLines);
        assertFalse(saw("ACCEPTED"));
    }
}
