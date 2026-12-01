package io.evangelium.server.util;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.Map;

/**
 * Records what the tick threads were doing while a tick runs long (2026-12-01: AntiFreecam spikes of 100-400 ms that averages could
 * not explain). Off unless -Devangeliumserver.slowTickMs=N: then, once a tick has run N ms, a watcher thread writes the stacks of every
 * tick thread and the main thread to logs/slow-ticks.log, again at 2N and 3N while it still runs, and the tick's length when it ends.
 * Nothing runs on the tick itself but two volatile writes. The file stops growing at 50 MB.
 */
public final class SlowTicks {

    public static final long THRESHOLD_MS = Long.getLong("evangeliumserver.slowTickMs", 0L);
    private static final long MAX_BYTES = 50L << 20;
    private static final int DEPTH = 40;

    private static volatile long tickStart;   // System.nanoTime of the running tick, 0 between ticks
    private static volatile long tickNo;
    private static long dumpedTick = -1;      // watcher thread only
    private static int samples;               // watcher thread only
    private static volatile long sampledTick = -1;
    private static long written;
    private static BufferedWriter out;

    private SlowTicks() {
    }

    public static void start(long nanos) {
        if (THRESHOLD_MS <= 0) {
            return;
        }
        tickNo++;
        tickStart = nanos;
        Watcher.ensure();
    }

    public static void end(long nanos) {
        if (THRESHOLD_MS <= 0) {
            return;
        }
        long s = tickStart;
        tickStart = 0;
        if (sampledTick == tickNo && s != 0) {
            write(LocalTime.now() + " tick " + tickNo + " took " + (nanos - s) / 1_000_000 + " ms\n\n");
        }
    }

    private static final class Watcher {
        private static Thread thread;

        static synchronized void ensure() {
            if (thread != null) {
                return;
            }
            thread = new Thread(SlowTicks::watch, "EvangeliumServer slow tick recorder");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void watch() {
        while (true) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
            long s = tickStart, no = tickNo;
            if (s == 0) {
                continue;
            }
            long ms = (System.nanoTime() - s) / 1_000_000;
            if (no != dumpedTick) {
                dumpedTick = no;
                samples = 0;
            }
            if (samples >= 3 || ms < THRESHOLD_MS * (samples + 1)) {
                continue;
            }
            samples++;
            sampledTick = no;
            dump(no, ms);
        }
    }

    private static void dump(long no, long ms) {
        StringBuilder b = new StringBuilder(8192);
        b.append(LocalTime.now()).append(" tick ").append(no).append(" running for ").append(ms).append(" ms (sample ").append(samples).append(")\n");
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            String name = e.getKey().getName();
            if (!name.contains("TickThread") && !name.equals("Server thread")) {
                continue;
            }
            StackTraceElement[] st = e.getValue();
            b.append("  \"").append(name).append("\" ").append(e.getKey().getState()).append('\n');
            for (int i = 0; i < st.length && i < DEPTH; i++) {
                b.append("      at ").append(st[i]).append('\n');
            }
        }
        write(b.append('\n').toString());
    }

    private static synchronized void write(String s) {
        if (written > MAX_BYTES) {
            return;
        }
        try {
            if (out == null) {
                Path p = Path.of("logs", "slow-ticks.log");
                Files.createDirectories(p.getParent());
                out = Files.newBufferedWriter(p, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            out.write(s);
            out.flush();
            written += s.length();
        } catch (IOException e) {
            written = MAX_BYTES + 1;   // cannot write: stop trying
        }
    }
}
