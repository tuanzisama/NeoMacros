package ink.tuanzi.neomacros.fabric;

import ink.tuanzi.neomacros.adapter.FabricLifecyclePort;
import ink.tuanzi.neomacros.fabric.web.WebService;
import ink.tuanzi.neomacros.fabric.web.auth.DeviceRecord;
import ink.tuanzi.neomacros.fabric.web.pair.PairingRequests;
import ink.tuanzi.neomacros.fabric.web.sse.SseHub;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.dialog.DialogConnectionAccess;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.gui.screens.dialog.DialogScreens;
import net.minecraft.core.Holder;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.ServerLinks;
import net.minecraft.server.dialog.ActionButton;
import net.minecraft.server.dialog.CommonButtonData;
import net.minecraft.server.dialog.CommonDialogData;
import net.minecraft.server.dialog.ConfirmationDialog;
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.NoticeDialog;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.DialogBody;
import net.minecraft.server.dialog.body.PlainMessage;

import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native {@link DialogScreen} workflow for creating and managing the NeoMacros
 * web panel pairing link from the title and pause menus. Starts the embedded
 * web service off the game thread when needed, reports instant actions via
 * system toasts, exposes paired/online devices with trust revocation, and
 * confirms service shutdown before disconnecting live editors.
 */
final class PanelLinkDialog {

    private static final int BODY_WIDTH = 300;
    private static final int ACTION_BUTTON_WIDTH = 140;
    private static final int WIDE_BUTTON_WIDTH = 200;
    private static final int DEVICE_BUTTON_WIDTH = 260;

    private static final String CMD_OPEN = "neomacros_panel_open";
    private static final String CMD_COPY = "neomacros_panel_copy";
    private static final String CMD_REFRESH = "neomacros_panel_refresh";
    private static final String CMD_DEVICES = "neomacros_panel_devices";
    private static final String CMD_DEVICES_REFRESH = "neomacros_panel_devices_refresh";
    private static final String CMD_UNTRUST_LOOPBACK = "neomacros_panel_untrust_loopback";
    private static final String CMD_REVOKE_PREFIX = "neomacros_panel_revoke:";
    private static final String CMD_PAIR_APPROVE_PREFIX = "neomacros_panel_pair_approve:";
    private static final String CMD_PAIR_TRUST_PREFIX = "neomacros_panel_pair_trust:";
    private static final String CMD_PAIR_DENY_PREFIX = "neomacros_panel_pair_deny:";
    private static final String CMD_STOP_PROMPT = "neomacros_panel_stop_prompt";
    private static final String CMD_STOP_CONFIRM = "neomacros_panel_stop_confirm";
    private static final String CMD_START = "neomacros_panel_start";
    private static final String CMD_RETURN_MAIN = "neomacros_panel_return_main";
    private static final String CMD_BACK = "neomacros_panel_back";

    private static final AtomicLong GENERATION = new AtomicLong();
    private static volatile Session activeSession;

    private PanelLinkDialog() {
    }

    /**
     * Opens the panel link dialog above {@code previousScreen}, automatically
     * starting the web service if it is stopped and minting a fresh pairing
     * link on the service worker.
     */
    static void open(Screen previousScreen) {
        Session session = new Session(previousScreen);
        activeSession = session;
        session.startAndMintLink(false);
    }

    /**
     * Refreshes the open panel dialog in place when a tokenless pairing request
     * arrives while the user is viewing it. Must be called on the client main
     * thread. Returns {@code true} if the panel dialog handled the prompt.
     */
    static boolean refreshForIncomingPairRequest(PairingRequests.Request request) {
        Session session = activeSession;
        if (session == null) {
            return false;
        }
        return session.onIncomingPairRequest(request);
    }

    /** Holds per-invocation dialog state so async callbacks stay scoped to one open flow. */
    private static final class Session {

        private enum View {
            LOADING,
            READY,
            DEVICES,
            STOP_CONFIRM,
            STOPPED,
            ERROR
        }

