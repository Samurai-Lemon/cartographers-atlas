package com.samurailemon.worldmap;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Everything the map draws, kept ready in the background whether or not the map is open:
 * <ul>
 * <li>detailed GPU meshes of the explored chunks around a focus (the player, or the middle of the
 * view while the map is open), built on worker threads, nearest first;</li>
 * <li>the {@link Overview}, low-detail terrain for every explored chunk without a detailed mesh;</li>
 * <li>the {@link PaperSheet} over everything unexplored.</li>
 * </ul>
 * Opening or panning the map never waits: every explored chunk is always drawn in one detail or
 * the other. Everything here but the mesh jobs themselves runs on the client thread.
 */
final class MapCache {
	private static final Logger LOG = LogUtils.getLogger();
	/** How far from the player, in chunks, detailed meshes are kept ready while the map is closed. */
	static final int RADIUS = 32;
	/** The most the map may ask for while open: enough to cover the screen at the farthest zoom that still shows blocks. */
	static final int MAX_RADIUS = 64;
	/**
	 * Beyond this many detailed meshes, the ones farthest from the focus fall back to low detail.
	 * Well over what any one view needs, so places recently looked at stay detailed.
	 */
	private static final int MAX_MESHES = 17_000;
	/** How far the player may wander from the focus before it follows them, in chunks. */
	private static final int FOLLOW_PLAYER = 4;
	private static final int THREADS = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() - 2));
	/** Jobs handed out at once; few enough that the nearest chunks are still meshed first. */
	private static final int MAX_IN_FLIGHT = THREADS * 3;
	/** Client-thread time per tick spent on map upkeep while playing, and per frame while the map is open. */
	static final long TICK_BUDGET_NANOS = 2_000_000, FRAME_BUDGET_NANOS = 4_000_000;
	/** Least time between re-layings of the paper as land is explored: while playing, and while the map is open. */
	private static final long PAPER_INTERVAL_NANOS = 3_000_000_000L, PAPER_INTERVAL_OPEN_NANOS = 250_000_000L;
	// After the constants above: THREADS isn't a compile-time constant, so it must be set before the constructor runs.
	static final MapCache INSTANCE = new MapCache();

	private final ExecutorService workers = Executors.newFixedThreadPool(THREADS, r -> {
		Thread thread = new Thread(r, "Cartographer's Atlas Mesher");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});
	private final ThreadLocal<ChunkMesher> meshers = ThreadLocal.withInitial(ChunkMesher::new);
	private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();

	private final Long2ObjectOpenHashMap<ChunkMesh> meshes = new Long2ObjectOpenHashMap<>();
	/** The snapshot each mesh was built from, to tell when it's out of date. */
	private final Map<ChunkMesh, ChunkSnapshot> sources = new IdentityHashMap<>();
	/** The snapshot each in-flight job is meshing. */
	private final Long2ObjectOpenHashMap<ChunkSnapshot> inFlight = new Long2ObjectOpenHashMap<>();
	private final LongArrayFIFOQueue queue = new LongArrayFIFOQueue();
	private final LongOpenHashSet queued = new LongOpenHashSet();
	/** Bumped whenever the meshes are thrown away, so jobs started before can be told apart. */
	private final AtomicInteger generation = new AtomicInteger();

	private final Overview overview = new Overview();
	private final PaperSheet paper = new PaperSheet();
	@Nullable private ClientLevel level;
	/** Reads the store directly, for the overview and the paper. */
	@Nullable private MapView storeView;
	@Nullable private ChunkPos focus;
	/** How far from the focus, in chunks, detailed meshes are wanted right now. */
	private int radius = RADIUS;

	/** A finished job: its vertices, or null if meshing failed. */
	private record Result(int generation, long key, ChunkSnapshot snapshot, @Nullable ChunkMesher.Built built) {}

	/**
	 * Every client tick, after {@link MapStore#tick}: follows level changes, keeps the focus on the
	 * player while the map is closed, and does a little upkeep.
	 */
	void tick(Minecraft minecraft) {
		if (minecraft.level != level) {
			clear();
			level = minecraft.level;
			if (level != null) {
				storeView = new MapView(MapStore.INSTANCE::get, level);
				MapStore.INSTANCE.forEachChunk(key -> snapshotChanged(key, true));
			}
		}
		if (level == null || minecraft.player == null || minecraft.screen instanceof WorldMapScreen) return;
		ChunkPos player = minecraft.player.chunkPosition();
		if (focus == null || radius != RADIUS || Math.max(Math.abs(player.x - focus.x), Math.abs(player.z - focus.z)) > FOLLOW_PLAYER) {
			recenter(player, RADIUS);
		}
		work(TICK_BUDGET_NANOS, false);
	}

	/**
	 * While the map is open, keeps everything on screen in full detail: {@code center} is the chunk
	 * in the middle of the view and {@code radius} how far the screen (plus a margin) reaches.
	 * Moves the focus when the view has drifted a quarter of the way out, or needs more reach.
	 */
	void follow(ChunkPos center, int radius) {
		radius = Math.min(radius, MAX_RADIUS);
		if (focus == null || radius > this.radius || radius < this.radius / 2
				|| Math.max(Math.abs(center.x - focus.x), Math.abs(center.z - focus.z)) > Math.max(2, this.radius / 4)) {
			recenter(center, radius);
		}
	}

	/**
	 * Moves the focus that detailed meshes are kept around: queues every explored chunk within
	 * {@code radius} that needs (re)meshing, chunks with no mesh at all first and nearest first,
	 * and drops meshes beyond the cap, farthest first.
	 */
	void recenter(ChunkPos focus, int radius) {
		this.focus = focus;
		this.radius = radius;
		queue.clear();
		queued.clear();
		MapStore.INSTANCE.readRegionsAround(focus, radius);

		List<ChunkPos> fresh = new ArrayList<>(), stale = new ArrayList<>();
		for (int dz = -radius; dz <= radius; dz++) {
			for (int dx = -radius; dx <= radius; dx++) {
				ChunkPos pos = new ChunkPos(focus.x + dx, focus.z + dz);
				if (!needsMesh(pos.toLong())) continue;
				(meshes.containsKey(pos.toLong()) ? stale : fresh).add(pos);
			}
		}
		Comparator<ChunkPos> nearest = Comparator.comparingInt(p -> p.distanceSquared(focus));
		fresh.sort(nearest);
		stale.sort(nearest);
		fresh.forEach(p -> enqueue(p.toLong()));
		stale.forEach(p -> enqueue(p.toLong()));

		evictBeyondCap(focus);
	}

	/** The chunk detailed meshes are kept around, or null before the first tick in a level. */
	@Nullable
	ChunkPos focus() {
		return focus;
	}

	/**
	 * A snapshot was captured or read from disk. Re-meshes it if it's near the focus, and updates
	 * the overview; a newly explored chunk also changes its neighbors' torn edges and the paper.
	 */
	void snapshotChanged(long key, boolean added) {
		overview.invalidate(key, added);
		if (added) paper.invalidate(key);
		enqueueNearFocus(key);
		if (!added) return;
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				long neighbor = ChunkPos.asLong(ChunkPos.getX(key) + dx, ChunkPos.getZ(key) + dz);
				ChunkMesh mesh = neighbor == key ? null : meshes.get(neighbor);
				if (mesh != null) {
					// Its snapshot didn't change, but its mesh shows a torn edge toward this chunk that's no
					// longer there: on screen now, so it jumps the queue.
					sources.remove(mesh);
					enqueueFirstNearFocus(neighbor);
				}
			}
		}
	}

	/**
	 * Lands finished meshes, starts jobs, and keeps the overview and paper up to date, until
	 * {@code budgetNanos} has passed. The paper is laid on a worker thread, more eagerly while the
	 * map is being drawn ({@code drawing}).
	 */
	void work(long budgetNanos, boolean drawing) {
		long deadline = System.nanoTime() + budgetNanos;
		Result result;
		while (System.nanoTime() < deadline && (result = results.poll()) != null) land(result);

		if (level == null || storeView == null) return;
		ClientLevel level = this.level;
		int paperY = MapStore.INSTANCE.paperY(); // where the parchment lies; edge walls reach it
		boolean caves = MapStore.INSTANCE.layer() != CaveCapture.SURFACE;
		boolean mapColors = Settings.INSTANCE.mapStyle == Settings.MapStyle.VANILLA;
		int postponed = 0;
		while (!queue.isEmpty() && inFlight.size() < MAX_IN_FLIGHT && postponed < queue.size() && System.nanoTime() < deadline) {
			long key = queue.dequeueLong();
			queued.remove(key);
			if (!needsMesh(key)) continue;
			int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
			// A neighbor that's loaded but not captured yet would show up as a torn edge: wait for it.
			if (neighborAwaitingCapture(cx, cz)) {
				enqueue(key);
				postponed++;
				continue;
			}
			ChunkSnapshot snapshot = MapStore.INSTANCE.get(cx, cz);
			int r = MapView.AREA_RADIUS, side = MapView.AREA_SIDE;
			ChunkSnapshot[] area = new ChunkSnapshot[side * side];
			for (int dz = -r; dz <= r; dz++) {
				for (int dx = -r; dx <= r; dx++) area[(dz + r) * side + dx + r] = MapStore.INSTANCE.get(cx + dx, cz + dz);
			}
			inFlight.put(key, snapshot);
			int gen = generation.get();
			workers.execute(() -> {
				ChunkMesher.Built built = null;
				try {
					built = meshers.get().mesh(new MapView(MapView.area(cx, cz, area), level), snapshot, paperY, caves, mapColors);
				} catch (Throwable t) {
					LOG.warn("World map couldn't mesh chunk {}, {}", cx, cz, t);
				}
				results.add(new Result(gen, key, snapshot, built));
			});
		}
		overview.update(storeView, meshes::containsKey, paperY, deadline);
		paper.update(storeView, deadline);
		paper.assemble(storeView, focus, radius, paperY, drawing ? PAPER_INTERVAL_OPEN_NANOS : PAPER_INTERVAL_NANOS);
	}

	/** Takes a finished job: uploads it unless the map was reset or the chunk changed since it started. */
	private void land(Result result) {
		if (result.generation != generation.get()) {
			if (result.built != null) result.built.close();
			return;
		}
		if (inFlight.get(result.key) == result.snapshot) inFlight.remove(result.key);
		if (result.built == null) return;
		if (MapStore.INSTANCE.get(ChunkPos.getX(result.key), ChunkPos.getZ(result.key)) != result.snapshot) {
			result.built.close(); // a newer snapshot is queued or meshing
			return;
		}
		ChunkMesh mesh = result.built.upload();
		sources.put(mesh, result.snapshot);
		ChunkMesh old = meshes.put(result.key, mesh);
		if (old != null) {
			sources.remove(old);
			old.close();
		} else {
			overview.meshChanged(result.key); // its low-detail stand-in steps aside
		}
	}

	/** Bytes of detailed mesh vertex data on the GPU. */
	long meshBytes() {
		long total = 0;
		for (ChunkMesh mesh : meshes.values()) total += mesh.bytes;
		return total;
	}

	/** Chunks waiting or being meshed. */
	int pending() {
		return queue.size() + inFlight.size();
	}

	Collection<ChunkMesh> meshes() {
		return meshes.values();
	}

	Overview overview() {
		return overview;
	}

	PaperSheet paper() {
		return paper;
	}

	/** Whether there's a snapshot for the chunk that neither its mesh nor a running job was built from. */
	private boolean needsMesh(long key) {
		ChunkSnapshot snapshot = MapStore.INSTANCE.get(ChunkPos.getX(key), ChunkPos.getZ(key));
		if (snapshot == null || inFlight.get(key) == snapshot) return false;
		ChunkMesh mesh = meshes.get(key);
		return mesh == null || sources.get(mesh) != snapshot;
	}

	private void enqueueNearFocus(long key) {
		if (focus == null) return;
		if (Math.max(Math.abs(ChunkPos.getX(key) - focus.x), Math.abs(ChunkPos.getZ(key) - focus.z)) > radius) return;
		enqueue(key);
	}

	private void enqueueFirstNearFocus(long key) {
		if (focus == null) return;
		if (Math.max(Math.abs(ChunkPos.getX(key) - focus.x), Math.abs(ChunkPos.getZ(key) - focus.z)) > radius) return;
		if (queued.add(key)) queue.enqueueFirst(key);
	}

	private static boolean neighborAwaitingCapture(int cx, int cz) {
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if ((dx | dz) != 0 && MapStore.INSTANCE.awaitingCapture(ChunkPos.asLong(cx + dx, cz + dz))) return true;
			}
		}
		return false;
	}

	private void enqueue(long key) {
		if (queued.add(key)) queue.enqueue(key);
	}

	private void evictBeyondCap(ChunkPos focus) {
		if (meshes.size() <= MAX_MESHES) return;
		List<Long2ObjectMap.Entry<ChunkMesh>> entries = new ArrayList<>(meshes.long2ObjectEntrySet());
		entries.sort(Comparator.comparingInt(e -> -focus.distanceSquared(e.getLongKey())));
		for (int i = 0; i < entries.size() - MAX_MESHES; i++) {
			long key = entries.get(i).getLongKey();
			ChunkMesh mesh = meshes.remove(key);
			sources.remove(mesh);
			mesh.close();
			overview.meshChanged(key); // back to low detail
		}
	}

	/** Frees everything drawn; called when leaving a level or when textures change. Running jobs are discarded as they land. */
	void clear() {
		generation.incrementAndGet();
		meshes.values().forEach(ChunkMesh::close);
		meshes.clear();
		sources.clear();
		inFlight.clear();
		queue.clear();
		queued.clear();
		Result result;
		while ((result = results.poll()) != null) {
			if (result.built != null) result.built.close();
		}
		overview.release();
		paper.release();
		storeView = null;
		level = null;
		focus = null;
		radius = RADIUS;
	}
}
