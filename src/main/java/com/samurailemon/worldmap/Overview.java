package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;

import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

import java.util.function.LongPredicate;

/**
 * Low-detail terrain for every explored chunk that has no detailed mesh: each chunk drawn as 4x4
 * flat-colored blocks, each 4x4 blocks wide, as tall as the tallest column under it and colored
 * with its blocks' average texture colors and biome tint. Cells under the parchment at a
 * {@link TornEdge torn edge} are left out, judged at each cell's middle.
 *
 * <p>Each chunk's geometry is worked out once and cached (until its snapshot or a neighbor's
 * changes); the GPU holds one buffer per 32x32-chunk region, assembled from those pieces, so a
 * chunk handing over to or from its detailed mesh only costs a quick reassembly. Render thread only.
 */
final class Overview {
	/** Blocks per cell side, and cells per chunk side. */
	private static final int CELL = 4, CELLS = 16 / CELL;
	private static final int HIDDEN = Integer.MIN_VALUE;
	private static final float SHADE_NS = 0.8f, SHADE_EW = 0.64f;
	/** Ints per cached vertex: x, y, z (float bits, relative to the region) and ARGB. */
	private static final int STRIDE = 4;

	/** Per explored chunk, its vertices; chunks with nothing to draw have none. */
	private final Long2ObjectOpenHashMap<int[]> geometry = new Long2ObjectOpenHashMap<>();
	/** Chunks whose geometry needs working out again. */
	private final LongOpenHashSet stale = new LongOpenHashSet();
	private final LongOpenHashSet dirtyRegions = new LongOpenHashSet();
	private final Long2ObjectOpenHashMap<VertexBuffer> buffers = new Long2ObjectOpenHashMap<>();
	private final ByteBufferBuilder bytes = new ByteBufferBuilder(1 << 16);
	/** Per chunk, during one update: its cells' heights (top surface Y, or HIDDEN) then colors. */
	private final Long2ObjectOpenHashMap<int[]> cells = new Long2ObjectOpenHashMap<>();
	private final IntArrayList scratch = new IntArrayList();
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

