package ink.tuanzi.neomacros.core.api.player;

import ink.tuanzi.neomacros.core.api.ScriptApiEnvironment;
import ink.tuanzi.neomacros.core.api.types.ItemStack;
import ink.tuanzi.neomacros.port.ChatPort;
import ink.tuanzi.neomacros.port.ClientPort;
import ink.tuanzi.neomacros.port.DialogPort;
import ink.tuanzi.neomacros.port.Draw3DPort;
import ink.tuanzi.neomacros.port.EntityPort;
import ink.tuanzi.neomacros.port.InventoryPort;
import ink.tuanzi.neomacros.port.LifecyclePort;
import ink.tuanzi.neomacros.port.NeomacrosAdapter;
import ink.tuanzi.neomacros.port.RenderPort;
import ink.tuanzi.neomacros.port.WorldPort;
import ink.tuanzi.neomacros.port.model.ItemStackData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The 0.8.0 coordinate unification: container-family handles read and write
 * whole-screen menu order (the container rows included), the player handle
 * keeps player-inventory order on the read face and translates it onto the
 * player menu on the write face, and the region queries speak menu order for
 * every handle.
 */
class InventoryMenuScopedFaceTest {

    private MenuCannedInventory port;
    private PlayerApi.Inventory chest;
    private PlayerApi.PlayerInventory player;

    @BeforeEach
    void install() {
        port = new MenuCannedInventory();
        ScriptApiEnvironment.install(null, new InventoryOnlyAdapter(port));
        // A double chest menu: 54 container rows, 27 main rows, 9 hotbar.
        chest = new PlayerApi.Inventory("Chest", "chest", 90);
        player = new PlayerApi.PlayerInventory();
    }

    @AfterEach
    void uninstall() {
        ScriptApiEnvironment.install(null, null);
    }

    private void canDoubleChest() {
        // menu: a shulker box in the first container row, beef in the menu's
        // main rows; the player face holds an offhand steak the menu cannot
        // see.
        port.menuSlots.put(0, new ItemStackData("minecraft:shulker_box", 1, "Shulker Box"));
        port.menuSlots.put(54, new ItemStackData("minecraft:cooked_beef", 58, "Steak"));
        port.slots.put(40, new ItemStackData("minecraft:cooked_beef", 58, "Steak"));
        for (int i = 0; i < 54; i++) {
            port.regions.put(i, "container");
        }
        for (int i = 54; i < 81; i++) {
            port.regions.put(i, "main");
        }
        for (int i = 81; i < 90; i++) {
            port.regions.put(i, "hotbar");
        }
    }

    @Test
    void containerReadsCoverTheContainerRows() {
        canDoubleChest();
        assertEquals("minecraft:shulker_box", chest.slot(0).getId(),
                "menu slot 0 is the container row the old face could not see");
        assertEquals("minecraft:cooked_beef", chest.slot(54).getId(),
                "menu player rows stay reachable");
        assertNull(chest.slot(40), "menu slot 40 is not the player offhand");

        Map<Integer, ItemStack> items = chest.getItems();
        assertEquals(2, items.size());
        assertTrue(items.containsKey(0));
        assertTrue(items.containsKey(54));

        assertEquals(List.of(0), chest.findAll("shulker_box", null));
        assertEquals(List.of(54), chest.findAll("cooked_beef", null));
        assertTrue(chest.contains("shulker_box"));
        assertNull(chest.findId("minecraft:diamond"));

        // counts aggregate the menu, not the player inventory face
        assertEquals(58, chest.countOf("minecraft:cooked_beef", null));
        assertEquals(58, chest.getItemCount().get("minecraft:cooked_beef"));
    }

    @Test
    void containerCountSeesOnlyTheMenu() {
        canDoubleChest();
        // the player face holds steak in the offhand (player slot 40) but the
        // menu's player rows are the menu's own view: the canned menu rows do
        // not include any extra steak, so the menu count stays 58.
        assertEquals(58, chest.countOf("minecraft:cooked_beef", null));
        port.menuSlots.put(55, new ItemStackData("minecraft:cooked_beef", 10, "Steak"));
        assertEquals(68, chest.countOf("minecraft:cooked_beef", null));
    }

    @Test
    void playerReadFaceKeepsPlayerInventoryOrder() {
        canDoubleChest();
        assertEquals("minecraft:cooked_beef", player.slot(40).getId(),
                "the player handle still reads player-inventory order");
        assertNull(player.slot(0), "player slot 0 stays the player hotbar");
        assertEquals(List.of(40), List.copyOf(player.getItems().keySet()));
        assertEquals(List.of(40), player.findAll("cooked_beef", null));
        assertEquals(58, player.countOf("minecraft:cooked_beef", null));
    }

