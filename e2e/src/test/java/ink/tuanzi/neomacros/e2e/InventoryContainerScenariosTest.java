package ink.tuanzi.neomacros.e2e;

import ink.tuanzi.neomacros.e2e.harness.E2ERuntime;
import ink.tuanzi.neomacros.e2e.harness.TestBridge;
import ink.tuanzi.neomacros.port.InventoryPort;
import ink.tuanzi.neomacros.port.model.ItemStackData;
import ink.tuanzi.neomacros.port.model.Pos2d;
import ink.tuanzi.neomacros.port.model.PlayerSnapshot;
import ink.tuanzi.neomacros.port.model.Pos3d;
import ink.tuanzi.neomacros.port.model.Rot2d;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Container common face scenarios: a real user-format script opens the
 * canned chest handle and reads the sync id, region names, slot corner,
 * slot under the mouse and the raw menu hatch, then exercises the player
 * equipment/craft-grid/recipe-book reads; the stub action log asserts the
 * dispatched open.
 */
class InventoryContainerScenariosTest {

    @TempDir
    Path dir;

    /** Writes one flat event-type script folder (manifest + index.js). */
    private static void fixture(Path scriptsDir, String name, String source) throws Exception {
        String stem = name.endsWith(".js") ? name.substring(0, name.length() - 3) : name;
        Path folder = scriptsDir.resolve(stem);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("neomacro.yml"), String.join("\n",
                "name: " + stem,
                "version: 1.0.0",
                "author: e2e",
                "category: event",
                "config:",
                "  event:",
                "    on: [game:start]",
                ""));
        Files.writeString(folder.resolve("index.js"), source + "\nexport function startup() {}\n");
    }

    @Test
    void openContainerAndReadTheCommonFace() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            var stub = e2e.adapter().inventoryPort();
            stub.opened = Optional.of(new InventoryPort.ContainerInfo("Chest", "chest", 63, 7));
            stub.regions.put(0, "container");
            stub.regions.put(54, "hotbar");
            stub.slotPositions.put(0, new Pos2d(7, 9));
            stub.underMouse = 9;
            stub.rawMenu = new Object();
            stub.slots.put(40, new ItemStackData("minecraft:shield", 1, "Shield"));
            stub.recipeBook = true;
            e2e.adapter().playerPort().setSelf(new PlayerSnapshot(UUID.randomUUID(), "tester",
                    new Pos3d(0, 64, 0), new Rot2d(0, 0), 20, 20, 300));
            fixture(dir.resolve("scripts"), "container.js", String.join("\n",
                    "neo.events.on('game:start', () => {",
                    "  try {",
                    "    const inv = neo.player.inventory;",
                    "    const pos = inv.getSlotPos(0);",
                    "    const self = neo.player.self.inventory;",
                    "    const checks = {",
                    "      kind: inv.kind === 'chest',",
                    "      syncId: inv.containerId === 7,",
                    "      region: inv.regionOf(0) === 'container'",
                    "          && inv.regionOf(54) === 'hotbar'",
                    "          && inv.regionOf(63) === undefined,",
                    "      slotPos: pos !== undefined && pos.x === 7 && pos.y === 9,",
                    "      underMouse: inv.slotUnderMouse === 9,",
                    "      raw: inv.raw !== undefined && inv.raw !== null,",
                    "      hotbar: self.isInHotbar(40) && !self.isInHotbar(9),",
                    "      equipment: self.offhand !== undefined",
                    "          && self.offhand.id === 'minecraft:shield',",
                    "      grid: self.craftingWidth === 2 && self.craftingSlotCount === 4",
                    "          && self.inputSize === 4,",
                    "      recipeBook: self.recipeBookOpened === true,",
                    "      openPromise: false,",
                    "    };",
                    "    inv.open().then(",
                    "      () => {",
                    "        checks.openPromise = true;",
                    "        const pass = Object.values(checks).every(Boolean);",
                    "        const failed = Object.keys(checks).filter((k) => !checks[k]);",
                    "        neo.__test.report('container', pass,",
                    "            'failed=' + failed.join(',') + ' kind=' + inv.kind);",
                    "      },",
                    "      (e) => neo.__test.report('container', false, 'open: ' + e));",
                    "  } catch (err) {",
                    "    neo.__test.report('container', false, 'sync-error: ' + err);",
                    "  }",
                    "});",
                    ""));
            e2e.loadScript(dir.resolve("scripts").resolve("container.js"));
            e2e.adapter().lifecyclePort().fireGameStart();
            e2e.awaitSettle();

            TestBridge.Report report = e2e.bridge().get("container");
            assertTrue(report != null && report.pass(),
                    "report was: " + report + " reports=" + e2e.bridge().all()
                            + " errors=" + e2e.scriptErrors());
            assertEquals(List.of("open:chest"), stub.actions(),
                    "action log was: " + stub.actions());
        }
    }

    @Test
    void dropChestReadsAndDropsTheContainerRegion() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            var stub = e2e.adapter().inventoryPort();
            // The issue #1 scenario: a double chest menu (54 container rows
            // full of shulker boxes) plus the player rows; the player face
            // holds an offhand steak the menu cannot see.
            stub.opened = Optional.of(new InventoryPort.ContainerInfo("Chest", "chest", 90, 7));
            for (int i = 0; i < 54; i++) {
                stub.menuSlots.put(i, new ItemStackData("minecraft:shulker_box", 1, "Shulker Box"));
                stub.regions.put(i, "container");
            }
            for (int i = 54; i < 81; i++) {
                stub.regions.put(i, "main");
            }
            for (int i = 81; i < 90; i++) {
                stub.regions.put(i, "hotbar");
            }
            stub.slots.put(40, new ItemStackData("minecraft:cooked_beef", 58, "Steak"));
            e2e.adapter().playerPort().setSelf(new PlayerSnapshot(UUID.randomUUID(), "tester",
                    new Pos3d(0, 64, 0), new Rot2d(0, 0), 20, 20, 300));
            fixture(dir.resolve("scripts"), "dropchest.js", String.join("\n",
                    "neo.events.on('game:start', () => {",
                    "  try {",
                    "    const inv = neo.player.inventory;",
                    "    const slots = inv.getSlots('container');",
                    "    const checks = {",
                    "      size: inv.size === 90,",
                    "      slot0: inv.slot(0) !== undefined",
                    "          && inv.slot(0).id === 'minecraft:shulker_box',",
                    "      allItems: Object.keys(inv.items).length === 54,",
                    "      findInContainer: inv.findAll('shulker_box').length === 54,",
                    "      noOffhandLeak: inv.slot(40) !== undefined",
                    "          && inv.slot(40).id === 'minecraft:shulker_box',",
                    "      noOffhandCount: inv.countOf('minecraft:cooked_beef') === 0,",
                    "      regionSlots: slots.length === 54 && slots[0] === 0",
                    "          && slots[53] === 53,",
                    "      regionFilter: inv.findAll('shulker_box', 'container').length === 54",
                    "          && inv.findAll('shulker_box', 'main').length === 0,",
                    "      dropped: false,",
                    "    };",
                    "    Promise.all(slots.map((s) => inv.drop(s, true))).then(",
                    "      () => {",
                    "        checks.dropped = true;",
                    "        const pass = Object.values(checks).every(Boolean);",
                    "        const failed = Object.keys(checks).filter((k) => !checks[k]);",
                    "        neo.__test.report('dropchest', pass,",
                    "            'failed=' + failed.join(','));",
                    "      },",
                    "      (e) => neo.__test.report('dropchest', false, 'drop: ' + e));",
                    "  } catch (err) {",
                    "    neo.__test.report('dropchest', false, 'sync-error: ' + err);",
                    "  }",
                    "});",
                    ""));
            e2e.loadScript(dir.resolve("scripts").resolve("dropchest.js"));
            e2e.adapter().lifecyclePort().fireGameStart();
            e2e.awaitSettle();

            TestBridge.Report report = e2e.bridge().get("dropchest");
            assertTrue(report != null && report.pass(),
                    "report was: " + report + " reports=" + e2e.bridge().all()
                            + " errors=" + e2e.scriptErrors());
            long dropped = stub.actions().stream()
                    .filter(action -> action.startsWith("drop:"))
                    .count();
            assertEquals(54, dropped, "every container slot got one THROW click");
            assertTrue(stub.actions().contains("drop:0:true"));
            assertTrue(stub.actions().contains("drop:53:true"));
            assertTrue(stub.actions().stream().noneMatch(action ->
                            action.matches("drop:(5[4-9]|[6-8][0-9]|9[0-1]):.*")),
                    "no drop landed on the player rows: " + stub.actions());
        }
    }

    @Test
    void playerWritesTranslateOntoThePlayerMenu() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            var stub = e2e.adapter().inventoryPort();
            // no container open: the player menu (containerId 0) owns clicks
            stub.opened = Optional.of(new InventoryPort.ContainerInfo(
                    "Inventory", "player", 46, 0));
            stub.slots.put(40, new ItemStackData("minecraft:shield", 1, "Shield"));
            e2e.adapter().playerPort().setSelf(new PlayerSnapshot(UUID.randomUUID(), "tester",
                    new Pos3d(0, 64, 0), new Rot2d(0, 0), 20, 20, 300));
            fixture(dir.resolve("scripts"), "playerwrite.js", String.join("\n",
                    "neo.events.on('game:start', () => {",
                    "  try {",
                    "    const self = neo.player.self.inventory;",
                    "    const checks = {",
                    "      offhandVisible: self.offhand !== undefined",
                    "          && self.offhand.id === 'minecraft:shield',",
                    "      dropResolved: false,",
                    "    };",
                    "    self.drop(40, true).then(",
                    "      () => {",
                    "        checks.dropResolved = true;",
                    "        const pass = Object.values(checks).every(Boolean);",
                    "        const failed = Object.keys(checks).filter((k) => !checks[k]);",
                    "        neo.__test.report('playerwrite', pass,",
                    "            'failed=' + failed.join(','));",
                    "      },",
                    "      (e) => neo.__test.report('playerwrite', false, 'drop: ' + e));",
                    "  } catch (err) {",
                    "    neo.__test.report('playerwrite', false, 'sync-error: ' + err);",
                    "  }",
                    "});",
                    ""));
            e2e.loadScript(dir.resolve("scripts").resolve("playerwrite.js"));
            e2e.adapter().lifecyclePort().fireGameStart();
            e2e.awaitSettle();

            TestBridge.Report report = e2e.bridge().get("playerwrite");
            assertTrue(report != null && report.pass(),
                    "report was: " + report + " reports=" + e2e.bridge().all()
                            + " errors=" + e2e.scriptErrors());
            assertEquals(List.of("drop:45:true"), stub.actions(),
                    "the offhand drop landed on player-menu slot 45: "
                            + stub.actions());
        }
    }

    @Test
    void playerWritesRejectWhileAContainerIsOpen() throws Exception {
        try (E2ERuntime e2e = E2ERuntime.create(dir.resolve("scripts"), dir.resolve("storage"))) {
            var stub = e2e.adapter().inventoryPort();
            stub.opened = Optional.of(new InventoryPort.ContainerInfo("Chest", "chest", 90, 7));
            e2e.adapter().playerPort().setSelf(new PlayerSnapshot(UUID.randomUUID(), "tester",
                    new Pos3d(0, 64, 0), new Rot2d(0, 0), 20, 20, 300));
            fixture(dir.resolve("scripts"), "playerguard.js", String.join("\n",
                    "neo.events.on('game:start', () => {",
                    "  try {",
                    "    const self = neo.player.self.inventory;",
                    "    self.drop(40, true).then(",
                    "      () => neo.__test.report('playerguard', false,",
                    "          'the drop resolved but should have rejected'),",
                    "      (e) => neo.__test.report('playerguard',",
                    "          String(e).indexOf('container menu is open') >= 0,",
                    "          'rejected with: ' + e));",
                    "  } catch (err) {",
                    "    neo.__test.report('playerguard',",
                    "        String(err).indexOf('container menu is open') >= 0,",
                    "        'sync-error: ' + err);",
                    "  }",
                    "});",
                    ""));
            e2e.loadScript(dir.resolve("scripts").resolve("playerguard.js"));
            e2e.adapter().lifecyclePort().fireGameStart();
            e2e.awaitSettle();

            TestBridge.Report report = e2e.bridge().get("playerguard");
            assertTrue(report != null && report.pass(),
                    "report was: " + report + " reports=" + e2e.bridge().all()
                            + " errors=" + e2e.scriptErrors());
            assertTrue(stub.actions().isEmpty(),
                    "no click may reach the port: " + stub.actions());
        }
    }
}
