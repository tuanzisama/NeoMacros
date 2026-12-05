package ink.tuanzi.neomacros.core.api;

import ink.tuanzi.neomacros.doc.api.ApiClass;
import ink.tuanzi.neomacros.doc.api.ApiClassKind;
import ink.tuanzi.neomacros.doc.api.ApiModule;
import ink.tuanzi.neomacros.doc.api.ApiLoader;
import ink.tuanzi.neomacros.doc.api.ApiMC;
import ink.tuanzi.neomacros.doc.api.ApiOptional;
import ink.tuanzi.neomacros.doc.api.ApiReadOnly;
import ink.tuanzi.neomacros.doc.api.ApiSince;
import ink.tuanzi.neomacros.doc.api.ApiType;
import ink.tuanzi.neomacros.core.api.ScriptHandle;
import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.module.LoadedModule;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The {@code neo.input} module: package key bindings (surfaced in the
 * vanilla controls menu, the player's own choice of key surviving
 * restarts), mouse wheel events, and key injection
 * ({@code press/release/hold/set}).
 *
 * @zh {@code neo.input}：包的按键绑定（显示在原版控制设置中，玩家改过的键在重启后保留）、鼠标滚轮事件与按键注入（{@code press/release/hold/set}）。
 */
@ApiModule(name = "input", category = "输入")
@ApiSince("0.1.0")
@ApiMC("*")
@ApiLoader("*")
public final class InputApi {

    /** Binding names inside one package. */
    private static final java.util.regex.Pattern BINDING_NAME =
            java.util.regex.Pattern.compile("^[a-z0-9_]{1,64}$");

    /** The trigger edges a binding can fire on. */
    private static final List<String> EDGES = List.of("keypress", "keydown", "keyup");

    /** The modifiers a binding can require. */
    private static final List<String> MODIFIERS = List.of("ctrl", "shift", "alt");

    private final InputBridge bridge;
    private final ScheduledExecutorService delayer;
    private final KeybindRegistryStore registry;

    /** Creates the API over the input bridge with an unpersisted keybind registry (tests). */
    public InputApi(InputBridge bridge) {
        this(bridge, defaultDelayer(), KeybindRegistryStore.inMemory());
    }

    /** Creates the API with an explicit delay scheduler (for hold) and an unpersisted registry. */
    public InputApi(InputBridge bridge, ScheduledExecutorService delayer) {
        this(bridge, delayer, KeybindRegistryStore.inMemory());
    }

    /** Creates the API with its delay scheduler and the persisted keybind registry. */
    public InputApi(InputBridge bridge, ScheduledExecutorService delayer, KeybindRegistryStore registry) {
        this.bridge = bridge;
        this.delayer = delayer;
        this.registry = registry;
    }

