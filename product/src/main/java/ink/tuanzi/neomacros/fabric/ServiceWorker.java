package ink.tuanzi.neomacros.fabric;

import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Single background daemon thread for mod service lifecycle and persistence
 * work triggered from client commands or settings screens: starting and
 * stopping the web panel and MCP servers, minting pairing tokens, mutating
 * paired devices, and saving config files. Keeps blocking socket, Log4j
 * reconfiguration, SSE drain sleeps, and disk I/O off the game main thread
 * while serializing service transitions independently of script compilation on
 * {@link ModuleWorker}.
 */
public final class ServiceWorker {

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "neomacros-service");
        thread.setDaemon(true);
        return thread;
    });

    private ServiceWorker() {
    }

    /** Runs one service or persistence task on the dedicated daemon worker. */
    public static void execute(Runnable task) {
        WORKER.execute(() -> {
            try {
                task.run();
            } catch (Throwable t) {
                LoggerFactory.getLogger(ServiceWorker.class)
                        .warn("neomacros service operation failed", t);
            }
        });
    }
}
