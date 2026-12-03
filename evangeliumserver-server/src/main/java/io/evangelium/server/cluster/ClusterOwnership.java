package io.evangelium.server.cluster;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Cluster mode (docs/one-world-cluster-plan-2026-12.md): several server processes share one world folder and each owns blocks of it.
 * A server ticks and saves only what it owns; the rest can be loaded and shown to players, read-only.
 *
 * The overworld is cut into blocks of 32x32 chunks, which are exactly the region files (r.x.z.mca = block x,z), so a region file
 * always has one owner. Who owns which block is a table every server of the cluster holds the same copy of (set by EvangeliumGate
 * from the cluster coordinator, setOwners); blocks not in the table belong to the default owner.
 *
 *   -Devangeliumserver.cluster.self=<this server's key id>      turns cluster mode on
 *   -Devangeliumserver.cluster.default=<key id>                 owner of blocks not in the table (until the coordinator says)
 *   -Devangeliumserver.cluster.ownOtherWorlds=true|false        the nether, the end and other worlds (one server owns them)
 * Without these properties every server owns everything (normal servers are not affected).
 */
public final class ClusterOwnership {
    public static final String SELF = System.getProperty("evangeliumserver.cluster.self");
    public static final boolean ACTIVE = SELF != null && !SELF.isBlank();
    /**
     * The world data owner: runs the nether, the end and other worlds, and is the only one that writes level.dat and the worlds' data
     * folders (maps, raids, scoreboard...). "@" in the table, so failover can give it to a living server.
     */
    private static volatile String worldDataOwner = "false".equals(System.getProperty("evangeliumserver.cluster.ownOtherWorlds"))
            ? System.getProperty("evangeliumserver.cluster.default", "") : SELF;
    /** 32 chunks = one region file */
    public static final int BLOCK_SHIFT = 5;
    private static volatile String defaultOwner = System.getProperty("evangeliumserver.cluster.default", SELF);
    private static final ConcurrentHashMap<Long, String> OWNERS = new ConcurrentHashMap<>();
    // a busy block split among servers: quarters (16x16 chunks, "h:x,z") and eighths (8x8 chunks = one tick region, "e:x,z"), in their
    // own coordinates; the finest entry covering a chunk owns it. Empty unless a crowd made the coordinator split a block.
    private static final ConcurrentHashMap<Long, String> QUARTERS = new ConcurrentHashMap<>(), EIGHTHS = new ConcurrentHashMap<>();

    static {
        // the table from before a restart (EvangeliumGate saves it in the world folder): in effect from the first tick, not only once the
        // gate has started (a server that lost its blocks to failover must not run them again until then)
        if (ACTIVE) {
            try {
                final java.nio.file.Path f = java.nio.file.Path.of("world", "cluster-owners.txt");
                if (java.nio.file.Files.isRegularFile(f)) setOwners(java.nio.file.Files.readString(f).trim());
            } catch (final java.io.IOException | RuntimeException ignored) {
                // no table: the start properties
            }
        }
    }

    private static boolean otherWorlds() {
        return SELF.equals(worldDataOwner);
    }

    /** the server running the nether, the end and other worlds, and writing the world data */
    public static String worldDataOwner() {
        return worldDataOwner;
    }

    /** whether this server writes level.dat and the data folders (one writer: the world data owner) */
    public static boolean writesWorldData() {
        return !ACTIVE || otherWorlds();
    }
    /**
     * Chunks loaded here while another server owned them (copies read before that server's last saves). When this server gains their
     * block they stay unowned (not ticked, never saved) until they unload; the next load reads them fresh from disk. EvangeliumGate marks
     * every loaded unowned chunk before each table change and clears the mark at unload.
     */
    private static final java.util.Set<Long> STALE = ConcurrentHashMap.newKeySet();

    private ClusterOwnership() {
    }

    private static long key(final int bx, final int bz) {
        return ((long) bx << 32) | (bz & 0xFFFFFFFFL);
    }

    /** the key id of the server owning the overworld chunk */
    public static String ownerOf(final int chunkX, final int chunkZ) {
        String o;
        if (!EIGHTHS.isEmpty() && (o = EIGHTHS.get(key(chunkX >> 3, chunkZ >> 3))) != null) return o;
        if (!QUARTERS.isEmpty() && (o = QUARTERS.get(key(chunkX >> 4, chunkZ >> 4))) != null) return o;
        o = OWNERS.get(key(chunkX >> BLOCK_SHIFT, chunkZ >> BLOCK_SHIFT));
        return o != null ? o : defaultOwner;
    }

    /** whether this server ticks and saves the chunk */
    public static boolean owns(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (!ACTIVE) return true;
        if (level.dimension() != Level.OVERWORLD) return otherWorlds();
        return SELF.equals(ownerOf(chunkX, chunkZ)) && (STALE.isEmpty() || !STALE.contains(key(chunkX, chunkZ)));
    }