    private static ScheduledExecutorService defaultDelayer() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, run -> {
            Thread thread = new Thread(run, "neomacros-input-delay");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Binds one key of this package. The binding shows in the vanilla
     * controls menu as {@code neomacros.key.<package_id>.<name>}; the key
     * passed here is only the default. A key the player chose in the
     * controls menu always wins and survives restarts. If a later version
     * of the package changes the default and the player is still on the old
     * one, the binding follows the new default; a player-chosen key is
     * never touched.
     *
     * <p>Binding the same {@code name} twice in one package is an error.
     * The call must come from a package (its entry module or one of its
     * lifecycle hooks), not from the DevTools console.</p>
     *
     * @param name the binding name inside the package, {@code ^[a-z0-9_]{1,64}$}
     * @param keyName the default key in vanilla key-name form, e.g. {@code key.keyboard.j}
     * @param handler called per press with {@code {event, key, code, clicks, modifiers}}
     * @param options {@code {on, modifiers, label}}; see {@link KeybindOptions}
     * @return a subscription; cancel unbinds
     * @zh 绑定本包的一个按键。绑定显示在原版控制设置里；这里传入的键只是默认键，玩家在控制设置里改过的键优先，并且在重启后保留。同一个包重复绑定同名按键会报错。
     * @zh-param name 包内登记名，{@code ^[a-z0-9_]{1,64}$}
     * @zh-param keyName 默认键，原版键名形式，如 {@code key.keyboard.j}
     * @zh-param handler 每次触发调用，收到 {@code {event, key, code, clicks, modifiers}}
     * @zh-param options {@code {on, modifiers, label}}，见 {@link KeybindOptions}
     * @zh-return 订阅句柄，cancel 解绑
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    public Subscription bindKey(String name, String keyName, Consumer<Object> handler,
                                @ApiType("KeybindOptions") java.util.Map<String, Object> options) {
        LoadedModule owner = LoadTracker.current();
        if (owner == null) {
            throw new IllegalArgumentException("neo.input.bindKey must be called from a package,"
                    + " not from the DevTools console");
        }
        if (name == null || !BINDING_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("bindKey: the binding name must be 1-64 characters"
                    + " of [a-z0-9_], got '" + name + "'");
        }
        if (keyName == null || keyName.isBlank()) {
            throw new IllegalArgumentException("bindKey: keyName is required (a vanilla key name"
                    + " such as key.keyboard.j)");
        }
        // Every argument is validated before the name is claimed, so a
        // rejected bind leaves nothing behind.
        KeybindOptions opts = KeybindOptions.of(options);
        if (owner.suppressRegistration("neo.input.bindKey")) {
            return new Subscription(() -> { });
        }
        if (!owner.claimKeybinding(name)) {
            throw new IllegalArgumentException("bindKey: '" + name + "' is already bound by this"
                    + " package (cancel the first binding before binding the name again)");
        }
        String translationKey = KeybindRegistryStore.Entry.translationKeyOf(owner.id(), name);
        try {
            KeybindRegistryStore.Entry remembered = registry.find(owner.id(), name).orElse(null);
            String current = bridge.currentKey(translationKey);
            if (current == null) {
                // First time in this installation: register now and remember it,
                // so the next client start pre-registers it before vanilla loads
                // its options and the player's choice of key can be restored.
                bridge.ensureKeyMapping(translationKey, keyName);
            } else if (remembered != null && current.equals(remembered.key())
                    && !current.equals(keyName)) {
                // The package changed its default and the player still sits on
                // the old default: follow. A player-chosen key is left alone.
                bridge.rebindKeyMapping(translationKey, keyName);
            }
            registry.put(new KeybindRegistryStore.Entry(owner.id(), name, keyName, opts.on(),
                    opts.modifiers(), opts.label()));
            bridge.labelKeyMapping(translationKey, opts.label());
            bridge.attachKeyHandler(translationKey, press -> handler.accept(pressOf(press)),
                    opts.on(), opts.modifiers());
        } catch (RuntimeException e) {
            owner.releaseKeybinding(name);
            throw e;
        }
        owner.onRelease(() -> bridge.releaseKeyHandler(translationKey));
        return new Subscription(() -> {
            owner.releaseKeybinding(name);
            bridge.releaseKeyHandler(translationKey);
        });
    }

    /** The handler payload: the same shape a manifest key binding used to pass to {@code startup}. */
    private static Map<String, Object> pressOf(ink.tuanzi.neomacros.port.model.KeyPress press) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("event", press.event());
        payload.put("key", press.key());
        payload.put("code", press.code());
        payload.put("clicks", press.clicks());
        payload.put("modifiers", press.modifiers());
        return payload;
    }

    /**
     * Subscribes to mouse wheel scroll; the value is the scroll offset
     * (positive = wheel up).
     *
     * @zh 订阅鼠标滚轮事件；正值表示向上滚动。
     */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiType("Promise<void>")
    public CompletableFuture<Void> onScroll(java.util.function.DoubleConsumer sink) {
        bridge.onScroll(sink);
        return CompletableFuture.completedFuture(null);
    }

    /** Cancels a subscription returned by {@link #bindKey}.
     * @zh 取消 {@link #bindKey} 返回的订阅。 */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    public void unregister(@ApiType("InputSubscription") Object handle) {
        if (handle instanceof Subscription subscription) {
            subscription.cancel();
        }
    }

    /**
     * Injects one raw key press (down edge).
     *
     * @zh 注入一个原始按键的按下沿。
     */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    public void press(String keyName) {
        bridge.injectKey(keyName, true);
    }

    /**
     * Injects one raw key release (up edge).
     *
     * @zh 注入一个原始按键的松开沿。
     */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    public void release(String keyName) {
        bridge.injectKey(keyName, false);
    }

    /**
     * Holds a raw key down for the given duration, then releases; the
     * promise resolves after the release.
     *
     * @zh 按住一个原始按键指定毫秒后松开；Promise 在松开后落定。
     */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiType("Promise<void>")
    public CompletableFuture<Void> hold(String keyName, long millis) {
        bridge.injectKey(keyName, true);
        CompletableFuture<Void> done = new CompletableFuture<>();
        delayer.schedule(() -> {
            try {
                bridge.injectKey(keyName, false);
            } finally {
                done.complete(null);
            }
        }, millis, TimeUnit.MILLISECONDS);
        return done;
    }

