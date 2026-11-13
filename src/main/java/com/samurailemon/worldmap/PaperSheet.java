package com.samurailemon.worldmap;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The parchment laid over everything not yet on the map: a flat sheet at sea level with ragged
 * holes torn where explored land is, and a fluffy fog above it. Land higher than the sheet rises
 * out of its holes; lower land sits in them like a pit. Covers everything explored, plus a margin
 * past what the farthest zoom shows.
 *
 * <p>Kept ready in the background: the paper along torn edges is worked out per chunk on the
 * client thread a little at a time and cached; whenever explored land changes, a worker thread
 * lays the whole sheet and fog from those pieces, and the client thread only uploads the result.
 * Opening the map never waits on it.
 */
final class PaperSheet {
	/** Blocks of parchment (and fog) beyond everything explored in every direction: past what even the farthest zoom shows. */
	private static final int MARGIN = 16384;
	/** Blocks per repeat of the paper texture (two blocks per pixel of the vanilla map's middle). */
	private static final int SHEET_BLOCKS = 64;
	/** Brightness of the paper, and of its torn rim, where the lighter inside of the paper shows. */
	private static final float PAPER = 0.92f, RIM = 1f;
	/**
	 * Around each hole, a scorched band: darkest one block out, fading out by {@link #BAND} blocks,
	 * which eases the land into the rest of the sheet. Must stay under 16: chunks two away from
	 * land are laid without it.
	 */
	private static final int BAND = 12;
	private static final float INK = 0.66f;
	private static final int BAND_SPAN = 16 + 2 * BAND;
	/** Chamfer weights for the distance transforms: a straight step, and a diagonal one (about √2). */
	private static final float STRAIGHT = 1, DIAGONAL = 1.4142f;

	/**
	 * The fog over the paper: one layer of {@link PaperTexture#fog fluffy fog} (its own opacity,
	 * about two thirds, times {@link #MIST}), clear over explored land and thickening from
	 * {@link #MIST_CLEAR} to {@link #MIST_FULL} blocks away from it, give or take
	 * {@link #MIST_BILLOW} blocks so the edge billows.
	 */
	private static final float MIST = 1f;
	private static final int MIST_CLEAR = 4, MIST_FULL = 48, MIST_BILLOW = 14;
	/** The fog's height above the paper, and blocks per repeat of its texture: far more than a screen holds. */
	private static final int MIST_HEIGHT = 4, MIST_BLOCKS = 2048;
	/** Faintly warm white. */
	private static final int MIST_COLOR = 0xFAF5EA;
	/** Chunks of fog laid one by one around everything explored, enough to reach full thickness. */
	private static final int MIST_PAD = MIST_FULL / 16 + 2;
	/** Ints per cached edge vertex: x, z (world blocks) and ARGB. */
	private static final int STRIDE = 3;

	private final boolean[] revealed = new boolean[BAND_SPAN * BAND_SPAN];
	/** Per column around the chunk, roughly how many blocks it is from the nearest land column. */
	private final float[] distances = new float[BAND_SPAN * BAND_SPAN];
	private final int[] corners = new int[17 * 17];
	private final IntArrayList scratch = new IntArrayList();

	/** Per chunk along a torn edge, its paper: still-covered columns shaded by the scorch band. Immutable once made. */
	private final Long2ObjectOpenHashMap<int[]> edges = new Long2ObjectOpenHashMap<>();
	/** Chunks whose edge paper needs working out again. */
	private final LongOpenHashSet stale = new LongOpenHashSet();
	private boolean dirty = true;
	private long assembledAt;

