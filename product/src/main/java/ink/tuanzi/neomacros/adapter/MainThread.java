package ink.tuanzi.neomacros.adapter;

import ink.tuanzi.neomacros.core.thread.RuntimeShutdown;
import net.minecraft.client.Minecraft;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Marshals world-touching queries onto the game main thread and waits for
 * the answer, so context loop threads observe completion ordering. Calls that
 * already originate on the main thread run inline instead of queueing through
 * {@code Minecraft.execute}, avoiding a self-deadlock on Minecraft's
 * {@code ReentrantBlockableEventLoop} when a task is already active on the
 * render thread. Timeouts surface as empty results rather than crashing the
 * calling loop.
 */
public final class MainThread {

    private MainThread() {
    }

    /** Runs the task on the main thread and waits for its result. */
    public static <T> T run(Supplier<T> task) {
        Minecraft minecraft = Minecraft.getInstance();
        return runOn(minecraft::isSameThread, minecraft::execute, task);
    }

    /** Runs the task on the main thread and waits for completion. */
    public static void run(Runnable task) {
        run(() -> {
            task.run();
            return null;
        });
    }

    /**
     * Runs {@code task} inline when already on the target thread; otherwise
     * schedules it on {@code executor} and waits up to two seconds. During
     * the game quit (the {@link RuntimeShutdown} gate) the render thread is
     * inside the quit handler and no longer drains its queue, so a queued
     * task could never run: it is dropped and the call returns null instead
     * of burning the timeout on both threads.
     */
    static <T> T runOn(BooleanSupplier onTargetThread, Executor executor, Supplier<T> task) {
        if (onTargetThread.getAsBoolean()) {
            try {
                return task.get();
            } catch (Throwable t) {
                return null;
            }
        }
        if (RuntimeShutdown.isActive()) {
            return null;
        }
        CompletableFuture<T> done = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                done.complete(task.get());
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        try {
            return done.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
            return null;
        }
    }
}
