package ink.tuanzi.neomacros.fabric;

import ink.tuanzi.neomacros.core.config.CoreOptions;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * Adds a vanilla-styled 20x20 icon button on the title screen and pause menu
 * that opens {@link PanelLinkDialog}. Runs in a post-default phase of
 * {@link ScreenEvents#AFTER_INIT} so other menu modifiers (such as ModMenu)
 * finish placing or shifting buttons before collision avoidance runs.
 */
final class PanelMenuButton {

    static final int BUTTON_SIZE = 20;
    static final int ICON_SIZE = 15;
    static final int GAP = 4;
    static final int STEP = BUTTON_SIZE + GAP;
    static final int EDGE_MARGIN = 4;

    private static final Identifier PANEL_ICON =
            Identifier.fromNamespaceAndPath("neomacros", "icon/panel");
    private static final Identifier AFTER_MENU_LAYOUT_PHASE =
            Identifier.fromNamespaceAndPath("neomacros", "after_menu_layout");

    private PanelMenuButton() {
    }

    /** Registers the screen-init hook on the Fabric client screen lifecycle. */
    static void register() {
        ScreenEvents.AFTER_INIT.addPhaseOrdering(Event.DEFAULT_PHASE, AFTER_MENU_LAYOUT_PHASE);
        ScreenEvents.AFTER_INIT.register(AFTER_MENU_LAYOUT_PHASE, PanelMenuButton::onAfterInit);
    }

    private static void onAfterInit(Minecraft client, Screen screen, int scaledWidth, int scaledHeight) {
        CoreOptions options = NeoMacrosFabric.configOptions();
        if (options == null || !options.web.showMenuButton) {
            return;
        }
        boolean isTitle = screen instanceof TitleScreen;
        boolean isPause = screen instanceof PauseScreen;
        if (!isTitle && !isPause) {
            return;
        }

        List<AbstractWidget> widgets = screenWidgets(screen);
        // PauseScreen constructed with showPauseMenu=false (F3+Esc) has no menu buttons.
        if (isPause && widgets.isEmpty()) {
            return;
        }

        List<Rect> occupied = new ArrayList<>(widgets.size());
        for (AbstractWidget widget : widgets) {
            occupied.add(new Rect(widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight()));
        }

        Point position = isTitle
                ? placeOnTitleScreen(occupied, scaledWidth, scaledHeight)
                : placeOnPauseScreen(occupied, scaledWidth, scaledHeight);

        SpriteIconButton button = SpriteIconButton.builder(
                        Component.translatable("neomacros.ui.panel_button.label"),
                        ignored -> PanelLinkDialog.open(screen),
                        true)
                .width(BUTTON_SIZE)
                .sprite(PANEL_ICON, ICON_SIZE, ICON_SIZE)
                .build();
        button.setPosition(position.x(), position.y());
        button.setTooltip(Tooltip.create(Component.translatable("neomacros.ui.panel_button.tooltip")));
        widgets.add(button);
    }

    /** Returns the mutable widget list exposed by Fabric Screen API for the active MC version. */
    private static List<AbstractWidget> screenWidgets(Screen screen) {
        //? if >=26.1 {
        return Screens.getWidgets(screen);
        //?} else {
        /*
        return Screens.getButtons(screen);
        */
        //?}
    }

    /** Axis-aligned widget bounds used for anchor selection and overlap checks. */
    record Rect(int x, int y, int width, int height) {

        int right() {
            return x + width;
        }

        int bottom() {
            return y + height;
        }

        boolean intersects(Rect other) {
            return x < other.right() && right() > other.x
                    && y < other.bottom() && bottom() > other.y;
        }
    }

    /** Computed top-left screen coordinate for the injected icon button. */
    record Point(int x, int y) {
    }

    /**
     * Computes the button position on {@link TitleScreen}: prefers placing it
     * immediately to the right of the bottom-right 20x20 icon button (the
     * vanilla accessibility button), shifting outward if occupied.
     */
    static Point placeOnTitleScreen(List<Rect> occupied, int screenWidth, int screenHeight) {
        Rect anchor = findBottomRightSquareAnchor(occupied);
        if (anchor == null) {
            anchor = findBottomRightWideAnchor(occupied);
        }
        if (anchor == null) {
            int fallbackX = screenWidth / 2 + 104;
            int fallbackY = screenHeight / 4 + 48 + 72 + 12;
            anchor = new Rect(fallbackX, fallbackY, BUTTON_SIZE, BUTTON_SIZE);
        }
        return resolvePlacement(anchor, occupied, screenWidth, screenHeight);
    }

    /**
     * Computes the button position on {@link PauseScreen}: aligns with the
     * right edge of the bottom-most menu button row, shifting outward if
     * occupied.
     */
    static Point placeOnPauseScreen(List<Rect> occupied, int screenWidth, int screenHeight) {
        Rect anchor = findBottomRightWideAnchor(occupied);
        if (anchor == null) {
            anchor = findBottomRightSquareAnchor(occupied);
        }
        if (anchor == null) {
            int fallbackX = screenWidth / 2 + 102;
            int fallbackY = screenHeight / 4 + 120;
            anchor = new Rect(fallbackX - BUTTON_SIZE, fallbackY, BUTTON_SIZE, BUTTON_SIZE);
        }
        return resolvePlacement(anchor, occupied, screenWidth, screenHeight);
    }

    /** Finds the right-most 20x20 button on the lowest row containing one. */
    private static Rect findBottomRightSquareAnchor(List<Rect> occupied) {
        Rect best = null;
        for (Rect rect : occupied) {
            if (rect.width() != BUTTON_SIZE || rect.height() != BUTTON_SIZE) {
                continue;
            }
            if (best == null || rect.y() > best.y() + 4
                    || (Math.abs(rect.y() - best.y()) <= 4 && rect.right() > best.right())) {
                best = rect;
            }
        }
        return best;
    }

    /** Finds the right-most standard menu button (height 20, width >= 90) on the lowest row. */
    private static Rect findBottomRightWideAnchor(List<Rect> occupied) {
        Rect best = null;
        for (Rect rect : occupied) {
            if (rect.height() != BUTTON_SIZE || rect.width() < 90) {
                continue;
            }
            if (best == null || rect.y() > best.y() + 4
                    || (Math.abs(rect.y() - best.y()) <= 4 && rect.right() > best.right())) {
                best = rect;
            }
        }
        return best;
    }

    /**
     * Picks the nearest non-overlapping 20x20 slot relative to {@code anchor}:
     * scans right along the same row first, falls back to scanning left of the
     * row's left-most widget, and finally steps upward if the row is full.
     */
    static Point resolvePlacement(Rect anchor, List<Rect> occupied, int screenWidth, int screenHeight) {
        int baseY = clamp(anchor.y(), EDGE_MARGIN, Math.max(EDGE_MARGIN, screenHeight - BUTTON_SIZE - EDGE_MARGIN));

        // 1. Scan right from the anchor along the same row.
        for (int x = anchor.right() + GAP; x + BUTTON_SIZE <= screenWidth - EDGE_MARGIN; x += STEP) {
            Rect candidate = new Rect(x, baseY, BUTTON_SIZE, BUTTON_SIZE);
            if (!overlapsAny(candidate, occupied)) {
                return new Point(x, baseY);
            }
        }

        // 2. Scan left from the left-most widget sharing this row.
        int rowLeft = anchor.x();
        for (Rect rect : occupied) {
            if (Math.abs(rect.y() - baseY) <= 4 && rect.x() < rowLeft) {
                rowLeft = rect.x();
            }
        }
        for (int x = rowLeft - STEP; x >= EDGE_MARGIN; x -= STEP) {
            Rect candidate = new Rect(x, baseY, BUTTON_SIZE, BUTTON_SIZE);
            if (!overlapsAny(candidate, occupied)) {
                return new Point(x, baseY);
            }
        }

        // 3. Step upward on the anchor's right side if the row is completely filled.
        int rightX = clamp(anchor.right() + GAP, EDGE_MARGIN,
                Math.max(EDGE_MARGIN, screenWidth - BUTTON_SIZE - EDGE_MARGIN));
        for (int y = baseY - STEP; y >= EDGE_MARGIN; y -= STEP) {
            Rect candidate = new Rect(rightX, y, BUTTON_SIZE, BUTTON_SIZE);
            if (!overlapsAny(candidate, occupied)) {
                return new Point(rightX, y);
            }
        }

        return new Point(rightX, baseY);
    }

    private static boolean overlapsAny(Rect candidate, List<Rect> occupied) {
        for (Rect rect : occupied) {
            if (candidate.intersects(rect)) {
                return true;
            }
        }
        return false;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