    public static void markStale(final long[] chunkKeys) {
        for (final long k : chunkKeys) STALE.add(k);
    }

    public static void unstale(final int chunkX, final int chunkZ) {
        if (!STALE.isEmpty()) STALE.remove(key(chunkX, chunkZ));
    }

    /** a region is ticked only when it is owned and has no stale chunk */
    private static boolean regionHasStale(final int firstChunkX, final int firstChunkZ) {
        if (STALE.isEmpty()) return false;
        final int size = 1 << io.evangelium.server.region.RegionPos.REGION_SHIFT;
        for (int x = 0; x < size; x++) for (int z = 0; z < size; z++) if (STALE.contains(key(firstChunkX + x, firstChunkZ + z))) return true;
        return false;
    }

    /** the same for a region (8x8 chunks always lie inside one block) */
    public static boolean ownsRegion(final ServerLevel level, final int regionX, final int regionZ) {
        if (!ACTIVE) return true;
        final int cx = regionX << io.evangelium.server.region.RegionPos.REGION_SHIFT, cz = regionZ << io.evangelium.server.region.RegionPos.REGION_SHIFT;
        return owns(level, cx, cz) && (level.dimension() != Level.OVERWORLD || !regionHasStale(cx, cz));
    }

    // ------------------------------------------------------------------ for EvangeliumGate (by reflection: it is built against the Paper API)

    /** overworld only; other worlds by ownOtherWorlds */
    public static boolean ownsChunk(final boolean overworld, final int chunkX, final int chunkZ) {
        if (!ACTIVE) return true;
        if (!overworld) return otherWorlds();
        return SELF.equals(ownerOf(chunkX, chunkZ)) && (STALE.isEmpty() || !STALE.contains(key(chunkX, chunkZ)));
    }

    /** the owner of the overworld chunk, as a key id */
    public static String owner(final int chunkX, final int chunkZ) {
        return ownerOf(chunkX, chunkZ);
    }

    /** whether a block position is within {@code range} blocks of a block owned by another server (the ghost zone) */
    public static boolean nearBorder(final int x, final int z, final int range) {
        if (!ACTIVE) return false;
        final String here = ownerOf(x >> 4, z >> 4);
        for (int dx = -range; dx <= range; dx += range) {
            for (int dz = -range; dz <= range; dz += range) {
                if (!here.equals(ownerOf((x + dx) >> 4, (z + dz) >> 4))) return true;
            }
        }
        return false;
    }

    /** the whole table as "bx,bz=owner;..." plus the default as "*=owner" */
    public static String owners() {
        final StringBuilder b = new StringBuilder("*=").append(defaultOwner).append(';');
        if (!worldDataOwner.isEmpty()) b.append("@=").append(worldDataOwner).append(';');
        OWNERS.forEach((k, v) -> b.append((int) (k >> 32)).append(',').append((int) (long) k).append('=').append(v).append(';'));
        QUARTERS.forEach((k, v) -> b.append("h:").append((int) (k >> 32)).append(',').append((int) (long) k).append('=').append(v).append(';'));
        EIGHTHS.forEach((k, v) -> b.append("e:").append((int) (k >> 32)).append(',').append((int) (long) k).append('=').append(v).append(';'));
        return b.toString();
    }

    /**
     * Replaces the table ("bx,bz=owner;...;*=default"). The coordinator only changes the owner of a block that no server has loaded:
     * the old owner saved it completely, the new owner holds no stale copy and reads it fresh from disk.
     */
    public static void setOwners(final String table) {
        final ConcurrentHashMap<Long, String> fresh = new ConcurrentHashMap<>(), quarters = new ConcurrentHashMap<>(), eighths = new ConcurrentHashMap<>();
        String def = defaultOwner, data = worldDataOwner;
        for (final String e : table.split(";")) {
            final int eq = e.indexOf('=');
            if (eq <= 0) continue;
            final String k = e.substring(0, eq), v = e.substring(eq + 1).trim();
            if (v.isEmpty()) continue;
            if (k.equals("*")) {
                def = v;
                continue;
            }
            if (k.equals("@")) {
                data = v;
                continue;
            }
            final ConcurrentHashMap<Long, String> into = k.startsWith("h:") ? quarters : k.startsWith("e:") ? eighths : fresh;
            final String c = into == fresh ? k : k.substring(2);
            final int comma = c.indexOf(',');
            try {
                into.put(key(Integer.parseInt(c.substring(0, comma).trim()), Integer.parseInt(c.substring(comma + 1).trim())), v);
            } catch (RuntimeException ignored) {
                // a broken entry
            }
        }
        defaultOwner = def;
        worldDataOwner = data;
        // finest first: a chunk passing from a block entry to a finer one is never briefly owned by the default in between
        EIGHTHS.putAll(eighths);
        QUARTERS.putAll(quarters);
        OWNERS.putAll(fresh);
        OWNERS.keySet().retainAll(fresh.keySet());
        QUARTERS.keySet().retainAll(quarters.keySet());
        EIGHTHS.keySet().retainAll(eighths.keySet());
    }

