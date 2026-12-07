package ink.tuanzi.neomacros.core.thread;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The game-quit gate: raising it is visible to every dispatch surface, and
 * the next game start clears it (the E2E harness reuses the JVM).
 */
class RuntimeShutdownTest {

    @Test
    void beginAndResetToggleTheGate() {
        try {
            assertFalse(RuntimeShutdown.isActive());
            RuntimeShutdown.begin();
            assertTrue(RuntimeShutdown.isActive());
            RuntimeShutdown.reset();
            assertFalse(RuntimeShutdown.isActive());
        } finally {
            RuntimeShutdown.reset();
        }
    }
}
