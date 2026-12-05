package ink.tuanzi.neomacros.fabric;

import ink.tuanzi.neomacros.core.security.PermissionRequests;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import ink.tuanzi.neomacros.adapter.FabricCommandPort;
import ink.tuanzi.neomacros.adapter.MainThread;
import ink.tuanzi.neomacros.adapter.NeomacrosAdapterImpl;
import ink.tuanzi.neomacros.core.NeoMacros;
import ink.tuanzi.neomacros.core.api.ChatApi;
import ink.tuanzi.neomacros.core.api.ThreadApi;
import ink.tuanzi.neomacros.core.api.CommandApi;
import ink.tuanzi.neomacros.core.api.entity.EntityApi;
import ink.tuanzi.neomacros.core.api.EventsApi;
import ink.tuanzi.neomacros.core.api.FsApi;
import ink.tuanzi.neomacros.core.api.InputApi;
import ink.tuanzi.neomacros.core.api.KeybindRegistryStore;
import ink.tuanzi.neomacros.core.api.NetApi;
import ink.tuanzi.neomacros.core.api.PackageApi;
import ink.tuanzi.neomacros.core.api.PerformanceApi;
import ink.tuanzi.neomacros.core.api.player.PlayerApi;
import ink.tuanzi.neomacros.core.api.ScriptApiEnvironment;
import ink.tuanzi.neomacros.core.api.StorageApi;
import ink.tuanzi.neomacros.core.api.world.WorldApi;
import ink.tuanzi.neomacros.core.api.bindgen.BindingRegistry;
import ink.tuanzi.neomacros.core.api.bindgen.PermissionView;
import ink.tuanzi.neomacros.core.config.ConfigManager;
import ink.tuanzi.neomacros.core.config.CoreOptions;
import ink.tuanzi.neomacros.core.event.EventBus;
import ink.tuanzi.neomacros.core.event.EventCatalog;
import ink.tuanzi.neomacros.core.event.PortEventWiring;
import ink.tuanzi.neomacros.core.event.ProductionEventSet;
import ink.tuanzi.neomacros.core.event.SyncWatchdog;
import ink.tuanzi.neomacros.core.module.ActivationTable;
import ink.tuanzi.neomacros.core.module.ConfigVersionTable;
import ink.tuanzi.neomacros.core.module.LoadedModule;
import ink.tuanzi.neomacros.core.module.ModuleManager;
import ink.tuanzi.neomacros.core.module.ScriptEntry;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;
import ink.tuanzi.neomacros.core.module.legacy.LegacyMigrator;
import ink.tuanzi.neomacros.core.runtime.ScriptEngine;
import ink.tuanzi.neomacros.core.runtime.ScriptRuntime;
import ink.tuanzi.neomacros.core.security.TrustManager;
import ink.tuanzi.neomacros.core.thread.ScriptThreadPool;
import ink.tuanzi.neomacros.engine.GraalJsEngine;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

/**
 * Fabric client entrypoint: assembles the script runtime for this node
 * (engine, adapter ports, event framework, threading), prepares the macros
 * folder layout with first-install examples, wires manifest key bindings,
 * and registers the root {@code /neomacros} client command.
 */
