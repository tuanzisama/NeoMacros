package ink.tuanzi.neomacros.core.api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The keybind registry: the host's memory of every key binding packages
 * registered through {@code neo.input.bindKey}, persisted beside the config
 * as {@code keybinds.json}.
 *
 * <p>Vanilla restores a rebound key only for mappings that exist when it
 * loads {@code options.txt}. A package registers its keys in code, at load
 * time — too late. The registry closes that gap: the host pre-registers
 * every remembered mapping during client init, before vanilla reads its
 * options, and a package's later {@code bindKey} call simply re-attaches to
 * the mapping the player already sees. That is why {@link #put} runs on
 * every bind (not only the first): the remembered default key is what tells
 * a later bind whether the player is still on the package's old default.</p>
 *
 * <p>Entries are never removed by an unload or a reload — only when the
 * package is deleted ({@link #forgetPackage}) or no longer exists on disk.</p>
 */
public final class KeybindRegistryStore {

    /** One remembered binding: the package, its name, the default key, and the options it was bound with. */
    public record Entry(String packageId, String name, String key, String on,
                        List<String> modifiers, String label) {

        public Entry {
            Objects.requireNonNull(packageId, "packageId");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(key, "key");
            on = on == null || on.isBlank() ? "keypress" : on;
            modifiers = modifiers == null ? List.of() : List.copyOf(modifiers);
            label = label == null ? "" : label;
        }

        /** The stable id of the binding: {@code <package_id>/<name>}. */
        public String id() {
            return packageId + "/" + name;
        }

        /** The vanilla mapping name: {@code neomacros.key.<package_id>.<name>}. */
        public String translationKey() {
            return "neomacros.key." + packageId + "." + name;
        }

        /** The vanilla mapping name of a binding: {@code neomacros.key.<package_id>.<name>}. */
        public static String translationKeyOf(String packageId, String name) {
            return "neomacros.key." + packageId + "." + name;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private final Consumer<String> warn;
    /** By binding id, in first-registration order. */
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    private KeybindRegistryStore(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
    }

    /**
     * Loads the registry from {@code file}. A missing file is an empty
     * registry; an unreadable one is reported and starts empty (nothing is
     * lost beyond the pre-registration of keys until the packages rebind).
     */
    public static KeybindRegistryStore load(Path file, Consumer<String> warn) {
        KeybindRegistryStore store = new KeybindRegistryStore(file, warn);
        if (!Files.isRegularFile(file)) {
            return store;
        }
        try {
            JsonObject root = JsonParser.parseString(
                    Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement element : root.getAsJsonArray("bindings")) {
                JsonObject entry = element.getAsJsonObject();
                store.entries.put(entry.get("id").getAsString(), new Entry(
                        entry.get("packageId").getAsString(),
                        entry.get("name").getAsString(),
                        entry.get("key").getAsString(),
                        entry.has("on") ? entry.get("on").getAsString() : "keypress",
                        entry.has("modifiers") ? strings(entry.getAsJsonArray("modifiers")) : List.of(),
                        entry.has("label") ? entry.get("label").getAsString() : ""));
            }
        } catch (RuntimeException | IOException e) {
            warn.accept("cannot read the keybind registry " + file + ": " + e.getMessage()
                    + "; starting from an empty registry");
            store.entries.clear();
        }
        return store;
    }

    /** A registry that is not persisted (tests and bare harnesses). */
    public static KeybindRegistryStore inMemory() {
        return new KeybindRegistryStore(null, line -> { });
    }

    /** Every remembered binding, in first-registration order. */
    public synchronized List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    /** The binding {@code name} of {@code packageId}, when remembered. */
    public synchronized Optional<Entry> find(String packageId, String name) {
        return Optional.ofNullable(entries.get(packageId + "/" + name));
    }

    /** Remembers (or refreshes) one binding and persists the registry. */
    public synchronized void put(Entry entry) {
        entries.put(entry.id(), entry);
        save();
    }

    /** Forgets every binding of one package (the package was deleted) and persists. */
    public synchronized void forgetPackage(String packageId) {
        String prefix = packageId + "/";
        boolean changed = entries.keySet().removeIf(id -> id.startsWith(prefix));
        if (changed) {
            save();
        }
    }

    /** Forgets every binding whose package is not in {@code packageIds}; returns whether anything went. */
    public synchronized boolean retainPackages(Collection<String> packageIds) {
        boolean changed = entries.values().removeIf(entry -> !packageIds.contains(entry.packageId()));
        if (changed) {
            save();
        }
        return changed;
    }

    private void save() {
        if (file == null) {
            return;
        }
        JsonArray bindings = new JsonArray();
        for (Entry entry : entries.values()) {
            JsonObject json = new JsonObject();
            json.addProperty("id", entry.id());
            json.addProperty("packageId", entry.packageId());
            json.addProperty("name", entry.name());
            json.addProperty("key", entry.key());
            json.addProperty("on", entry.on());
            JsonArray modifiers = new JsonArray();
            entry.modifiers().forEach(modifiers::add);
            json.add("modifiers", modifiers);
            json.addProperty("label", entry.label());
            bindings.add(json);
        }
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        root.add("bindings", bindings);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn.accept("cannot write the keybind registry " + file + ": " + e.getMessage());
        }
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<>();
        for (JsonElement item : array) {
            out.add(item.getAsString());
        }
        return out;
    }
}