        private final Screen previousScreen;
        private volatile long activeGen;
        private volatile Screen currentDialogScreen;
        private volatile Screen mainDialogScreen;
        private volatile View currentView = View.LOADING;
        private volatile String link;
        private volatile String host;
        private volatile int port;
        private volatile boolean stoppedView;

        Session(Screen previousScreen) {
            this.previousScreen = previousScreen;
        }

        /** Shows the loading dialog and starts/mints the link on the service worker. */
        void startAndMintLink(boolean showRefreshedToast) {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            this.stoppedView = false;
            showScreen(buildLoadingDialog(), previousScreen, View.LOADING);

            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web == null) {
                    finishOnMain(gen, () -> showScreen(buildErrorDialog(
                            Component.translatable("neomacros.cmd.web.start_failed",
                                    "Web service is not initialized")
                                    .withStyle(ChatFormatting.RED)), previousScreen, View.ERROR));
                    return;
                }
                try {
                    if (!web.running()) {
                        web.start();
                    }
                    String mintedLink = NeoMacrosFabric.buildEditorLink();
                    String boundHost = NeoMacrosFabric.deepLinkHost();
                    int boundPort = web.port();
                    finishOnMain(gen, () -> {
                        this.link = mintedLink;
                        this.host = boundHost;
                        this.port = boundPort;
                        this.stoppedView = false;
                        showMainScreen(buildReadyDialog(), View.READY);
                        if (showRefreshedToast) {
                            showToast(Component.translatable("neomacros.ui.panel_dialog.feedback.refreshed"));
                        }
                    });
                } catch (BindException e) {
                    finishOnMain(gen, () -> showScreen(buildErrorDialog(
                            Component.translatable("neomacros.cmd.web.bind_failed")
                                    .withStyle(ChatFormatting.RED)), previousScreen, View.ERROR));
                } catch (IOException | RuntimeException e) {
                    String detail = e.getMessage() != null && !e.getMessage().isBlank()
                            ? e.getMessage() : e.getClass().getSimpleName();
                    finishOnMain(gen, () -> showScreen(buildErrorDialog(
                            Component.translatable("neomacros.cmd.web.start_failed", detail)
                                    .withStyle(ChatFormatting.RED)), previousScreen, View.ERROR));
                }
            });
        }

        /** Mints a fresh pairing link without restarting an already running service. */
        private void refreshLink() {
            startAndMintLink(true);
        }

        /** Opens the stop confirmation dialog showing the live Web Editor count. */
        private void promptStopService() {
            WebService web = NeoMacrosFabric.webService();
            int sessionCount = web == null ? 0 : web.sessions().size();
            showSubScreen(buildStopConfirmDialog(sessionCount), View.STOP_CONFIRM);
        }

        /** Stops the web service on the service worker and switches to the stopped dialog. */
        private void confirmStopService() {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web != null && web.running()) {
                    web.stop();
                }
                finishOnMain(gen, () -> {
                    this.link = null;
                    this.stoppedView = true;
                    showMainScreen(buildStoppedDialog(), View.STOPPED);
                    showToast(Component.translatable("neomacros.ui.panel_dialog.feedback.stopped"));
                });
            });
        }

        /** Opens (or refreshes) the paired devices list dialog. */
        private void openDevicesDialog() {
            showSubScreen(buildDevicesDialog(), View.DEVICES);
        }

        /**
         * Called on the main thread when a new tokenless pairing request arrives:
         * if this panel dialog session is currently visible, shows a toast and
         * refreshes the active view in place.
         */
        private boolean onIncomingPairRequest(PairingRequests.Request request) {
            Screen current = FabricLifecyclePort.currentScreen();
            if (current == null) {
                return false;
            }
            View visibleView;
            if (current == this.currentDialogScreen) {
                visibleView = this.currentView;
            } else if (current == this.mainDialogScreen) {
                // Pressing ESC on a sub-screen returns to mainDialogScreen via
                // vanilla DialogScreen.onClose(); synchronize our tracked state.
                visibleView = this.stoppedView ? View.STOPPED : View.READY;
                this.currentDialogScreen = this.mainDialogScreen;
                this.currentView = visibleView;
            } else {
                return false;
            }
            showToast(Component.translatable(
                    "neomacros.ui.pair_dialog.toast",
                    PairRequestDialog.displayLabel(request),
                    PairRequestDialog.formatSource(request.source())));
            switch (visibleView) {
                case DEVICES -> showSubScreen(buildDevicesDialog(), View.DEVICES);
                case READY -> showMainScreen(buildReadyDialog(), View.READY);
                case STOPPED -> showMainScreen(buildStoppedDialog(), View.STOPPED);
                default -> {
                }
            }
            return true;
        }

        /** Approves (optionally trusting loopback) one pending pairing request off the main thread. */
        private void approvePairRequest(String requestId, boolean trustLoopback) {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web == null) {
                    return;
                }
                String label = web.pendingPairRequests().stream()
                        .filter(r -> r.id().equals(requestId))
                        .map(PairRequestDialog::displayLabel)
                        .findFirst()
                        .orElse(requestId);
                String deviceId = trustLoopback
                        ? web.trustPairRequest(requestId)
                        : web.approvePairRequest(requestId);
                finishOnMain(gen, () -> {
                    if (deviceId != null) {
                        showToast(Component.translatable(
                                trustLoopback
                                        ? "neomacros.ui.pair_dialog.feedback.trusted"
                                        : "neomacros.ui.pair_dialog.feedback.approved",
                                label, deviceId));
                    } else {
                        showToast(Component.translatable("neomacros.ui.pair_dialog.feedback.expired"));
                    }
                    showSubScreen(buildDevicesDialog(), View.DEVICES);
                });
            });
        }

        /** Denies one pending pairing request off the main thread and refreshes the devices list. */
        private void denyPairRequest(String requestId) {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web == null) {
                    return;
                }
                String label = web.pendingPairRequests().stream()
                        .filter(r -> r.id().equals(requestId))
                        .map(PairRequestDialog::displayLabel)
                        .findFirst()
                        .orElse(requestId);
                boolean denied = web.denyPairRequest(requestId);
                finishOnMain(gen, () -> {
                    if (denied) {
                        showToast(Component.translatable(
                                "neomacros.ui.pair_dialog.feedback.denied", label));
                    } else {
                        showToast(Component.translatable("neomacros.ui.pair_dialog.feedback.expired"));
                    }
                    showSubScreen(buildDevicesDialog(), View.DEVICES);
                });
            });
        }

        /** Revokes one paired device off the main thread and refreshes the devices list. */
        private void revokeDevice(String deviceId) {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web == null) {
                    return;
                }
                String label = web.devices().stream()
                        .filter(d -> d.id().equals(deviceId))
                        .map(Session::displayLabel)
                        .findFirst()
                        .orElse(deviceId);
                boolean revoked = web.revokeDevice(deviceId);
                finishOnMain(gen, () -> {
                    if (revoked) {
                        // Revoking a device also revokes the active pairing token,
                        // so drop any cached link/main screen holding the dead token.
                        this.link = null;
                        this.mainDialogScreen = null;
                        showToast(Component.translatable(
                                "neomacros.ui.panel_dialog.feedback.revoked", label));
                    }
                    showSubScreen(buildDevicesDialog(), View.DEVICES);
                });
            });
        }

        /** Disables automatic loopback trust off the main thread and refreshes the devices list. */
        private void untrustLoopback() {
            long gen = GENERATION.incrementAndGet();
            this.activeGen = gen;
            ServiceWorker.execute(() -> {
                WebService web = NeoMacrosFabric.webService();
                if (web == null) {
                    return;
                }
                web.setTrustLoopback(false);
                finishOnMain(gen, () -> {
                    showToast(Component.translatable("neomacros.ui.panel_dialog.feedback.untrusted"));
                    showSubScreen(buildDevicesDialog(), View.DEVICES);
                });
            });
        }

        /** Returns from a sub-dialog back to the main ready/stopped panel dialog. */
        private void returnToMainView() {
            if (stoppedView) {
                showMainScreen(buildStoppedDialog(), View.STOPPED);
            } else if (link == null) {
                startAndMintLink(false);
            } else {
                showMainScreen(buildReadyDialog(), View.READY);
            }
        }

        /** Dispatches button actions emitted by our custom dialog connection access. */
        private void handleAction(String command) {
            if (command.startsWith(CMD_REVOKE_PREFIX)) {
                revokeDevice(command.substring(CMD_REVOKE_PREFIX.length()));
                return;
            }
            if (command.startsWith(CMD_PAIR_APPROVE_PREFIX)) {
                approvePairRequest(command.substring(CMD_PAIR_APPROVE_PREFIX.length()), false);
                return;
            }
            if (command.startsWith(CMD_PAIR_TRUST_PREFIX)) {
                approvePairRequest(command.substring(CMD_PAIR_TRUST_PREFIX.length()), true);
                return;
            }
            if (command.startsWith(CMD_PAIR_DENY_PREFIX)) {
                denyPairRequest(command.substring(CMD_PAIR_DENY_PREFIX.length()));
                return;
            }
            switch (command) {
                case CMD_OPEN -> openCurrentLinkInBrowser();
                case CMD_COPY -> copyCurrentLink();
                case CMD_REFRESH -> refreshLink();
                case CMD_DEVICES, CMD_DEVICES_REFRESH -> openDevicesDialog();
                case CMD_UNTRUST_LOOPBACK -> untrustLoopback();
                case CMD_STOP_PROMPT -> promptStopService();
                case CMD_STOP_CONFIRM -> confirmStopService();
                case CMD_START -> startAndMintLink(false);
                case CMD_RETURN_MAIN -> returnToMainView();
                case CMD_BACK -> closeToPrevious();
                default -> {
                }
            }
        }

        private void openCurrentLinkInBrowser() {
            String target = this.link;
            if (target == null || target.isBlank()) {
                return;
            }
            try {
                openUriInBrowser(URI.create(target));
                showToast(Component.translatable("neomacros.ui.panel_dialog.feedback.opened"));
            } catch (RuntimeException e) {
                String detail = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage() : e.getClass().getSimpleName();
                showToast(Component.translatable(
                        "neomacros.ui.panel_dialog.feedback.open_failed", detail));
            }
        }

        private void copyCurrentLink() {
            String target = this.link;
            if (target == null || target.isBlank()) {
                return;
            }
            Minecraft.getInstance().keyboardHandler.setClipboard(target);
            showToast(Component.translatable("neomacros.ui.panel_dialog.feedback.copied"));
        }

        private void closeToPrevious() {
            this.activeGen = GENERATION.incrementAndGet();
            this.currentDialogScreen = null;
            this.mainDialogScreen = null;
            if (activeSession == this) {
                activeSession = null;
            }
            Minecraft.getInstance().gui.setScreen(previousScreen);
        }

        /**
         * Marshals an async completion back to the client thread, dropping the
         * transition if the user already dismissed or superseded this dialog.
         */
        private void finishOnMain(long expectedGen, Runnable transition) {
            Minecraft.getInstance().execute(() -> {
                if (this.activeGen != expectedGen) {
                    return;
                }
                if (FabricLifecyclePort.currentScreen() != this.currentDialogScreen) {
                    return;
                }
                transition.run();
            });
        }

        private void showMainScreen(Dialog dialog, View view) {
            DialogScreen<Dialog> screen = DialogScreens.createFromData(
                    dialog, previousScreen, connectionAccess());
            this.mainDialogScreen = screen;
            this.currentDialogScreen = screen;
            this.currentView = view;
            Minecraft.getInstance().gui.setScreen(screen);
        }

        private void showSubScreen(Dialog dialog, View view) {
            Screen parent = mainDialogScreen != null ? mainDialogScreen : previousScreen;
            showScreen(dialog, parent, view);
        }

        private void showScreen(Dialog dialog, Screen parentOnEsc, View view) {
            DialogScreen<Dialog> screen = DialogScreens.createFromData(
                    dialog, parentOnEsc, connectionAccess());
            this.currentDialogScreen = screen;
            this.currentView = view;
            Minecraft.getInstance().gui.setScreen(screen);
        }

        private DialogConnectionAccess connectionAccess() {
            return new DialogConnectionAccess() {
                @Override
                public void runCommand(String command, Screen screen) {
                    handleAction(command);
                }

                @Override
                public void disconnect(Component reason) {
                }

                @Override
                public void openDialog(Holder<Dialog> dialog, Screen screen) {
                }

                @Override
                public void sendCustomAction(Identifier id, Optional<Tag> payload) {
                }

                @Override
                public ServerLinks serverLinks() {
                    return ServerLinks.EMPTY;
                }
            };
        }

        private Dialog buildLoadingDialog() {
            List<DialogBody> body = List.of(
                    plain(Component.translatable("neomacros.ui.panel_dialog.starting")));
            CommonDialogData common = new CommonDialogData(
                    title(), Optional.empty(), true, true, DialogAction.CLOSE, body, List.of());
            ActionButton back = new ActionButton(
                    new CommonButtonData(
                            Component.translatable("neomacros.ui.panel_dialog.back"),
                            WIDE_BUTTON_WIDTH),
                    Optional.empty());
            return new NoticeDialog(common, back);
        }

        private Dialog buildReadyDialog() {
            WebService web = NeoMacrosFabric.webService();
            int onlineSessions = web == null ? 0 : web.sessions().size();
            int deviceCount = web == null ? 0 : web.devices().size();
            int pendingCount = web == null ? 0 : web.pendingPairRequests().size();

            List<DialogBody> body = new ArrayList<>();
            body.add(plain(Component.translatable(
                    "neomacros.ui.panel_dialog.running", host, String.valueOf(port))
                    .withStyle(ChatFormatting.GREEN)));
            body.add(plain(Component.translatable(
                    "neomacros.ui.panel_dialog.summary",
                    String.valueOf(onlineSessions), String.valueOf(deviceCount))
                    .withStyle(onlineSessions > 0 ? ChatFormatting.YELLOW : ChatFormatting.GRAY)));
            if (pendingCount > 0) {
                body.add(plain(Component.translatable(
                        "neomacros.ui.panel_dialog.pending_notice", String.valueOf(pendingCount))
                        .withStyle(ChatFormatting.GOLD)));
            }
            body.add(plain(Component.literal(link).withStyle(ChatFormatting.AQUA)));
            body.add(plain(Component.translatable("neomacros.ui.panel_dialog.hint")
                    .withStyle(ChatFormatting.GRAY)));

            CommonDialogData common = new CommonDialogData(
                    title(), Optional.empty(), true, true, DialogAction.NONE, body, List.of());
            Component devicesLabel = pendingCount > 0
                    ? Component.translatable("neomacros.ui.panel_dialog.devices_button_pending",
                            String.valueOf(deviceCount), String.valueOf(pendingCount))
                            .withStyle(ChatFormatting.YELLOW)
                    : Component.translatable(
                            "neomacros.ui.panel_dialog.devices_button", String.valueOf(deviceCount));
            List<ActionButton> actions = List.of(
                    actionButton("neomacros.ui.panel_dialog.open", CMD_OPEN, ACTION_BUTTON_WIDTH),
                    actionButton("neomacros.ui.panel_dialog.copy", CMD_COPY, ACTION_BUTTON_WIDTH),
                    actionButton("neomacros.ui.panel_dialog.refresh", CMD_REFRESH, ACTION_BUTTON_WIDTH),
                    actionButton(devicesLabel, Optional.empty(), CMD_DEVICES, ACTION_BUTTON_WIDTH),
                    actionButton(
                            Component.translatable("neomacros.ui.panel_dialog.stop")
                                    .withStyle(ChatFormatting.RED),
                            Optional.empty(), CMD_STOP_PROMPT, WIDE_BUTTON_WIDTH));
            return new MultiActionDialog(common, actions, Optional.of(backActionButton()), 2);
        }

        private Dialog buildDevicesDialog() {
            WebService web = NeoMacrosFabric.webService();
            List<DeviceRecord> devices = web == null ? List.of() : new ArrayList<>(web.devices());
            List<SseHub.SessionInfo> sessions = web == null ? List.of() : web.sessions();
            List<PairingRequests.Request> pending = web == null ? List.of() : web.pendingPairRequests();
            boolean trustLoopback = web != null && web.trustLoopback();

            Map<String, Integer> onlineCounts = new HashMap<>();
            for (SseHub.SessionInfo session : sessions) {
                if (session.deviceId() != null && !session.deviceId().isBlank()) {
                    onlineCounts.merge(session.deviceId(), 1, Integer::sum);
                }
            }

            // Show online devices first, then most recently active devices.
            devices.sort(Comparator
                    .<DeviceRecord, Boolean>comparing(d -> !onlineCounts.containsKey(d.id()))
                    .thenComparing(Comparator.comparingLong(DeviceRecord::lastSeenAt).reversed()));

            List<DialogBody> body = new ArrayList<>();
            body.add(plain(Component.translatable(
                    "neomacros.ui.panel_dialog.devices.summary",
                    String.valueOf(sessions.size()), String.valueOf(devices.size()))
                    .withStyle(sessions.size() > 0 ? ChatFormatting.GREEN : ChatFormatting.GRAY)));
            if (trustLoopback) {
                body.add(plain(Component.translatable("neomacros.ui.panel_dialog.devices.loopback_trusted")
                        .withStyle(ChatFormatting.YELLOW)));
            }
            if (!pending.isEmpty()) {
                long now = System.currentTimeMillis();
                body.add(plain(Component.translatable(
                        "neomacros.ui.panel_dialog.devices.pending_header",
                        String.valueOf(pending.size()))
                        .withStyle(ChatFormatting.GOLD)));
                for (PairingRequests.Request req : pending) {
                    long remainingSec = Math.max(1L, (req.expiresAtMillis() - now + 999L) / 1000L);
                    body.add(plain(Component.translatable(
                            "neomacros.ui.panel_dialog.devices.pending_row",
                            PairRequestDialog.displayLabel(req),
                            PairRequestDialog.formatSource(req.source()),
                            String.valueOf(remainingSec))
                            .withStyle(ChatFormatting.YELLOW)));
                }
            }
            if (devices.isEmpty()) {
                body.add(plain(Component.translatable("neomacros.ui.panel_dialog.devices.empty")
                        .withStyle(ChatFormatting.GRAY)));
            } else {
                for (DeviceRecord device : devices) {
                    int liveCount = onlineCounts.getOrDefault(device.id(), 0);
                    String label = displayLabel(device);
                    Component line = liveCount > 1
                            ? Component.translatable(
                                    "neomacros.ui.panel_dialog.devices.row_online_multi",
                                    label, device.id(), String.valueOf(liveCount))
                                    .withStyle(ChatFormatting.GREEN)
                            : liveCount == 1
                                    ? Component.translatable(
                                            "neomacros.ui.panel_dialog.devices.row_online",
                                            label, device.id())
                                            .withStyle(ChatFormatting.GREEN)
                                    : Component.translatable(
                                            "neomacros.ui.panel_dialog.devices.row_offline",
                                            label, device.id())
                                            .withStyle(ChatFormatting.GRAY);
                    body.add(plain(line));
                }
            }

            List<ActionButton> actions = new ArrayList<>();
            if (!pending.isEmpty()) {
                Component trustTooltip = Component.translatable("neomacros.ui.pair_dialog.trust_tooltip");
                for (PairingRequests.Request req : pending) {
                    String shortLabel = truncate(PairRequestDialog.displayLabel(req), 16);
                    actions.add(actionButton(
                            Component.translatable("neomacros.ui.panel_dialog.devices.pending_approve",
                                    shortLabel).withStyle(ChatFormatting.GREEN),
                            Optional.empty(), CMD_PAIR_APPROVE_PREFIX + req.id(), DEVICE_BUTTON_WIDTH));
                    actions.add(actionButton(
                            Component.translatable("neomacros.ui.panel_dialog.devices.pending_trust",
                                    shortLabel).withStyle(ChatFormatting.YELLOW),
                            Optional.of(trustTooltip), CMD_PAIR_TRUST_PREFIX + req.id(), DEVICE_BUTTON_WIDTH));
                    actions.add(actionButton(
                            Component.translatable("neomacros.ui.panel_dialog.devices.pending_deny",
                                    shortLabel).withStyle(ChatFormatting.RED),
                            Optional.empty(), CMD_PAIR_DENY_PREFIX + req.id(), DEVICE_BUTTON_WIDTH));
                }
            }
            Component revokeTooltip = Component.translatable("neomacros.ui.panel_dialog.devices.revoke_tooltip");
            for (DeviceRecord device : devices) {
                int liveCount = onlineCounts.getOrDefault(device.id(), 0);
                String shortLabel = truncate(displayLabel(device), 18);
                Component buttonLabel = liveCount > 0
                        ? Component.translatable("neomacros.ui.panel_dialog.devices.revoke_online",
                                shortLabel, device.id())
                                .withStyle(ChatFormatting.RED)
                        : Component.translatable("neomacros.ui.panel_dialog.devices.revoke",
                                shortLabel, device.id());
                actions.add(actionButton(buttonLabel, Optional.of(revokeTooltip),
                        CMD_REVOKE_PREFIX + device.id(), DEVICE_BUTTON_WIDTH));
            }
            if (trustLoopback) {
                actions.add(actionButton(
                        Component.translatable("neomacros.ui.panel_dialog.devices.untrust_loopback")
                                .withStyle(ChatFormatting.YELLOW),
                        Optional.empty(), CMD_UNTRUST_LOOPBACK, DEVICE_BUTTON_WIDTH));
            }
            actions.add(actionButton("neomacros.ui.panel_dialog.devices.refresh",
                    CMD_DEVICES_REFRESH, WIDE_BUTTON_WIDTH));

            CommonDialogData common = new CommonDialogData(
                    Component.translatable("neomacros.ui.panel_dialog.devices.title"),
                    Optional.empty(), true, true, DialogAction.NONE, body, List.of());
            ActionButton returnButton = actionButton(
                    "neomacros.ui.panel_dialog.back", CMD_RETURN_MAIN, WIDE_BUTTON_WIDTH);
            return new MultiActionDialog(common, actions, Optional.of(returnButton), 1);
        }

        private Dialog buildStopConfirmDialog(int sessionCount) {
            Component warning = sessionCount > 0
                    ? Component.translatable(
                            "neomacros.ui.panel_dialog.stop_confirm.body_connected",
                            String.valueOf(sessionCount))
                            .withStyle(ChatFormatting.YELLOW)
                    : Component.translatable("neomacros.ui.panel_dialog.stop_confirm.body_idle")
                            .withStyle(ChatFormatting.GRAY);
            List<DialogBody> body = List.of(plain(warning));
            CommonDialogData common = new CommonDialogData(
                    Component.translatable("neomacros.ui.panel_dialog.stop_confirm.title"),
                    Optional.empty(), true, true, DialogAction.NONE, body, List.of());
            ActionButton confirm = actionButton(
                    Component.translatable("neomacros.ui.panel_dialog.stop_confirm.confirm")
                            .withStyle(ChatFormatting.RED),
                    Optional.empty(), CMD_STOP_CONFIRM, ACTION_BUTTON_WIDTH);
            ActionButton cancel = actionButton(
                    "neomacros.ui.panel_dialog.stop_confirm.cancel",
                    CMD_RETURN_MAIN, ACTION_BUTTON_WIDTH);
            return new ConfirmationDialog(common, confirm, cancel);
        }

        private Dialog buildStoppedDialog() {
            WebService web = NeoMacrosFabric.webService();
            int deviceCount = web == null ? 0 : web.devices().size();
            List<DialogBody> body = List.of(
                    plain(Component.translatable("neomacros.ui.panel_dialog.stopped")
                            .withStyle(ChatFormatting.GRAY)));
            CommonDialogData common = new CommonDialogData(
                    title(), Optional.empty(), true, true, DialogAction.NONE, body, List.of());
            List<ActionButton> actions = List.of(
                    actionButton("neomacros.ui.panel_dialog.start", CMD_START, WIDE_BUTTON_WIDTH),
                    actionButton(
                            Component.translatable("neomacros.ui.panel_dialog.devices_button",
                                    String.valueOf(deviceCount)),
                            Optional.empty(), CMD_DEVICES, WIDE_BUTTON_WIDTH));
            return new MultiActionDialog(common, actions, Optional.of(backActionButton()), 1);
        }

        private Dialog buildErrorDialog(Component errorLine) {
            List<DialogBody> body = List.of(plain(errorLine));
            CommonDialogData common = new CommonDialogData(
                    title(), Optional.empty(), true, true, DialogAction.NONE, body, List.of());
            List<ActionButton> actions = List.of(
                    actionButton("neomacros.ui.panel_dialog.retry", CMD_START, WIDE_BUTTON_WIDTH));
            return new MultiActionDialog(common, actions, Optional.of(backActionButton()), 1);
        }

        private static String displayLabel(DeviceRecord device) {
            String label = device.label();
            return label == null || label.isBlank() ? device.id() : label.strip();
        }

        private static String truncate(String text, int maxChars) {
            if (text.length() <= maxChars) {
                return text;
            }
            return text.substring(0, Math.max(1, maxChars - 1)) + "…";
        }

        private static Component title() {
            return Component.translatable("neomacros.ui.panel_dialog.title");
        }

        private static DialogBody plain(Component text) {
            return new PlainMessage(text, BODY_WIDTH);
        }

        private static ActionButton actionButton(String labelKey, String command, int width) {
            return actionButton(Component.translatable(labelKey), Optional.empty(), command, width);
        }

        private static ActionButton actionButton(Component label, Optional<Component> tooltip,
                                                 String command, int width) {
            return new ActionButton(
                    new CommonButtonData(label, tooltip, width),
                    Optional.of(new StaticAction(new ClickEvent.RunCommand(command))));
        }

        private static ActionButton backActionButton() {
            return actionButton("neomacros.ui.panel_dialog.back", CMD_BACK, WIDE_BUTTON_WIDTH);
        }
    }

    /** Shows a system toast notification under the NeoMacros Panel title. */
    private static void showToast(Component message) {
        SystemToast.addOrUpdate(
                Minecraft.getInstance().gui.toastManager(),
                SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                Component.translatable("neomacros.ui.panel_dialog.title"),
                message);
    }

    /** Launches the URI in the operating system's default browser. */
    private static void openUriInBrowser(URI uri) {
        //? if >=26.3 {
        com.mojang.blaze3d.Blaze3D.openUri(uri);
        //?} elif >=26.1 {
        /*
        net.minecraft.util.Util.getPlatform().openUri(uri);
        */
        //?} else {
        /*
        net.minecraft.Util.getPlatform().openUri(uri);
        */
        //?}
    }
}