    @Test
    void regionQueriesSpeakMenuOrderForEveryHandle() {
        canDoubleChest();
        List<Integer> container = chest.getSlots("container");
        assertEquals(54, container.size());
        assertEquals(0, container.get(0));
        assertEquals(53, container.get(53));
        List<Integer> main = chest.getSlots("main");
        assertEquals(27, main.size());
        assertEquals(54, main.get(0));
        assertEquals(80, main.get(26));
        List<Integer> hotbar = chest.getSlots("hotbar");
        assertEquals(9, hotbar.size());
        assertEquals(81, hotbar.get(0));
        assertEquals(89, hotbar.get(8));
        assertTrue(chest.getSlots("nope").isEmpty(),
                "a region this menu does not have reads as an empty list");

        port.menuOpen = false;
        assertNull(chest.getSlots("container"), "no menu reads undefined");
    }

    @Test
    void regionFilterNarrowsMenuQueries() {
        canDoubleChest();
        assertEquals(List.of(54), chest.findAll("cooked_beef", "main"));
        assertEquals(List.of(), chest.findAll("cooked_beef", "container"));
        assertEquals(List.of(0), chest.findAll("shulker_box", "container"));
        assertEquals(0, chest.countOf("cooked_beef", "container"));
        assertEquals(58, chest.countOf("cooked_beef", "main"));
        // the player handle's region queries still answer over the menu
        assertEquals(List.of(54), player.findAll("cooked_beef", "main"));
    }

    @Test
    void containerFreeSlotsFollowMenuRegions() {
        canDoubleChest();
        // the canned menu holds slots 0 and 54; the first menu hotbar slot
        // (81) is free
        assertEquals(81, chest.findFreeHotbarSlot());
        assertEquals(55, chest.findFreeInventorySlot(),
                "the first free main-region menu slot");
    }

