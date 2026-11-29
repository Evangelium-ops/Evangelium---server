package io.evangelium.server.threading;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Array;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * CPU priorities so the tick always comes first (owner, 2026-11-29: "helper threads and region threads have the biggest priority, the
 * rest of the important stuff more than AntiFreecam or AntiESP"). Without root a process can only lower a thread's priority, never raise
 * it above normal, so the tick, its helpers, the main thread, the network threads, the garbage collector and the JIT stay at nice 0 and
 * the rest is moved below them by thread name (Linux keeps the first 15 characters):
 *   2  chunk I/O workers (players wait on loads, but these mostly wait on the disk)
 *   4  chunk workers: loading and generation
 *   6  other plugins' background threads (Bukkit and Folia async schedulers)
 * AntiFreecam and AntiESP lower their own background threads to 10 (only they can tell their urgent reveal thread apart). Run once a
 * second by the pool scaler, so threads made later are caught too. Linux only; off with -Devangeliumserver.threadNice=false.
 */
public final class ThreadPriorities {

    static final Map<String, Integer> NICE_BY_NAME = Map.of(
            "Paper I/O Worke", 2,
            "Paper Common Wo", 4,
            "Craft Scheduler", 6,
            "Folia Async Sch", 6);

    private static final MethodHandle SETPRIORITY = setpriority();
    private static final Map<Integer, Integer> done = new HashMap<>();   // tid -> nice set (a reused tid with another name is set again)

    private ThreadPriorities() {
    }

    /** The nice value for a thread name (as /proc shows it), or -1 to leave it alone. */
    static int niceFor(String comm) {
        for (Map.Entry<String, Integer> e : NICE_BY_NAME.entrySet()) {
            if (comm.startsWith(e.getKey())) {
                return e.getValue();
            }
        }
        return -1;
    }

    static void apply() {
        if (SETPRIORITY == null) {
            return;
        }
        Path tasks = Path.of("/proc/self/task");
        try (var list = Files.list(tasks)) {
            java.util.Set<Integer> alive = new java.util.HashSet<>();
            for (Path t : (Iterable<Path>) list::iterator) {
                int tid;
                try {
                    tid = Integer.parseInt(t.getFileName().toString());
                } catch (NumberFormatException e) {
                    continue;
                }
                alive.add(tid);
                String comm;
                try {
                    comm = Files.readString(t.resolve("comm")).trim();
                } catch (IOException e) {
                    continue;   // gone meanwhile
                }
                int nice = niceFor(comm);
                if (nice < 0 || Integer.valueOf(nice).equals(done.get(tid))) {
                    continue;
                }
                try {
                    if ((int) SETPRIORITY.invokeWithArguments(0, tid, nice) == 0) {
                        done.put(tid, nice);
                    }
                } catch (Throwable e) {
                    // refused: leave it
                }
            }
            done.keySet().retainAll(alive);
        } catch (IOException | RuntimeException e) {
            // no /proc: nothing to do
        }
    }

    private static MethodHandle setpriority() {
        if (!Boolean.parseBoolean(System.getProperty("evangeliumserver.threadNice", "true"))
                || !System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            return null;
        }
        try {
            Class<?> linkerC = Class.forName("java.lang.foreign.Linker");
            Class<?> layoutC = Class.forName("java.lang.foreign.MemoryLayout");
            Class<?> descC = Class.forName("java.lang.foreign.FunctionDescriptor");
            Class<?> segC = Class.forName("java.lang.foreign.MemorySegment");
            Class<?> optC = Class.forName("java.lang.foreign.Linker$Option");
            Object linker = linkerC.getMethod("nativeLinker").invoke(null);
            Object lookup = linkerC.getMethod("defaultLookup").invoke(linker);
            Object jint = Class.forName("java.lang.foreign.ValueLayout").getField("JAVA_INT").get(null);
            Object three = Array.newInstance(layoutC, 3);
            for (int i = 0; i < 3; i++) Array.set(three, i, jint);
            Object desc = descC.getMethod("of", layoutC, three.getClass()).invoke(null, jint, three);
            var find = Class.forName("java.lang.foreign.SymbolLookup").getMethod("find", String.class);   // the public interface: its hidden implementation refuses setAccessible
            Object sym = ((java.util.Optional<?>) find.invoke(lookup, "setpriority")).orElseThrow();
            return (MethodHandle) linkerC.getMethod("downcallHandle", segC, descC, Array.newInstance(optC, 0).getClass())
                    .invoke(linker, sym, desc, Array.newInstance(optC, 0));
        } catch (Throwable e) {
            return null;
        }
    }
}
