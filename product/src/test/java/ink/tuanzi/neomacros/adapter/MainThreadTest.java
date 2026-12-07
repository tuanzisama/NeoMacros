package ink.tuanzi.neomacros.adapter;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Thread-marshaling contract of {@link MainThread}: callers already on the
 * render thread execute inline so reentrant event-loop tasks never deadlock
 * waiting on their own queue, while off-thread callers marshal through the
 * executor and wait for the answer.
 */
class MainThreadTest {

    @Test
    void runsInlineOnMainThreadEvenWhenExecutorDefersTasks() {
        List<Runnable> deferred = new ArrayList<>();

        String result = assertTimeoutPreemptively(Duration.ofMillis(500),
                () -> MainThread.runOn(() -> true, deferred::add, () -> "inline"));

        assertEquals("inline", result);
        assertTrue(deferred.isEmpty(),
                "inline main-thread execution must not queue onto the reentrant event loop");
    }

    @Test
    void marshalsOffThreadCallsOntoTargetExecutor() {
        ExecutorService target = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "fake-render-thread");
            thread.setDaemon(true);
            return thread;
        });
        try {
            AtomicReference<String> executedOn = new AtomicReference<>();
            String result = MainThread.runOn(() -> false, target, () -> {
                executedOn.set(Thread.currentThread().getName());
                return "marshaled";
            });

            assertEquals("marshaled", result);
            assertEquals("fake-render-thread", executedOn.get());
        } finally {
            target.shutdownNow();
        }
    }

    @Test
    void returnsNullWhenInlineTaskThrows() {
        String result = MainThread.runOn(() -> true, Runnable::run, () -> {
            throw new IllegalStateException("boom");
        });

        assertNull(result);
    }

    @Test
    void dropsOffThreadCallsWhileShuttingDown() {
        List<Runnable> queued = new ArrayList<>();
        boolean[] ran = {false};
        try {
            ink.tuanzi.neomacros.core.thread.RuntimeShutdown.begin();

            String result = assertTimeoutPreemptively(Duration.ofMillis(500),
                    () -> MainThread.runOn(() -> false, queued::add, () -> {
                        ran[0] = true;
                        return "never";
                    }));

            assertNull(result, "the render thread no longer drains its queue; fast-return null");
            assertTrue(queued.isEmpty(), "the task must not be queued during shutdown");
            assertFalse(ran[0]);
        } finally {
            ink.tuanzi.neomacros.core.thread.RuntimeShutdown.reset();
        }

        // The gate cleared: off-thread calls marshal again.
        assertEquals("marshaled", MainThread.runOn(() -> false, Runnable::run, () -> "marshaled"));
    }
}