    @Test
    void playerWritesTranslateOntoThePlayerMenu() throws Exception {
        port.opened = Optional.of(new InventoryPort.ContainerInfo(
                "Inventory", "player", 46, 0));

        assertTrue(player.drop(0, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:36:false", port.calls.get(0), "hotbar 0 is menu 36");
        assertTrue(player.drop(8, true).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:44:true", port.calls.get(1), "hotbar 8 is menu 44");
        assertTrue(player.drop(9, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:9:false", port.calls.get(2), "main rows keep their index");
        assertTrue(player.drop(35, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:35:false", port.calls.get(3));
        assertTrue(player.drop(36, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:8:false", port.calls.get(4), "boots are menu slot 8");
        assertTrue(player.drop(39, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:5:false", port.calls.get(5), "helmet is menu slot 5");
        assertTrue(player.drop(40, true).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:45:true", port.calls.get(6), "the offhand is menu slot 45");

        assertTrue(player.click(40, 0, false).get(1, TimeUnit.SECONDS) == null);
        assertEquals("click:45:0", port.calls.get(7));
        assertTrue(player.quickMove(0).get(1, TimeUnit.SECONDS) == null);
        assertEquals("click:36:0:shift", port.calls.get(8));
        assertTrue(player.swapHotbar(40, 2).get(1, TimeUnit.SECONDS) == null);
        assertEquals("swap:45:2", port.calls.get(9));
        assertTrue(player.grabAll(9).get(1, TimeUnit.SECONDS) == null);
        assertEquals(List.of("click:9:0", "pickupAll:9"),
                port.calls.subList(10, 12));
        assertTrue(player.split(0, 1).get(1, TimeUnit.SECONDS) == null);
        assertEquals(List.of("click:36:1", "click:37:0"),
                port.calls.subList(12, 14));
        assertTrue(player.quickAll(0, null).get(1, TimeUnit.SECONDS) == null);
        assertEquals("quickAll:36:0", port.calls.get(14));
    }

    @Test
    void playerWritesRejectWhileAContainerMenuIsOpen() {
        port.opened = Optional.of(new InventoryPort.ContainerInfo(
                "Chest", "chest", 90, 7));
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> player.drop(40, true));
        assertTrue(rejected.getMessage().contains("container menu is open"));
        assertThrows(IllegalStateException.class, () -> player.click(0, 0, false));
        assertThrows(IllegalStateException.class, () -> player.quickMove(9));
        assertThrows(IllegalStateException.class, () -> player.swapHotbar(40, 1));
        assertThrows(IllegalStateException.class, () -> player.grabAll(0));
        assertThrows(IllegalStateException.class, () -> player.split(0, 1));
        assertThrows(IllegalStateException.class, () -> player.quickAll(0, null));
    }

    @Test
    void playerWritesRejectIndexesWithoutAMenuSlot() {
        port.opened = Optional.of(new InventoryPort.ContainerInfo(
                "Inventory", "player", 46, 0));
        assertThrows(IllegalArgumentException.class, () -> player.drop(41, false),
                "body/saddle indexes have no player-menu slot");
        assertThrows(IllegalArgumentException.class, () -> player.drop(-1, false));
        assertThrows(IllegalArgumentException.class, () -> player.drop(99, false));
    }

    @Test
    void containerWritesStayMenuOrder() throws Exception {
        canDoubleChest();
        assertTrue(chest.drop(0, true).get(1, TimeUnit.SECONDS) == null);
        assertEquals("drop:0:true", port.calls.get(0),
                "container handles pass menu slots straight through");
        assertTrue(chest.click(54, 0, true).get(1, TimeUnit.SECONDS) == null);
        assertEquals("click:54:0:shift", port.calls.get(1));
    }

    /** Canned menu-order inventory port serving both faces. */
    private static final class MenuCannedInventory implements InventoryPort {
        final Map<Integer, ItemStackData> slots = new LinkedHashMap<>();
        final Map<Integer, ItemStackData> menuSlots = new LinkedHashMap<>();
        final Map<Integer, String> regions = new LinkedHashMap<>();
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile Optional<ContainerInfo> opened = Optional.empty();
        volatile boolean menuOpen = true;

        private CompletableFuture<Void> record(String what) {
            calls.add(what);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Supplier<Optional<ItemStackData>> heldItem() {
            return Optional::empty;
        }

        @Override
        public Optional<ItemStackData> slot(int index) {
            return Optional.ofNullable(slots.get(index));
        }

        @Override
        public Supplier<List<IndexedStack>> allItems() {
            return () -> slots.entrySet().stream()
                    .map(entry -> new IndexedStack(entry.getKey(), entry.getValue()))
                    .toList();
        }

        @Override
        public int countOf(String item) {
            int count = 0;
            for (ItemStackData stack : slots.values()) {
                if (stack.id().equals(item)) {
                    count += stack.count();
                }
            }
            return count;
        }

        @Override
        public Optional<ContainerInfo> openedContainer() {
            return opened;
        }

        @Override
        public Optional<ItemStackData> menuSlot(int index) {
            return Optional.ofNullable(menuSlots.get(index));
        }

        @Override
        public Supplier<List<IndexedStack>> allMenuItems() {
            return () -> menuSlots.entrySet().stream()
                    .map(entry -> new IndexedStack(entry.getKey(), entry.getValue()))
                    .toList();
        }

        @Override
        public int menuCountOf(String item) {
            int count = 0;
            for (ItemStackData stack : menuSlots.values()) {
                if (stack.id().equals(item)) {
                    count += stack.count();
                }
            }
            return count;
        }

        @Override
        public Optional<List<Integer>> regionSlots(String region) {
            if (!menuOpen || region == null) {
                return Optional.empty();
            }
            List<Integer> out = new java.util.ArrayList<>();
            for (var entry : new java.util.TreeMap<>(regions).entrySet()) {
                if (region.equals(entry.getValue())) {
                    out.add(entry.getKey());
                }
            }
            return Optional.of(out);
        }

        @Override
        public CompletableFuture<Void> click(int slot, int button, boolean shift) {
            return record("click:" + slot + ":" + button + (shift ? ":shift" : ""));
        }

        @Override
        public CompletableFuture<Void> pickupAll(int slot) {
            return record("pickupAll:" + slot);
        }

        @Override
        public CompletableFuture<Integer> quickAll(int slot, int button) {
            record("quickAll:" + slot + ":" + button);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> drop(int slot, boolean all) {
            return record("drop:" + slot + ":" + all);
        }

        @Override
        public CompletableFuture<Void> swapHotbar(int slot, int hotbarIndex) {
            return record("swap:" + slot + ":" + hotbarIndex);
        }
    }

    /** Minimal adapter double exposing only the inventory port. */
    private static final class InventoryOnlyAdapter implements NeomacrosAdapter {
        private final InventoryPort inventory;

        InventoryOnlyAdapter(InventoryPort inventory) {
            this.inventory = inventory;
        }

        @Override
        public LifecyclePort lifecycle() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChatPort chat() {
            throw new UnsupportedOperationException();
        }

        @Override
        public WorldPort world() {
            throw new UnsupportedOperationException();
        }

        @Override
        public EntityPort entity() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ink.tuanzi.neomacros.port.PlayerPort player() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ink.tuanzi.neomacros.port.InputPort input() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ClientPort client() {
            throw new UnsupportedOperationException();
        }

        @Override
        public InventoryPort inventory() {
            return inventory;
        }

        @Override
        public DialogPort dialog() {
            throw new UnsupportedOperationException();
        }

        @Override
        public RenderPort render() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Draw3DPort draw3d() {
            throw new UnsupportedOperationException();
        }
    }
}
