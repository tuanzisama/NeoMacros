package ink.tuanzi.neomacros.fabric.web;

import ink.tuanzi.neomacros.core.console.ScriptConsole;
import ink.tuanzi.neomacros.core.console.ScriptConsoleEvent;
import ink.tuanzi.neomacros.core.net.NetTrace;
import ink.tuanzi.neomacros.core.net.NetTraceEvent;
import ink.tuanzi.neomacros.fabric.web.auth.DeviceRecord;
import ink.tuanzi.neomacros.fabric.web.auth.DeviceRegistry;
import ink.tuanzi.neomacros.fabric.web.auth.Nm1Verifier;
import ink.tuanzi.neomacros.fabric.web.auth.NonceStore;
import ink.tuanzi.neomacros.fabric.web.console.ConsoleRing;
import ink.tuanzi.neomacros.fabric.web.http.AuthFilter;
import ink.tuanzi.neomacros.fabric.web.http.CorsPolicy;
import ink.tuanzi.neomacros.fabric.web.http.WebServer;
import ink.tuanzi.neomacros.fabric.web.json.Jsons;
import ink.tuanzi.neomacros.fabric.web.log.LogRing;
import ink.tuanzi.neomacros.fabric.web.log.LogTap;
import ink.tuanzi.neomacros.fabric.web.net.NetRing;
import ink.tuanzi.neomacros.fabric.web.openapi.DocsRoutes;
import ink.tuanzi.neomacros.fabric.web.openapi.OpenApiGenerator;
import ink.tuanzi.neomacros.fabric.web.pair.PairingRequests;
import ink.tuanzi.neomacros.fabric.web.pair.PairingService;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import ink.tuanzi.neomacros.fabric.web.sse.SseHub;
import ink.tuanzi.neomacros.fabric.web.v1.ApiV1;
import ink.tuanzi.neomacros.fabric.web.v1.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.BindException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The web panel service: owns the HTTP server, the authentication
 * chain, the pairing flow, the device registry handle, and the log ring,
 * and maps the {@code core.web} settings onto them per start. Starting is
 * explicit (command, editor deep link, or autoStart); stopping broadcasts
 * the SSE goodbye before the listener closes. The fabric layer feeds it the
 * game-state backend and surfaces pairing prompts in chat.
 */
public final class WebService {

    /** The status line the commands render. */
    public record Status(boolean running, int port, String listen, long uptimeMs,
                         int deviceCount) {
    }

    private static final Logger LOG = LoggerFactory.getLogger("neomacros.web");

    private final PanelBackend backend;
    private final GameRunner game;
    private final DeviceRegistry devices;
    private final PairingService pairing;
    private final PairingRequests pairingRequests;
    private final Supplier<String> listenScope;
    private final IntSupplier configuredPort;
    private final Supplier<String> panelUrl;
    private final Supplier<java.util.List<String>> extraOrigins;
    private final PanelEvents events;
    private final ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter;
    private final ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplace;
    private volatile Consumer<PairingRequests.Request> pairRequestListener;
    private LogRing logs;
    private LogTap logTap;
    private ConsoleRing console;
    private Consumer<ScriptConsoleEvent> consoleDispatcher;
    private NetRing net;
    private Consumer<NetTraceEvent> netDispatcher;
    private ink.tuanzi.neomacros.fabric.web.memory.MemoryRing memory;
    private volatile SseHub sse;
    private volatile WebServer server;

    /**
     * Creates the service. The pairing store, request table, and device
     * registry are process-lifetime collaborators handed in by the fabric
     * layer (the stores' files survive service stop/start); the setting
     * suppliers are read per start so config changes apply without
     * recreating the service; the events module carries broadcasts from
     * game-side surfaces to the per-start hub.
     */
    public WebService(PanelBackend backend, GameRunner game, DeviceRegistry devices,
                      PairingService pairing, PairingRequests pairingRequests,
                      Supplier<String> listenScope, IntSupplier configuredPort,
                      Supplier<String> panelUrl,
                      Supplier<java.util.List<String>> extraOrigins, PanelEvents events,
                      ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter) {
        this(backend, game, devices, pairing, pairingRequests, listenScope, configuredPort,
                panelUrl, extraOrigins, events, memoryCenter, null);
    }

    public WebService(PanelBackend backend, GameRunner game, DeviceRegistry devices,
                      PairingService pairing, PairingRequests pairingRequests,
                      Supplier<String> listenScope, IntSupplier configuredPort,
                      Supplier<String> panelUrl,
                      Supplier<java.util.List<String>> extraOrigins, PanelEvents events,
                      ink.tuanzi.neomacros.fabric.web.memory.MemoryCenter memoryCenter,
                      ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplace) {
        this.backend = backend;
        this.game = game;
        this.devices = devices;
        this.pairing = pairing;
        this.pairingRequests = pairingRequests;
        this.listenScope = listenScope;
        this.configuredPort = configuredPort;
        this.memoryCenter = memoryCenter;
        this.marketplace = marketplace;
        this.panelUrl = panelUrl;
        this.extraOrigins = extraOrigins;
        this.events = events;
    }

