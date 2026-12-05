package ink.tuanzi.neomacros.core.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The persisted memory of every {@code bindKey} registration ({@code keybinds.json}). */
class KeybindRegistryStoreTest {

    private static KeybindRegistryStore.Entry entry(String packageId, String name, String key) {
        return new KeybindRegistryStore.Entry(packageId, name, key, null, null, null);
    }

    @Test
    void aMissingFileIsAnEmptyRegistry() {
        KeybindRegistryStore store = KeybindRegistryStore.load(Path.of("nowhere", "keybinds.json"), m -> { });

        assertTrue(store.entries().isEmpty());
        assertFalse(store.retainPackages(List.of()));
    }

    @Test
    void entriesPersistAndLoadBack(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config").resolve("keybinds.json");
        KeybindRegistryStore store = KeybindRegistryStore.load(file, m -> { });

        store.put(new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j",
                "keydown", List.of("alt"), "Toggle the HUD"));
        store.put(entry("someone.else", "main", "key.keyboard.k"));

        KeybindRegistryStore reloaded = KeybindRegistryStore.load(file, m -> { });
        assertEquals(List.of(
                new KeybindRegistryStore.Entry("tuanzi.demo", "toggle", "key.keyboard.j", "keydown",
                        List.of("alt"), "Toggle the HUD"),
                new KeybindRegistryStore.Entry("someone.else", "main", "key.keyboard.k", "keypress",
                        List.of(), "")), reloaded.entries(), "first-registration order survives");
        assertEquals("tuanzi.demo/toggle", reloaded.entries().get(0).id());
        assertEquals("neomacros.key.tuanzi.demo.toggle", reloaded.entries().get(0).translationKey());

        // The file the next client start reads.
        String text = Files.readString(file);
        assertTrue(text.contains("\"schema\": 1"), text);
        assertTrue(text.contains("\"packageId\": \"tuanzi.demo\""), text);
        assertTrue(text.contains("\"name\": \"toggle\""), text);
        assertTrue(text.contains("\"key\": \"key.keyboard.j\""), text);
    }

    @Test
    void findPutAndForgetKeyByPackage(@TempDir Path dir) {
        KeybindRegistryStore store = KeybindRegistryStore.load(dir.resolve("keybinds.json"), m -> { });
        store.put(entry("tuanzi.demo", "toggle", "key.keyboard.j"));
        store.put(entry("tuanzi.demo", "save", "key.keyboard.k"));
        store.put(entry("someone.else", "main", "key.keyboard.k"));

        assertEquals("key.keyboard.j", store.find("tuanzi.demo", "toggle").orElseThrow().key());
        assertTrue(store.find("tuanzi.demo", "main").isEmpty());
        assertTrue(store.find("someone.else", "toggle").isEmpty(), "names are scoped to the package");

        // put refreshes: a new default of the same binding replaces the old entry.
        store.put(entry("tuanzi.demo", "toggle", "key.keyboard.x"));
        assertEquals(3, store.entries().size());
        assertEquals("key.keyboard.x", store.find("tuanzi.demo", "toggle").orElseThrow().key());

        // The prefix of one package id must not catch another.
        store.put(entry("tuanzi.demolition", "boom", "key.keyboard.b"));
        store.forgetPackage("tuanzi.demo");
        assertTrue(store.find("tuanzi.demo", "toggle").isEmpty());
        assertTrue(store.find("tuanzi.demo", "save").isEmpty());
        assertTrue(store.find("tuanzi.demolition", "boom").isPresent(), "a longer id is another package");
        assertTrue(store.find("someone.else", "main").isPresent());
    }

    @Test
    void retainPackagesDropsBindingsOfVanishedPackages(@TempDir Path dir) {
        KeybindRegistryStore store = KeybindRegistryStore.load(dir.resolve("keybinds.json"), m -> { });
        store.put(entry("tuanzi.demo", "toggle", "key.keyboard.j"));
        store.put(entry("someone.gone", "main", "key.keyboard.k"));

        assertTrue(store.retainPackages(List.of("tuanzi.demo", "someone.else")));
        assertEquals(List.of("tuanzi.demo/toggle"), store.entries().stream()
                .map(KeybindRegistryStore.Entry::id).toList());
        assertFalse(store.retainPackages(List.of("tuanzi.demo")), "nothing left to drop");
    }

    @Test
    void anUnreadableFileStartsEmptyWithAWarning(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keybinds.json");
        Files.writeString(file, "{ this is not json");
        List<String> warnings = new ArrayList<>();

        KeybindRegistryStore store = KeybindRegistryStore.load(file, warnings::add);

        assertTrue(store.entries().isEmpty());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("cannot read the keybind registry"), warnings.get(0));
        assertTrue(warnings.get(0).contains("starting from an empty registry"), warnings.get(0));
    }

    @Test
    void anInMemoryRegistryIsNeverWritten() {
        KeybindRegistryStore store = KeybindRegistryStore.inMemory();
        store.put(entry("tuanzi.demo", "toggle", "key.keyboard.j"));
        assertEquals(1, store.entries().size());
    }

    @Test
    void entryDefaultsTheOptionalFields() {
        KeybindRegistryStore.Entry entry = new KeybindRegistryStore.Entry("a.b", "main", "key.keyboard.j",
                " ", null, null);

        assertEquals("keypress", entry.on());
        assertEquals(List.of(), entry.modifiers());
        assertEquals("", entry.label());
        assertEquals("a.b/main", entry.id());
        assertEquals("neomacros.key.a.b.main", KeybindRegistryStore.Entry.translationKeyOf("a.b", "main"));
    }
}