	/**
	 * A chunk's snapshot changed. A newly explored chunk also changes its neighbors (their torn
	 * edges and the walls along their sides), so those are worked out again too.
	 */
	void invalidate(long key, boolean added) {
		int r = added ? 1 : 0;
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) stale.add(ChunkPos.asLong(ChunkPos.getX(key) + dx, ChunkPos.getZ(key) + dz));
		}
	}

	/** The chunk gained or lost its detailed mesh, so its region is reassembled with or without it. */
	void meshChanged(long key) {
		dirtyRegions.add(regionOf(key));
	}

	/** Works out stale chunks, then reassembles changed regions, until {@code deadline} (System.nanoTime). */
	void update(MapView view, LongPredicate meshed, int paperY, long deadline) {
		if (!stale.isEmpty()) {
			view.invalidate();
			BlockColors blockColors = Minecraft.getInstance().getBlockColors();
			LongIterator it = stale.iterator();
			while (it.hasNext() && System.nanoTime() < deadline) {
				long key = it.nextLong();
				it.remove();
				compute(view, blockColors, key, paperY);
			}
			cells.clear();
		}
		LongIterator it = dirtyRegions.iterator();
		while (it.hasNext() && System.nanoTime() < deadline) {
			long region = it.nextLong();
			it.remove();
			assemble(region, meshed, buffers);
		}
	}

	/** Draws every region with whatever texture is bound (the {@link MiniAtlas}, or the haze pass's white). */
	/** Draws the regions: the explored chunks without detailed meshes. */
	void draw(Matrix4f view, Matrix4f projection, ShaderInstance shader, int centerX, int centerY, int centerZ) {
		if (buffers.isEmpty()) return;
		Matrix4f model = new Matrix4f();
		Batch.begin(shader, projection);
		for (Long2ObjectMap.Entry<VertexBuffer> entry : buffers.long2ObjectEntrySet()) {
			int x = ChunkPos.getX(entry.getLongKey()) * 512, z = ChunkPos.getZ(entry.getLongKey()) * 512;
			Batch.draw(shader, entry.getValue(), view.translate(x - centerX, -centerY, z - centerZ, model));
		}
		Batch.end(shader);
	}

	/** GPU regions currently held, for the stats line. */
	int regions() {
		return buffers.size();
	}

	/** Forgets everything; chunks come back as they're invalidated again. */
	void release() {
		buffers.values().forEach(VertexBuffer::close);
		buffers.clear();
		geometry.clear();
		stale.clear();
		dirtyRegions.clear();
		cells.clear();
	}

	private static long regionOf(long chunkKey) {
		return ChunkPos.asLong(ChunkPos.getX(chunkKey) >> 5, ChunkPos.getZ(chunkKey) >> 5);
	}

	/** Puts the region's chunks without detailed meshes into its GPU buffer. */
	/** Puts the region's chunks (those {@code skip} doesn't reject) into its buffer in {@code into}. */
	private void assemble(long region, LongPredicate skip, Long2ObjectOpenHashMap<VertexBuffer> into) {
		int rx = ChunkPos.getX(region), rz = ChunkPos.getZ(region);
		BufferBuilder out = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
		float u = MiniAtlas.u(0, 0.5f), v = MiniAtlas.v(0, 0.5f); // the white tile: color comes from the vertices
		for (int cz = rz * 32; cz < rz * 32 + 32; cz++) {
			for (int cx = rx * 32; cx < rx * 32 + 32; cx++) {
				long key = ChunkPos.asLong(cx, cz);
				int[] vertices = geometry.get(key);
				if (vertices == null || skip.test(key)) continue;
				for (int i = 0; i < vertices.length; i += STRIDE) {
					out.addVertex(Float.intBitsToFloat(vertices[i]), Float.intBitsToFloat(vertices[i + 1]), Float.intBitsToFloat(vertices[i + 2]))
							.setUv(u, v).setColor(vertices[i + 3]);
				}
			}
		}
		MeshData data = out.build();
		VertexBuffer buffer = into.get(region);
		if (data == null) {
			if (buffer != null) into.remove(region).close();
			return;
		}
		if (buffer == null) {
			buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
			into.put(region, buffer);
		}
		buffer.bind();
		buffer.upload(data);
		VertexBuffer.unbind();
	}

	/** Works out a chunk's geometry from its cells and its neighbors' (for the walls between them). */
	private void compute(MapView view, BlockColors blockColors, long key, int paperY) {
		dirtyRegions.add(regionOf(key));
		int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
		int[] chunkCells = cells(view, blockColors, cx, cz);
		if (chunkCells == null) {
			geometry.remove(key);
			return;
		}
		int originX = (cx >> 5) * 512, originZ = (cz >> 5) * 512;
		scratch.clear();
		for (int j = 0; j < CELLS; j++) {
			for (int i = 0; i < CELLS; i++) {
				int h = chunkCells[j * CELLS + i];
				if (h == HIDDEN) continue;
				int color = chunkCells[16 + j * CELLS + i];
				float x0 = cx * 16 + i * CELL - originX, z0 = cz * 16 + j * CELL - originZ, x1 = x0 + CELL, z1 = z0 + CELL;
				quad(x0, h, z0, x0, h, z1, x1, h, z1, x1, h, z0, color, 1);
				for (Direction dir : MapView.SEEN_SIDES) {
					int neighbor = height(view, blockColors, cx, cz, i + dir.getStepX(), j + dir.getStepZ());
					int bottom = neighbor == HIDDEN ? paperY : neighbor;
					if (bottom >= h) continue;
					float s = dir.getAxis() == Direction.Axis.Z ? SHADE_NS : SHADE_EW;
					switch (dir) {
						case NORTH -> quad(x0, h, z0, x0, bottom, z0, x1, bottom, z0, x1, h, z0, color, s);
						case SOUTH -> quad(x1, h, z1, x1, bottom, z1, x0, bottom, z1, x0, h, z1, color, s);
						case WEST -> quad(x0, h, z1, x0, bottom, z1, x0, bottom, z0, x0, h, z0, color, s);
						case EAST -> quad(x1, h, z0, x1, bottom, z0, x1, bottom, z1, x1, h, z1, color, s);
						default -> {}
					}
				}
			}
		}
		if (scratch.isEmpty()) geometry.remove(key);
		else geometry.put(key, scratch.toIntArray());
	}

	/** Height of cell (i, j) of a chunk, where i and j may step one cell into a neighboring chunk. */
	private int height(MapView view, BlockColors blockColors, int cx, int cz, int i, int j) {
		if (i < 0) { cx--; i += CELLS; } else if (i >= CELLS) { cx++; i -= CELLS; }
		if (j < 0) { cz--; j += CELLS; } else if (j >= CELLS) { cz++; j -= CELLS; }
		int[] chunkCells = cells(view, blockColors, cx, cz);
		return chunkCells == null ? HIDDEN : chunkCells[j * CELLS + i];
	}

	/** A chunk's cells, worked out once per update; null for unexplored chunks. */
	@Nullable
	private int[] cells(MapView view, BlockColors blockColors, int cx, int cz) {
		long key = ChunkPos.asLong(cx, cz);
		if (cells.containsKey(key)) return cells.get(key);
		ChunkSnapshot chunk = MapStore.INSTANCE.get(cx, cz);
		int[] result = null;
		if (chunk != null) {
			result = new int[32];
			for (int j = 0; j < CELLS; j++) {
				for (int i = 0; i < CELLS; i++) {
					int c = j * CELLS + i;
					int x = cx * 16 + i * CELL, z = cz * 16 + j * CELL;
					if (!view.has(x + CELL / 2, z + CELL / 2)) {
						result[c] = HIDDEN;
						continue;
					}
					// The tallest column for the height; four columns spread over the cell for the color.
					int top = HIDDEN;
					for (int dz = 0; dz < CELL; dz++) {
						for (int dx = 0; dx < CELL; dx++) {
							int lx = i * CELL + dx, lz = j * CELL + dz;
							if (chunk.top(lx, lz) >= chunk.bottom(lx, lz)) top = Math.max(top, chunk.top(lx, lz) + 1);
						}
					}
					result[c] = top;
					int r = 0, g = 0, b = 0, n = 0;
					for (int s = 0; s < 4; s++) {
						int lx = i * CELL + (s & 1) * 2 + 1, lz = j * CELL + (s >> 1) * 2 + 1;
						if (chunk.top(lx, lz) < chunk.bottom(lx, lz)) continue;
						int rgb = columnColor(view, blockColors, chunk, lx, lz);
						r += rgb >> 16 & 0xFF;
						g += rgb >> 8 & 0xFF;
						b += rgb & 0xFF;
						n++;
					}
					result[16 + c] = n == 0 ? 0x808080 : (r / n) << 16 | (g / n) << 8 | (b / n);
				}
			}
		}
		cells.put(key, result);
		return result;
	}

	/** The color of a column's top block, as the map would show it from far away. */
	private int columnColor(MapView view, BlockColors blockColors, ChunkSnapshot chunk, int lx, int lz) {
		int y = chunk.top(lx, lz);
		BlockState state = chunk.state(lx, y, lz);
		pos.set(chunk.chunkX * 16 + lx, y, chunk.chunkZ * 16 + lz);
		try {
			if (Settings.INSTANCE.mapStyle == Settings.MapStyle.VANILLA) {
				// The vanilla map color, as the detailed meshes draw it.
				FluidState fluid = state.getFluidState();
				int col = (fluid.isEmpty() ? state : fluid.createLegacyBlock()).getMapColor(view, pos).col;
				if (col != 0) return col;
			}
			FluidState fluid = state.getFluidState();
			if (!fluid.isEmpty()) {
				// Any fluid, modded ones too, with the sprite and tint the game draws it with.
				BlockPalette.FluidLook look = BlockPalette.fluid(view, pos, fluid);
				return multiply(MiniAtlas.averageColor(look.slot()), look.color());
			}
			BlockPalette.Entry entry = BlockPalette.get(state);
			int rgb = multiply(MiniAtlas.averageColor(entry.topSlot()), entry.color());
			if (entry.topTint() >= 0) {
				int tint = blockColors.getColor(state, view, pos, entry.topTint());
				if (tint != -1) rgb = multiply(rgb, tint);
			}
			return rgb;
		} catch (RuntimeException e) {
			// A modded block or color provider that expects a real world: its plain map color will do.
			return state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
		}
	}

	private static int multiply(int a, int b) {
		return ((a >> 16 & 0xFF) * (b >> 16 & 0xFF) / 255) << 16 | ((a >> 8 & 0xFF) * (b >> 8 & 0xFF) / 255) << 8
				| (a & 0xFF) * (b & 0xFF) / 255;
	}

	/** Appends a quad to {@link #scratch}. */
	private void quad(float xa, float ya, float za, float xb, float yb, float zb, float xc, float yc, float zc, float xd, float yd,
			float zd, int rgb, float shade) {
		int r = (int) ((rgb >> 16 & 0xFF) * shade), g = (int) ((rgb >> 8 & 0xFF) * shade), b = (int) ((rgb & 0xFF) * shade);
		int color = 0xFF000000 | r << 16 | g << 8 | b;
		vertex(xa, ya, za, color);
		vertex(xb, yb, zb, color);
		vertex(xc, yc, zc, color);
		vertex(xd, yd, zd, color);
	}

	private void vertex(float x, float y, float z, int color) {
		scratch.add(Float.floatToRawIntBits(x));
		scratch.add(Float.floatToRawIntBits(y));
		scratch.add(Float.floatToRawIntBits(z));
		scratch.add(color);
	}
}