    /** Whether the HTTP listener is up. */
    public boolean running() {
        WebServer current = server;
        return current != null && current.running();
    }

    /** The bound port, or 0 when stopped. */
    public int port() {
        WebServer current = server;
        return current == null ? 0 : current.port();
    }

    /**
     * Starts the service with the current settings. Returns the bound port.
     *
     * @throws BindException when the configured port is taken
     * @throws IllegalStateException when already running
     */
    public synchronized int start() throws IOException {
        if (running()) {
            throw new IllegalStateException("the web service is already running");
        }
        String scope = listenScope.get();
        LogRing ring = new LogRing(1000);
        ConsoleRing consoleRing = new ConsoleRing(1000);
        NetRing netRing = new NetRing(500);
        var memoryRing = new ink.tuanzi.neomacros.fabric.web.memory.MemoryRing(1800);
        SseHub hub = new SseHub(System::currentTimeMillis);
        Nm1Verifier verifier = new Nm1Verifier(devices,
                new NonceStore(2 * Nm1Verifier.WINDOW_MILLIS), System::currentTimeMillis);
        AuthFilter auth = new AuthFilter(verifier);
        var origins = new ArrayList<String>();
        origins.add(panelUrl.get());
        origins.addAll(extraOrigins.get());
        CorsPolicy cors = new CorsPolicy(origins);
        ApiV1 controller = new ApiV1(backend, game, pairing, pairingRequests,
                cors::allowsOrigin, request -> {
                    Consumer<PairingRequests.Request> listener = pairRequestListener;
                    if (listener != null) {
                        listener.accept(request);
                    }
                }, devices, hub, ring,
                consoleRing, netRing, memoryRing);
        var marketplaceController = new ink.tuanzi.neomacros.fabric.web.v1.MarketplaceApiV1(marketplace);
        // The OpenAPI contract is built lazily on first /api-docs request over
        // the server's scanned routes and bound port, keeping service startup
        // free of reflection schema generation.
        var document = new java.util.concurrent.atomic.AtomicReference<
                com.google.gson.JsonElement>();
        var httpRef = new java.util.concurrent.atomic.AtomicReference<WebServer>();
        DocsRoutes docs = new DocsRoutes(() -> {
            com.google.gson.JsonElement cached = document.get();
            if (cached != null) {
                return cached;
            }
            WebServer current = httpRef.get();
            if (current == null) {
                return null;
            }
            var meta = backend.meta();
            com.google.gson.JsonElement built = new OpenApiGenerator(current.routes(),
                    "NeoMacros Web Panel API", meta.modVersion(), meta.gameVersion(),
                    current.port()).generate();
            return document.compareAndSet(null, built) ? built : document.get();
        });
        WebServer http = new WebServer(controller, hub, auth, cors,
                controller, marketplaceController, docs);
        httpRef.set(http);
        int bound = http.start(scope, configuredPort.getAsInt());
        this.logs = ring;
        this.console = consoleRing;
        this.net = netRing;
        this.memory = memoryRing;
        this.sse = hub;
        this.server = http;
        events.attach(hub);
        // Memory feed: sampler ticks land in the ring (replay) and the SSE
        // memory:sample event (live tail). Sampling gates itself on hub
        // sessions (auto mode), so an idle panel costs nothing.
        if (memoryCenter != null) {
            memoryCenter.start(memoryRing::append, () -> !hub.sessions().isEmpty());
            memoryRing.addListener(entry -> events.broadcast("memory:sample",
                    Jsons.stringify(entry)));
        }
        ring.addListener(entry -> events.broadcast("log",
                Jsons.stringify(new LogEntry(
                        entry.seq(), entry.ts(), entry.level(), entry.logger(),
                        entry.line()))));
        this.logTap = LogTap.install("neomacros", ring);
        // Script console feed: core events land in the ring (replay) and the
        // SSE console event (live tail). The dispatcher is removed on stop;
        // the always-on log4j mirror is separate and stays installed.
        this.consoleDispatcher = consoleRing::append;
        ScriptConsole.installDispatcher(this.consoleDispatcher);
        consoleRing.addListener(entry -> events.broadcast("console", Jsons.stringify(entry)));
        // Network feed: settled neo.net requests land in the ring (replay) and
        // the SSE network event (live tail). The dispatcher is removed on stop.
        this.netDispatcher = netRing::append;
        NetTrace.installDispatcher(this.netDispatcher);
        netRing.addListener(entry -> events.broadcast("network", Jsons.stringify(entry)));
        ring.append(System.currentTimeMillis(), "INFO", "neomacros.web", "web panel listening on "
                + scope + " port " + bound);
        LOG.info("web panel listening on {} port {} (apifox import: "
                        + "http://127.0.0.1:{}/api-docs/openapi.json)",
                scope, bound, bound);
        return bound;
    }

