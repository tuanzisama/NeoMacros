package ink.tuanzi.neomacros.fabric;

import ink.tuanzi.neomacros.adapter.FabricLifecyclePort;
import ink.tuanzi.neomacros.fabric.web.WebService;
import ink.tuanzi.neomacros.fabric.web.pair.PairingRequests;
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
import net.minecraft.server.dialog.Dialog;
import net.minecraft.server.dialog.DialogAction;
import net.minecraft.server.dialog.MultiActionDialog;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.dialog.body.DialogBody;
import net.minecraft.server.dialog.body.PlainMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native {@link DialogScreen} approval prompt for tokenless pairing requests
 * ({@code POST /api/v1/pair-request}). Works everywhere — including the title
 * screen and pause menu where chat is hidden — and defers to an already-open
 * {@link PanelLinkDialog} by refreshing its pending section in place.
 */
final class PairRequestDialog {

    private static final int BODY_WIDTH = 300;
    private static final int BUTTON_WIDTH = 220;

    private static final String CMD_APPROVE = "neomacros_pair_approve";
    private static final String CMD_TRUST = "neomacros_pair_trust";
    private static final String CMD_DENY = "neomacros_pair_deny";
    private static final String CMD_LATER = "neomacros_pair_later";

    private static volatile Screen activeDialogScreen;
    private static volatile Screen activePreviousScreen;

    private PairRequestDialog() {
    }

    /**
     * Surfaces one incoming tokenless pairing request on the client main thread:
     * refreshes {@link PanelLinkDialog} if it is currently displayed, otherwise
     * opens a standalone native approval dialog above the current screen.
     */
    static void presentOnMain(PairingRequests.Request request) {
        if (PanelLinkDialog.refreshForIncomingPairRequest(request)) {
            return;
        }
        String label = displayLabel(request);
        String source = formatSource(request.source());
        showToast(Component.translatable("neomacros.ui.pair_dialog.toast", label, source));

        Screen current = FabricLifecyclePort.currentScreen();
        // If another pairing prompt is already on screen, replace it while
        // preserving the real underlying screen so ESC/decision returns cleanly.
        Screen parent = (current != null && current == activeDialogScreen)
                ? activePreviousScreen
                : current;

        Dialog dialog = buildDialog(request, label, source);
        AtomicReference<Screen> holder = new AtomicReference<>();
        DialogConnectionAccess access = new DialogConnectionAccess() {
            @Override
            public void runCommand(String command, Screen screen) {
                handleDecision(command, request, label, holder.get(), parent);
            }

            @Override
            public void disconnect(Component reason) {
            }

            @Override
            public void openDialog(Holder<Dialog> next, Screen screen) {
            }

            @Override
            public void sendCustomAction(Identifier id, Optional<Tag> payload) {
            }

            @Override
            public ServerLinks serverLinks() {
                return ServerLinks.EMPTY;
            }
        };
        DialogScreen<Dialog> screen = DialogScreens.createFromData(dialog, parent, access);
        holder.set(screen);
        activePreviousScreen = parent;
        activeDialogScreen = screen;
        Minecraft.getInstance().gui.setScreen(screen);
    }

    private static void handleDecision(String command, PairingRequests.Request request,
                                       String label, Screen dialogScreen, Screen parent) {
        if (activeDialogScreen == dialogScreen) {
            activeDialogScreen = null;
            activePreviousScreen = null;
        }
        if (FabricLifecyclePort.currentScreen() == dialogScreen) {
            Minecraft.getInstance().gui.setScreen(parent);
        }
        if (CMD_LATER.equals(command)) {
            return;
        }
        ServiceWorker.execute(() -> {
            WebService web = NeoMacrosFabric.webService();
            if (web == null) {
                return;
            }
            Component feedback = switch (command) {
                case CMD_APPROVE -> {
                    String deviceId = web.approvePairRequest(request.id());
                    yield deviceId != null
                            ? Component.translatable("neomacros.ui.pair_dialog.feedback.approved",
                                    label, deviceId)
                            : Component.translatable("neomacros.ui.pair_dialog.feedback.expired");
                }
                case CMD_TRUST -> {
                    String deviceId = web.trustPairRequest(request.id());
                    yield deviceId != null
                            ? Component.translatable("neomacros.ui.pair_dialog.feedback.trusted",
                                    label, deviceId)
                            : Component.translatable("neomacros.ui.pair_dialog.feedback.expired");
                }
                case CMD_DENY -> web.denyPairRequest(request.id())
                        ? Component.translatable("neomacros.ui.pair_dialog.feedback.denied", label)
                        : Component.translatable("neomacros.ui.pair_dialog.feedback.expired");
                default -> null;
            };
            if (feedback != null) {
                Minecraft.getInstance().execute(() -> showToast(feedback));
            }
        });
    }

    private static Dialog buildDialog(PairingRequests.Request request, String label, String source) {
        List<DialogBody> body = new ArrayList<>();
        body.add(plain(Component.translatable("neomacros.ui.pair_dialog.device", label)
                .withStyle(ChatFormatting.AQUA)));
        String origin = request.origin() == null ? "" : request.origin().strip();
        if (!origin.isEmpty()) {
            body.add(plain(Component.translatable(
                    "neomacros.ui.pair_dialog.source_origin", source, origin)
                    .withStyle(ChatFormatting.GRAY)));
        } else {
            body.add(plain(Component.translatable("neomacros.ui.pair_dialog.source", source)
                    .withStyle(ChatFormatting.GRAY)));
        }
        body.add(plain(Component.translatable("neomacros.ui.pair_dialog.hint")
                .withStyle(ChatFormatting.GRAY)));

        CommonDialogData common = new CommonDialogData(
                Component.translatable("neomacros.ui.pair_dialog.title"),
                Optional.empty(), true, true, DialogAction.NONE, body, List.of());

        List<ActionButton> actions = List.of(
                actionButton(
                        Component.translatable("neomacros.ui.pair_dialog.approve")
                                .withStyle(ChatFormatting.GREEN),
                        Optional.empty(), CMD_APPROVE),
                actionButton(
                        Component.translatable("neomacros.ui.pair_dialog.trust")
                                .withStyle(ChatFormatting.YELLOW),
                        Optional.of(Component.translatable("neomacros.ui.pair_dialog.trust_tooltip")),
                        CMD_TRUST),
                actionButton(
                        Component.translatable("neomacros.ui.pair_dialog.deny")
                                .withStyle(ChatFormatting.RED),
                        Optional.empty(), CMD_DENY));

        ActionButton later = actionButton(
                Component.translatable("neomacros.ui.pair_dialog.later"),
                Optional.empty(), CMD_LATER);
        return new MultiActionDialog(common, actions, Optional.of(later), 1);
    }

    static String displayLabel(PairingRequests.Request request) {
        String label = request.label();
        return label == null || label.isBlank() ? "?" : label.strip();
    }

    static String formatSource(String source) {
        if (source == null || source.isBlank()) {
            return "127.0.0.1";
        }
        return source.replaceFirst("^/", "");
    }

    private static DialogBody plain(Component text) {
        return new PlainMessage(text, BODY_WIDTH);
    }

    private static ActionButton actionButton(Component label, Optional<Component> tooltip,
                                             String command) {
        return new ActionButton(
                new CommonButtonData(label, tooltip, BUTTON_WIDTH),
                Optional.of(new StaticAction(new ClickEvent.RunCommand(command))));
    }

    private static void showToast(Component message) {
        SystemToast.addOrUpdate(
                Minecraft.getInstance().gui.toastManager(),
                SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
                Component.translatable("neomacros.ui.pair_dialog.title"),
                message);
    }
}
