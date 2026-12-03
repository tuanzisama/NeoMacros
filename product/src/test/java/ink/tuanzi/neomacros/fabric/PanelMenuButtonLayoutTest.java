package ink.tuanzi.neomacros.fabric;

import ink.tuanzi.neomacros.fabric.PanelMenuButton.Point;
import ink.tuanzi.neomacros.fabric.PanelMenuButton.Rect;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Layout and collision-avoidance checks for {@link PanelMenuButton}. */
class PanelMenuButtonLayoutTest {

    @Test
    void titleScreenPlacesImmediatelyRightOfAccessibilityButton() {
        // Classic 1.21.6-26.2 title screen bottom row (427x240 scaled).
        int w = 427;
        int h = 240;
        int y = 192;
        List<Rect> widgets = List.of(
                new Rect(w / 2 - 100, 108, 200, 20), // Singleplayer
                new Rect(w / 2 - 100, 132, 200, 20), // Multiplayer
                new Rect(w / 2 - 100, 156, 200, 20), // Realms
                new Rect(w / 2 - 124, y, 20, 20),    // Language
                new Rect(w / 2 - 100, y, 98, 20),    // Options
                new Rect(w / 2 + 2, y, 98, 20),      // Quit Game
                new Rect(w / 2 + 104, y, 20, 20));   // Accessibility

        Point placed = PanelMenuButton.placeOnTitleScreen(widgets, w, h);

        assertEquals(new Point(w / 2 + 128, y), placed);
        assertNoOverlap(placed, widgets);
    }

    @Test
    void titleScreenSupportsCenteredIconRowInModernVersions() {
        // 26.3 title screen with friends / language / accessibility icons centered on one row.
        int w = 427;
        int h = 240;
        int y = 204;
        List<Rect> widgets = List.of(
                new Rect(w / 2 - 100, 180, 98, 20), // Options
                new Rect(w / 2 + 2, 180, 98, 20),   // Quit Game
                new Rect(w / 2 - 34, y, 20, 20),    // Friends
                new Rect(w / 2 - 10, y, 20, 20),    // Language
                new Rect(w / 2 + 14, y, 20, 20));   // Accessibility

        Point placed = PanelMenuButton.placeOnTitleScreen(widgets, w, h);

        assertEquals(new Point(w / 2 + 38, y), placed);
        assertNoOverlap(placed, widgets);
    }

    @Test
    void titleScreenShiftsPastModButtonOccupyingNextSlot() {
        int w = 427;
        int h = 240;
        int y = 192;
        List<Rect> widgets = List.of(
                new Rect(w / 2 - 124, y, 20, 20),  // Language
                new Rect(w / 2 - 100, y, 98, 20),  // Options
                new Rect(w / 2 + 2, y, 98, 20),    // Quit Game
                new Rect(w / 2 + 104, y, 20, 20),  // Accessibility
                new Rect(w / 2 + 128, y, 20, 20)); // Another mod's icon button

        Point placed = PanelMenuButton.placeOnTitleScreen(widgets, w, h);

        assertEquals(new Point(w / 2 + 152, y), placed);
        assertNoOverlap(placed, widgets);
    }

    @Test
    void fallsBackToLeftOfRowWhenRightEdgeIsFull() {
        // Narrow viewport where no space remains to the right of accessibility.
        int w = 260;
        int h = 240;
        int y = 192;
        List<Rect> widgets = List.of(
                new Rect(40, y, 20, 20),   // Language
                new Rect(64, y, 98, 20),   // Options
                new Rect(166, y, 66, 20),  // Quit
                new Rect(236, y, 20, 20)); // Accessibility (right=256, near right margin)

        Point placed = PanelMenuButton.placeOnTitleScreen(widgets, w, h);

        assertEquals(new Point(16, y), placed);
        assertNoOverlap(placed, widgets);
        assertTrue(placed.x() >= PanelMenuButton.EDGE_MARGIN);
    }

    @Test
    void pauseScreenAlignsToRightOfBottomMenuRow() {
        int w = 427;
        int h = 240;
        List<Rect> widgets = List.of(
                new Rect(w / 2 - 102, 50, 204, 20),  // Back to Game
                new Rect(w / 2 - 102, 74, 98, 20),   // Advancements
                new Rect(w / 2 + 4, 74, 98, 20),     // Statistics
                new Rect(w / 2 - 102, 122, 98, 20),  // Options
                new Rect(w / 2 + 4, 122, 98, 20),    // Open to LAN
                new Rect(w / 2 - 102, 146, 204, 20)); // Save and Quit

        Point placed = PanelMenuButton.placeOnPauseScreen(widgets, w, h);

        assertEquals(new Point(w / 2 + 106, 146), placed);
        assertNoOverlap(placed, widgets);
    }

    private static void assertNoOverlap(Point placed, List<Rect> widgets) {
        Rect target = new Rect(placed.x(), placed.y(),
                PanelMenuButton.BUTTON_SIZE, PanelMenuButton.BUTTON_SIZE);
        for (Rect existing : widgets) {
            assertFalse(target.intersects(existing),
                    () -> "Placed button " + target + " overlaps existing widget " + existing);
        }
    }
}