    /**
     * Injects one keybind state by bind name ({@code key.use} and friends),
     * as if the user pressed the bound input.
     *
     * @zh 按键位绑定名（如 key.use）注入按下/松开状态。
     */
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    public void set(String bindName, boolean down) {
        bridge.injectBind(bindName, down);
    }

    /**
     * The vanilla keybind rows as {@code [{name, key}]} in registration
     * order; {@code key} is the friendly label of the bound key.
     *
     * @zh 原版键位表 {@code [{name, key}]}，按注册顺序；{@code key} 为绑定键的友好名称。
     */
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public java.util.List<ink.tuanzi.neomacros.port.model.KeybindData> getKeybinds() {
        return bridge.keybinds();
    }

    /**
     * Rebinds one vanilla keybind to the key description
     * ({@code key.keyboard.w} form).
     *
     * @zh 重新绑定一个原版键位到按键描述（{@code key.keyboard.w} 形式）。
     * @zh-param bindName 键位绑定名
     * @zh-param keyName 按键描述
     */
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    public void setBind(String bindName, String keyName) {
        bridge.setBind(bindName, keyName);
    }

    /**
     * The vanilla keybind names currently held down.
     *
     * @zh 当前按住的原版键位绑定名数组。
     */
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public java.util.List<String> getPressedKeys() {
        java.util.List<String> down = new java.util.ArrayList<>();
        for (ink.tuanzi.neomacros.port.model.KeybindData bind : bridge.keybinds()) {
            if (bridge.bindDown(bind.name())) {
                down.add(bind.name());
            }
        }
        return down;
    }

