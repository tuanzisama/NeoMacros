package ink.tuanzi.neomacros.core.module;

import ink.tuanzi.neomacros.core.api.KeybindRegistryStore;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * What the packages registered at runtime, as the host sees it right now:
 * the exported lifecycle hooks, the key bindings, the event subscriptions,
 * the client commands, and the declared dependencies of each package. The
 * manifest declares no trigger any more, so this is the one place that can
 * answer "what does this package hook into" — authoritative once the
 * package is loaded.
 */
public final class RuntimeRegistry {

    /** One remembered key binding of a package; {@code attached} tells whether its handler is on right now. */
    public record Keybinding(String packageId, String name, String key, String on,
                             List<String> modifiers, String label, boolean attached) {

        /** The stable id of the binding: {@code <package_id>/<name>}. */
        public String id() {
            return packageId + "/" + name;
        }
    }

    /** One event subscription a loaded package holds. */
    public record EventSubscription(String pattern, boolean wildcard, boolean sync) {
    }

    /** One declared dependency: the version range (and the source, when one is named). */
    public record Dependency(String packageId, String range, String url) {
    }

    /**
     * The runtime state of one package.
     *
     * @param id           the package id
     * @param running      whether the package is loaded right now
     * @param hooks        the lifecycle hooks its entry exports, in lifecycle order
     * @param keybindings  every binding the keybind registry remembers for it
     * @param events       the event subscriptions it holds while loaded
     * @param commands     the client commands it registered while loaded
     * @param dependencies the code dependencies it declares
     * @param services     the service dependencies it declares
     */
    public record PackageState(String id, boolean running, List<String> hooks, List<Keybinding> keybindings,
                               List<EventSubscription> events, List<String> commands,
                               List<Dependency> dependencies, List<Dependency> services) {
    }

    private final ModuleManager modules;
    private final KeybindRegistryStore keybindings;

    /** Creates the registry over the loaded modules and the keybind registry. */
    public RuntimeRegistry(ModuleManager modules, KeybindRegistryStore keybindings) {
        this.modules = modules;
        this.keybindings = keybindings;
    }

    /** The runtime state of the package with the given id, when it was discovered. */
    public Optional<PackageState> packageState(String id) {
        Optional<ScriptEntry> entry = modules.entries().stream()
                .filter(e -> e.id().equals(id)).findFirst();
        if (entry.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(state(entry.get()));
    }

    /** The runtime state of every discovered package, in package id order. */
    public List<PackageState> packages() {
        return modules.entries().stream()
                .sorted(Comparator.comparing(ScriptEntry::id))
                .map(this::state)
                .toList();
    }

    private PackageState state(ScriptEntry entry) {
        String id = entry.id();
        Optional<LoadedModule> loaded = modules.loaded(id);
        List<String> hooks = loaded.map(module -> module.hooks().stream()
                .sorted(Comparator.comparingInt(hook -> hook.ordinal()))
                .map(LifecycleHook::export).toList()).orElse(List.of());
        List<Keybinding> bindings = new ArrayList<>();
        for (KeybindRegistryStore.Entry binding : keybindings.entries()) {
            if (binding.packageId().equals(id)) {
                bindings.add(new Keybinding(binding.packageId(), binding.name(), binding.key(),
                        binding.on(), binding.modifiers(), binding.label(),
                        loaded.map(module -> module.keybindings().contains(binding.name())).orElse(false)));
            }
        }
        List<EventSubscription> events = loaded.map(module -> module.eventSubscriptions().stream()
                .map(subscription -> new EventSubscription(
                        subscription.pattern(), subscription.isWildcard(), subscription.isSync()))
                .toList()).orElse(List.of());
        List<String> commands = loaded.map(module -> module.commands().stream().sorted().toList())
                .orElse(List.of());
        MacroManifest manifest = entry.manifest();
        return new PackageState(id, loaded.isPresent(), hooks, List.copyOf(bindings), events, commands,
                manifest.dependencies().entrySet().stream()
                        .map(e -> new Dependency(e.getKey(), e.getValue().range(), e.getValue().url())).toList(),
                manifest.services().entrySet().stream()
                        .map(e -> new Dependency(e.getKey(), e.getValue().range(), e.getValue().url())).toList());
    }

    /** Every remembered key binding, in first-registration order. */
    public List<Keybinding> keybindings() {
        List<Keybinding> out = new ArrayList<>();
        for (KeybindRegistryStore.Entry binding : keybindings.entries()) {
            boolean attached = modules.loaded(binding.packageId())
                    .map(module -> module.keybindings().contains(binding.name())).orElse(false);
            out.add(new Keybinding(binding.packageId(), binding.name(), binding.key(), binding.on(),
                    binding.modifiers(), binding.label(), attached));
        }
        return List.copyOf(out);
    }
}
