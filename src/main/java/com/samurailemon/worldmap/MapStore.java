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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Everything the map remembers about the current level: a {@link ChunkSnapshot} per explored chunk,
 * kept in memory and saved to {@code .minecraft/worldmap/<world>/<dimension>/r.<x>.<z>.dat}, one
 * compressed NBT file per 32x32-chunk region.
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
	private static final int FILE_VERSION = 1;

	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "World Map IO");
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

	@Nullable private ClientLevel level;
	@Nullable private Path dir;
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

	/** Every client tick: follows level changes, sweeps loaded chunks, saves now and then. */
	void tick(Minecraft minecraft) {
		if (minecraft.level != level) {
			detach();
			if (minecraft.level != null) attach(minecraft);
		}
		if (level == null || minecraft.player == null) return;
		ticks++;
		sweep(minecraft.player, minecraft.options.getEffectiveRenderDistance());
		if (ticks % SAVE_TICKS == 0) save();
	}

	void onChunkUnload(ClientLevel level, LevelChunk chunk) {
		if (level == this.level && !chunk.isEmpty()) capture(chunk);
	}

	/** Snapshots a loaded chunk now, replacing what was remembered. */
	void capture(LevelChunk chunk) {
		if (level == null) return;
		long key = chunk.getPos().toLong();
		readRegion(regionOf(chunk.getPos().x, chunk.getPos().z));
		chunks.put(key, SurfaceCapture.capture(level, chunk));
		capturedAt.put(key, ticks);
		regionsDirty.add(regionOf(chunk.getPos().x, chunk.getPos().z));
		MapCache.INSTANCE.snapshotChanged(key);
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
			CompoundTag tag = regionTag(region);
			Path file = regionFile(dir, region);
			io.execute(() -> write(file, tag));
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
		dir = minecraft.gameDirectory.toPath().resolve("worldmap").resolve(worldName(minecraft))
				.resolve(safe(level.dimension().location().toString()));
		ticks = 0;
	}

	/** Saves, then forgets the level. */
	private void detach() {
		if (level == null) return;
		save();
		chunks.clear();
		capturedAt.clear();
		regionsRead.clear();
		regionsReading.clear();
		regionsDirty.clear();
		level = null;
		dir = null;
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
		CompletableFuture.supplyAsync(() -> read(file), io)
				.thenAcceptAsync(tag -> onRegionRead(forDir, region, tag), Minecraft.getInstance());
	}

	private void onRegionRead(Path forDir, long region, @Nullable CompoundTag tag) {
		if (!forDir.equals(dir)) return; // left that world meanwhile
		regionsReading.remove(region);
		regionsRead.add(region);
		if (tag == null) return;
		ListTag list = tag.getList("chunks", Tag.TAG_COMPOUND);
		for (int i = 0; i < list.size(); i++) {
			try {
				ChunkSnapshot snapshot = ChunkSnapshot.load(list.getCompound(i), blockLookup);
				long key = ChunkPos.asLong(snapshot.chunkX, snapshot.chunkZ);
				// Anything captured this session is newer than the file.
				if (chunks.putIfAbsent(key, snapshot) == null) MapCache.INSTANCE.snapshotChanged(key);
			} catch (RuntimeException e) {
				LOG.warn("Skipping a damaged world map chunk in {}", regionFile(forDir, region), e);
			}
		}
	}

	/** The region's chunks as NBT. {@code tag.get("chunks")} is a fresh list, safe to hand to the IO thread. */
	private CompoundTag regionTag(long region) {
		int rx = ChunkPos.getX(region), rz = ChunkPos.getZ(region);
		ListTag list = new ListTag();
		for (int z = 0; z < 32; z++) {
			for (int x = 0; x < 32; x++) {
				ChunkSnapshot snapshot = get(rx * 32 + x, rz * 32 + z);
				if (snapshot != null) list.add(snapshot.save());
			}
		}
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

	/** The save folder's name in singleplayer, the server address in multiplayer. */
	private static String worldName(Minecraft minecraft) {
		if (minecraft.getSingleplayerServer() != null) {
			Path save = minecraft.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
			return "sp-" + safe(String.valueOf(save.getFileName()));
		}
		ServerData server = minecraft.getCurrentServer();
		return server != null ? "mp-" + safe(server.ip) : "unknown";
	}

	private static String safe(String name) {
		return name.replaceAll("[^A-Za-z0-9._-]", "_");
	}
}
