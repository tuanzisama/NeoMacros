package ink.tuanzi.neomacros.core.thread;

/**
 * The game-quit gate. Set as the first step of the quit handler and kept for
 * the rest of the process (reset only on the next game start, so the E2E
 * harness can reuse the JVM).
 *
 * <p>During quit the render thread is inside the quit handler itself: it no
 * longer drains its {@code Minecraft.execute} queue, and the tick-driven
 * drain of {@link MainThreadScheduler} is dead because ticks have stopped.
 * Any script-facing call that queues onto either surface and waits would
 * burn its full timeout on both threads — the render thread waits for the
 * unload hook while the hook's context loop waits for a task that can never
 * run. Gate consumers fast-return instead: the product main-thread marshal
 * drops the task, and {@link MainThreadScheduler#submit} settles the future
 * with null without queueing.</p>
 */
public final class RuntimeShutdown {

    private RuntimeShutdown() {
    }

    private static volatile boolean shuttingDown;

    /** Enters the shutdown state (the quit handler's first step). */
    public static void begin() {
        shuttingDown = true;
    }

    /** Returns whether the game quit has begun. */
    public static boolean isActive() {
        return shuttingDown;
    }

    /** Leaves the shutdown state (the next game start). */
    public static void reset() {
        shuttingDown = false;
    }
}