    // ------------------------------------------------------------------ entity ids

    /**
     * Each cluster server numbers its entities in its own range ((index + 1) << 24, index = its place in the sorted member list), so a
     * copy of an entity on another server can carry the same id as the real one: a player moving between servers then sees the same
     * entities under the same ids and nothing blinks out and back in.
     */
    private static final int ID_BASE;

    static {
        final int index = Integer.getInteger("evangeliumserver.cluster.index", -1);
        ID_BASE = ACTIVE && index >= 0 && index < 126 ? (index + 1) << 24 : 0;
    }

    private static final ThreadLocal<Integer> FORCED_ID = new ThreadLocal<>();

    /** the id of a new entity (Entity's field initialiser and nextEntityId) */
    public static int entityId(final java.util.concurrent.atomic.AtomicInteger counter) {
        final Integer forced = FORCED_ID.get();
        if (forced != null) {
            FORCED_ID.remove();
            return forced;
        }
        final int n = counter.incrementAndGet();
        return ID_BASE == 0 ? n : ID_BASE + (n & 0xFFFFFF);
    }

    /** the next entity created on this thread gets this id (EvangeliumGate: a copy with the real entity's id); 0 clears it */
    public static void forceNextEntityId(final int id) {
        if (id == 0) FORCED_ID.remove();
        else FORCED_ID.set(id);
    }

    /** whether an id is one this server hands out itself (a copy must never take one of those) */
    public static boolean ownIdRange(final int id) {
        return ID_BASE == 0 || (id & ~0xFFFFFF) == ID_BASE;
    }

    // ------------------------------------------------------------------ live hand-over of a block (crowds)