	private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "World Map Paper");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});
	/** The latest sheet a worker finished, waiting to be uploaded. */
	private final AtomicReference<Laid> ready = new AtomicReference<>();
	private boolean building;
	/** Bumped by {@link #release}, so a sheet laid before it is thrown away. */
	private int generation;

	@Nullable private VertexBuffer paper, mist;
	/** Block position the uploaded sheet's vertices are relative to, so floats stay precise. */
	private int originX, originZ;

	/** Everything a worker needs to lay the sheet, gathered on the client thread; never changed after. */
	private record Plan(int generation, int originX, int originZ, int y, int bx0, int bz0, int w, int h, int[][] edges,
			boolean[] explored) {}

	/** A laid sheet: its vertices (null where there was nothing), and the buffers holding them. */
	private record Laid(Plan plan, @Nullable MeshData paper, @Nullable MeshData mist, ByteBufferBuilder paperBytes,
			ByteBufferBuilder mistBytes) {
		void close() {
			if (paper != null) paper.close();
			if (mist != null) mist.close();
			paperBytes.close();
			mistBytes.close();
		}
	}

	/**
	 * A chunk was newly explored: the edge paper of every chunk whose torn edge or scorch band it
	 * can reach (two chunks around) is worked out again, and the sheet is laid again.
	 */
	void invalidate(long key) {
		for (int dz = -2; dz <= 2; dz++) {
			for (int dx = -2; dx <= 2; dx++) stale.add(ChunkPos.asLong(ChunkPos.getX(key) + dx, ChunkPos.getZ(key) + dz));
		}
		dirty = true;
	}

	/** Works out stale edge chunks until {@code deadline} (System.nanoTime). Cheap enough to run while playing. */
	void update(MapView view, long deadline) {
		if (stale.isEmpty()) return;
		view.invalidate();
		LongIterator it = stale.iterator();
		while (it.hasNext() && System.nanoTime() < deadline) {
			long key = it.nextLong();
			it.remove();
			int[] edge = edgeChunk(view, ChunkPos.getX(key), ChunkPos.getZ(key));
			if (edge == null) edges.remove(key);
			else edges.put(key, edge);
		}
	}

	/**
	 * Uploads a sheet a worker finished, and starts laying a new one if land changed since the last
	 * and at least {@code intervalNanos} have passed. Laying covers everything explored and around
	 * {@code focus}: the cached edge paper, plain paper over unexplored chunks (merged into runs),
	 * broad strips beyond, and the fog.
	 */
	void assemble(MapView view, @Nullable ChunkPos focus, int radius, int paperY, long intervalNanos) {
		Laid laid = ready.getAndSet(null);
		if (laid != null) upload(laid);

		long now = System.nanoTime();
		if (!dirty || building || paper != null && now - assembledAt < intervalNanos) return;
		Plan plan = plan(view, focus, radius, paperY);
		if (plan == null) return;
		assembledAt = now;
		dirty = !stale.isEmpty(); // come back once the stale edges are worked out
		building = true;
		worker.execute(() -> {
			Laid superseded = ready.getAndSet(lay(plan));
			if (superseded != null) superseded.close(); // never uploaded; a newer sheet replaces it
		});
	}

	private void upload(Laid laid) {
		building = false;
		if (laid.plan.generation != generation || laid.paper == null || laid.mist == null) {
			laid.close();
			return;
		}
		if (paper == null) paper = new VertexBuffer(VertexBuffer.Usage.STATIC);
		if (mist == null) mist = new VertexBuffer(VertexBuffer.Usage.STATIC);
		paper.bind();
		paper.upload(laid.paper);
		mist.bind();
		mist.upload(laid.mist);
		VertexBuffer.unbind();
		laid.paperBytes.close();
		laid.mistBytes.close();
		originX = laid.plan.originX;
		originZ = laid.plan.originZ;
	}

	/** Gathers what laying the sheet needs; null if there's nothing to lay it around yet. */
	@Nullable
	private Plan plan(MapView view, @Nullable ChunkPos focus, int radius, int paperY) {
		int[] bounds = MapStore.INSTANCE.exploredBounds();
		if (focus == null && bounds == null) return null;
		view.invalidate();
		int bx0 = Integer.MAX_VALUE, bz0 = Integer.MAX_VALUE, bx1 = Integer.MIN_VALUE, bz1 = Integer.MIN_VALUE;
		if (focus != null) {
			bx0 = focus.x - radius;
			bz0 = focus.z - radius;
			bx1 = focus.x + radius;
			bz1 = focus.z + radius;
		}
		if (bounds != null) {
			bx0 = Math.min(bx0, bounds[0] - 1);
			bz0 = Math.min(bz0, bounds[1] - 1);
			bx1 = Math.max(bx1, bounds[2] + 1);
			bz1 = Math.max(bz1, bounds[3] + 1);
		}
		// The fog's grid reaches MIST_PAD chunks further than the paper's.
		bx0 -= MIST_PAD;
		bz0 -= MIST_PAD;
		bx1 += MIST_PAD;
		bz1 += MIST_PAD;
		int w = bx1 - bx0 + 1, h = bz1 - bz0 + 1;
		int[][] chunkEdges = new int[w * h][];
		boolean[] explored = new boolean[w * h];
		for (int j = 0; j < h; j++) {
			for (int i = 0; i < w; i++) {
				chunkEdges[j * w + i] = edges.get(ChunkPos.asLong(bx0 + i, bz0 + j));
				explored[j * w + i] = view.explored(bx0 + i, bz0 + j);
			}
		}
		return new Plan(generation, ((bx0 + bx1) / 2) * 16, ((bz0 + bz1) / 2) * 16, paperY, bx0, bz0, w, h, chunkEdges, explored);
	}

	/** Lays the sheet from a plan. Worker thread: touches nothing but the plan and its own buffers. */
	private static Laid lay(Plan plan) {
		ByteBufferBuilder paperBytes = new ByteBufferBuilder(1 << 18), mistBytes = new ByteBufferBuilder(1 << 16);
		try {
			BufferBuilder paperOut = new BufferBuilder(paperBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
			BufferBuilder mistOut = new BufferBuilder(mistBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
			layPaper(plan, paperOut);
			layMist(plan, mistOut);
			return new Laid(plan, paperOut.build(), mistOut.build(), paperBytes, mistBytes);
		} catch (Throwable t) {
			LogUtils.getLogger().warn("World map couldn't lay the parchment", t);
			return new Laid(plan, null, null, paperBytes, mistBytes);
		}
	}

	/** The paper: cached edge pieces, unexplored chunks merged into runs along each row, then four strips beyond. */
	private static void layPaper(Plan plan, BufferBuilder out) {
		int paper = color(PAPER, 0);
		int w = plan.w, h = plan.h;
		for (int j = 0; j < h; j++) {
			int z = (plan.bz0 + j) * 16;
			int runStart = -1;
			for (int i = 0; i <= w; i++) {
				boolean plain = i < w && plan.edges[j * w + i] == null && !plan.explored[j * w + i];
				if (plain) {
					if (runStart < 0) runStart = i;
					continue;
				}
				if (runStart >= 0) {
					quad(plan, out, (plan.bx0 + runStart) * 16, z, (plan.bx0 + i) * 16, z + 16, paper);
					runStart = -1;
				}
				if (i < w && plan.edges[j * w + i] != null) {
					int[] edge = plan.edges[j * w + i];
					for (int k = 0; k < edge.length; k += STRIDE) paperVertex(plan, out, edge[k], edge[k + 1], edge[k + 2]);
				}
			}
		}
		int wx0 = plan.bx0 * 16, wx1 = (plan.bx0 + w) * 16, wz0 = plan.bz0 * 16, wz1 = (plan.bz0 + h) * 16;
		int fx0 = wx0 - MARGIN, fx1 = wx1 + MARGIN, fz0 = wz0 - MARGIN, fz1 = wz1 + MARGIN;
		quad(plan, out, fx0, fz0, fx1, wz0, paper);
		quad(plan, out, fx0, wz1, fx1, fz1, paper);
		quad(plan, out, fx0, wz0, wx0, wz1, paper);
		quad(plan, out, wx1, wz0, fx1, wz1, paper);
	}

	/**
	 * The fog: chunk by chunk, each corner as opaque as its distance from explored land calls for
	 * (clear over land, thickening outward, with a billowing wobble); then four strips of full fog.
	 */
	private static void layMist(Plan plan, BufferBuilder out) {
		int w = plan.w, h = plan.h;
		float[] chunkDistance = new float[w * h];
		for (int k = 0; k < w * h; k++) chunkDistance[k] = plan.explored[k] ? 0 : Float.MAX_VALUE / 2;
		chamfer(chunkDistance, w, h);

		float[] corner = new float[(w + 1) * (h + 1)];
		for (int j = 0; j <= h; j++) {
			for (int i = 0; i <= w; i++) {
				float d = Float.MAX_VALUE;
				for (int k = 0; k < 4; k++) {
					int ci = i - (k & 1), cj = j - (k >> 1);
					if (ci >= 0 && cj >= 0 && ci < w && cj < h) d = Math.min(d, chunkDistance[cj * w + ci]);
				}
				// Chunks count from their middles; land reaches 8 blocks from a corner of its chunk.
				int x = (plan.bx0 + i) * 16, z = (plan.bz0 + j) * 16;
				float billow = (TornEdge.noise(x / 40f, z / 40f, 0x2B7F) - 0.5f) * 2 * MIST_BILLOW;
				float blocks = d * 16 - 8 + billow;
				float t = Mth.clamp((blocks - MIST_CLEAR) / (MIST_FULL - MIST_CLEAR), 0, 1);
				corner[j * (w + 1) + i] = MIST * t * t * (3 - 2 * t);
			}
		}
		for (int j = 0; j < h; j++) {
			for (int i = 0; i < w; i++) {
				float a00 = corner[j * (w + 1) + i], a10 = corner[j * (w + 1) + i + 1];
				float a01 = corner[(j + 1) * (w + 1) + i], a11 = corner[(j + 1) * (w + 1) + i + 1];
				if (a00 + a10 + a01 + a11 == 0) continue;
				int x0 = (plan.bx0 + i) * 16, z0 = (plan.bz0 + j) * 16;
				mistQuad(plan, out, x0, z0, x0 + 16, z0 + 16, a00, a01, a11, a10);
			}
		}
		int wx0 = plan.bx0 * 16, wz0 = plan.bz0 * 16, wx1 = (plan.bx0 + w) * 16, wz1 = (plan.bz0 + h) * 16;
		int fx0 = wx0 - MARGIN, fx1 = wx1 + MARGIN, fz0 = wz0 - MARGIN, fz1 = wz1 + MARGIN;
		mistQuad(plan, out, fx0, fz0, fx1, wz0, MIST, MIST, MIST, MIST);
		mistQuad(plan, out, fx0, wz1, fx1, fz1, MIST, MIST, MIST, MIST);
		mistQuad(plan, out, fx0, wz0, wx0, wz1, MIST, MIST, MIST, MIST);
		mistQuad(plan, out, wx1, wz0, fx1, wz1, MIST, MIST, MIST, MIST);
	}

	private static void quad(Plan plan, BufferBuilder out, int x0, int z0, int x1, int z1, int color) {
		paperVertex(plan, out, x0, z0, color);
		paperVertex(plan, out, x0, z1, color);
		paperVertex(plan, out, x1, z1, color);
		paperVertex(plan, out, x1, z0, color);
	}

	private static void paperVertex(Plan plan, BufferBuilder out, int x, int z, int color) {
		out.addVertex(x - plan.originX, plan.y, z - plan.originZ)
				.setUv(repeatUv(x, plan.originX, SHEET_BLOCKS), repeatUv(z, plan.originZ, SHEET_BLOCKS)).setColor(color);
	}

	/** A fog quad, with an opacity per corner (x0z0, x0z1, x1z1, x1z0). */
	private static void mistQuad(Plan plan, BufferBuilder out, int x0, int z0, int x1, int z1, float a00, float a01, float a11,
			float a10) {
		int[] xs = {x0, x0, x1, x1}, zs = {z0, z1, z1, z0};
		float[] alphas = {a00, a01, a11, a10};
		for (int k = 0; k < 4; k++) {
			int x = xs[k], z = zs[k], color = (int) (alphas[k] * 255) << 24 | MIST_COLOR;
			out.addVertex(x - plan.originX, plan.y + MIST_HEIGHT, z - plan.originZ)
					.setUv(repeatUv(x, plan.originX, MIST_BLOCKS), repeatUv(z, plan.originZ, MIST_BLOCKS)).setColor(color);
		}
	}

	/** Texture coordinate for a texture repeating every {@code blocks}, small near the origin. */
	private static float repeatUv(int coordinate, int origin, int blocks) {
		return (coordinate - origin + Math.floorMod(origin, blocks)) / (float) blocks;
	}

	/** Draws the paper. {@code view} maps world positions relative to {@code (centerX, centerY, centerZ)}. */
	void draw(Matrix4f view, Matrix4f projection, ShaderInstance shader, int centerX, int centerY, int centerZ) {
		if (paper == null) return;
		RenderSystem.setShaderTexture(0, PaperTexture.texture());
		paper.bind();
		paper.drawWithShader(view.translate(originX - centerX, -centerY, originZ - centerZ, new Matrix4f()), projection, shader);
		VertexBuffer.unbind();
	}

	/** Draws the fog, blended over whatever's beneath; after the terrain, so land above it hides it. */
	void drawMist(Matrix4f view, Matrix4f projection, ShaderInstance shader, int centerX, int centerY, int centerZ) {
		if (mist == null) return;
		RenderSystem.setShaderTexture(0, PaperTexture.fog());
		RenderSystem.enableBlend();
		RenderSystem.defaultBlendFunc();
		RenderSystem.depthMask(false);
		mist.bind();
		mist.drawWithShader(view.translate(originX - centerX, -centerY, originZ - centerZ, new Matrix4f()), projection, shader);
		VertexBuffer.unbind();
		RenderSystem.depthMask(true);
		RenderSystem.disableBlend();
	}

	/**
	 * The paper for a chunk along a torn edge, or null for chunks with no torn edge near them (all
	 * land, or all paper). Each column still under the paper gets a quad whose corners are shaded
	 * by how far they are from land, so the tear shows a light torn rim with a scorched band behind it.
	 */
	@Nullable
	private int[] edgeChunk(MapView view, int cx, int cz) {
		if (view.explored(cx, cz) ? !view.nearUnexplored(cx, cz) : !exploredAround(view, cx, cz)) return null;
		int x0 = cx * 16, z0 = cz * 16;
		// Which columns around the chunk show land, by the same test the terrain is drawn with.
		for (int gz = 0; gz < BAND_SPAN; gz++) {
			for (int gx = 0; gx < BAND_SPAN; gx++) revealed[gz * BAND_SPAN + gx] = view.shown(x0 - BAND + gx, z0 - BAND + gz);
		}
		for (int i = 0; i < distances.length; i++) distances[i] = revealed[i] ? 0 : Float.MAX_VALUE / 2;
		chamfer(distances, BAND_SPAN, BAND_SPAN);
		// Each corner's shade from the nearest of the four columns it touches: 0 beside land.
		for (int qz = 0; qz <= 16; qz++) {
			for (int qx = 0; qx <= 16; qx++) {
				int gx = qx + BAND, gz = qz + BAND;
				float d = Math.min(Math.min(distances[(gz - 1) * BAND_SPAN + gx - 1], distances[(gz - 1) * BAND_SPAN + gx]),
						Math.min(distances[gz * BAND_SPAN + gx - 1], distances[gz * BAND_SPAN + gx]));
				corners[qz * 17 + qx] = cornerColor(d);
			}
		}
		scratch.clear();
		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				if (revealed[(lz + BAND) * BAND_SPAN + lx + BAND]) continue;
				int x = x0 + lx, z = z0 + lz;
				corner(x, z, corners[lz * 17 + lx]);
				corner(x, z + 1, corners[(lz + 1) * 17 + lx]);
				corner(x + 1, z + 1, corners[(lz + 1) * 17 + lx + 1]);
				corner(x + 1, z, corners[lz * 17 + lx + 1]);
			}
		}
		return scratch.isEmpty() ? null : scratch.toIntArray();
	}

	private void corner(int x, int z, int color) {
		scratch.add(x);
		scratch.add(z);
		scratch.add(color);
	}

	/** Whether any of the chunk's 8 neighbors is explored. */
	private static boolean exploredAround(MapView view, int cx, int cz) {
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				if ((dx | dz) != 0 && view.explored(cx + dx, cz + dz)) return true;
			}
		}
		return false;
	}

	/** Chamfer distance transform in place over a w x h grid: 0 cells stay, others become the distance to the nearest 0. */
	private static void chamfer(float[] d, int w, int h) {
		for (int j = 0; j < h; j++) {
			for (int i = 0; i < w; i++) {
				int k = j * w + i;
				float v = d[k];
				if (i > 0) v = Math.min(v, d[k - 1] + STRAIGHT);
				if (j > 0) {
					v = Math.min(v, d[k - w] + STRAIGHT);
					if (i > 0) v = Math.min(v, d[k - w - 1] + DIAGONAL);
					if (i < w - 1) v = Math.min(v, d[k - w + 1] + DIAGONAL);
				}
				d[k] = v;
			}
		}
		for (int j = h - 1; j >= 0; j--) {
			for (int i = w - 1; i >= 0; i--) {
				int k = j * w + i;
				float v = d[k];
				if (i < w - 1) v = Math.min(v, d[k + 1] + STRAIGHT);
				if (j < h - 1) {
					v = Math.min(v, d[k + w] + STRAIGHT);
					if (i < w - 1) v = Math.min(v, d[k + w + 1] + DIAGONAL);
					if (i > 0) v = Math.min(v, d[k + w - 1] + DIAGONAL);
				}
				d[k] = v;
			}
		}
	}

	/** Paper at {@code distance} blocks from land: the light torn rim at 0, the darkest ink at 1, plain paper by {@link #BAND}. */
	private static int cornerColor(float distance) {
		if (distance <= 0) return color(RIM, 0);
		if (distance < 1) return color(Mth.lerp(distance, RIM, PAPER * INK), 1);
		float t = Mth.clamp((distance - 1) / (BAND - 1), 0, 1);
		t = t * t * (3 - 2 * t);
		float ink = 1 - t;
		return color(Mth.lerp(t, PAPER * INK, PAPER), ink);
	}

	/** An opaque color at {@code brightness}, browner by {@code ink} (0 to 1), as scorched paper is. */
	private static int color(float brightness, float ink) {
		int r = (int) (255 * brightness), g = (int) (255 * brightness * (1 - 0.08f * ink)), b = (int) (255 * brightness * (1 - 0.24f * ink));
		return 0xFF000000 | r << 16 | g << 8 | b;
	}

	/** Frees the GPU buffers and forgets the edge paper; chunks come back as they're invalidated. A sheet being laid is thrown away. */
	void release() {
		if (paper != null) paper.close();
		if (mist != null) mist.close();
		paper = null;
		mist = null;
		edges.clear();
		stale.clear();
		dirty = true;
		generation++;
		Laid laid = ready.getAndSet(null);
		if (laid != null) laid.close();
		building = false;
	}
}