    /** Stops the service: goodbye event, brief drain when clients are connected, then close. */
    public synchronized void stop() {
        WebServer currentServer = server;
        if (currentServer == null) {
            return;
        }
        SseHub currentSse = sse;
        if (currentSse != null) {
            if (currentSse.connectionCount() > 0) {
                currentSse.broadcast("server:shutdown", "");
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            currentSse.closeAll();
        }
        currentServer.stop();
        events.detach();
        if (logTap != null) {
            logTap.remove();
            logTap = null;
        }
        if (consoleDispatcher != null) {
            ScriptConsole.removeDispatcher(consoleDispatcher);
            consoleDispatcher = null;
        }
        if (netDispatcher != null) {
            NetTrace.removeDispatcher(netDispatcher);
            netDispatcher = null;
        }
        if (memoryCenter != null) {
            memoryCenter.close();
        }
        server = null;
        sse = null;
        logs = null;
        console = null;
        net = null;
        memory = null;
        LOG.info("web panel stopped");
    }

    /**
     * Mints a fresh pairing token for a deep link. Callers ensure the
     * service is running first (the token belongs to a listener the
     * browser can reach); the store itself lives across stop/start.
     */
    public String newPairingToken() {
        return pairing.newToken();
    }

    /** Registers the game-side listener rendered for each new request. */
    public void onPairRequest(Consumer<PairingRequests.Request> listener) {
        this.pairRequestListener = listener;
    }

    /**
     * Approves one pending pairing request: registers the device and
     * freezes its client id. Returns the new device id, or {@code null}
     * when the request is unknown, expired, or already decided.
     */
    public String approvePairRequest(String id) {
        PairingRequests.Request request = pairingRequests.get(id);
        if (request == null
                || pairingRequests.outcomeOf(id) != PairingRequests.Outcome.PENDING) {
            return null;
        }
        DeviceRecord device = devices.register(
                request.label(), request.algo(), request.pubJwk());
        pairingRequests.approve(id, device.id());
        return device.id();
    }

    /**
     * Approves one pending request and remembers the machine: later
     * loopback browsers pair without asking again. Returns the new device
     * id, or {@code null} when the request is not decidable.
     */
    public String trustPairRequest(String id) {
        String deviceId = approvePairRequest(id);
        if (deviceId != null) {
            pairing.setTrustLoopback(true);
        }
        return deviceId;
    }

    /** Denies one pending pairing request; false when not decidable. */
    public boolean denyPairRequest(String id) {
        return pairingRequests.deny(id);
    }

    /** The live pending pairing requests (tab completion and prompts). */
    public List<PairingRequests.Request> pendingPairRequests() {
        return pairingRequests.pending();
    }

    /** Whether tokenless pairing from loopback browsers is auto-approved. */
    public boolean trustLoopback() {
        return pairing.trustLoopback();
    }

    /** Toggles tokenless loopback trust (persisted immediately). */
    public void setTrustLoopback(boolean value) {
        pairing.setTrustLoopback(value);
    }

    /** The live editor sessions (empty while the service is stopped). */
    public List<SseHub.SessionInfo> sessions() {
        SseHub current = sse;
        return current == null ? List.of() : current.sessions();
    }

    /** Closes one live editor session; false for an unknown id. */
    public boolean disconnectSession(String id) {
        SseHub current = sse;
        return current != null && current.disconnect(id);
    }

    /** All paired devices (the command listing). */
    public List<DeviceRecord> devices() {
        return devices.all();
    }

    /**
     * Revokes one device, invalidates any active pairing token, notifies its
     * live SSE sessions with {@code device:revoked}, and closes them; returns
     * false when unknown.
     */
    public boolean revokeDevice(String id) {
        boolean removed = devices.revoke(id);
        if (removed) {
            pairing.revokeToken();
            SseHub current = sse;
            if (current != null) {
                current.disconnectByDevice(id, "device:revoked",
                        Jsons.stringify(java.util.Map.of("deviceId", id, "reason", "revoked")));
            }
        }
        return removed;
    }

    /** Saves the device table (game quit flush for the last-seen updates). */
    public void saveDevices() {
        devices.save();
    }

    /** The current status for the command surface. */
    public Status status() {
        WebServer current = server;
        return new Status(current != null && current.running(),
                current == null ? 0 : current.port(), listenScope.get(),
                current == null ? 0 : current.uptimeMs(), devices.all().size());
    }

    /** The log ring (the SSE log feed for tests and diagnostics). */
    LogRing logs() {
        return logs;
    }

    /** The script console ring (the SSE console feed for tests). */
    ConsoleRing console() {
        return console;
    }

    /** The network ring (the SSE network feed for tests). */
    NetRing net() {
        return net;
    }

    /** The SSE hub (tests broadcast panels events through it). */
    SseHub sse() {
        return sse;
    }

    private void logLine(String line) {
        if (logs != null) {
            logs.append(System.currentTimeMillis(), "INFO", "neomacros.web", line);
        }
        LOG.info(line);
    }
}