    /**
     * On the chunk's own thread: saves it now (blocks, entities, points of interest) and from then on this server neither ticks nor
     * saves it (stale), so the next owner can read it from disk. EvangeliumGate calls this for every loaded chunk of a block it hands
     * over, then flushWrites, then confirms. False when the chunk is not loaded.
     */
    public static boolean releaseChunk(final org.bukkit.World world, final int chunkX, final int chunkZ) {
        final ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) world).getHandle();
        final ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder holder =
                ((ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(chunkX, chunkZ);
        if (holder == null) return false;
        holder.save(false);
        STALE.add(key(chunkX, chunkZ));
        return true;
    }

    /** blocks until every write of the world queued so far is on disk (not on a tick thread) */
    public static void flushWrites(final org.bukkit.World world) {
        ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.flush(((org.bukkit.craftbukkit.CraftWorld) world).getHandle());
    }

    // ------------------------------------------------------------------ storage over the links (the default)

    /**
     * Storage: "link" (default) = every server keeps its own copy of the world; each saved chunk a server owns is sent to the others
     * (replicate -> sink -> EvangeliumGate -> the launcher links), which write it into their copy (writeReplica). "shared" = all servers
     * use one world folder (one machine, or a network share).
     */
    public static final boolean SHARED = ACTIVE && "shared".equals(System.getProperty("evangeliumserver.cluster.storage"));
    public static final boolean LINK = ACTIVE && !SHARED;
    private static volatile java.util.function.Consumer<String> replicaSink;
    private static final ThreadLocal<Boolean> REPLICA_WRITE = new ThreadLocal<>();
    private static final java.util.concurrent.ExecutorService REPLICATOR = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Evangelium cluster replication");
        t.setDaemon(true);
        return t;
    });

    /** EvangeliumGate: where saved chunks go ("world|type|x|z|base64 of the compressed tag", type 0 blocks, 1 POI, 2 entities) */
    public static void setReplicaSink(final java.util.function.Consumer<String> sink) {
        replicaSink = sink;
    }

    /** whether this write is a replica from the owner (MoonriseRegionFileIO.scheduleSave lets it through) */
    public static boolean replicaWrite() {
        return Boolean.TRUE.equals(REPLICA_WRITE.get());
    }

    /** a chunk this server owns was saved: send it to the others (in save order, off the saving thread) */
    public static void replicate(final ServerLevel level, final int type, final int chunkX, final int chunkZ, final net.minecraft.nbt.CompoundTag data) {
        final java.util.function.Consumer<String> sink = replicaSink;
        if (!LINK || sink == null || data == null || replicaWrite()) return;
        final String world = level.getWorld().getName();
        REPLICATOR.execute(() -> {
            try {
                final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                net.minecraft.nbt.NbtIo.writeCompressed(data, out);
                sink.accept(world + "|" + type + "|" + chunkX + "|" + chunkZ + "|" + java.util.Base64.getEncoder().encodeToString(out.toByteArray()));
            } catch (final Throwable t) {
                // not sent: the next save of the chunk sends it
            }
        });
    }

    /** a chunk saved by its owner on another server: into this server's copy of the world (never over a chunk this server owns) */
    public static void writeReplica(final String line) {
        final String[] x = line.split("\\|", 5);
        if (x.length != 5) return;
        final org.bukkit.World w = org.bukkit.Bukkit.getWorld(x[0]);
        if (w == null) return;
        final ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) w).getHandle();
        try {
            final int type = Integer.parseInt(x[1]), cx = Integer.parseInt(x[2]), cz = Integer.parseInt(x[3]);
            if (owns(level, cx, cz) && !STALE.contains(key(cx, cz))) return;
            final net.minecraft.nbt.CompoundTag tag = net.minecraft.nbt.NbtIo.readCompressed(
                    new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(x[4])), net.minecraft.nbt.NbtAccounter.unlimitedHeap());
            REPLICA_WRITE.set(Boolean.TRUE);
            try {
                ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.scheduleSave(level, cx, cz, tag,
                        ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType.values()[type]);
            } finally {
                REPLICA_WRITE.remove();
            }
        } catch (final Throwable t) {
            // a broken entry
        }
    }

    /** a chunk as this server has it on disk ("base64 of the compressed tag"), or null (not there); blocks: not on a tick thread */
    public static String readChunk(final org.bukkit.World w, final int type, final int chunkX, final int chunkZ) {
        try {
            final net.minecraft.nbt.CompoundTag tag = ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.loadData(
                    ((org.bukkit.craftbukkit.CraftWorld) w).getHandle(), chunkX, chunkZ,
                    ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType.values()[type],
                    ca.spottedleaf.concurrentutil.util.Priority.HIGHER);
            if (tag == null) return null;
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.writeCompressed(tag, out);
            return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (final Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ files

    /** The world folder's lock file: cluster servers share the folder, each locks its own (two copies of one server still cannot). */
    public static String lockFileName() {
        return ACTIVE ? "session-" + SELF + ".lock" : "session.lock";
    }

    /**
     * Whether this server may repair (rewrite the header of) a region file: only one it owns (a region file is one block). Another
     * server writes the others; a header read here earlier is stale and a "repair" would corrupt it (seen 2026-12-03).
     */
    public static boolean mayRepairRegionFile(final java.nio.file.Path path) {
        if (!ACTIVE) return true;
        final String p = path.toString().replace('\\', '/');
        if (p.contains("/DIM-1/") || p.contains("/DIM1/") || p.contains("/dimensions/")) return otherWorlds();
        final String[] name = path.getFileName().toString().split("\\.");   // r.<x>.<z>.mca
        if (name.length != 4) return false;
        try {
            final int bx = Integer.parseInt(name[1]), bz = Integer.parseInt(name[2]);
            if (!STALE.isEmpty()) for (final long k : STALE) if ((int) (k >> 32) >> BLOCK_SHIFT == bx && (int) k >> BLOCK_SHIFT == bz) return false;
            // every eighth of the block must be this server's (a split block's file holds other servers' chunks too)
            for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) if (!SELF.equals(ownerOf((bx << BLOCK_SHIFT) + i * 8, (bz << BLOCK_SHIFT) + j * 8))) return false;
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ border block changes (phase 2)

    /** blocks from a border within which changes are sent to the other servers (their players see this far across) */
    public static final int MIRROR_RANGE = Integer.getInteger("evangeliumserver.cluster.mirrorRange", 48);
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> BORDER_CHANGES = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger QUEUED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * Every block change on owned ground near a border (LevelChunk.setBlockState: players, explosions, fluids, pistons, commands,
     * plugins alike) is queued as "world|x|y|z|state"; EvangeliumGate drains it every tick (drainBorderChanges) and sends it on.
     */
    public static void noteBlockChange(final Level level, final net.minecraft.core.BlockPos pos, final net.minecraft.world.level.block.state.BlockState state) {
        if (level.isClientSide() || level.dimension() != Level.OVERWORLD) return;
        if (!SELF.equals(ownerOf(pos.getX() >> 4, pos.getZ() >> 4)) || (!STALE.isEmpty() && STALE.contains(key(pos.getX() >> 4, pos.getZ() >> 4)))) return;
        if (!nearBorder(pos.getX(), pos.getZ(), MIRROR_RANGE) || QUEUED.get() > 100_000) return;   // a runaway (a huge fill) must not eat the heap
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
}
