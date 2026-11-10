package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Chunk meshes for the current level, kept between map openings so chunks that have unloaded
 * stay on the map. Meshing is spread over frames by {@link #work}. Render thread only.
 */
final class MapCache {
	static final MapCache INSTANCE = new MapCache();

	/** Beyond this many chunks, the ones farthest from the player are dropped. */
	private static final int MAX_MESHES = 4096;

	private final Long2ObjectOpenHashMap<ChunkMesh> meshes = new Long2ObjectOpenHashMap<>();
	private final LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
	@Nullable private ClientLevel level;
	@Nullable private ChunkMesher mesher;

	/**
	 * Queues every loaded chunk within {@code radius} of the center for (re)meshing: chunks not on
	 * the map yet first, then ones already on it, each nearest first. Old meshes stay drawn until replaced.
	 */
	void open(ClientLevel level, ChunkPos center, int radius) {
		if (level != this.level) {
			clear();
			this.level = level;
		}
		queue.clear();

		List<ChunkPos> fresh = new ArrayList<>(), stale = new ArrayList<>();
		for (int dz = -radius; dz <= radius; dz++) {
			for (int dx = -radius; dx <= radius; dx++) {
				ChunkPos pos = new ChunkPos(center.x + dx, center.z + dz);
				if (!level.hasChunk(pos.x, pos.z)) continue;
				(meshes.containsKey(pos.toLong()) ? stale : fresh).add(pos);
			}
		}
		Comparator<ChunkPos> nearest = Comparator.comparingInt(p -> p.distanceSquared(center));
		fresh.sort(nearest);
		stale.sort(nearest);
		fresh.forEach(p -> queue.enqueue(p.toLong()));
		stale.forEach(p -> queue.enqueue(p.toLong()));

		evictBeyond(center);
	}

	/** Meshes queued chunks until {@code budgetNanos} has passed. */
	void work(long budgetNanos) {
		if (level == null) return;
		if (mesher == null) mesher = new ChunkMesher();
		long deadline = System.nanoTime() + budgetNanos;
		while (!queue.isEmpty() && System.nanoTime() < deadline) {
			long key = queue.dequeueLong();
			LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false);
			if (chunk == null) continue;
			ChunkMesh old = meshes.put(key, mesher.mesh(level, chunk));
			if (old != null) old.close();
		}
	}

	int pending() {
		return queue.size();
	}

	Collection<ChunkMesh> meshes() {
		return meshes.values();
	}

	private void evictBeyond(ChunkPos center) {
		if (meshes.size() <= MAX_MESHES) return;
		List<Long2ObjectMap.Entry<ChunkMesh>> entries = new ArrayList<>(meshes.long2ObjectEntrySet());
		entries.sort(Comparator.comparingInt(e -> -center.distanceSquared(e.getLongKey())));
		for (int i = 0; i < entries.size() - MAX_MESHES; i++) {
			meshes.remove(entries.get(i).getLongKey()).close();
		}
	}

	/** Frees every mesh; called when leaving a level. */
	void clear() {
		meshes.values().forEach(ChunkMesh::close);
		meshes.clear();
		queue.clear();
		level = null;
	}
}
