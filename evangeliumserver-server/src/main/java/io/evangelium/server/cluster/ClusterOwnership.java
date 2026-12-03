package io.evangelium.server.cluster;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * Cluster mode, phase 1 (docs/one-world-cluster-plan-2026-12.md): several server processes share one world folder and each owns a
 * part of it. A server ticks and saves only what it owns; the rest can be loaded and shown to players, read-only.
 *
 * Phase 1 is a static split of the overworld along chunk x (set at start):
 *   -Devangeliumserver.cluster.minChunkX / maxChunkX   owned chunk x range in the overworld (inclusive; default: everything)
 *   -Devangeliumserver.cluster.ownOtherWorlds=false    the nether, the end and other worlds belong to another server
 * Without these properties every server owns everything (normal servers are not affected).
 * The border should be a multiple of the region size so a region is never split.
 */
public final class ClusterOwnership {
    public static final boolean ACTIVE = System.getProperty("evangeliumserver.cluster.minChunkX") != null
            || System.getProperty("evangeliumserver.cluster.maxChunkX") != null
            || System.getProperty("evangeliumserver.cluster.ownOtherWorlds") != null;
    private static final int MIN_X = Integer.getInteger("evangeliumserver.cluster.minChunkX", Integer.MIN_VALUE);
    private static final int MAX_X = Integer.getInteger("evangeliumserver.cluster.maxChunkX", Integer.MAX_VALUE);
    private static final boolean OTHER_WORLDS = !"false".equals(System.getProperty("evangeliumserver.cluster.ownOtherWorlds"));

    private ClusterOwnership() {
    }

    /**
     * The world folder's lock file. Cluster servers share the folder, so each locks its own file named after the part it owns: two
     * copies of the same server still cannot open the world at once.
     */
    public static String lockFileName() {
        if (!ACTIVE) return "session.lock";
        return "session-" + (MIN_X == Integer.MIN_VALUE ? "min" : MIN_X) + "_" + (MAX_X == Integer.MAX_VALUE ? "max" : MAX_X) + (OTHER_WORLDS ? "_all" : "") + ".lock";
    }

    /**
     * Whether this server may repair (rewrite the header of) a region file. Not for a file with any chunk another server owns: that
     * server writes the file, and a header read here earlier is stale, so a "repair" would corrupt it (seen 2026-12-03: West read East's
     * r.0.0.mca and wanted to recalculate it). shortcut: reads of such files can still see stale data; phase 3 streams chunks instead.
     */
    public static boolean mayRepairRegionFile(final java.nio.file.Path path) {
        if (!ACTIVE) return true;
        final String p = path.toString().replace('\\', '/');
        if (p.contains("/DIM-1/") || p.contains("/DIM1/") || p.contains("/dimensions/")) return OTHER_WORLDS;
        final String[] name = path.getFileName().toString().split("\\.");   // r.<x>.<z>.mca
        if (name.length != 4) return false;
        try {
            final int rx = Integer.parseInt(name[1]);
            return (long) rx * 32 >= MIN_X && (long) rx * 32 + 31 <= MAX_X;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** blocks from the border within which changes are sent to the other server (its players see this far across) */
    public static final int MIRROR_RANGE = Integer.getInteger("evangeliumserver.cluster.mirrorRange", 48);
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> BORDER_CHANGES = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger QUEUED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Every block change on owned ground near the border (LevelChunk.setBlockState: players, explosions, fluids, pistons, commands,
     * plugins alike) is queued as "world|x|y|z|state"; EvangeliumGate drains it every tick (drainBorderChanges, by reflection) and
     * sends it to the other server.
     */
    public static void noteBlockChange(final Level level, final net.minecraft.core.BlockPos pos, final net.minecraft.world.level.block.state.BlockState state) {
        if (level.isClientSide() || level.dimension() != Level.OVERWORLD) return;
        final int cx = pos.getX() >> 4;
        if (cx < MIN_X || cx > MAX_X) return;
        final long toBorder = Math.min(MIN_X == Integer.MIN_VALUE ? Long.MAX_VALUE : pos.getX() - ((long) MIN_X << 4),
                MAX_X == Integer.MAX_VALUE ? Long.MAX_VALUE : (((long) MAX_X + 1) << 4) - pos.getX());
        if (toBorder > MIRROR_RANGE || QUEUED.get() > 100_000) return;   // a runaway (a huge fill) must not eat the heap
        BORDER_CHANGES.add(((ServerLevel) level).getWorld().getName() + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ() + "|"
                + net.minecraft.commands.arguments.blocks.BlockStateParser.serialize(state));
        QUEUED.incrementAndGet();
    }

    /** the queued border changes, joined by ';' (empty when none); called by EvangeliumGate */
    public static String drainBorderChanges() {
        final StringBuilder b = new StringBuilder();
        String s;
        int n = 0;
        while (n < 5000 && (s = BORDER_CHANGES.poll()) != null) {
            b.append(s).append(';');
            n++;
        }
        QUEUED.addAndGet(-n);
        return b.toString();
    }

    /** whether this server ticks and saves the chunk */
    public static boolean owns(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (!ACTIVE) return true;
        if (level.dimension() != Level.OVERWORLD) return OTHER_WORLDS;
        return chunkX >= MIN_X && chunkX <= MAX_X;
    }

    /** the same for a region (its first chunk; borders are region aligned) */
    public static boolean ownsRegion(final ServerLevel level, final int regionX, final int regionZ) {
        if (!ACTIVE) return true;
        return owns(level, regionX << io.evangelium.server.region.RegionPos.REGION_SHIFT, regionZ << io.evangelium.server.region.RegionPos.REGION_SHIFT);
    }
}
