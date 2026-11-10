package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * GPU meshes of the remembered chunks around where the map was opened, built from
 * {@link MapStore}'s snapshots a few per frame by {@link #work}. Meshes are kept between openings
 * and rebuilt when their snapshot changes. Render thread only.
 */
final class MapCache {
	static final MapCache INSTANCE = new MapCache();

	/** How far from the player, in chunks, the map shows remembered terrain. */
	static final int RADIUS = 32;
	/** Beyond this many chunks, the ones farthest from the player are dropped. */
	private static final int MAX_MESHES = (RADIUS * 2 + 1) * (RADIUS * 2 + 1);

	private final Long2ObjectOpenHashMap<ChunkMesh> meshes = new Long2ObjectOpenHashMap<>();
	/** The snapshot each mesh was built from, to tell when it's out of date. */
	private final Map<ChunkMesh, ChunkSnapshot> sources = new IdentityHashMap<>();
	private final LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
	private final LongOpenHashSet queued = new LongOpenHashSet();
	/** Queued chunks that are loaded, to be captured fresh before meshing. */
	private final LongOpenHashSet recapture = new LongOpenHashSet();
	@Nullable private ClientLevel level;
	@Nullable private MapView view;
	@Nullable private ChunkMesher mesher;
	@Nullable private ChunkPos center;

	/**
	 * Starts filling the map around {@code center}: loaded chunks are re-captured, and remembered
	 * chunks without an up-to-date mesh are meshed; chunks with no mesh at all go first, nearest first.
	 */
	void open(ClientLevel level, ChunkPos center, int renderDistance) {
		if (level != this.level) {
			clear();
			this.level = level;
			view = new MapView(MapStore.INSTANCE, level);
		}
		this.center = center;
		clearQueue();
		MapStore.INSTANCE.readRegionsAround(center, RADIUS);

		List<ChunkPos> fresh = new ArrayList<>(), stale = new ArrayList<>();
		for (int dz = -RADIUS; dz <= RADIUS; dz++) {
			for (int dx = -RADIUS; dx <= RADIUS; dx++) {
				ChunkPos pos = new ChunkPos(center.x + dx, center.z + dz);
				boolean loaded = Math.max(Math.abs(dx), Math.abs(dz)) <= renderDistance && level.hasChunk(pos.x, pos.z);
				if (loaded) recapture.add(pos.toLong());
				else if (!needsMesh(pos.toLong())) continue;
				(meshes.containsKey(pos.toLong()) ? stale : fresh).add(pos);
			}
		}
		Comparator<ChunkPos> nearest = Comparator.comparingInt(p -> p.distanceSquared(center));
		fresh.sort(nearest);
		stale.sort(nearest);
		fresh.forEach(p -> enqueue(p.toLong()));
		stale.forEach(p -> enqueue(p.toLong()));

		evictBeyond(center);
	}

	/** The map closed: stop meshing, keep the meshes. */
	void close() {
		center = null;
		clearQueue();
	}

	/** A snapshot was captured or read from disk; re-mesh it if the map is open and it's in range. */
	void snapshotChanged(long key) {
		if (center == null || queued.contains(key)) return;
		if (Math.max(Math.abs(ChunkPos.getX(key) - center.x), Math.abs(ChunkPos.getZ(key) - center.z)) > RADIUS) return;
		enqueue(key);
	}

	/** Meshes queued chunks until {@code budgetNanos} has passed. */
	void work(long budgetNanos) {
		if (level == null || view == null) return;
		if (mesher == null) mesher = new ChunkMesher();
		long deadline = System.nanoTime() + budgetNanos;
		while (!queue.isEmpty() && System.nanoTime() < deadline) {
			long key = queue.dequeueLong();
			if (recapture.remove(key)) {
				LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false);
				if (chunk != null && !chunk.isEmpty()) MapStore.INSTANCE.capture(chunk); // still queued, so no re-enqueue
			}
			queued.remove(key);
			if (!needsMesh(key)) continue;
			ChunkSnapshot snapshot = MapStore.INSTANCE.get(ChunkPos.getX(key), ChunkPos.getZ(key));
			ChunkMesh mesh = mesher.mesh(view, snapshot);
			sources.put(mesh, snapshot);
			ChunkMesh old = meshes.put(key, mesh);
			if (old != null) {
				sources.remove(old);
				old.close();
			}
		}
	}

	int pending() {
		return queue.size();
	}

	Collection<ChunkMesh> meshes() {
		return meshes.values();
	}

	/** Whether there's a snapshot for the chunk that its mesh (if any) wasn't built from. */
	private boolean needsMesh(long key) {
		ChunkSnapshot snapshot = MapStore.INSTANCE.get(ChunkPos.getX(key), ChunkPos.getZ(key));
		if (snapshot == null) return false;
		ChunkMesh mesh = meshes.get(key);
		return mesh == null || sources.get(mesh) != snapshot;
	}

	private void enqueue(long key) {
		if (queued.add(key)) queue.enqueue(key);
	}

	private void clearQueue() {
		queue.clear();
		queued.clear();
		recapture.clear();
	}

	private void evictBeyond(ChunkPos center) {
		if (meshes.size() <= MAX_MESHES) return;
		List<Long2ObjectMap.Entry<ChunkMesh>> entries = new ArrayList<>(meshes.long2ObjectEntrySet());
		entries.sort(Comparator.comparingInt(e -> -center.distanceSquared(e.getLongKey())));
		for (int i = 0; i < entries.size() - MAX_MESHES; i++) {
			ChunkMesh mesh = meshes.remove(entries.get(i).getLongKey());
			sources.remove(mesh);
			mesh.close();
		}
	}

	/** Frees every mesh; called when leaving a level or when textures change. */
	void clear() {
		meshes.values().forEach(ChunkMesh::close);
		meshes.clear();
		sources.clear();
		clearQueue();
		level = null;
		view = null;
		center = null;
	}
}
