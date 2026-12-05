package ink.tuanzi.neomacros.fabric.web.v1;

/**
 * One package's memory signal at sample time: the cumulative bytes its
 * dedicated event-loop thread allocated since the package loaded (the JDK
 * per-thread allocation counter; every GraalJS operation of a package runs
 * on that thread). It is a growth/leak signal, not a live-heap number — GC
 * reclamation is not attributed per package.
 *
 * @param taskId    the owning task id; 0 marks the shared DevTools session
 * @param name      the package id ({@code author.name}), or {@code devtools}
 *                  for the shared DevTools session
 * @param bytes     cumulative allocated bytes on the package's loop thread
 * @param sampledAt epoch millis of this sample (samples are taken per package,
 *                  so the value may lag the envelope timestamp slightly)
 */
public record ScriptMemory(long taskId, String name, long bytes, long sampledAt) {
}
