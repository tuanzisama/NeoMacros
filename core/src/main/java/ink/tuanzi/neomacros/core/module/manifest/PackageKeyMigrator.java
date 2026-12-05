package ink.tuanzi.neomacros.core.module.manifest;

import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import ink.tuanzi.neomacros.core.storage.ModuleStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Moves the host-side state of a package from its legacy bare-name key to
 * the package id. Before the package id became the runtime key, the enable
 * intent ({@code core.autoload}), the key override ({@code core.keybinds}),
 * and the storage file were all keyed by the manifest {@code name}; they
 * follow the package id the first time the package is discovered, so an
 * upgrade keeps the player's enable choices, rebound keys, and stored data.
 * This migrates player data, not the package format: nothing inside the
 * package folder is touched, so marketplace install records stay valid.
 *
 * <p>An idempotent no-op once every installed package has been seen: the
 * tables only change when a legacy key is still present.</p>
 */
public final class PackageKeyMigrator {

    /** The tables one move touched; the config tables need a save afterwards. */
    public record Result(boolean autoload, boolean keybinds, boolean storage) {

        /** Whether a persisted config table changed and the caller should save the config. */
        public boolean configChanged() {
            return autoload || keybinds;
        }

        /** Whether anything at all moved. */
        public boolean changed() {
            return autoload || keybinds || storage;
        }
    }

    /** One move that found nothing to do. */
    public static final Result NOTHING = new Result(false, false, false);

    private final CoreOptions options;
    private final Path storageDir;
    private final Consumer<String> warn;
    /** Package ids whose state was already moved in this session. */
    private final Set<String> visited = ConcurrentHashMap.newKeySet();

    /** Creates the migrator over the live core options and the per-package storage directory. */
    public PackageKeyMigrator(CoreOptions options, Path storageDir, Consumer<String> warn) {
        this.options = options;
        this.storageDir = storageDir;
        this.warn = warn;
    }

    /**
     * Discovery hook: moves the state of every valid entry the first time
     * the package is seen in this session. Returns true when a config table
     * changed and the caller should save the config.
     */
    public boolean onDiscovered(Collection<ScriptEntry> entries) {
        boolean configChanged = false;
        for (ScriptEntry entry : entries) {
            if (visited.add(entry.id())) {
                configChanged |= move(entry.manifest().name(), entry.id()).configChanged();
            }
        }
        return configChanged;
    }

    /**
     * Folder-migration hook, called when a legacy folder just received its
     * package id ({@link PackageIdMigrator}): its state may still sit under
     * the raw pre-slug name as well as under the slug. Same return contract
     * as {@link #onDiscovered}.
     */
    public boolean onFolderMigrated(String oldName, String newName, String packageId) {
        visited.add(packageId);
        boolean configChanged = move(oldName, packageId).configChanged();
        configChanged |= move(newName, packageId).configChanged();
        return configChanged;
    }

    /**
     * Moves one legacy key onto the package id. An entry already present
     * under the package id wins: the legacy copy is a stale duplicate and is
     * dropped. The storage file only moves when the target does not exist
     * (an unreadable move is reported and leaves both files in place).
     */
    public Result move(String legacyKey, String packageId) {
        if (legacyKey == null || legacyKey.isBlank() || legacyKey.equals(packageId)) {
            return NOTHING;
        }
        return new Result(
                moveTable(options.autoload, legacyKey, packageId, next -> options.autoload = next),
                moveTable(options.keybinds, legacyKey, packageId, next -> options.keybinds = next),
                moveStorage(legacyKey, packageId));
    }

    /**
     * Moves one entry between the keys of a persisted table with a
     * copy-on-write swap (concurrent readers never see a half-updated map).
     */
    private static <V> boolean moveTable(Map<String, V> table, String legacyKey, String packageId,
                                         java.util.function.Consumer<Map<String, V>> install) {
        if (table == null || !table.containsKey(legacyKey)) {
            return false;
        }
        Map<String, V> next = new LinkedHashMap<>(table);
        V value = next.remove(legacyKey);
        if (value != null) {
            next.putIfAbsent(packageId, value);
        }
        install.accept(next);
        return true;
    }

    /** Renames the legacy storage file onto the package id file when the target is free. */
    private boolean moveStorage(String legacyKey, String packageId) {
        Path from = storageDir.resolve(ModuleStorage.fileNameFor(legacyKey));
        Path to = storageDir.resolve(ModuleStorage.fileNameFor(packageId));
        if (!Files.isRegularFile(from) || Files.exists(to)) {
            return false;
        }
        try {
            Files.move(from, to);
            return true;
        } catch (IOException e) {
            warn.accept("cannot migrate storage '" + from.getFileName() + "' to '"
                    + to.getFileName() + "': " + e.getMessage());
            return false;
        }
    }
}
