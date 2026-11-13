package com.samurailemon.worldmap;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.storage.LevelResource;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Everything the map remembers about the current level: a {@link ChunkSnapshot} per explored chunk,
 * kept in memory and saved to {@code .minecraft/cartographers_atlas/<world>/<dimension>/r.<x>.<z>.dat}, one
 * compressed NBT file per 32x32-chunk region.
 *
 * <p>That's the surface. Underground (and always under a ceiling, as in the Nether) it's instead a
 * {@link CaveCapture cave layer} around the player's height, kept apart in
 * {@code <dimension>/caves/<layer>/}: only the layer shown is held and captured.
 *
 * <p>Snapshots are taken as the player explores: a sweep over the loaded chunks re-captures each
 * about once a minute, and every chunk is captured once more as it unloads. Region files are read
 * when first needed and written every 30 seconds and on leaving, both on a background thread.
 * Everything else runs on the client thread.
 */
final class MapStore {
	static final MapStore INSTANCE = new MapStore();

	private static final Logger LOG = LogUtils.getLogger();
	private static final int RECAPTURE_TICKS = 20 * 60;
	private static final int SAVE_TICKS = 20 * 30;
	/** Per tick, how many chunk positions the sweep looks at and how many it may capture. */
	private static final int SWEEP_STEPS = 128, SWEEP_CAPTURES = 2;
	/** Most time per tick spent capturing chunks that just loaded. */
	private static final long LOAD_CAPTURE_NANOS = 2_000_000;
	/** Longest a loaded chunk waits for its neighbors before it's captured anyway (at the edge of the view distance, some never load). */
	private static final int LOAD_WAIT_TICKS = 40;
	private static final int FILE_VERSION = 1;
	/** How long a different layer has to be wanted before switching to it, so passing moments don't flicker. */
	private static final int LAYER_SWITCH_TICKS = 10;

	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "Cartographer's Atlas IO");
		thread.setDaemon(true);
		return thread;
	});
	private final HolderGetter<Block> blockLookup = BuiltInRegistries.BLOCK.asLookup();

	private final Long2ObjectOpenHashMap<ChunkSnapshot> chunks = new Long2ObjectOpenHashMap<>();
	/** Game ticks (since attaching) at which each chunk was last captured this session. */
	private final Long2LongOpenHashMap capturedAt = new Long2LongOpenHashMap();
	private final LongOpenHashSet regionsRead = new LongOpenHashSet();
	private final LongOpenHashSet regionsReading = new LongOpenHashSet();
	private final LongOpenHashSet regionsDirty = new LongOpenHashSet();
	/**
	 * Chunks that loaded and are waiting to be captured, oldest first, with the tick each loaded at.
	 * One waits until its neighbors have loaded too (or {@link #LOAD_WAIT_TICKS} pass), so its first
	 * snapshot doesn't take a not-yet-loaded neighbor for unexplored land and tear its edge.
	 */
	private final it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap justLoaded = new it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap();

	@Nullable private ClientLevel level;
	/** This level's folder, and the shown layer's within it (the same for the surface). */
	@Nullable private Path dimensionDir, dir;
	/** The layer shown and captured: {@link CaveCapture#SURFACE} or a cave layer. */
	private int layer = CaveCapture.SURFACE;
	/** Whether the layer has been chosen since attaching; nothing is captured until it is. */
	private boolean layerSettled;
	private int wantedLayer = CaveCapture.SURFACE, wantedTicks;
	/** Chunk bounds of everything remembered: min x, min z, max x, max z; empty when min > max. */
	private int minChunkX = Integer.MAX_VALUE, minChunkZ = Integer.MAX_VALUE, maxChunkX = Integer.MIN_VALUE, maxChunkZ = Integer.MIN_VALUE;
	private long ticks;
	private int sweepCursor;

	@Nullable
	ChunkSnapshot get(int chunkX, int chunkZ) {
		return chunks.get(ChunkPos.asLong(chunkX, chunkZ));
	}

	@Nullable
	ClientLevel level() {
		return level;
	}

	/** The layer shown: {@link CaveCapture#SURFACE} or a cave layer. */
	int layer() {
		return layer;
	}

	/** Where the parchment lies: sea level on the surface, the cut on a cave layer. */
	int paperY() {
		if (level == null) return 63;
		return layer == CaveCapture.SURFACE ? level.getSeaLevel() : CaveCapture.cutY(layer) + 1;
	}

	/** Every client tick: follows level changes, sweeps loaded chunks, saves now and then. */
	void tick(Minecraft minecraft) {
		if (minecraft.level != level) {
			detach();
			if (minecraft.level != null) attach(minecraft);
		}
		if (level == null || minecraft.player == null) return;
		ticks++;
		updateLayer(minecraft.player, minecraft.options.getEffectiveRenderDistance());
		captureJustLoaded();
		sweep(minecraft.player, minecraft.options.getEffectiveRenderDistance());
		if (ticks % SAVE_TICKS == 0) save();
	}

	/** A chunk loaded: it's captured within a few ticks, so new land is on the map right away. */
	void onChunkLoad(ClientLevel level, LevelChunk chunk) {
		if (level == this.level) justLoaded.putIfAbsent(chunk.getPos().toLong(), ticks);
	}

	/** Captures chunks that just loaded, oldest first, for up to {@link #LOAD_CAPTURE_NANOS}. */
	private void captureJustLoaded() {
		long deadline = System.nanoTime() + LOAD_CAPTURE_NANOS;
		var it = justLoaded.long2LongEntrySet().fastIterator();
		while (it.hasNext() && System.nanoTime() < deadline) {
			var entry = it.next();
			long key = entry.getLongKey();
			if (!neighborsLoaded(key) && ticks - entry.getLongValue() < LOAD_WAIT_TICKS) continue;
			it.remove();
			LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false);
			if (chunk != null && !chunk.isEmpty()) capture(chunk);
		}
	}

	private boolean neighborsLoaded(long key) {
		int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if ((dx | dz) != 0 && !level.hasChunk(cx + dx, cz + dz)) return false;
			}
		}
		return true;
	}

	/** Whether the chunk has loaded and is waiting to be captured: meshing next to it should wait for it. */
	boolean awaitingCapture(long key) {
		return justLoaded.containsKey(key);
	}

	void onChunkUnload(ClientLevel level, LevelChunk chunk) {
		justLoaded.remove(chunk.getPos().toLong());
		if (level == this.level && !chunk.isEmpty()) capture(chunk);
	}

	/**
	 * Picks the layer for where the player is. The first pick in a level is made at once; after that
	 * a different layer has to be wanted for {@link #LAYER_SWITCH_TICKS} before it's switched to.
	 */
	private void updateLayer(LocalPlayer player, int radius) {
		int wanted = CaveCapture.wantedLayer(level, player, layer);
		if (!layerSettled) {
			switchLayer(wanted, player, radius);
			return;
		}
		if (wanted == layer) {
			wantedTicks = 0;
			return;
		}
		if (wanted != wantedLayer) {
			wantedLayer = wanted;
			wantedTicks = 0;
		}
		if (++wantedTicks >= LAYER_SWITCH_TICKS) switchLayer(wanted, player, radius);
	}

	/**
	 * Saves the layer shown and shows {@code to} instead: its saved regions are read, and every
	 * loaded chunk is captured into it, nearest the player first.
	 */
	private void switchLayer(int to, LocalPlayer player, int radius) {
		save();
		forgetChunks();
		layer = to;
		layerSettled = true;
		wantedLayer = to;
		wantedTicks = 0;
		dir = to == CaveCapture.SURFACE ? dimensionDir : dimensionDir.resolve("caves").resolve(String.valueOf(to));
		justLoaded.clear();
		ChunkPos center = player.chunkPosition();
		List<ChunkPos> loaded = new ArrayList<>();
		for (int dz = -radius; dz <= radius; dz++) {
			for (int dx = -radius; dx <= radius; dx++) {
				if (level.hasChunk(center.x + dx, center.z + dz)) loaded.add(new ChunkPos(center.x + dx, center.z + dz));
			}
		}
		loaded.sort(java.util.Comparator.comparingInt(pos -> pos.distanceSquared(center)));
		// Already loaded, so captured as soon as there's time, without waiting for neighbors.
		for (ChunkPos pos : loaded) justLoaded.put(pos.toLong(), ticks - LOAD_WAIT_TICKS);
		readAllRegions();
		MapCache.INSTANCE.clear();
	}

	/** Snapshots a loaded chunk now, replacing what was remembered. */
	void capture(LevelChunk chunk) {
		if (level == null || !layerSettled) return;
		long key = chunk.getPos().toLong();
		readRegion(regionOf(chunk.getPos().x, chunk.getPos().z));
		ChunkSnapshot captured = layer == CaveCapture.SURFACE ? SurfaceCapture.capture(level, chunk) : CaveCapture.capture(level, chunk, layer);
		capturedAt.put(key, ticks);
		ChunkSnapshot old = chunks.get(key);
		// Most re-captures find nothing changed: keep the old snapshot, so nothing is re-meshed or saved.
		if (old != null && old.sameAs(captured)) return;
		chunks.put(key, captured);
		extendBounds(chunk.getPos().x, chunk.getPos().z);
		regionsDirty.add(regionOf(chunk.getPos().x, chunk.getPos().z));
		MapCache.INSTANCE.snapshotChanged(key, old == null);
	}

	/** Runs a task on the IO thread, in order with the map's own reads and writes; dropped once shut down. */
	void runIo(Runnable task) {
		if (!io.isShutdown()) io.execute(task);
	}

	/** How many chunks are remembered, for the stats line. */
	int size() {
		return chunks.size();
	}

	/** Calls {@code action} with the key of every remembered chunk. */
	void forEachChunk(java.util.function.LongConsumer action) {
		chunks.keySet().forEach(action);
	}

	/** Chunk bounds of everything remembered as {min x, min z, max x, max z}, or null if nothing is. */
	@Nullable
	int[] exploredBounds() {
		return minChunkX > maxChunkX ? null : new int[] {minChunkX, minChunkZ, maxChunkX, maxChunkZ};
	}

	private void extendBounds(int chunkX, int chunkZ) {
		minChunkX = Math.min(minChunkX, chunkX);
		minChunkZ = Math.min(minChunkZ, chunkZ);
		maxChunkX = Math.max(maxChunkX, chunkX);
		maxChunkZ = Math.max(maxChunkZ, chunkZ);
	}

	/** Starts reading every region file that overlaps the square of chunks around {@code center}. */
	void readRegionsAround(ChunkPos center, int radius) {
		for (int rz = (center.z - radius) >> 5; rz <= (center.z + radius) >> 5; rz++) {
			for (int rx = (center.x - radius) >> 5; rx <= (center.x + radius) >> 5; rx++) {
				readRegion(ChunkPos.asLong(rx, rz));
			}
		}
	}

	/** Queues every changed region to be written. */
	void save() {
		if (dir == null || io.isShutdown()) return;
		for (long region : regionsDirty) {
			// Snapshots never change, so the IO thread can turn them into NBT itself.
			List<ChunkSnapshot> snapshots = regionSnapshots(region);
			Path file = regionFile(dir, region);
			io.execute(() -> write(file, regionTag(snapshots)));
		}
		regionsDirty.clear();
	}

	/** Saves and waits for the writes, for when the game closes. */
	void shutdown() {
		detach();
		io.shutdown();
		try {
			if (!io.awaitTermination(10, TimeUnit.SECONDS)) LOG.warn("World map didn't finish saving");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void attach(Minecraft minecraft) {
		level = minecraft.level;
		Path root = minecraft.gameDirectory.toPath().resolve("cartographers_atlas");
		String world = worldName(minecraft);
		dimensionDir = root.resolve(world).resolve(safe(level.dimension().location().toString()));
		dir = dimensionDir;
		layer = CaveCapture.SURFACE;
		layerSettled = false; // chosen on the first tick with a player, which also reads the regions
		ticks = 0;
		Waypoints.INSTANCE.attach(dimensionDir);
	}

	/** Starts reading every region file saved for this level, so the whole explored map can be shown. */
	private void readAllRegions() {
		if (dir == null || !Files.isDirectory(dir)) return;
		try (var files = Files.list(dir)) {
			files.forEach(file -> {
				String[] parts = file.getFileName().toString().split("\\.");
				if (parts.length != 4 || !parts[0].equals("r") || !parts[3].equals("dat")) return;
				try {
					readRegion(ChunkPos.asLong(Integer.parseInt(parts[1]), Integer.parseInt(parts[2])));
				} catch (NumberFormatException ignored) {
					// not one of ours
				}
			});
		} catch (IOException e) {
			LOG.warn("Couldn't list world map regions in {}", dir, e);
		}
	}

	/** Saves, then forgets the level. */
	private void detach() {
		if (level == null) return;
		save();
		Waypoints.INSTANCE.detach();
		forgetChunks();
		justLoaded.clear();
		level = null;
		dimensionDir = dir = null;
		layer = CaveCapture.SURFACE;
		layerSettled = false;
	}

	/** Forgets every remembered chunk (after saving them), as when leaving a level or layer. */
	private void forgetChunks() {
		chunks.clear();
		capturedAt.clear();
		regionsRead.clear();
		regionsReading.clear();
		regionsDirty.clear();
		minChunkX = minChunkZ = Integer.MAX_VALUE;
		maxChunkX = maxChunkZ = Integer.MIN_VALUE;
	}

	/** Captures loaded chunks around the player that are new or more than a minute old, a few per tick. */
	private void sweep(LocalPlayer player, int radius) {
		int side = radius * 2 + 1;
		ChunkPos center = player.chunkPosition();
		int captures = 0;
		for (int step = 0; step < SWEEP_STEPS && captures < SWEEP_CAPTURES; step++) {
			sweepCursor = (sweepCursor + 1) % (side * side);
			int cx = center.x + sweepCursor % side - radius, cz = center.z + sweepCursor / side - radius;
			LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
			if (chunk == null || chunk.isEmpty()) continue;
			long last = capturedAt.getOrDefault(ChunkPos.asLong(cx, cz), -1);
			if (last >= 0 && ticks - last < RECAPTURE_TICKS) continue;
			capture(chunk);
			captures++;
		}
	}

	private void readRegion(long region) {
		if (dir == null || io.isShutdown() || regionsRead.contains(region) || !regionsReading.add(region)) return;
		Path forDir = dir;
		Path file = regionFile(dir, region);
		// Read and decode on the IO thread; the client thread only files the results.
		CompletableFuture.supplyAsync(() -> decode(file, read(file), blockLookup), io)
				.thenAcceptAsync(snapshots -> onRegionRead(forDir, region, snapshots), Minecraft.getInstance());
	}

	/** The region file's chunks as snapshots, skipping damaged ones. IO thread. */
	private static List<ChunkSnapshot> decode(Path file, @Nullable CompoundTag tag, HolderGetter<Block> blockLookup) {
		List<ChunkSnapshot> snapshots = new ArrayList<>();
		if (tag == null) return snapshots;
		ListTag list = tag.getList("chunks", Tag.TAG_COMPOUND);
		for (int i = 0; i < list.size(); i++) {
			try {
				snapshots.add(ChunkSnapshot.load(list.getCompound(i), blockLookup));
			} catch (RuntimeException e) {
				LOG.warn("Skipping a damaged world map chunk in {}", file, e);
			}
		}
		return snapshots;
	}

	private void onRegionRead(Path forDir, long region, List<ChunkSnapshot> snapshots) {
		if (!forDir.equals(dir)) return; // left that world meanwhile
		regionsReading.remove(region);
		regionsRead.add(region);
		for (ChunkSnapshot snapshot : snapshots) {
			long key = ChunkPos.asLong(snapshot.chunkX, snapshot.chunkZ);
			// Anything captured this session is newer than the file.
			if (chunks.putIfAbsent(key, snapshot) == null) {
				extendBounds(snapshot.chunkX, snapshot.chunkZ);
				MapCache.INSTANCE.snapshotChanged(key, true);
			}
		}
	}

	/** The region's snapshots, for saving. Client thread. */
	private List<ChunkSnapshot> regionSnapshots(long region) {
		int rx = ChunkPos.getX(region), rz = ChunkPos.getZ(region);
		List<ChunkSnapshot> snapshots = new ArrayList<>();
		for (int z = 0; z < 32; z++) {
			for (int x = 0; x < 32; x++) {
				ChunkSnapshot snapshot = get(rx * 32 + x, rz * 32 + z);
				if (snapshot != null) snapshots.add(snapshot);
			}
		}
		return snapshots;
	}

	/** Snapshots as a region file's NBT. Any thread: snapshots never change. */
	private static CompoundTag regionTag(List<ChunkSnapshot> snapshots) {
		ListTag list = new ListTag();
		for (ChunkSnapshot snapshot : snapshots) list.add(snapshot.save());
		CompoundTag tag = new CompoundTag();
		tag.putInt("version", FILE_VERSION);
		tag.put("chunks", list);
		return tag;
	}

	@Nullable
	private static CompoundTag read(Path file) {
		if (!Files.exists(file)) return null;
		try {
			CompoundTag tag = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
			if (tag.getInt("version") != FILE_VERSION) return null;
			return tag;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Couldn't read world map region {}", file, e);
			return null;
		}
	}

	/**
	 * Writes the region, keeping chunks from the existing file that {@code tag} doesn't have (the
	 * file may not have been read into memory yet). Writes beside the file, then swaps it in, so a
	 * crash mid-write can't corrupt the region. IO thread only.
	 */
	private static void write(Path file, CompoundTag tag) {
		CompoundTag old = read(file);
		if (old != null) {
			ListTag ours = tag.getList("chunks", Tag.TAG_COMPOUND);
			LongOpenHashSet have = new LongOpenHashSet();
			for (int i = 0; i < ours.size(); i++) have.add(ChunkPos.asLong(ours.getCompound(i).getInt("x"), ours.getCompound(i).getInt("z")));
			ListTag theirs = old.getList("chunks", Tag.TAG_COMPOUND);
			for (int i = 0; i < theirs.size(); i++) {
				CompoundTag chunk = theirs.getCompound(i);
				if (!have.contains(ChunkPos.asLong(chunk.getInt("x"), chunk.getInt("z")))) ours.add(chunk);
			}
		}
		try {
			Files.createDirectories(file.getParent());
			Path temp = file.resolveSibling(file.getFileName() + ".tmp");
			NbtIo.writeCompressed(tag, temp);
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			LOG.warn("Couldn't save world map region {}", file, e);
		}
	}

	private static long regionOf(int chunkX, int chunkZ) {
		return ChunkPos.asLong(chunkX >> 5, chunkZ >> 5);
	}

	private static Path regionFile(Path dir, long region) {
		return dir.resolve("r." + ChunkPos.getX(region) + "." + ChunkPos.getZ(region) + ".dat");
	}

	/**
	 * The name of this world's map folder: in singleplayer the save folder's name and the world's
	 * seed (so a new world reusing a deleted one's name starts with a fresh map and no waypoints),
	 * in multiplayer the server address.
	 */
	private static String worldName(Minecraft minecraft) {
		if (minecraft.getSingleplayerServer() != null) {
			return singleplayerName(minecraft) + "-" + Long.toHexString(minecraft.getSingleplayerServer().getWorldData().worldGenOptions().seed());
		}
		ServerData server = minecraft.getCurrentServer();
		return server != null ? "mp-" + safe(server.ip) : "unknown";
	}

	private static String singleplayerName(Minecraft minecraft) {
		Path save = minecraft.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
		return "sp-" + safe(String.valueOf(save.getFileName()));
	}

	private static String safe(String name) {
		return name.replaceAll("[^A-Za-z0-9._-]", "_");
	}
}
