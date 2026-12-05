package ink.tuanzi.neomacros.fabric;

import com.mojang.brigadier.CommandDispatcher;
import ink.tuanzi.neomacros.core.config.McpSettings;
import ink.tuanzi.neomacros.e2e.harness.StubAdapter;
import ink.tuanzi.neomacros.e2e.harness.StubCommandRegistry;
import ink.tuanzi.neomacros.fabric.mcp.McpService;
import ink.tuanzi.neomacros.fabric.web.GameRunner;
import ink.tuanzi.neomacros.fabric.web.PanelBackend;
import ink.tuanzi.neomacros.fabric.web.WebService;
import ink.tuanzi.neomacros.fabric.web.auth.DeviceRegistry;
import ink.tuanzi.neomacros.fabric.web.pair.PairingRequests;
import ink.tuanzi.neomacros.fabric.web.pair.PairingService;
import ink.tuanzi.neomacros.fabric.web.sse.PanelEvents;
import ink.tuanzi.neomacros.fabric.web.v1.Meta;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@code /neomacros editor} and {@code /neomacros mcp} commands
 * offload blocking server lifecycle and persistence work onto the injected
 * worker instead of running it synchronously on the Brigadier command thread.
 */
class CommandOffloadTest {

    @TempDir
    Path temp;

    private WebService webService;
    private McpService mcpService;

    @AfterEach
    void tearDown() {
        if (webService != null) {
            webService.stop();
        }
        if (mcpService != null) {
            mcpService.stop();
        }
    }

    @Test
    void editorAndStopCommandsOffloadWorkToWorker() throws Exception {
        webService = new WebService(
                stubBackend(), DIRECT,
                new DeviceRegistry(temp.resolve("web-devices.json"), msg -> { }),
                new PairingService(temp.resolve("web-pairing.json"),
                        System::currentTimeMillis, () -> 60_000L, msg -> { }),
                new PairingRequests(System::currentTimeMillis),
                () -> "127.0.0.1", () -> 0,
                () -> "https://neomacros-editor.tuanzi.ink",
                () -> List.of("*"), new PanelEvents(), null);
        StubAdapter adapter = new StubAdapter();
        List<Runnable> queued = new ArrayList<>();
        WebCommands.Context context = new WebCommands.Context(
                webService,
                () -> "https://neomacros-editor.tuanzi.ink/?host=127.0.0.1:"
                        + webService.port() + "&pair=" + webService.newPairingToken(),
                adapter.chat(),
                queued::add);

        CommandDispatcher<FabricClientCommandSource> dispatcher = new CommandDispatcher<>();
        dispatcher.register(WebCommands.subtree(context));

        dispatcher.execute("editor", null);
        assertFalse(webService.running(),
                "command execution must not start the web server synchronously");
        assertEquals(1, queued.size());

        queued.remove(0).run();
        assertTrue(webService.running());

        dispatcher.execute("editor stop", null);
        assertTrue(webService.running(),
                "stop command must not stop the web server synchronously");
        assertEquals(1, queued.size());

        queued.remove(0).run();
        assertFalse(webService.running());
    }

    @Test
    void mcpStartAndStopCommandsOffloadWorkToWorker() throws Exception {
        McpSettings settings = new McpSettings();
        settings.listen = "127.0.0.1";
        settings.port = 0;
        StubAdapter adapter = new StubAdapter();
        mcpService = new McpService(stubBackend(), DIRECT, adapter,
                new StubCommandRegistry(), () -> settings, () -> "0.1.0-test");
        List<Runnable> queued = new ArrayList<>();
        McpCommands.Context context = new McpCommands.Context(
                mcpService, adapter.chat(), queued::add);

        CommandDispatcher<FabricClientCommandSource> dispatcher = new CommandDispatcher<>();
        dispatcher.register(McpCommands.subtree(context));

        dispatcher.execute("mcp start", null);
        assertFalse(mcpService.running(),
                "mcp start must not bind the listener synchronously");
        assertEquals(1, queued.size());

        queued.remove(0).run();
        assertTrue(mcpService.running());

        dispatcher.execute("mcp stop", null);
        assertTrue(mcpService.running(),
                "mcp stop must not shut down the listener synchronously");
        assertEquals(1, queued.size());

        queued.remove(0).run();
        assertFalse(mcpService.running());
    }

    private static final GameRunner DIRECT = new GameRunner() {
        @Override
        public <T> T call(java.util.function.Supplier<T> task) {
            return task.get();
        }
    };

    private static PanelBackend stubBackend() {
        return new PanelBackend() {
            @Override
            public Meta meta() {
                return new Meta(List.of(1), Meta.CONTRACT, "0.1.0-test", "26.3", "dev");
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.StateSnapshot snapshot() {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.MacroView macroAction(String id, String action) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.RuntimePackage runtimePackage(String id) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.KeybindsResponse keybinds() {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse runtimeServices() {
                return new ink.tuanzi.neomacros.fabric.web.v1.RuntimeServicesResponse(List.of());
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.MigrationPlan migrationPlan(String id) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.MigrationResult applyMigration(String id) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.TasksResponse tasks() {
                return null;
            }

            @Override
            public void stopTask(long taskId) {
            }

            @Override
            public void restartTask(long taskId) {
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.FileContent readFile(String path) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.FilesResponse listFiles(String id) {
                return null;
            }

            @Override
            public void deleteFile(String path) {
            }

            @Override
            public void moveFile(String from, String to) {
            }

            @Override
            public void makeDirectory(String path) {
            }

            @Override
            public void reveal(String path) {
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.FileWriteResult writeFile(
                    String path, byte[] content, String ifMatch) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.MacroView createMacro(
                    String author, String name, String description, String lifecycle) {
                return null;
            }

            @Override
            public void deleteMacro(String id) {
            }

            @Override
            public PanelBackend.EvalExecution evaluateConsole(String target, String expression) {
                return null;
            }

            @Override
            public ink.tuanzi.neomacros.fabric.web.v1.EventsCatalogResponse eventCatalog() {
                return null;
            }
        };
    }
}