public final class NeoMacrosFabric implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger(NeoMacros.MOD_ID);

    private static ScriptRuntime runtime;
    private static ConfigManager configManager;
    private static CoreOptions options;
    private static Path configDir;
    private static Path macrosDir;
    private static ModuleManager modules;
    private static NeomacrosAdapterImpl adapter;
    private static TrustManager trustManager;
    private static ink.tuanzi.neomacros.core.security.PermissionRequests permissionRequests;
    private static boolean quitOnDone;
    private static ink.tuanzi.neomacros.core.task.TaskRegistry tasks;
    private static ink.tuanzi.neomacros.fabric.web.WebService webService;
    private static ink.tuanzi.neomacros.fabric.mcp.McpService mcpService;
    private static ink.tuanzi.neomacros.fabric.web.WebRuntime webRuntime;
    private static ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService marketplaceService;
    private static ink.tuanzi.neomacros.fabric.update.UpdateChecker updateChecker;
    /** Which packages the host may load on its own (shared with the panel backend). */
    private static ActivationTable activation;
    /** The service channel's registry (shared with the panel backend). */
    private static ink.tuanzi.neomacros.core.runtime.ServiceRegistry serviceRegistryInstance;
    /** Every key binding packages registered, remembered across sessions. */
    private static KeybindRegistryStore keybindRegistry;

    /**
     * The version string this install actually runs (channel-suffixed, e.g.
     * {@code 0.1.0-dev.123+abc1234}), resolved from the fabric.mod.json
     * metadata the build stamps; {@link NeoMacros#VERSION} stays the plain
     * baseline fallback.
     */
    private static String runtimeVersion = NeoMacros.VERSION;

    @Override
    public void onInitializeClient() {
        LOGGER.info("NeoMacros bootstrap");
        runtimeVersion = FabricLoader.getInstance()
                .getModContainer(NeoMacros.MOD_ID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse(NeoMacros.VERSION);
        configDir = FabricLoader.getInstance().getConfigDir().resolve(NeoMacros.CONFIG_DIR_NAME);
        // Carry a pre-rename options.json over so player settings survive.
        Path configFile = configDir.resolve("config.json");
        Path legacyConfigFile = configDir.resolve("options.json");
        if (!Files.exists(configFile) && Files.exists(legacyConfigFile)) {
            try {
                Files.move(legacyConfigFile, configFile);
                LOGGER.info("neomacros: migrated options.json to config.json");
            } catch (IOException e) {
                LOGGER.warn("neomacros: cannot migrate options.json to config.json: {}",
                        e.getMessage());
            }
        }
        configManager = new ConfigManager(configFile,
                message -> LOGGER.warn("neomacros config: {}", message));
        options = new CoreOptions();
        configManager.register(options);
        configManager.load();
        configManager.createIfMissing();
        // The hosted panel moved from neomacro-editor to neomacros-editor:
        // configs still holding the retired default follow the rename so the
        // CORS echo and deep links keep working without a manual edit. A
        // customized URL is left untouched.
        if (options.web.panelUrl != null && options.web.panelUrl.strip()
                .equals("https://neomacro-editor.tuanzi.ink")) {
            options.web.panelUrl =
                    ink.tuanzi.neomacros.core.config.WebSettings.DEFAULT_PANEL_URL;
            configManager.save();
        }
        // The packet hub reads packetIgnore off this instance on every fire,
        // so config reloads take effect without re-binding (G-002 §3).
        ink.tuanzi.neomacros.adapter.PacketHub.configure(options);

        macrosDir = options.macrosDir.isEmpty()
                ? configDir.resolve("macros") : Path.of(options.macrosDir);
        keybindRegistry = KeybindRegistryStore.load(configDir.resolve("keybinds.json"),
                message -> LOGGER.warn("neomacros keybinds: {}", message));
        boolean seeded = ExampleSeeder.ensureLayout(macrosDir,
                message -> LOGGER.info("neomacros: {}", message));
        if (!seeded) {
            noteLegacyScriptsDir();
        }

        adapter = new NeomacrosAdapterImpl();
        var catalog = new EventCatalog();
        // Explicit registration: the classpath scanner cannot see mod classes
        // in nested-jar deployments (java.class.path is not mod-resolved), so
        // the event list comes from the shared production set. Keep in sync
        // with core/event/def.
        catalog.registerAll(ProductionEventSet.records());
        var pool = new ScriptThreadPool(Runtime.getRuntime().availableProcessors());
        var bus = new EventBus(catalog, pool.workers());
        // Behind the packet hub's hasDispatchTarget fast path (G-002 §3).
        ink.tuanzi.neomacros.adapter.PacketHub.bind(bus);
        var registry = new BindingRegistry(mcVersion());

        var ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "neomacros-io");
            thread.setDaemon(true);
            return thread;
        });
        registry.registerAll(java.util.List.of(
                EventsApi.class, ThreadApi.class, ChatApi.class, StorageApi.class,
                PerformanceApi.class,
                WorldApi.class, EntityApi.class, PlayerApi.class,
                ink.tuanzi.neomacros.core.api.client.ClientApi.class,
                PackageApi.class));
        registry.registerInstance(new ink.tuanzi.neomacros.core.api.reflect.ReflectApi(
                ink.tuanzi.neomacros.adapter.FabricClassResolver::resolve));
        registry.registerInstance(
                new ink.tuanzi.neomacros.core.api.java.JavaApi(
                        ink.tuanzi.neomacros.adapter.FabricClassResolver::resolve,
                        NeoMacrosFabric::wrapRaw));
        
        registry.registerGuestType("Entity", EntityApi.Entity.class);
        registry.registerGuestType("Player", PlayerApi.Player.class);
        registry.registerGuestType("LocalPlayer", PlayerApi.LocalPlayer.class);
        registry.registerGuestType("Options",
                ink.tuanzi.neomacros.core.api.client.ClientApi.Options.class);
        registry.registerGuestType("VideoOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.VideoOptions.class);
        registry.registerGuestType("SkinOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.SkinOptions.class);
        registry.registerGuestType("MusicOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.MusicOptions.class);
        registry.registerGuestType("ControlOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.ControlOptions.class);
        registry.registerGuestType("ChatOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.ChatOptions.class);
        registry.registerGuestType("AccessibilityOptions",
                ink.tuanzi.neomacros.core.api.client.ClientApi.AccessibilityOptions.class);
        for (var descriptor : catalog.all()) {
            registry.registerEventType(descriptor.name(), descriptor.cancellable(), descriptor.direction());
        }

        registry.registerGuestType("Pos2D", ink.tuanzi.neomacros.core.api.types.Pos2D.class);
        registry.registerGuestType("Pos3D", ink.tuanzi.neomacros.core.api.types.Pos3D.class);
        registry.registerGuestType("ChunkPos", ink.tuanzi.neomacros.core.api.types.ChunkPos.class);
        registry.registerGuestType("BlockPos", ink.tuanzi.neomacros.core.api.types.BlockPos.class);
        registry.registerGuestType("Block", ink.tuanzi.neomacros.core.api.types.Block.class);
        registry.registerGuestType("BlockState", ink.tuanzi.neomacros.core.api.types.BlockState.class);
        registry.registerGuestType("RayHit", ink.tuanzi.neomacros.core.api.types.RayHit.class);
        registry.registerGuestType("ItemStack", ink.tuanzi.neomacros.core.api.types.ItemStack.class);
        registry.registerGuestType("ItemStackBuilder", ink.tuanzi.neomacros.core.api.types.ItemStackBuilder.class);
        registry.registerGuestType("Enchantment", ink.tuanzi.neomacros.core.api.types.Enchantment.class);
        registry.registerGuestType("Image", ink.tuanzi.neomacros.core.api.types.Image.class);
        registry.registerGuestType("CustomImage", ink.tuanzi.neomacros.core.api.types.CustomImage.class);
        registry.registerGuestType("HudLayer", ink.tuanzi.neomacros.core.api.render.HudLayer.class);
        registry.registerGuestType("Texture", ink.tuanzi.neomacros.core.api.types.Texture.class);
        registry.registerGuestType("Draw2DElement", ink.tuanzi.neomacros.core.api.render.components.Draw2DElement.class);
        registry.registerGuestType("Draw2DText", ink.tuanzi.neomacros.core.api.render.components.Draw2DText.class);
        registry.registerGuestType("Draw2DRect", ink.tuanzi.neomacros.core.api.render.components.Draw2DRect.class);
        registry.registerGuestType("Draw2DLine", ink.tuanzi.neomacros.core.api.render.components.Draw2DLine.class);
        registry.registerGuestType("Draw2DImage", ink.tuanzi.neomacros.core.api.render.components.Draw2DImage.class);
        registry.registerGuestType("Draw2DItem", ink.tuanzi.neomacros.core.api.render.components.Draw2DItem.class);
        registry.registerGuestType("Draw3D", ink.tuanzi.neomacros.core.api.render.Draw3D.class);
        registry.registerGuestType("Box", ink.tuanzi.neomacros.core.api.render.components3d.Box.class);
        registry.registerGuestType("Line3D", ink.tuanzi.neomacros.core.api.render.components3d.Line3D.class);
        registry.registerGuestType("RenderElement3D",
                ink.tuanzi.neomacros.core.api.render.components3d.RenderElement3D.class);
        registry.registerGuestType("Surface", ink.tuanzi.neomacros.core.api.render.components3d.Surface.class);
        registry.registerGuestType("TraceLine", ink.tuanzi.neomacros.core.api.render.components3d.TraceLine.class);
        registry.registerGuestType("EntityTraceLine",
                ink.tuanzi.neomacros.core.api.render.components3d.EntityTraceLine.class);
        registry.registerGuestType("PacketBuffer",
                ink.tuanzi.neomacros.core.api.types.PacketBuffer.class);
        registry.registerGuestType("FileHandle",
                ink.tuanzi.neomacros.core.api.FsApi.FileHandle.class);
        registry.registerGuestType("Ws", ink.tuanzi.neomacros.core.api.NetApi.Ws.class);
        registry.registerGuestType("ReflectClass",
                ink.tuanzi.neomacros.core.api.reflect.ReflectClass.class);
        registry.registerGuestType("ReflectField",
                ink.tuanzi.neomacros.core.api.reflect.ReflectField.class);
        registry.registerGuestType("ReflectMethod",
                ink.tuanzi.neomacros.core.api.reflect.ReflectMethod.class);
        registry.registerGuestType("ReflectConstructor",
                ink.tuanzi.neomacros.core.api.reflect.ReflectConstructor.class);
        registry.registerGuestType("MobEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.MobEntity.class);
        registry.registerGuestType("AnimalEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AnimalEntity.class);
        registry.registerGuestType("TamableAnimalEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.TamableAnimalEntity.class);
        registry.registerGuestType("SheepEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SheepEntity.class);
        registry.registerGuestType("WolfEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WolfEntity.class);
        registry.registerGuestType("CatEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CatEntity.class);
        registry.registerGuestType("VillagerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.VillagerEntity.class);
        registry.registerGuestType("CreeperEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CreeperEntity.class);
        registry.registerGuestType("ZombieEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ZombieEntity.class);
        registry.registerGuestType("PrimedTntEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PrimedTntEntity.class);
        registry.registerGuestType("BatEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.BatEntity.class);
        registry.registerGuestType("MushroomCowEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.MushroomCowEntity.class);
        registry.registerGuestType("AbstractHorseEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractHorseEntity.class);
        registry.registerGuestType("AbstractChestedHorseEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractChestedHorseEntity.class);
        registry.registerGuestType("DonkeyEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.DonkeyEntity.class);
        registry.registerGuestType("EndermanEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.EndermanEntity.class);
        registry.registerGuestType("HorseEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.HorseEntity.class);
        registry.registerGuestType("IronGolemEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.IronGolemEntity.class);
        registry.registerGuestType("LlamaEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.LlamaEntity.class);
        registry.registerGuestType("PhantomEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PhantomEntity.class);
        registry.registerGuestType("SpiderEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SpiderEntity.class);
        registry.registerGuestType("ChickenEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ChickenEntity.class);
        registry.registerGuestType("GhastEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.GhastEntity.class);
        registry.registerGuestType("OcelotEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.OcelotEntity.class);
        registry.registerGuestType("RabbitEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.RabbitEntity.class);
        registry.registerGuestType("StriderEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.StriderEntity.class);
        registry.registerGuestType("WitherBossEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WitherBossEntity.class);
        registry.registerGuestType("Chunk", ink.tuanzi.neomacros.core.api.types.Chunk.class);
        registry.registerGuestType("FurnaceInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.FurnaceInventory.class);
        registry.registerGuestType("ContainerInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.ContainerInventory.class);
        registry.registerGuestType("RecipeInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.RecipeInventory.class);
        registry.registerGuestType("CraftingInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.CraftingInventory.class);
        registry.registerGuestType("AnvilInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.AnvilInventory.class);
        registry.registerGuestType("EnchantInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.EnchantInventory.class);
        registry.registerGuestType("GrindstoneInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.GrindstoneInventory.class);
        registry.registerGuestType("StonecutterInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.StonecutterInventory.class);
        registry.registerGuestType("SmithingInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.SmithingInventory.class);
        registry.registerGuestType("CartographyInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.CartographyInventory.class);
        registry.registerGuestType("BeaconInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.BeaconInventory.class);
        registry.registerGuestType("BrewingStandInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.BrewingStandInventory.class);
        registry.registerGuestType("VillagerInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.VillagerInventory.class);
        registry.registerGuestType("TradeOffer", ink.tuanzi.neomacros.core.api.player.PlayerApi.TradeOffer.class);
        registry.registerGuestType("HorseInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.HorseInventory.class);
        registry.registerGuestType("LoomInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.LoomInventory.class);
        registry.registerGuestType("CreativeInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.CreativeInventory.class);
        registry.registerGuestType("Abilities", ink.tuanzi.neomacros.core.api.player.PlayerApi.Abilities.class);
        registry.registerGuestType("AxolotlEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AxolotlEntity.class);
        registry.registerGuestType("BeeEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.BeeEntity.class);
        registry.registerGuestType("FoxEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.FoxEntity.class);
        registry.registerGuestType("FrogEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.FrogEntity.class);
        registry.registerGuestType("GoatEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.GoatEntity.class);
        registry.registerGuestType("PandaEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PandaEntity.class);
        registry.registerGuestType("ParrotEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ParrotEntity.class);
        registry.registerGuestType("PolarBearEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PolarBearEntity.class);
        registry.registerGuestType("ShulkerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ShulkerEntity.class);
        registry.registerGuestType("SnowGolemEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SnowGolemEntity.class);
        registry.registerGuestType("TurtleEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.TurtleEntity.class);
        registry.registerGuestType("VexEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.VexEntity.class);
        registry.registerGuestType("WitchEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WitchEntity.class);
        registry.registerGuestType("DolphinEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.DolphinEntity.class);
        registry.registerGuestType("WardenEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WardenEntity.class);
        registry.registerGuestType("DrownedEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.DrownedEntity.class);
        registry.registerGuestType("ZombieVillagerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ZombieVillagerEntity.class);
        registry.registerGuestType("ZombifiedPiglinEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ZombifiedPiglinEntity.class);
        registry.registerGuestType("AllayEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AllayEntity.class);
        registry.registerGuestType("CowEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CowEntity.class);
        registry.registerGuestType("ArmadilloEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ArmadilloEntity.class);
        registry.registerGuestType("CamelEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CamelEntity.class);
        registry.registerGuestType("SnifferEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SnifferEntity.class);
        registry.registerGuestType("AbstractFishEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractFishEntity.class);
        registry.registerGuestType("AbstractSchoolingFishEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractSchoolingFishEntity.class);
        registry.registerGuestType("SalmonEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SalmonEntity.class);
        registry.registerGuestType("CodEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CodEntity.class);
        registry.registerGuestType("PufferfishEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PufferfishEntity.class);
        registry.registerGuestType("TropicalFishEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.TropicalFishEntity.class);
        registry.registerGuestType("PiglinEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PiglinEntity.class);
        registry.registerGuestType("PiglinBruteEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PiglinBruteEntity.class);
        registry.registerGuestType("PillagerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PillagerEntity.class);
        registry.registerGuestType("EvokerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.EvokerEntity.class);
        registry.registerGuestType("WanderingTraderEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WanderingTraderEntity.class);
        registry.registerGuestType("EnderDragonEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.EnderDragonEntity.class);
        registry.registerGuestType("BreezeEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.BreezeEntity.class);
        registry.registerGuestType("CreakingEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.CreakingEntity.class);
        registry.registerGuestType("ArmorStandEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ArmorStandEntity.class);
        registry.registerGuestType("FallingBlockEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.FallingBlockEntity.class);
        registry.registerGuestType("ItemFrameEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ItemFrameEntity.class);
        registry.registerGuestType("AreaEffectCloudEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AreaEffectCloudEntity.class);
        registry.registerGuestType("ProjectileEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ProjectileEntity.class);
        registry.registerGuestType("AbstractArrowEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractArrowEntity.class);
        registry.registerGuestType("ArrowEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ArrowEntity.class);
        registry.registerGuestType("ThrownTridentEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ThrownTridentEntity.class);
        registry.registerGuestType("WitherSkullEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.WitherSkullEntity.class);
        registry.registerGuestType("FishingHookEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.FishingHookEntity.class);
        registry.registerGuestType("BoatEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.BoatEntity.class);
        registry.registerGuestType("ChestBoatEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ChestBoatEntity.class);
        registry.registerGuestType("AbstractMinecartEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractMinecartEntity.class);
        registry.registerGuestType("MinecartFurnaceEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.MinecartFurnaceEntity.class);
        registry.registerGuestType("MinecartTntEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.MinecartTntEntity.class);
        registry.registerGuestType("EndCrystalEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.EndCrystalEntity.class);
        registry.registerGuestType("InteractionEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.InteractionEntity.class);
        registry.registerGuestType("HangingEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.HangingEntity.class);
        registry.registerGuestType("PaintingEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PaintingEntity.class);
        registry.registerGuestType("DisplayEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.DisplayEntity.class);
        registry.registerGuestType("BlockDisplayEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.BlockDisplayEntity.class);
        registry.registerGuestType("ItemDisplayEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.ItemDisplayEntity.class);
        registry.registerGuestType("TextDisplayEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.TextDisplayEntity.class);
        registry.registerGuestType("SlimeEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SlimeEntity.class);
        registry.registerGuestType("GuardianEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.GuardianEntity.class);
        registry.registerGuestType("AbstractIllagerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.AbstractIllagerEntity.class);
        registry.registerGuestType("SpellcasterIllagerEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.SpellcasterIllagerEntity.class);
        registry.registerGuestType("VindicatorEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.VindicatorEntity.class);
        registry.registerGuestType("PigEntity", ink.tuanzi.neomacros.core.api.entity.SpeciesEntities.PigEntity.class);
        registry.registerGuestType("Component", ink.tuanzi.neomacros.core.api.types.Component.class);
        registry.registerGuestType("TextComponent", ink.tuanzi.neomacros.core.api.types.TextComponent.class);
        registry.registerGuestType("Inventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.Inventory.class);
        registry.registerGuestType("PlayerInventory", ink.tuanzi.neomacros.core.api.player.PlayerApi.PlayerInventory.class);
        registry.registerGuestType("Recipe", ink.tuanzi.neomacros.core.api.player.PlayerApi.Recipe.class);
        registry.registerGuestType("Screen", ink.tuanzi.neomacros.core.api.player.PlayerApi.Screen.class);
        registry.registerGuestType("BuiltScreen", ink.tuanzi.neomacros.core.api.render.screen.BuiltScreen.class);
        registry.registerGuestType("Widget", ink.tuanzi.neomacros.core.api.render.screen.Widget.class);
        registry.registerGuestType("Button", ink.tuanzi.neomacros.core.api.render.screen.Button.class);
        registry.registerGuestType("ImageButton", ink.tuanzi.neomacros.core.api.render.screen.ImageButton.class);
        registry.registerGuestType("Checkbox", ink.tuanzi.neomacros.core.api.render.screen.Checkbox.class);
        registry.registerGuestType("Slider", ink.tuanzi.neomacros.core.api.render.screen.Slider.class);
        registry.registerGuestType("EditBox", ink.tuanzi.neomacros.core.api.render.screen.EditBox.class);
        registry.registerGuestType("AbstractWidgetBuilder", ink.tuanzi.neomacros.core.api.render.screen.AbstractWidgetBuilder.class);
        registry.registerGuestType("ButtonBuilder", ink.tuanzi.neomacros.core.api.render.screen.ButtonBuilder.class);
        registry.registerGuestType("TexturedButtonBuilder", ink.tuanzi.neomacros.core.api.render.screen.TexturedButtonBuilder.class);
        registry.registerGuestType("CheckBoxBuilder", ink.tuanzi.neomacros.core.api.render.screen.CheckBoxBuilder.class);
        registry.registerGuestType("SliderBuilder", ink.tuanzi.neomacros.core.api.render.screen.SliderBuilder.class);
        registry.registerGuestType("TextFieldBuilder", ink.tuanzi.neomacros.core.api.render.screen.TextFieldBuilder.class);
        registry.registerGuestType("CycleButton", ink.tuanzi.neomacros.core.api.render.screen.CycleButton.class);
        registry.registerGuestType("LockButton", ink.tuanzi.neomacros.core.api.render.screen.LockButton.class);
        registry.registerGuestType("CyclicButtonBuilder", ink.tuanzi.neomacros.core.api.render.screen.CyclicButtonBuilder.class);
        registry.registerGuestType("LockButtonBuilder", ink.tuanzi.neomacros.core.api.render.screen.LockButtonBuilder.class);
        registry.registerGuestType("InventoryScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.InventoryScreen.class);
        registry.registerGuestType("ContainerScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.ContainerScreen.class);
        registry.registerGuestType("ChatScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.ChatScreen.class);
        registry.registerGuestType("SignScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.SignScreen.class);
        registry.registerGuestType("BookEditScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.BookEditScreen.class);
        registry.registerGuestType("BookViewScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.BookViewScreen.class);
        registry.registerGuestType("DialogScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.DialogScreen.class);
        registry.registerGuestType("TitleScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.TitleScreen.class);
        registry.registerGuestType("PauseScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.PauseScreen.class);
        registry.registerGuestType("DeathScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.DeathScreen.class);
        registry.registerGuestType("CreativeScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.CreativeScreen.class);
        registry.registerGuestType("ProgressScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.ProgressScreen.class);
        registry.registerGuestType("DisconnectedScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.DisconnectedScreen.class);
        registry.registerGuestType("WinScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.WinScreen.class);
        registry.registerGuestType("ConfirmScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.ConfirmScreen.class);
        registry.registerGuestType("CommandBlockScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.CommandBlockScreen.class);
        registry.registerGuestType("StructureBlockScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.StructureBlockScreen.class);
        registry.registerGuestType("JigsawScreen", ink.tuanzi.neomacros.core.api.player.PlayerApi.JigsawScreen.class);
        registry.registerGuestType("DialogHandle", ink.tuanzi.neomacros.core.api.player.PlayerApi.DialogHandle.class);
        registry.registerGuestType("ItemEntity", EntityApi.ItemEntity.class);
        registry.registerGuestType("LivingEntity", EntityApi.LivingEntity.class);
        registry.registerInstance(new FsApi(new GameDirFsBridge(), ioExecutor));
        ink.tuanzi.neomacros.core.api.types.CustomImage.installRoot(new ConfigDirFsBridge());
        registry.registerInstance(new NetApi(ioExecutor));
        registry.registerInstance(new ink.tuanzi.neomacros.core.api.HudApi(
                adapter.render(), Minecraft.getInstance()::execute, () -> {
                    var window = Minecraft.getInstance().getWindow();
                    if (window == null) {
                        return new ink.tuanzi.neomacros.port.model.WindowData(0, 0, 0, 0);
                    }
                    return new ink.tuanzi.neomacros.port.model.WindowData(
                            window.getWidth(), window.getHeight(),
                            window.getGuiScaledWidth(), window.getGuiScaledHeight());
                }));
        registry.registerInstance(new ink.tuanzi.neomacros.core.api.render.RenderApi(
                adapter.draw3d()));
        var inputDelayer = new java.util.concurrent.ScheduledThreadPoolExecutor(1, run -> {
            Thread thread = new Thread(run, "neomacros-input-delay");
            thread.setDaemon(true);
            return thread;
        });
        var inputApi = new InputApi(new InputApi.InputBridge() {
            @Override
            public void ensureKeyMapping(String translationKey, String key) {
                adapter.input().ensureKeyMapping(translationKey, key);
            }

            @Override
            public String currentKey(String translationKey) {
                return adapter.input().currentKey(translationKey);
            }

            @Override
            public void rebindKeyMapping(String translationKey, String key) {
                adapter.input().rebindKeyMapping(translationKey, key);
            }

            @Override
            public void labelKeyMapping(String translationKey, String label) {
                adapter.input().labelKeyMapping(translationKey, label);
            }

            @Override
            public void attachKeyHandler(String translationKey,
                                         java.util.function.Consumer<ink.tuanzi.neomacros.port.model.KeyPress> handler,
                                         String on, List<String> modifiers) {
                adapter.input().attachKeyHandler(translationKey, handler, on, modifiers);
            }

            @Override
            public void releaseKeyHandler(String translationKey) {
                adapter.input().releaseKeyHandler(translationKey);
            }

            @Override
            public void onScroll(java.util.function.DoubleConsumer sink) {
                adapter.input().onScroll(sink::accept);
            }

            @Override
            public void injectKey(String keyName, boolean down) {
                adapter.input().injectKey(keyName, down);
            }

            @Override
            public void injectBind(String bindName, boolean down) {
                adapter.input().injectBind(bindName, down);
            }

            @Override
            public boolean bindDown(String bindName) {
                return adapter.input().bindDown(bindName);
            }

            @Override
            public java.util.List<ink.tuanzi.neomacros.port.model.KeybindData> keybinds() {
                return adapter.input().keybinds();
            }

            @Override
            public void setBind(String bindName, String keyName) {
                adapter.input().setBind(bindName, keyName);
            }
        }, inputDelayer, keybindRegistry);
        registry.registerInstance(inputApi);
        registry.promoteRootMembers("thread", java.util.List.of("sleep", "ticks", "nextTick", "runOnMain"));
        ScriptApiEnvironment.install(bus, adapter);
        ScriptApiEnvironment.installStorage(configDir.resolve("storage"));
        // Script console: MC components render through this node's real API,
        // and the plain-text mirror into the logging tree is always on (the
        // web service adds its ring/SSE dispatcher per start).
        ink.tuanzi.neomacros.core.console.ScriptConsole.installComponentView(
                ink.tuanzi.neomacros.adapter.ComponentViews::toChatView);
        ink.tuanzi.neomacros.adapter.ConsoleMirror.install();

        var commandPort = new FabricCommandPort();
        var commandApi = new CommandApi(commandPort);
        registry.registerInstance(commandApi);
        // The service channel: the registry fills as packages that export a
        // service object load; neo.services routes calls through it.
        var serviceRegistry = new ink.tuanzi.neomacros.core.runtime.ServiceRegistry();
        registry.registerInstance(new ink.tuanzi.neomacros.core.api.ServicesApi(serviceRegistry));
        serviceRegistryInstance = serviceRegistry;

        ScriptEngine engine = new GraalJsEngine();
        runtime = new ScriptRuntime(engine, adapter, catalog, bus, pool, options.maxSyncTime);
        var extraIgnores = new java.util.ArrayList<>(EventBus.DEFAULT_WILDCARD_IGNORES);
        extraIgnores.addAll(options.wildcardIgnoresExtra);
        runtime.eventBus().setWildcardIgnores(extraIgnores);

        trustManager = new TrustManager(options);
        // The single pending-decision table: first-load trust prompts and
        // runtime requestPermission calls both queue here, surfaced by the
        // onRequest listener below and settled through the dialog buttons or
        // the /neomacros permission command (one grant semantics everywhere).
        permissionRequests = new ink.tuanzi.neomacros.core.security.PermissionRequests(trustManager);
        registry.registerInstance(
                new ink.tuanzi.neomacros.core.api.PermissionApi(permissionRequests));
        trustManager.onPrompt(prompt -> {
            String packageId = prompt.packageId() != null ? prompt.packageId() : prompt.contentHash();
            String description = prompt.packageId() == null ? ""
                    : entry(prompt.packageId())
                            .map(e -> e.manifest().description()).orElse("");
            permissionRequests.submitLoad(packageId, prompt.contentHash(), description,
                    prompt.requested());
        });

        var viewResolver = new ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver() {
            @Override
            public ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver.ResolvedPermissions resolve(
                    String packageId, List<String> declared) {
                if (declared == null || declared.isEmpty()) {
                    return new ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver.ResolvedPermissions(
                            PermissionView.ALLOW_ALL, null);
                }
                Optional<ScriptEntry> entry = modules.entries().stream()
                        .filter(e -> e.id().equals(packageId))
                        .findFirst();
                if (entry.isEmpty() || !Files.isRegularFile(entry.get().entryFile())) {
                    return new ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver.ResolvedPermissions(
                            PermissionView.DENY_ALL, null);
                }
                try {
                    // The trust hash covers the dependency closure: any file
                    // of a declared dependency changing re-asks the player.
                    // A package without dependencies hashes its entry only,
                    // exactly as before.
                    String hash = trustHash(entry.get());
                    return new ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver.ResolvedPermissions(
                            trustManager.viewFor(packageId, hash, declared), hash);
                } catch (IOException e) {
                    LOGGER.warn("neomacros: cannot hash {} for trust: {}", packageId, e.getMessage());
                    return new ink.tuanzi.neomacros.core.api.bindgen.PermissionViewResolver.ResolvedPermissions(
                            PermissionView.DENY_ALL, null);
                }
            }

            /**
             * The content hash the trust table keys on: the entry source,
             * then every file of every declared dependency (sorted paths) —
             * or just the entry source when nothing is declared.
             */
            private String trustHash(ScriptEntry entry) throws IOException {
                StringBuilder material = new StringBuilder();
                material.append(hashFile(entry.entryFile()));
                Map<String, ScriptEntry> closure;
                try {
                    closure = ink.tuanzi.neomacros.core.module.DependencyResolver.closure(entry,
                            id -> modules.entries().stream()
                                    .filter(e -> e.id().equals(id)).findFirst());
                } catch (RuntimeException e) {
                    // An unresolvable closure fails the load later with its
                    // structured error; trust here covers what is declared.
                    closure = java.util.Map.of();
                }
                for (ScriptEntry dependency : closure.values()) {
                    material.append('|').append(dependency.id()).append('|')
                            .append(dependency.manifest().version());
                    try (Stream<Path> files = Files.walk(dependency.folder())) {
                        List<Path> sorted = files.filter(Files::isRegularFile).sorted().toList();
                        for (Path file : sorted) {
                            material.append('|')
                                    .append(dependency.folder().relativize(file).toString()
                                            .replace('\\', '/'))
                                    .append('|').append(hashFile(file));
                        }
                    }
                }
                return TrustManager.hashOf(material.toString());
            }

            /** The SHA-256 hex of one file's bytes. */
            private String hashFile(Path file) throws IOException {
                java.security.MessageDigest digest;
                try {
                    digest = java.security.MessageDigest.getInstance("SHA-256");
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new IOException("sha-256 unavailable", e);
                }
                byte[] bytes = Files.readAllBytes(file);
                StringBuilder out = new StringBuilder();
                for (byte b : digest.digest(bytes)) {
                    out.append(Character.forDigit((b >> 4) & 0xF, 16))
                            .append(Character.forDigit(b & 0xF, 16));
                }
                return out.toString();
            }
        };

        modules = new ModuleManager(runtime, registry, viewResolver, macrosDir,
                message -> LOGGER.warn("neomacros scripts: {}", message));
        // Per-package host state (enable intent, key override, storage file)
        // follows the package id: state still keyed by a legacy bare name
        // moves on the package's first discovery, and right away when a
        // legacy folder receives its package id.
        var keyMigrator = new ink.tuanzi.neomacros.core.module.manifest.PackageKeyMigrator(
                options, configDir.resolve("storage"),
                message -> LOGGER.warn("neomacros: {}", message));
        modules.onDiscovered(entries -> {
            if (keyMigrator.onDiscovered(entries)) {
                configManager.save();
            }
        });
        modules.withMigrationListener((oldName, newName, packageId, oldFolder, newFolder) -> {
            LOGGER.info("neomacros: migrated legacy macro '{}' ({}) -> '{}'",
                    oldName, oldFolder.getFileName(), packageId);
            if (keyMigrator.onFolderMigrated(oldName, newName, packageId)) {
                configManager.save();
            }
        });
        modules.withEventCatalog(catalog);
        // Task manager: one task per macro activation, enriched with session
        // metadata captured on the main thread at start.
        tasks = new ink.tuanzi.neomacros.core.task.TaskRegistry();
        tasks.metadataProvider(NeoMacrosFabric::captureTaskMetadata);
        modules.withTaskRegistry(tasks);
        // The activation table is the one source of "may the host load this
        // package on its own": the panel, the commands, and the installer
        // all write it.
        activation = new ActivationTable(options, configManager::save);
        modules.withAutoloadFilter(activation::isActive);
        modules.withServiceRegistry(serviceRegistryInstance);
        // The recorded version of each package drives its onInstall /
        // onUpdate gates.
        modules.withVersionTable(new ConfigVersionTable(options, configManager::save));
        modules.onLoad(module ->
                PerformanceApi.touch(module.id()));
        modules.onUnload(module ->
                PerformanceApi.drop(module.id()));
        // A pending runtime permission request outlives nothing: its script
        // unloading settles the script's future as denied and frees the slot.
        modules.onUnload(module ->
                permissionRequests.cancelFor(module.id()));
        // Surface each runtime permission request: a confirmation dialog on
        // nodes with the vanilla dialog system, a clickable chat line below.
        permissionRequests.onRequest(NeoMacrosFabric::surfacePermissionRequest);

        // Web panel subsystem: state backend over the module manager, device
        // registry beside options.json, and the service mapping core.web. The
        // events module carries the panel broadcasts to whatever hub the
        // current service start owns.
        var panelEvents = new ink.tuanzi.neomacros.fabric.web.sse.PanelEvents();
        webRuntime = new ink.tuanzi.neomacros.fabric.web.WebRuntime(
                modules, options, configManager, macrosDir, runtime.mainThread(), panelEvents,
                runtimeVersion, mcVersion(), tasks,
                keybindRegistry, name -> adapter.input().currentKey(name),
                configDir.resolve("migration-backup"));
        webRuntime.serviceRegistry(serviceRegistryInstance);
        modules.onLoadError(webRuntime::moduleLoadError);
        modules.onLoad(webRuntime::moduleLoaded);
        modules.onUnload(webRuntime::moduleUnloaded);
        modules.onFolderChange(webRuntime::folderChanged);
        var devices = new ink.tuanzi.neomacros.fabric.web.auth.DeviceRegistry(
                configDir.resolve("web-devices.json"),
                message -> LOGGER.warn("neomacros web-devices: {}", message));
        var pairingStore = new ink.tuanzi.neomacros.fabric.web.pair.PairingService(
                configDir.resolve("web-pairing.json"), System::currentTimeMillis,
                () -> options.web.pairingTokenTtlMinutes * 60_000L,
                message -> LOGGER.warn("neomacros web-pairing: {}", message));
        var pairingRequests = new ink.tuanzi.neomacros.fabric.web.pair.PairingRequests(
                System::currentTimeMillis);
        var marketplaceSources = new ink.tuanzi.neomacros.fabric.marketplace.MarketplaceSourceStore(
                configDir.resolve("marketplace-sources.json"),
                message -> LOGGER.warn("neomacros marketplace-sources: {}", message));
        var marketplaceInstalled = new ink.tuanzi.neomacros.fabric.marketplace.InstalledScriptStore(
                configDir.resolve("marketplace-installed.json"),
                message -> LOGGER.warn("neomacros marketplace-installed: {}", message));
        marketplaceService = new ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService(
                marketplaceSources, marketplaceInstalled, () -> options.marketplace,
                configDir.resolve(".marketplace-tmp"), webRuntime, webRuntime);
        webRuntime.marketplace(marketplaceService);
        webService = new ink.tuanzi.neomacros.fabric.web.WebService(
                webRuntime, webRuntime, devices, pairingStore, pairingRequests,
                () -> options.web.listen, () -> options.web.port,
                () -> options.web.panelUrl, () -> options.web.allowedOrigins, panelEvents,
                webRuntime.memoryCenter(), marketplaceService);
        // Tokenless pairing prompts: refresh the open panel dialog or show a
        // native approval dialog (works on title/pause screens too), and mirror
        // a clickable chat card while in-world as an additional fallback.
        webService.onPairRequest(NeoMacrosFabric::presentPairRequest);
        webRuntime.serverInfo(() -> new ink.tuanzi.neomacros.fabric.web.v1.ServerInfo(
                webService.port(), webService.status().uptimeMs(), options.web.listen));
        // Update checker: compares the running build's channel against the
        // remote manifest (self-hosted, GitHub fallback). Notices fan out to
        // the in-game card and the panel SSE stream; dedupe and ignores
        // persist in the update config section.
        updateChecker = new ink.tuanzi.neomacros.fabric.update.UpdateChecker(
                options.update, runtimeVersion,
                notice -> presentUpdateNotice(notice, panelEvents));
        updateChecker.start();
        // The MCP agent server reads the same rings' data through its own
        // instances and shares the backend/command registry.
        mcpService = new ink.tuanzi.neomacros.fabric.mcp.McpService(
                webRuntime, webRuntime, adapter, commandPort,
                () -> options.mcp, () -> runtimeVersion);
        // Error presentation chain: script failures become a throttled
        // clickable chat line pointing at the recent-errors viewer screen.
        var errorPresenter = new ink.tuanzi.neomacros.core.runtime.ErrorPresenter(
                line -> adapter.chat().logClickable(
                        Msg.line(UiText.tr("neomacros.chat.error_line", Msg.err(line))),
                        "/neomacros errors"),
                3000);
        runtime.setErrorHandler(error -> {
            webRuntime.recordRuntimeError(error);
            errorPresenter.record(error);
        });

        quitOnDone = Boolean.getBoolean("neomacros.e2e.quitOnDone");

        PortEventWiring.wire(adapter, bus, modules, runtime.tickClock(), ModuleWorker::execute);
        // Fabric-local extras ride as additional sinks: the scripts-loaded log,
        // the config-driven script file watch, and the E2E quit-on-done poll.
        adapter.lifecycle().onGameStart(() ->
                LOGGER.info("NeoMacros: {} scripts loaded", modules.loaded().size()));
        adapter.lifecycle().onGameQuit(() -> {
            updateChecker.stop();
            mcpService.stop();
            webService.stop();
            if (marketplaceService != null) {
                marketplaceService.close();
            }
            webService.saveDevices();
            configManager.save();
        });
        adapter.lifecycle().onTick(tick -> {
            if (options.scriptWatch && tick % options.scriptWatchInterval == 0) {
                // The scan walks every watched folder and a change reloads
                // scripts; neither belongs on the game thread.
                ModuleWorker.execute(modules::checkForChanges);
            }
        });
        // The persisted intent (last start/stop) or autoStart brings the web
        // service up with the client; a bind failure stays a log line here.
        if (options.web.autoStart || options.web.enabled) {
            try {
                int port = webService.start();
                LOGGER.info("neomacros: web panel auto-started on port {}", port);
            } catch (java.io.IOException e) {
                LOGGER.warn("neomacros: web panel auto-start failed: {}", e.getMessage());
            }
        }
        if (options.mcp.autoStart || options.mcp.enabled) {
            try {
                int port = mcpService.start();
                LOGGER.info("neomacros: mcp server auto-started on port {}", port);
            } catch (java.io.IOException e) {
                LOGGER.warn("neomacros: mcp server auto-start failed: {}", e.getMessage());
            }
        }
        if (quitOnDone) {
            adapter.lifecycle().onTick(tick -> {
                if (tick % 100 == 0 && tick > 0
                        && Files.exists(configDir.resolve("storage").resolve("e2e-suite.json"))) {
                    LOGGER.info("NeoMacros E2E results present; shutting down client");
                    mcpService.stop();
                    webService.stop();
                    webService.saveDevices();
                    configManager.save();
                    adapter.lifecycle().requestShutdown();
                }
            });
        }
        // Hub→Bus wiring: adapter mixin event sources → EventBus.publish.
        ink.tuanzi.neomacros.adapter.EntityLifecycleHub.onLoad((uuid, typeId) ->
                bus.publish("entity:load", new ink.tuanzi.neomacros.core.event.def.entity.EntityLoadEvent(
                        new ink.tuanzi.neomacros.port.model.EntitySnapshot(
                                java.util.UUID.fromString(uuid), typeId, typeId,
                                new ink.tuanzi.neomacros.port.model.Pos3d(0, 64, 0), 20))));
        // Unload sinks receive the uuid resolved from the tracking id; an
        // entity never seen loading (stale login-replaced entries) has none
        // and cannot form a valid snapshot, so the event is skipped.
        ink.tuanzi.neomacros.adapter.EntityLifecycleHub.onUnload(uuid -> {
            if (uuid == null) {
                return;
            }
            bus.publish("entity:unload", new ink.tuanzi.neomacros.core.event.def.entity.EntityUnloadEvent(
                    new ink.tuanzi.neomacros.port.model.EntitySnapshot(
                            java.util.UUID.fromString(uuid), "", "",
                            new ink.tuanzi.neomacros.port.model.Pos3d(0, 0, 0), 0)));
        });
        ink.tuanzi.neomacros.adapter.SoundEventHub.register(data ->
                bus.publish("world:sound", new ink.tuanzi.neomacros.core.event.def.world.WorldSoundEvent(
                        data.soundId(),
                        new ink.tuanzi.neomacros.core.api.types.Pos3D(data.x(), data.y(), data.z()),
                        data.volume(), data.pitch())));
        ink.tuanzi.neomacros.adapter.WorldEventHub.onBlockUpdate(data ->
                bus.publish("world:blockUpdate",
                        new ink.tuanzi.neomacros.core.event.def.world.WorldBlockUpdateEvent(
                                new ink.tuanzi.neomacros.core.api.types.BlockPos(
                                        data.x(), data.y(), data.z()),
                                data.blockId())));
        ink.tuanzi.neomacros.adapter.ChunkEventHub.onLoad((chunkX, chunkZ) ->
                bus.publish("world:chunkLoad",
                        new ink.tuanzi.neomacros.core.event.def.world.WorldChunkLoadEvent(
                                new ink.tuanzi.neomacros.core.api.types.ChunkPos(chunkX, chunkZ))));
        ink.tuanzi.neomacros.adapter.ChunkEventHub.onUnload((chunkX, chunkZ) ->
                bus.publish("world:chunkUnload",
                        new ink.tuanzi.neomacros.core.event.def.world.WorldChunkUnloadEvent(
                                new ink.tuanzi.neomacros.core.api.types.ChunkPos(chunkX, chunkZ))));
        ink.tuanzi.neomacros.adapter.BossbarHub.register(data ->
                bus.publish("world:bossbar",
                        new ink.tuanzi.neomacros.core.event.def.world.WorldBossbarEvent(
                                data.uuid(), data.action(), data.name(), data.progress())));

        // The inventory event family is wired through the port sinks in
        // PortEventWiring, so the e2e harness observes the same publishes.

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            runtime.mainThread().runQueuedTasks();
            ink.tuanzi.neomacros.adapter.BlockScanScheduler.tick();
        });
        registerCommands(errorPresenter, updateChecker, adapter.chat(),
                permissionRequests);
        PanelMenuButton.register();
        preRegisterKeyMappings();
        // Raw keyboard source: the cancellable path fans the edge out to
        // the key:press event (sync subscribers may cancel, which also
        // swallows the vanilla update) and then to the keydown / keyup
        // bindings of the loaded packages.
        ink.tuanzi.neomacros.adapter.KeyEdgeHub.registerCancellable(raw -> {
            boolean canceled = adapter.input().fireKeyPress(new ink.tuanzi.neomacros.port.model.KeyPressEdge(
                    raw.keyName(), raw.keyCode(), raw.down()));
            if (!canceled) {
                adapter.input().fireRawKey(raw.keyName(), raw.keyCode(), raw.down());
            }
            return canceled;
        });
        // A package that waits for its migration is visible where the player
        // looks first: one clickable chat line at startup.
        adapter.lifecycle().onGameStart(() -> ModuleWorker.execute(() -> {
            List<ScriptEntry> waiting = needsMigration();
            if (waiting.isEmpty()) {
                return;
            }
            MainThread.run(() -> adapter.chat().logClickable(
                    Msg.line(UiText.tr("neomacros.chat.needs_migration", Msg.num(waiting.size()))),
                    "/neomacros list"));
        }));
    }

    /** The pre-0.9 mapping name of a package's manifest-declared key binding. */
    private static final String LEGACY_SCRIPT_KEY_PREFIX = "neomacros.script.";

    /** The discovered packages that wait for their migration, in package id order. */
    private static List<ScriptEntry> needsMigration() {
        return modules.discover().stream()
                .filter(ScriptEntry::needsMigration)
                .sorted(java.util.Comparator.comparing(ScriptEntry::packageId))
                .toList();
    }

    /**
     * Registers one key mapping per remembered key binding during client
     * init, while fabric api still accepts registrations and before vanilla
     * loads {@code options.txt} — which is what restores the player's own
     * choice of key. A package's later {@code bindKey} call only attaches
     * its handler. Bindings of packages that no longer exist are skipped.
     *
     * <p>A package that waits for its migration keeps its pre-0.9 mapping
     * registered as well, with no handler: vanilla restores, and keeps
     * saving, only keys whose mapping exists, so without this the key the
     * player chose for the old package would be gone before the migration
     * could read it. The mapping is not registered any more once the
     * package is migrated.</p>
     */
    private static void preRegisterKeyMappings() {
        for (KeybindRegistryStore.Entry binding : keybindRegistry.entries()) {
            if (!Files.isDirectory(macrosDir.resolve(binding.packageId()))) {
                continue;
            }
            adapter.input().ensureKeyMapping(binding.translationKey(), binding.key());
            adapter.input().labelKeyMapping(binding.translationKey(), binding.label());
        }
        for (ScriptEntry entry : modules.discover()) {
            var legacy = entry.legacy();
            if (legacy == null || legacy.kind() != LegacyManifestParser.Kind.KEYPRESS) {
                continue;
            }
            String override = options.keybinds.get(entry.id());
            String key = override != null && !override.isBlank() ? override : legacy.key();
            if (!key.isEmpty()) {
                adapter.input().ensureKeyMapping(LEGACY_SCRIPT_KEY_PREFIX + entry.id(), key);
            }
        }
    }

    /** Captures the session metadata a new task row shows (main-thread marshalled). */
    private static ink.tuanzi.neomacros.core.task.TaskRegistry.Metadata captureTaskMetadata() {
        var captured = ink.tuanzi.neomacros.adapter.MainThread.run(() -> {
            var mc = net.minecraft.client.Minecraft.getInstance();
            //? if >=26.2 {
            boolean singleplayer = mc.hasSingleplayerServer();
            //?} else {
            /*
            boolean singleplayer = mc.isSingleplayer();
            */
            //?}
            String server = singleplayer ? "Integrated" : "";
            var connection = mc.getConnection();
            if (!singleplayer && connection != null && connection.getServerData() != null) {
                server = connection.getServerData().ip;
            }
            String uuid = mc.player != null ? mc.player.getUUID().toString() : "";
            String player = mc.player != null ? mc.player.getName().getString() : "";
            String gameType = singleplayer ? "single" : (server.isEmpty() ? "" : "multi");
            return new ink.tuanzi.neomacros.core.task.TaskRegistry.Metadata(
                    uuid, player, gameType, server, mcVersion());
        });
        return captured != null ? captured
                : ink.tuanzi.neomacros.core.task.TaskRegistry.Metadata.EMPTY;
    }

    /** Logs a one-time notice when the legacy flat scripts directory still holds scripts. */
    private static void noteLegacyScriptsDir() {
        Path legacy = configDir.resolve("scripts");
        if (!Files.isDirectory(legacy)) {
            return;
        }
        long count;
        try (Stream<Path> files = Files.list(legacy)) {
            count = files.filter(p -> p.getFileName().toString().endsWith(".js")).count();
        } catch (IOException e) {
            return;
        }
        if (count > 0) {
            LOGGER.warn("neomacros: {} flat script(s) remain in the legacy folder {} and are no"
                    + " longer loaded; move each one into macros/<author>.<name>/ with a"
                    + " neomacro.json manifest", count, legacy);
        }
    }

    /** The running Minecraft version (node trimming key for ApiMC ranges). */
    /** Maps one raw host object onto its registered script handle, or null. */
    private static Object wrapRaw(Object raw) {
        if (raw instanceof net.minecraft.client.player.LocalPlayer local) {
            return new PlayerApi.LocalPlayer(local.getUUID());
        }
        if (raw instanceof net.minecraft.world.entity.player.Player remote) {
            return new PlayerApi.Player(remote.getUUID());
        }
        if (raw instanceof net.minecraft.world.entity.item.ItemEntity item) {
            return new EntityApi.ItemEntity(item.getUUID());
        }
        if (raw instanceof net.minecraft.world.entity.LivingEntity living) {
            return new EntityApi.LivingEntity(living.getUUID());
        }
        if (raw instanceof net.minecraft.world.entity.Entity entity) {
            return new EntityApi.Entity(entity.getUUID());
        }
        if (raw instanceof net.minecraft.world.level.block.state.BlockState state) {
            java.util.Map<String, String> props = new java.util.LinkedHashMap<>();
            state.getProperties().forEach(property ->
                    props.put(property.getName(), String.valueOf(state.getValue(property))));
            return new ink.tuanzi.neomacros.core.api.types.BlockState(
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK
                            .getKey(state.getBlock()).toString(), props);
        }
        return null;
    }

    private static String mcVersion() {
        return FabricLoader.getInstance().getModContainer("minecraft")
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("26.3");
    }

    // ---- command helpers -------------------------------------------------

    /**
     * Suggests script package ids across every category from the cached
     * discovery result: suggestions run on the game thread on every
     * keystroke, so this must not rescan the macros root (the module worker
     * refreshes the cache every watch interval).
     */
    private static final SuggestionProvider<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource>
            SUGGEST_ANY = (ctx, builder) -> {
        modules.entries().forEach(e -> builder.suggest(e.id()));
        return builder.buildFuture();
    };

    /** The discovered entry with the given package id, if any. */
    private static Optional<ScriptEntry> entry(String packageId) {
        return modules.discover().stream()
                .filter(e -> e.id().equals(packageId))
                .findFirst();
    }

    /**
     * Resolves a package reference to its discovered entry. The package id
     * wins; the bare manifest name still resolves, but only while it
     * identifies exactly one package (two authors may share a bare name).
     * Suggestions offer package ids. Runs on the module worker.
     */
    private static Optional<ScriptEntry> resolveScript(String reference) {
        List<ScriptEntry> entries = modules.discover();
        Optional<ScriptEntry> exact = entries.stream()
                .filter(e -> e.id().equals(reference))
                .findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        List<ScriptEntry> bare = entries.stream()
                .filter(e -> reference.equals(e.manifest().name()))
                .toList();
        return bare.size() == 1 ? Optional.of(bare.get(0)) : Optional.empty();
    }

    /** Suggests every discovered script by its package id (cached entries only). */
    private static final SuggestionProvider<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource>
            SUGGEST_TYPED = (ctx, builder) -> {
        modules.entries().forEach(e -> builder.suggest(e.id()));
        return builder.buildFuture();
    };

    private static String string(CommandContext<?> ctx, String arg) {
        return StringArgumentType.getString(ctx, arg);
    }

    /**
     * One chat line: the lang key resolved with tagged accents. Output goes
     * through the mod chat port rather than FabricClientCommandSource
     * sendFeedback, so the channel is the same one the trust and pairing
     * cards use and survives the 1.21.11 chat split on any fabric-api build.
     */
    private static void feedback(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx,
                                 String key, Object... args) {
        adapter.chat().log(Msg.line(UiText.tr(key, args)));
    }

    /** One chat line from a pre-resolved (already colored) message. */
    private static void feedbackText(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx,
                                     String message) {
        adapter.chat().log(Msg.line(message));
    }

    /**
     * Surfaces one pending trust decision: a dialog on nodes with the
     * vanilla dialog system (>=1.21.6) — for first-load prompts and runtime
     * requests alike, one prompt at a time — showing the script (name and
     * manifest description), the requested capabilities with their localized
     * names, and Allow / Ignore / Deny buttons. Allow persists trust for the
     * whole script and flips the running view immediately; deny remembers
     * the refusal for this session; ignore and escape settle the script's
     * future as false and remember nothing. Nodes without the dialog system
     * fall back to a clickable chat line.
     */
    private static void surfacePermissionRequest(
            ink.tuanzi.neomacros.core.security.PermissionRequests.PermissionRequest request) {
        //? if >=1.21.6 {
        List<String> shown = request.capabilities().isEmpty()
                ? request.declared() : request.capabilities();
        String caps = shown.stream().map(NeoMacrosFabric::capabilityLabel)
                .collect(java.util.stream.Collectors.joining(", "));
        List<String> body = new java.util.ArrayList<>();
        if (request.description() != null && !request.description().isEmpty()) {
            body.add(UiText.tr("neomacros.ui.permission_dialog.script_desc",
                    request.packageId(), request.description()));
        } else {
            body.add(UiText.tr("neomacros.ui.permission_dialog.script", request.packageId()));
        }
        body.add(UiText.tr("neomacros.ui.permission_dialog.requests", caps));
        body.add(UiText.tr("neomacros.ui.permission_dialog.hint"));
        adapter.dialog().show(java.util.Map.of(
                        "type", "multi_action",
                        "title", UiText.tr("neomacros.ui.permission_dialog.title"),
                        "canCloseWithEscape", true,
                        "columns", 1,
                        "body", body,
                        "actions", java.util.List.of(
                                decisionAction("neomacros.ui.permission_dialog.allow", "allow", request),
                                decisionAction("neomacros.ui.permission_dialog.ignore", "ignore", request),
                                decisionAction("neomacros.ui.permission_dialog.deny", "deny", request))))
                .thenAccept(actionValue -> ModuleWorker.execute(() -> {
                    // A command-carrying button resolves the future with its
                    // command string; escape or a stale close resolves null.
                    // Both end up here: null counts as ignore (nothing
                    // remembered), and only a grant mutates the trust table.
                    var decision = decisionOf(actionValue);
                    String applied = permissionRequests.respond(request.id(), decision);
                    if (decision == PermissionRequests.Decision.GRANT
                            && applied != null) {
                        configManager.save();
                    }
                }));
        //?} else {
        /*
        List<String> shown = request.capabilities().isEmpty()
                ? request.declared() : request.capabilities();
        String caps = shown.stream().map(NeoMacrosFabric::capabilityLabel)
                .collect(java.util.stream.Collectors.joining(", "));
        adapter.chat().logClickable(
                Msg.line(UiText.tr("neomacros.chat.permission_prompt",
                        request.packageId(), caps)),
                "/neomacros permission allow " + request.packageId());
        */
        //?}
    }

    /** The localized display name of one capability, with its key for correlation. */
    private static String capabilityLabel(String capability) {
        return UiText.tr("neomacros.ui.capability." + capability) + " (" + capability + ")";
    }

    /** One decision button: localized label plus the command that settles the request. */
    private static java.util.Map<String, Object> decisionAction(String labelKey, String verb,
            ink.tuanzi.neomacros.core.security.PermissionRequests.PermissionRequest request) {
        return java.util.Map.of(
                "label", UiText.tr(labelKey),
                "id", verb,
                "command", "/neomacros permission " + verb + " " + request.id());
    }

    /** Parses a dialog action value into a decision; null (escape) ignores. */
    private static PermissionRequests.Decision decisionOf(
            String actionValue) {
        if (actionValue != null) {
            String[] parts = actionValue.split(" ");
            if (parts.length == 4 && parts[0].equals("neomacros")
                    && parts[1].equals("permission")) {
                return switch (parts[2]) {
                    case "allow" -> PermissionRequests.Decision.GRANT;
                    case "deny" -> PermissionRequests.Decision.DENY;
                    default -> PermissionRequests.Decision.IGNORE;
                };
            }
        }
        return PermissionRequests.Decision.IGNORE;
    }

    /** Registers the root {@code /neomacros} command, its subcommands and the {@code /nm} alias. */
    private static void registerCommands(
            ink.tuanzi.neomacros.core.runtime.ErrorPresenter errorPresenter,
            ink.tuanzi.neomacros.fabric.update.UpdateChecker updateChecker,
            ink.tuanzi.neomacros.port.ChatPort chat,
            ink.tuanzi.neomacros.core.security.PermissionRequests permissionRequests) {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var root = dispatcher.register(literal("neomacros")
                    .executes(ctx -> {
                        feedbackText(ctx, Msg.dim(UiText.tr("neomacros.cmd.help")));
                        return Command.SINGLE_SUCCESS;
                    })
                    .then(literal("status").executes(ctx -> {
                        feedback(ctx, "neomacros.cmd.status",
                                Msg.name(runtimeVersion),
                                Msg.num(runtime.eventCatalog().all().size()),
                                Msg.num(modules.loaded().size()),
                                Msg.num(modules.errors().size()),
                                Msg.num(runtime.tickClock().currentTick()));
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(UpdateCommands.subtree(updateChecker, chat))
                    .then(literal("list")
                            .executes(ctx -> {
                                // The digest needs a fresh discovery (a walk of
                                // every macro folder); the worker takes the scan.
                                ModuleWorker.execute(() ->
                                        feedbackText(ctx, describePackages()));
                                return Command.SINGLE_SUCCESS;
                            }))
                    .then(literal("deps")
                            .executes(ctx -> {
                                feedbackText(ctx, Msg.dim(UiText.tr("neomacros.cmd.deps.help")));
                                return Command.SINGLE_SUCCESS;
                            })
                            .then(literal("list")
                                    .executes(ctx -> {
                                        // Statuses read discovery (a folder walk); the
                                        // worker takes it.
                                        ModuleWorker.execute(() ->
                                                feedbackText(ctx, describeDependencies(null)));
                                        return Command.SINGLE_SUCCESS;
                                    })
                                    .then(argument("script", StringArgumentType.string())
                                            .suggests(SUGGEST_ANY)
                                            .executes(ctx -> {
                                                String target = string(ctx, "script");
                                                ModuleWorker.execute(() ->
                                                        feedbackText(ctx, describeDependencies(target)));
                                                return Command.SINGLE_SUCCESS;
                                            })))
                            .then(literal("install")
                                    .then(argument("script", StringArgumentType.string())
                                            .suggests(SUGGEST_ANY)
                                            .executes(ctx -> {
                                                depsInstall(ctx, string(ctx, "script"), false, false);
                                                return Command.SINGLE_SUCCESS;
                                            })
                                            .then(literal("confirm")
                                                    .executes(ctx -> {
                                                        depsInstall(ctx, string(ctx, "script"), true, false);
                                                        return Command.SINGLE_SUCCESS;
                                                    })
                                                    .then(literal("sources")
                                                            .executes(ctx -> {
                                                                depsInstall(ctx, string(ctx, "script"), true, true);
                                                                return Command.SINGLE_SUCCESS;
                                                            }))))))
                    .then(literal("migrate")
                            .then(argument("script", StringArgumentType.string())
                                    .suggests(SUGGEST_ANY)
                                    .executes(ctx -> {
                                        migrateCommand(ctx, string(ctx, "script"), false);
                                        return Command.SINGLE_SUCCESS;
                                    })
                                    .then(literal("confirm")
                                            .executes(ctx -> {
                                                migrateCommand(ctx, string(ctx, "script"), true);
                                                return Command.SINGLE_SUCCESS;
                                            }))))
                    .then(literal("reload")
                            .executes(ctx -> {
                                // Reload blocks until every script recompiles; the
                                // worker takes it so the game keeps rendering.
                                feedbackText(ctx, Msg.dim(UiText.tr("neomacros.cmd.reloading")));
                                ModuleWorker.execute(() -> {
                                    modules.reloadAll();
                                    feedback(ctx, "neomacros.cmd.reloaded",
                                            Msg.num(modules.loaded().size()));
                                });
                                return Command.SINGLE_SUCCESS;
                            })
                            .then(argument("script", StringArgumentType.word())
                                    .suggests(SUGGEST_ANY)
                                    .executes(ctx -> {
                                        String target = string(ctx, "script");
                                        ModuleWorker.execute(() -> {
                                            Optional<ScriptEntry> resolved = resolveScript(target);
                                            if (resolved.isEmpty()) {
                                                feedback(ctx, "neomacros.cmd.unknown_script",
                                                        Msg.name(target));
                                                return;
                                            }
                                            String id = resolved.get().id();
                                            if (resolved.get().needsMigration()) {
                                                feedback(ctx, "neomacros.cmd.needs_migration_action",
                                                        Msg.name(id));
                                                return;
                                            }
                                            modules.reload(id);
                                            feedback(ctx, "neomacros.cmd.reloaded_one",
                                                    Msg.name(id));
                                        });
                                        return Command.SINGLE_SUCCESS;
                                    })))
                    .then(literal("enable")
                            .then(argument("script", StringArgumentType.string())
                                    .suggests(SUGGEST_TYPED)
                                    .executes(ctx -> {
                                        String target = string(ctx, "script");
                                        // Validation, the config write, and the load
                                        // all run on the worker: nothing on the game
                                        // thread beyond parsing the command itself.
                                        ModuleWorker.execute(() -> {
                                            Optional<ScriptEntry> resolved = resolveScript(target);
                                            if (resolved.isEmpty()) {
                                                feedback(ctx, "neomacros.cmd.unknown_script",
                                                        Msg.name(target));
                                                return;
                                            }
                                            String id = resolved.get().id();
                                            if (resolved.get().needsMigration()) {
                                                feedback(ctx, "neomacros.cmd.needs_migration_action",
                                                        Msg.name(id));
                                                return;
                                            }
                                            activation.activate(id);
                                            if (modules.loaded(id).isEmpty()) {
                                                modules.loadById(id);
                                            }
                                            feedback(ctx, "neomacros.cmd.enabled", Msg.name(id));
                                        });
                                        return Command.SINGLE_SUCCESS;
                                    })))
                    .then(literal("disable")
                            .then(argument("script", StringArgumentType.string())
                                    .suggests(SUGGEST_TYPED)
                                    .executes(ctx -> {
                                        String target = string(ctx, "script");
                                        ModuleWorker.execute(() -> {
                                            Optional<ScriptEntry> resolved = resolveScript(target);
                                            if (resolved.isEmpty()) {
                                                feedback(ctx, "neomacros.cmd.unknown_script",
                                                        Msg.name(target));
                                                return;
                                            }
                                            String id = resolved.get().id();
                                            activation.deactivate(id, ActivationTable.USER);
                                            modules.unload(id);
                                            feedback(ctx, "neomacros.cmd.disabled", Msg.name(id));
                                        });
                                        return Command.SINGLE_SUCCESS;
                                    })))
                    .then(literal("permission")
                            .then(literal("allow")
                                    .then(argument("target", StringArgumentType.greedyString())
                                            .suggests((ctx, builder) -> {
                                                // Script package ids first (script-wide
                                                // grant), then exact request ids.
                                                for (var req : permissionRequests.pending()) {
                                                    builder.suggest(req.packageId());
                                                    builder.suggest(req.id());
                                                }
                                                return builder.buildFuture();
                                            })
                                            .executes(ctx -> {
                                                String target = string(ctx, "target");
                                                ModuleWorker.execute(() -> {
                                                    // Requests match on the package id
                                                    // (a bare name still resolves while
                                                    // it identifies exactly one script).
                                                    String script = resolveScript(target)
                                                            .map(ScriptEntry::id).orElse(target);
                                                    String applied = permissionRequests
                                                            .respond(script,
                                                                    PermissionRequests.Decision.GRANT);
                                                    if (applied != null) {
                                                        // The grant mutated the trust
                                                        // table; persist it alongside
                                                        // the decision.
                                                        configManager.save();
                                                        feedbackText(ctx,
                                                                UiText.tr("neomacros.cmd.permission_allowed",
                                                                        applied));
                                                    } else {
                                                        feedbackText(ctx,
                                                                UiText.tr("neomacros.cmd.no_pending_permission",
                                                                        target));
                                                    }
                                                });
                                                return Command.SINGLE_SUCCESS;
                                            })))
                            .then(literal("deny")
                                    .then(argument("target", StringArgumentType.greedyString())
                                            .suggests((ctx, builder) -> {
                                                for (var req : permissionRequests.pending()) {
                                                    builder.suggest(req.packageId());
                                                    builder.suggest(req.id());
                                                }
                                                return builder.buildFuture();
                                            })
                                            .executes(ctx -> {
                                                String target = string(ctx, "target");
                                                ModuleWorker.execute(() -> {
                                                    String script = resolveScript(target)
                                                            .map(ScriptEntry::id).orElse(target);
                                                    String settled = permissionRequests
                                                            .respond(script,
                                                                    PermissionRequests.Decision.DENY);
                                                    feedbackText(ctx, UiText.tr(settled != null
                                                            ? "neomacros.cmd.permission_denied"
                                                            : "neomacros.cmd.no_pending_permission",
                                                            settled != null ? settled : target));
                                                });
                                                return Command.SINGLE_SUCCESS;
                                            })))
                            .then(literal("revoke")
                                    .then(argument("script", StringArgumentType.string())
                                            .suggests(SUGGEST_TYPED)
                                            .executes(ctx -> {
                                                String target = string(ctx, "script");
                                                ModuleWorker.execute(() -> {
                                                    Optional<ScriptEntry> resolved =
                                                            resolveScript(target);
                                                    if (resolved.isEmpty()) {
                                                        feedback(ctx, "neomacros.cmd.unknown_script",
                                                                Msg.name(target));
                                                        return;
                                                    }
                                                    ScriptEntry script = resolved.get();
                                                    try {
                                                        String hash = TrustManager.hashOf(
                                                                Files.readString(script.entryFile()));
                                                        // Every grant for the current
                                                        // content goes: the persisted
                                                        // entry, any session grant, any
                                                        // session denial, and the running
                                                        // view flips back to denying — the
                                                        // gated calls throw again on the
                                                        // next call, no reload.
                                                        trustManager.revokeAll(hash);
                                                        configManager.save();
                                                        feedback(ctx, "neomacros.cmd.revoked",
                                                                Msg.name(script.id()));
                                                    } catch (IOException e) {
                                                        feedbackText(ctx, UiText.tr(
                                                                "neomacros.cmd.revoke_failed",
                                                                script.id(), e.getMessage()));
                                                    }
                                                });
                                                return Command.SINGLE_SUCCESS;
                                            }))))
                    .then(literal("errors").executes(ctx -> {
                        var recent = errorPresenter.recent();
                        var lines = new java.util.ArrayList<String>(recent);
                        for (ink.tuanzi.neomacros.core.module.ScriptLoadError error : modules.errors()) {
                            lines.add(UiText.tr("neomacros.cmd.invalid_folder",
                                    Msg.err(error.folder().getFileName()),
                                    Msg.err(error.message())));
                        }
                        ScriptViewerScreen.open(UiText.tr("neomacros.cmd.recent_errors"),
                                lines.isEmpty() ? UiText.tr("neomacros.cmd.no_recent_errors")
                                        : String.join("\n\n", lines));
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(WebCommands.subtree(webContext()))
                    .then(McpCommands.subtree(mcpContext())));
            dispatcher.register(literal("nm").redirect(root));
        });
    }

    /** The web commands' collaborators over the live runtime. */
    private static WebCommands.Context webContext() {
        return new WebCommands.Context(webService, NeoMacrosFabric::buildEditorLink, adapter.chat());
    }

    /**
     * Builds the editor deep link with a fresh one-time pairing token.
     * Callers must ensure {@link #webService()} is running first.
     */
    static String buildEditorLink() {
        if (webService == null || !webService.running()) {
            throw new IllegalStateException("the web service is not running");
        }
        String panel = options.web.panelUrl == null || options.web.panelUrl.isBlank()
                ? ink.tuanzi.neomacros.core.config.WebSettings.DEFAULT_PANEL_URL
                : options.web.panelUrl.strip();
        while (panel.endsWith("/")) {
            panel = panel.substring(0, panel.length() - 1);
        }
        int hash = panel.indexOf('#');
        if (hash >= 0) {
            panel = panel.substring(0, hash);
        }
        // Query-parameter deep link: the panel reads search params and
        // clears them with history.replaceState. The long-lived one-time
        // token plus the loopback/Origin gates are the security boundary.
        return new StringBuilder(panel)
                .append("/?host=").append(deepLinkHost()).append(':')
                .append(webService.port())
                .append("&view=editor&pair=")
                .append(webService.newPairingToken())
                .toString();
    }

    /** The live web panel service instance, or {@code null} before bootstrap. */
    static ink.tuanzi.neomacros.fabric.web.WebService webService() {
        return webService;
    }

    /** The mcp commands' collaborators over the live runtime. */
    private static McpCommands.Context mcpContext() {
        return new McpCommands.Context(mcpService, adapter.chat());
    }

    /**
     * The host the browser should use in the deep link, derived from the
     * listen scope: the loopback literals pass through (IPv6 bracketed),
     * and a wildcard bind falls back to loopback — always reachable when
     * the game is local.
     */
    static String deepLinkHost() {
        String listen = options.web.listen == null ? "" : options.web.listen.strip();
        return switch (listen) {
            case "::1" -> "[::1]";
            default -> "127.0.0.1";
        };
    }

    /**
     * Fan-out for an update notice: the editor stream hears every finding,
     * while the in-game toast plus chat card fires once per
     * {@code channel@version} and never for one the player ignored.
     * Arrives on the checker thread.
     */
    private static void presentUpdateNotice(
            ink.tuanzi.neomacros.fabric.update.UpdateNotice notice,
            ink.tuanzi.neomacros.fabric.web.sse.PanelEvents panelEvents) {
        String key = notice.key();
        if (key.equals(options.update.ignoredVersion)) {
            return;
        }
        if (options.update.notifyEditor) {
            panelEvents.broadcast("update:available", new com.google.gson.Gson().toJson(
                    java.util.Map.of(
                            "channel", notice.channel(),
                            "current", notice.currentVersion(),
                            "latest", notice.latestVersion(),
                            "notes", notice.notes() == null ? "" : notice.notes(),
                            "date", notice.date() == null ? "" : notice.date())));
        }
        if (!options.update.notifyInGame || key.equals(options.update.lastNotified)) {
            return;
        }
        options.update.lastNotified = key;
        configManager.save();
        MainThread.run(() -> {
            adapter.chat().toast(
                    UiText.tr("neomacros.chat.update.toast_title"),
                    UiText.tr("neomacros.chat.update.toast_body",
                            Msg.name(notice.latestVersion()), Msg.dim(notice.channel())));
            adapter.chat().log(Msg.line(UiText.tr("neomacros.chat.update.available",
                    Msg.name(notice.latestVersion()), Msg.dim(notice.channel()))));
            if (notice.notes() != null && !notice.notes().isBlank()) {
                adapter.chat().logLink(
                        Msg.line(UiText.tr("neomacros.chat.update.notes")), notice.notes());
            }
            adapter.chat().logClickable(
                    Msg.line(Msg.dim(UiText.tr("neomacros.chat.update.ignore"))),
                    "/neomacros update ignore");
        });
    }

    /**
     * Surfaces an incoming tokenless pairing request on the client thread:
     * updates the open panel dialog or shows the native approval dialog, and
     * mirrors the clickable chat card when the player is in a world.
     */
    private static void presentPairRequest(
            ink.tuanzi.neomacros.fabric.web.pair.PairingRequests.Request request) {
        Minecraft.getInstance().execute(() -> {
            PairRequestDialog.presentOnMain(request);
            if (adapter.lifecycle().inWorld().get()) {
                sendPairRequestCard(request);
            }
        });
    }

    /**
     * Renders the in-game decision card for one tokenless pairing request:
     * a header line plus three clickable commands (the trust-prompt
     * idiom). Arrives on an HTTP thread; the chat port marshals to main.
     */
    private static void sendPairRequestCard(
            ink.tuanzi.neomacros.fabric.web.pair.PairingRequests.Request request) {
        String label = request.label() == null || request.label().isBlank()
                ? "?" : request.label();
        String source = request.source() == null ? "" : request.source().replaceFirst("^/", "");
        adapter.chat().log(Msg.line(UiText.tr("neomacros.chat.pair_request",
                Msg.name(label), Msg.num(source))));
        String id = request.id();
        adapter.chat().logClickable(
                Msg.line(Msg.ok(UiText.tr("neomacros.chat.pair_request_approve"))),
                "/neomacros editor approve " + id);
        adapter.chat().logClickable(
                Msg.line(Msg.num(UiText.tr("neomacros.chat.pair_request_trust"))),
                "/neomacros editor trust-host " + id);
        adapter.chat().logClickable(
                Msg.line(Msg.err(UiText.tr("neomacros.chat.pair_request_deny"))),
                "/neomacros editor deny " + id);
    }

    /**
     * Lists every package in three sections — running, stopped, and waiting
     * for migration — plus the folders discovery rejected. Runs on the
     * module worker.
     */
    private static String describePackages() {
        modules.discover();
        List<ScriptEntry> entries = modules.entries().stream()
                .sorted(java.util.Comparator.comparing(ScriptEntry::packageId))
                .toList();
        List<String> running = new java.util.ArrayList<>();
        List<String> stopped = new java.util.ArrayList<>();
        List<String> waiting = new java.util.ArrayList<>();
        for (ScriptEntry entry : entries) {
            // The package id is what every command takes, and it stays
            // unambiguous when two authors share a bare name.
            String id = entry.id();
            String line = "  " + Msg.name(id) + " "
                    + Msg.dim(UiText.tr("neomacros.ui.state.version",
                            entry.manifest().version(), entry.manifest().author()))
                    + "  " + entryState(id);
            if (entry.needsMigration()) {
                waiting.add(line + "  " + Msg.err(UiText.tr("neomacros.cmd.needs_migration")));
            } else if (modules.loaded(id).isPresent()) {
                running.add(line);
            } else {
                stopped.add(line);
            }
        }
        var lines = new java.util.ArrayList<String>();
        section(lines, "neomacros.cmd.list.running", running);
        section(lines, "neomacros.cmd.list.stopped", stopped);
        section(lines, "neomacros.cmd.list.needs_migration", waiting);
        if (!waiting.isEmpty()) {
            lines.add("  " + Msg.dim(UiText.tr("neomacros.cmd.migrate_hint")));
        }
        for (ink.tuanzi.neomacros.core.module.ScriptLoadError error : modules.errors()) {
            lines.add("  " + UiText.tr("neomacros.cmd.invalid_folder",
                    Msg.err(error.folder().getFileName()), Msg.err(error.message())));
        }
        return String.join("\n", lines);
    }

    /** One list section: its heading and its lines (the "(none)" line when empty). */
    private static void section(List<String> out, String heading, List<String> lines) {
        out.add(Msg.name(UiText.tr(heading)) + " " + Msg.dim("(" + lines.size() + ")"));
        if (lines.isEmpty()) {
            out.add("  " + Msg.dim(UiText.tr("neomacros.cmd.none")));
        } else {
            out.addAll(lines);
        }
    }

    /** The localized run-state word for one package (loaded/stopped/disabled), by package id. */
    private static String entryState(String id) {
        if (!activation.isActive(id)) {
            return "§8" + UiText.tr("neomacros.ui.state.disabled") + "§r";
        }
        return modules.loaded(id).isPresent()
                ? Msg.ok(UiText.tr("neomacros.ui.state.loaded"))
                : Msg.dim(UiText.tr("neomacros.ui.state.stopped"));
    }

    /**
     * {@code /neomacros migrate <package> [confirm]}: the plan's notes, or —
     * with {@code confirm} — the migration itself, through the same code
     * the editor calls. Runs on the module worker.
     */
    private static void migrateCommand(
            CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx,
            String target, boolean apply) {
        ModuleWorker.execute(() -> {
            Optional<ScriptEntry> resolved = resolveScript(target);
            if (resolved.isEmpty()) {
                feedback(ctx, "neomacros.cmd.unknown_script", Msg.name(target));
                return;
            }
            String id = resolved.get().id();
            try {
                if (!apply) {
                    var plan = webRuntime.migrationPlan(id);
                    if (!plan.applicable()) {
                        feedbackText(ctx, UiText.tr("neomacros.cmd.migrate_not_applicable",
                                Msg.name(id), Msg.err(plan.reason())));
                        plan.notes().forEach(note -> feedbackText(ctx, "  - " + Msg.dim(note)));
                        feedbackText(ctx, "  " + Msg.dim(UiText.tr("neomacros.cmd.migrate_manual")));
                        return;
                    }
                    feedbackText(ctx, UiText.tr("neomacros.cmd.migrate_plan", Msg.name(id),
                            Msg.name(plan.lifecycle().name().toLowerCase(java.util.Locale.ROOT))));
                    plan.notes().forEach(note -> feedbackText(ctx, "  - " + Msg.dim(note)));
                    feedbackText(ctx, "  " + UiText.tr("neomacros.cmd.migrate_confirm", Msg.name(id)));
                    return;
                }
                var result = webRuntime.applyMigration(id);
                feedback(ctx, "neomacros.cmd.migrated", Msg.name(id), Msg.name(result.backupDir()));
                result.notes().forEach(note -> feedbackText(ctx, "  - " + Msg.dim(note)));
            } catch (ink.tuanzi.neomacros.fabric.web.http.ApiError e) {
                feedbackText(ctx, UiText.tr("neomacros.cmd.migrate_failed",
                        Msg.name(id), Msg.err(e.getMessage())));
            }
        });
    }

    /**
     * Lists each package's declared dependencies with their local status —
     * every package that declares any, or just {@code target}. Runs on the
     * module worker (discovery is a folder walk).
     */
    private static String describeDependencies(String target) {
        var groups = webRuntime.dependencyStatuses(target);
        if (groups.isEmpty()) {
            return Msg.dim(UiText.tr("neomacros.cmd.deps.none"));
        }
        var lines = new java.util.ArrayList<String>();
        for (var group : groups) {
            lines.add(Msg.name(group.packageId()));
            for (var dep : group.dependencies()) {
                String status = switch (dep.status()) {
                    case "ok" -> Msg.ok(UiText.tr("neomacros.cmd.deps.status_ok"));
                    case "missing" -> Msg.err(UiText.tr("neomacros.cmd.deps.status_missing"));
                    case "unsatisfied" -> Msg.err(UiText.tr("neomacros.cmd.deps.status_unsatisfied"));
                    default -> Msg.dim(UiText.tr("neomacros.cmd.deps.status_unknown"));
                };
                lines.add("  " + Msg.name(dep.name()) + " " + Msg.dim(dep.range()) + "  " + status
                        + (dep.installedVersion() == null ? ""
                        : "  " + Msg.dim(dep.installedVersion())));
            }
        }
        return String.join("\n", lines);
    }

    /**
     * {@code /neomacros deps install <script> [confirm [sources]]}: prints the
     * dependency plan, then — with {@code confirm} — runs it through the same
     * resolve → transaction path the panel uses (the package itself is not
     * reinstalled). Plans that touch new sources need {@code confirm sources}.
     * Network and install run on the module worker.
     */
    private static void depsInstall(
            CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx,
            String target, boolean confirm, boolean acceptSources) {
        ModuleWorker.execute(() -> {
            Optional<ScriptEntry> resolved = resolveScript(target);
            if (resolved.isEmpty()) {
                feedback(ctx, "neomacros.cmd.unknown_script", Msg.name(target));
                return;
            }
            String id = resolved.get().id();
            if (marketplaceService == null) {
                feedbackText(ctx, UiText.tr("neomacros.cmd.deps.unavailable"));
                return;
            }
            try {
                var plan = marketplaceService.planLocalDependencies(id);
                if (!plan.ok()) {
                    for (var problem : plan.problems()) {
                        feedbackText(ctx, UiText.tr("neomacros.cmd.deps.problem",
                                Msg.err(problem.code()), Msg.name(problem.packageId()),
                                problem.message()));
                    }
                    return;
                }
                if (!confirm) {
                    feedbackText(ctx, UiText.tr("neomacros.cmd.deps.plan", Msg.name(id)));
                    for (var step : plan.steps()) {
                        feedbackText(ctx, UiText.tr("neomacros.cmd.deps.step", step.action(),
                                Msg.name(step.packageId()),
                                step.version() == null ? "-" : step.version()));
                    }
                    if (!plan.newSources().isEmpty()) {
                        feedbackText(ctx, UiText.tr("neomacros.cmd.deps.new_sources",
                                String.join(", ", plan.newSources())));
                    }
                    feedbackText(ctx, "  " + UiText.tr("neomacros.cmd.deps.confirm_hint", id));
                    return;
                }
                if (!plan.newSources().isEmpty() && !acceptSources) {
                    feedbackText(ctx, UiText.tr("neomacros.cmd.deps.sources_required",
                            String.join(", ", plan.newSources())));
                    return;
                }
                var result = marketplaceService.installDependencyPlan(id,
                        new ink.tuanzi.neomacros.fabric.web.v1.MarketplaceDtos
                                .MarketplaceDependencyInstallRequest(
                                plan.planId(), acceptSources ? plan.newSources() : null, true));
                feedback(ctx, "neomacros.cmd.deps.installed",
                        Msg.num(result.installed().size()), Msg.name(id));
                // The package now finds its dependencies: bring it back up.
                if (modules.loaded(id).isPresent() || activation.isActive(id)) {
                    modules.reload(id);
                }
            } catch (ink.tuanzi.neomacros.fabric.web.http.ApiError
                     | ink.tuanzi.neomacros.fabric.marketplace.MarketplaceService.ConflictException e) {
                feedbackText(ctx, UiText.tr("neomacros.cmd.deps.failed",
                        Msg.name(id), Msg.err(e.getMessage())));
            }
        });
    }

    /** Config bridge for the optional Cloth settings screen. */
    static CoreOptions configOptions() {
        return options;
    }

    /**
     * The macro root folder scripts and macro assets live under (the
     * configured {@code macrosDir}, defaulting below the config directory);
     * {@code null} before bootstrap. Read by the adapter for the panorama
     * capture target.
     */
    public static Path macrosDir() {
        return macrosDir;
    }

    /** Saves the config; used as the Cloth screen save hook. */
    static void saveConfig() {
        configManager.save();
    }

    /**
     * Applies changed web settings to a running panel by restarting it;
     * a bind failure (e.g. the new port is taken) stays a log line and the
     * panel stays stopped.
     */
    static void restartWebIfRunning() {
        if (webService == null || !webService.running()) {
            return;
        }
        webService.stop();
        try {
            webService.start();
        } catch (java.io.IOException e) {
            LOGGER.warn("neomacros: web panel restart failed: {}", e.getMessage());
        }
    }

    /**
     * Applies changed mcp settings to a running server by restarting it;
     * a bind failure (e.g. the new port is taken) stays a log line and the
     * server stays stopped.
     */
    static void restartMcpIfRunning() {
        if (mcpService == null || !mcpService.running()) {
            return;
        }
        mcpService.stop();
        try {
            mcpService.start();
        } catch (java.io.IOException e) {
            LOGGER.warn("neomacros: mcp server restart failed: {}", e.getMessage());
        }
    }

    /**
     * Sandbox boundary for the fs API: game-dir relative, traversal denied.
     */
    private record GameDirFsBridge() implements ink.tuanzi.neomacros.core.api.FsApi.FsBridge {
        @Override
        public Path resolve(String path) {
            Path gameDir = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
            Path resolved = gameDir.toAbsolutePath().resolve(path).normalize();
            if (!resolved.startsWith(gameDir.toAbsolutePath())) {
                throw new java.lang.SecurityException("path escapes the game directory: " + path);
            }
            return resolved;
        }
    }

    /**
     * Sandbox boundary for the CustomImage file faces: config-dir relative
     * (the macro config folder), traversal denied.
     */
    private record ConfigDirFsBridge() implements ink.tuanzi.neomacros.core.api.FsApi.FsBridge {
        @Override
        public Path resolve(String path) {
            Path root = configDir.toAbsolutePath().normalize();
            Path resolved = root.resolve(path).normalize();
            if (!resolved.startsWith(root)) {
                throw new java.lang.SecurityException("path escapes the config directory: " + path);
            }
            return resolved;
        }
    }
}