    /**
     * Holds the given movement binds down until the returned subscription is
     * cancelled. Recognized keys: {@code forward}, {@code backward},
     * {@code left}, {@code right}, {@code jump}, {@code sneak},
     * {@code sprint}.
     *
     * @zh 按住给定的移动键位，直到取消返回的订阅。识别键：{@code forward}/{@code backward}/{@code left}/{@code right}/{@code jump}/{@code sneak}/{@code sprint}。
     * @zh-param spec 移动键位表
     */
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    public Subscription movement(@ApiType("MovementSpec") java.util.Map<String, Object> spec) {
        if (spec == null) {
            throw new IllegalArgumentException("movement spec is required");
        }
        java.util.List<String> held = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, Object> entry : spec.entrySet()) {
            String bind = MOVEMENT_BINDS.get(entry.getKey());
            if (bind == null) {
                throw new IllegalArgumentException("unknown movement key: " + entry.getKey());
            }
            if (Boolean.TRUE.equals(entry.getValue())
                    || "true".equals(String.valueOf(entry.getValue()))) {
                held.add(bind);
            }
        }
        for (String bind : held) {
            bridge.injectBind(bind, true);
        }
        return new Subscription(() -> {
            for (String bind : held) {
                bridge.injectBind(bind, false);
            }
        });
    }

    /**
     * The movement bind states as {@code {forward, backward, left, right,
     * jump, sneak, sprint}}.
     *
     * @zh 移动键位状态 {@code {forward, backward, left, right, jump, sneak, sprint}}。
     */
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public java.util.Map<String, Boolean> getMovementState() {
        java.util.Map<String, Boolean> view = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, String> entry : MOVEMENT_BINDS.entrySet()) {
            view.put(entry.getKey(), bridge.bindDown(entry.getValue()));
        }
        return view;
    }

    /** The vanilla bind names behind each movement key. */
    private static final java.util.Map<String, String> MOVEMENT_BINDS = java.util.Map.of(
            "forward", "key.forward",
            "backward", "key.back",
            "left", "key.left",
            "right", "key.right",
            "jump", "key.jump",
            "sneak", "key.sneak",
            "sprint", "key.sprint");

    /**
     * One movement-hold spec: each key maps to whether the bind stays held
     * until the subscription is cancelled.
     *
     * @zh 一次按住移动键位的规格：每个键表示对应绑定是否按住到订阅取消。
     */
    @ApiClass(name = "MovementSpec", kind = ApiClassKind.DATA)
    @ApiSince("0.2.0")
    @ApiMC("*")
    @ApiLoader("*")
    public record MovementSpec(
            @ApiOptional Boolean forward,
            @ApiOptional Boolean backward,
            @ApiOptional Boolean left,
            @ApiOptional Boolean right,
            @ApiOptional Boolean jump,
            @ApiOptional Boolean sneak,
            @ApiOptional Boolean sprint) {
    }

    /**
     * The options of {@link #bindKey}: {@code on} is the trigger edge
     * ({@code keypress} by default: vanilla click semantics, repeats while
     * held; {@code keydown} / {@code keyup}: the raw edge, no repeat), every
     * key in {@code modifiers} must be held, and {@code label} is a
     * human-readable name for the binding.
     *
     * @zh {@link #bindKey} 的选项：{@code on} 是触发边沿（缺省 {@code keypress}，原版点击语义，按住会重复触发；{@code keydown} / {@code keyup} 是原始边沿，不重复），{@code modifiers} 列出的修饰键必须全部按住，{@code label} 是给人看的名称。
     */
    @ApiClass(name = "KeybindOptions", kind = ApiClassKind.DATA)
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    public record KeybindOptions(
            @ApiOptional String on,
            @ApiOptional java.util.List<String> modifiers,
            @ApiOptional String label) {

        /** Reads the options from their script form, applying the defaults and validating the values. */
        static KeybindOptions of(java.util.Map<String, Object> options) {
            String on = text(options == null ? null : options.get("on"), "keypress");
            if (!EDGES.contains(on)) {
                throw new IllegalArgumentException("bindKey: options.on must be one of"
                        + " keypress, keydown, keyup but was '" + on + "'");
            }
            List<String> modifiers = new java.util.ArrayList<>();
            Object raw = options == null ? null : options.get("modifiers");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    String modifier = String.valueOf(item).trim().toLowerCase(java.util.Locale.ROOT);
                    if (!MODIFIERS.contains(modifier)) {
                        throw new IllegalArgumentException("bindKey: options.modifiers must be a subset"
                                + " of ctrl, shift, alt but contained '" + item + "'");
                    }
                    if (!modifiers.contains(modifier)) {
                        modifiers.add(modifier);
                    }
                }
            } else if (raw != null) {
                throw new IllegalArgumentException("bindKey: options.modifiers must be a list");
            }
            return new KeybindOptions(on, List.copyOf(modifiers),
                    text(options == null ? null : options.get("label"), ""));
        }

        private static String text(Object value, String fallback) {
            if (value == null) {
                return fallback;
            }
            String text = String.valueOf(value).trim();
            return text.isEmpty() ? fallback : text;
        }
    }

    /** A live registration that can be cancelled.
     * @zh 一条可取消的实时注册。 */
    @ApiClass(name = "InputSubscription", kind = ApiClassKind.HANDLE)
    @ApiSince("0.1.0")
    @ApiMC("*")
    @ApiLoader("*")
    public static final class Subscription implements ScriptHandle {

        private final Runnable cancel;

        Subscription(Runnable cancel) {
            this.cancel = cancel;
        }

        /** Cancels the registration (unbinds / detaches).
         * @zh 取消注册（解绑/分离）。 */
        @ApiSince("0.1.0")
        @ApiMC("*")
        @ApiLoader("*")
        public void cancel() {
            cancel.run();
        }
    }

    /** Engine-facing input bridge implemented by the input port wiring. */
    public interface InputBridge {
        /** Ensures the key mapping exists, bound to {@code key}; an existing mapping is left alone. */
        void ensureKeyMapping(String translationKey, String key);

        /** The vanilla key currently bound to the mapping, or null when there is none. */
        String currentKey(String translationKey);

        /**
         * Moves the mapping onto {@code key}, in a way that survives a
         * restart: the next start must not restore the previous default from
         * the saved options and pass it off as the player's own choice.
         */
        void rebindKeyMapping(String translationKey, String key);

        /** Delivers the mapping's presses to {@code handler}, for its edge and modifiers. */
        void attachKeyHandler(String translationKey,
                              java.util.function.Consumer<ink.tuanzi.neomacros.port.model.KeyPress> handler,
                              String on, java.util.List<String> modifiers);

        /** Detaches the handler; the mapping stays. */
        void releaseKeyHandler(String translationKey);

        /** Gives the mapping its controls-menu label (empty when the package named none). */
        default void labelKeyMapping(String translationKey, String label) {
        }

        void onScroll(java.util.function.DoubleConsumer sink);

        /** Injects one raw key state. */
        void injectKey(String keyName, boolean down);

        /** Injects one keybind state by bind name. */
        void injectBind(String bindName, boolean down);

        /** Returns whether the vanilla keybind is currently held down. */
        boolean bindDown(String bindName);

        /** Returns the vanilla keybind rows in registration order. */
        java.util.List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds();

        /** Rebinds one vanilla keybind to the key description. */
        void setBind(String bindName, String keyName);
    }
}
