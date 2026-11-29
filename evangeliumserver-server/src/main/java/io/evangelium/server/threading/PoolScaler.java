package io.evangelium.server.threading;

import ca.spottedleaf.concurrentutil.executor.thread.BalancedPrioritisedThreadPool;
import ca.spottedleaf.moonrise.common.util.MoonriseCommon;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * The chunk worker pool (generation, loading, compression, saving) and the chunk I/O pool sized by need instead of a fixed count
 * (owner, 2026-11-29: "make everything scale"). Once a second: a pool with runnable work waiting grows by one thread, up to the count
 * the launcher configured; one with nothing waiting for 5 seconds shrinks by one, down to one. The worker pool also follows the tick:
 * it does not grow while the 5 s MSPT is at or over {@link #GROW_BELOW_MS}, shrinks by one over {@link #SHRINK_ABOVE_MS} and halves
 * over {@link #HALVE_ABOVE_MS}, so world generation never takes the cores the tick needs (in a 4-core test it took half the CPU).
 * The I/O pool only follows its backlog: waiting on the disk costs no CPU. Off with -Devangeliumserver.poolScaler=false.
 */
public final class PoolScaler {

    static final double GROW_BELOW_MS = 35, SHRINK_ABOVE_MS = 45, HALVE_ABOVE_MS = 60;
    static final int IDLE_SECONDS = 5;

    private static volatile boolean started;

    /** One pool's controller: the count it may use, its current count and how long it has had nothing to do. */
    static final class Pool {
        final int max;
        int count, idleSeconds;

        Pool(int max) {
            this.max = Math.max(1, max);
            this.count = this.max;
        }

        /** The next count for a backlog and the tick (mspt <= 0 = unknown, or a pool that ignores the tick). */
        int next(long backlog, double mspt, boolean followsTick) {
            idleSeconds = backlog > 0 ? 0 : idleSeconds + 1;
            if (followsTick && mspt > HALVE_ABOVE_MS) {
                count = Math.max(1, count / 2);
            } else if (followsTick && mspt > SHRINK_ABOVE_MS) {
                count = Math.max(1, count - 1);
            } else if (backlog > count && (!followsTick || mspt <= 0 || mspt < GROW_BELOW_MS)) {
                count = Math.min(max, count + 1);
            } else if (idleSeconds >= IDLE_SECONDS) {
                count = Math.max(1, count - 1);
                idleSeconds = 0;
            }
            return count;
        }
    }

    private PoolScaler() {
    }

    public static void start(MinecraftServer server) {
        boolean scale = Boolean.parseBoolean(System.getProperty("evangeliumserver.poolScaler", "true"));
        if (started || (!scale && !Boolean.parseBoolean(System.getProperty("evangeliumserver.threadNice", "true")))) {
            return;
        }
        started = true;
        Pool workers = new Pool(MoonriseCommon.WORKER_POOL.getCoreThreads().length);
        Pool io = new Pool(MoonriseCommon.IO_POOL.getCoreThreads().length);
        Thread t = new Thread(() -> {
            while (server.isRunning()) {
                try {
                    Thread.sleep(1000L);
                    ThreadPriorities.apply();   // the tick first, then I/O, chunk work, plugins' background work
                    if (!scale) {
                        continue;
                    }
                    long gen = 0, disk = 0;
                    for (ServerLevel level : server.getAllLevels()) {
                        ChunkTaskScheduler s = ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler();
                        gen += waiting(s.parallelGenExecutor) + waiting(s.loadExecutor) + waiting(s.compressionExecutor) + waiting(s.saveExecutor);
                        disk += waiting(s.ioExecutor);
                    }
                    var data = server.getMSPTData5s();
                    double mspt = data == null ? 0 : data.avg();
                    apply(MoonriseCommon.WORKER_POOL, workers, workers.next(gen, mspt, true));
                    apply(MoonriseCommon.IO_POOL, io, io.next(disk, mspt, false));
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    // a world loading or unloading meanwhile: next round
                }
            }
        }, "Evangelium Pool Scaler");
        t.setDaemon(true);
        t.start();
    }

    private static long waiting(BalancedPrioritisedThreadPool.OrderedStreamGroup.Queue q) {
        return Math.max(0, q.getTotalTasksScheduled() - q.getTotalTasksExecuted());
    }


    private static void apply(BalancedPrioritisedThreadPool pool, Pool p, int count) {
        if (pool.getCoreThreads().length != count) {
            pool.adjustThreadCount(count);
        }
    }

    /** For /status-like output and tests: the current counts. */
    public static String describe() {
        return "chunk workers " + MoonriseCommon.WORKER_POOL.getCoreThreads().length + ", chunk I/O " + MoonriseCommon.IO_POOL.getCoreThreads().length;
    }
}
