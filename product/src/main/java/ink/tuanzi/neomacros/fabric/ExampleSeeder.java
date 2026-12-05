package ink.tuanzi.neomacros.fabric;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Creates the macros folder on first install and seeds three runnable
 * example packages (a key binding, an event subscription, a periodic
 * timer). Seeding happens only when the macros root itself is missing, so
 * deleting a single example is stable across restarts while deleting the
 * whole root resets to a fresh install.
 */
public final class ExampleSeeder {

    /** Example files below {@code /neomacros-examples/} on the classpath. */
    private static final List<String> EXAMPLE_FILES = List.of(
            "example.hello_key/neomacro.json",
            "example.hello_key/index.js",
            "example.hello_world/neomacro.json",
            "example.hello_world/index.js",
            "example.uptime/neomacro.json",
            "example.uptime/index.js");

    private ExampleSeeder() {
    }

    /** Prepares the layout, returning whether examples were seeded this run. */
    public static boolean ensureLayout(Path macrosRoot, java.util.function.Consumer<String> info) {
        if (!Files.isDirectory(macrosRoot)) {
            seedExamples(macrosRoot);
            info.accept("first install: created " + macrosRoot.getFileName()
                    + " with three example packages (key binding, event, timer)");
            return true;
        }
        return false;
    }

    private static void seedExamples(Path macrosRoot) {
        try {
            for (String example : EXAMPLE_FILES) {
                Path target = macrosRoot.resolve(example);
                Files.createDirectories(target.getParent());
                try (InputStream in = ExampleSeeder.class
                        .getResourceAsStream("/neomacros-examples/" + example)) {
                    if (in == null) {
                        throw new IOException("missing bundled example resource: " + example);
                    }
                    Files.copy(in, target);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot seed example macros", e);
        }
    }
}
