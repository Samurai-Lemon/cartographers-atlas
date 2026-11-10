package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/**
 * Turns a {@link ChunkSnapshot} into a {@link ChunkMesh} of simple textured boxes: one box per
 * block (its outline's bounding box), textured with a {@link MiniAtlas} tile of the block's
 * sprite and tinted by biome.
 *
 * <p>For the look, rather than accuracy:
 * <ul>
 * <li>faces are shaded by direction, like vanilla (top brightest, east/west darkest);</li>
 * <li>top faces get corner ambient occlusion, which outlines terraces and tree canopies;</li>
 * <li>blocks sunk below the ground around them (pits, ravines, cave mouths, deep sea floors) darken with depth;</li>
 * <li>each block's brightness is nudged by a positional hash, so repeated tiles don't read as a grid;</li>
 * <li>plants (grass, ferns, flowers, saplings) are a cross of two quads; water is one flat translucent surface.</li>
 * </ul>
 * Bottom faces are never emitted: the camera always looks down.
 */
final class ChunkMesher implements AutoCloseable {
	private static final float WATER_SURFACE = 0.875f;
	private static final int WATER_ALPHA = 210;
	/** Brightness of a top-face corner with 0..3 occluding blocks around it. */
	private static final float[] AO = {1f, 0.86f, 0.74f, 0.6f};
	private static final float SHADE_NS = 0.8f, SHADE_EW = 0.64f, SHADE_PLANT = 0.9f;
	/** How far a plant's cross sits in from the block's corners, like vanilla's. */
	private static final float PLANT_INSET = 0.15f;
	/** How far, in blocks, each direction is searched for the ground that encloses a column. */
	private static final int ENCLOSURE_RANGE = 8;
	/** Depth darkening: free for the first blocks below the surroundings, then this much per block, down to a floor. */
	private static final int DEPTH_FREE = 2;
	private static final float DEPTH_STEP = 0.045f, DEPTH_MIN = 0.25f;
	/** Columns covered by {@link #grounds}: the chunk plus the search range and one more for neighbors' faces. */
	private static final int GROUND_MARGIN = ENCLOSURE_RANGE + 1, GROUND_SPAN = 16 + 2 * GROUND_MARGIN;

	private final ByteBufferBuilder opaqueBytes = new ByteBufferBuilder(1 << 18);
	private final ByteBufferBuilder translucentBytes = new ByteBufferBuilder(1 << 16);
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
	private final int[] grounds = new int[GROUND_SPAN * GROUND_SPAN];
	/** Surrounding ground level of the chunk's columns and the ring just outside it, indexed (lz + 1) * 18 + lx + 1. */
	private final int[] surroundings = new int[18 * 18];
	private final int[] directionHighs = new int[4];

	/** The remembered world, standing in for the level; neighbors' blocks and biomes come from it too. */
	private MapView level;
	private ChunkSnapshot chunk;
	private BlockColors blockColors;
	private int baseX, baseZ;
	/** The block being drawn, chunk-local; UVs are taken relative to it. */
	private int bx, by, bz;

	/** Meshes the blocks of each column's run in {@code chunk}. Must run on the render thread: it uploads to the GPU. */
	ChunkMesh mesh(MapView view, ChunkSnapshot chunk) {
		this.level = view;
		this.chunk = chunk;
		view.invalidate();
		blockColors = Minecraft.getInstance().getBlockColors();
		baseX = chunk.chunkX * 16;
		baseZ = chunk.chunkZ * 16;
		BufferBuilder opaque = new BufferBuilder(opaqueBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
		BufferBuilder translucent = new BufferBuilder(translucentBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
		computeSurroundings();

		int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;

		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				for (int y = chunk.top(lx, lz); y >= chunk.bottom(lx, lz); y--) {
					BlockState state = chunk.state(lx, y, lz);
					if (state.isAir()) continue;
					pos.set(baseX + lx, y, baseZ + lz);
					bx = lx;
					by = y;
					bz = lz;

					boolean drew = false;
					FluidState fluid = state.getFluidState();
					if (!fluid.isEmpty()) drew = fluid(fluid, opaque, translucent);
					drew |= block(state, opaque, translucent);
					if (drew) {
						minY = Math.min(minY, y);
						maxY = Math.max(maxY, y);
					}
				}
			}
		}

		this.level = null;
		this.chunk = null;
		return new ChunkMesh(chunk.chunkX, chunk.chunkZ, minY, maxY + 1, upload(opaque.build()), upload(translucent.build()));
	}

	/** Draws the block at {@link #pos}: plants as a cross, everything else as its outline's bounding box. */
	private boolean block(BlockState state, BufferBuilder opaque, BufferBuilder translucent) {
		BlockPalette.Entry entry;
		if (state.getBlock() instanceof BushBlock) {
			entry = BlockPalette.get(state);
			int color = tint(entry.color(), entry.topTint(), state);
			cross(opaque, entry.topSlot(), color, noise() * SHADE_PLANT * depthShade(0, 0));
			return true;
		}
		if (state.canBeReplaced() && !(state.getBlock() instanceof SnowLayerBlock)) return false; // water, vines
		AABB box;
		if (state.isSolidRender(level, pos)) {
			box = null; // full cube
		} else {
			VoxelShape shape = state.getShape(level, pos);
			if (shape.isEmpty()) return false;
			box = shape.bounds();
		}

		entry = BlockPalette.get(state);
		int top = tint(entry.color(), entry.topTint(), state);
		int side = entry.sideTint() == entry.topTint() ? top : tint(entry.color(), entry.sideTint(), state);
		boolean isTranslucent = ItemBlockRenderTypes.getChunkRenderType(state) == RenderType.translucent();
		BufferBuilder out = isTranslucent ? translucent : opaque;

		float x0 = bx, y0 = by, z0 = bz, x1 = bx + 1, y1 = by + 1, z1 = bz + 1;
		if (box != null) {
			x0 += (float) box.minX;
			y0 += (float) box.minY;
			z0 += (float) box.minZ;
			x1 = bx + (float) box.maxX;
			y1 = by + (float) box.maxY;
			z1 = bz + (float) box.maxZ;
		}
		boolean full = box == null;
		box(out, x0, y0, z0, x1, y1, z1, entry.topSlot(), top, entry.sideSlot(), side, 255, noise(), full, full || box.maxY == 1);
		return true;
	}

	/** Water as a flat surface just below the block top, with sides only where it meets open air. */
	private boolean fluid(FluidState fluid, BufferBuilder opaque, BufferBuilder translucent) {
		boolean water = fluid.is(FluidTags.WATER);
		boolean covered = level.getFluidState(probe.setWithOffset(pos, Direction.UP)).getType().isSame(fluid.getType());
		int slot = BlockPalette.particleSlot(water ? Blocks.WATER.defaultBlockState() : Blocks.LAVA.defaultBlockState());
		int color = water ? BiomeColors.getAverageWaterColor(level, pos) & 0xFFFFFF : 0xFFFFFF;
		BufferBuilder out = water ? translucent : opaque;
		int alpha = water ? WATER_ALPHA : 255;

		float x0 = bx, z0 = bz, x1 = bx + 1, z1 = bz + 1, y1 = by + (covered ? 1 : WATER_SURFACE);
		float shade = depthShade(0, 0);
		if (!covered) top(out, x0, y1, z0, x1, z1, slot, color, shade, shade, shade, shade, alpha);
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockState next = level.getBlockState(probe.setWithOffset(pos, dir));
			if (!next.getFluidState().isEmpty() || next.isSolidRender(level, probe)) continue;
			sideFace(out, dir, x0, by, z0, x1, y1, z1, slot, color, 1f, alpha);
		}
		return true;
	}

	/**
	 * Emits a box's top and four sides. Faces on the block's boundary are skipped where the
	 * neighbor hides them ({@code cull}); {@code ao} darkens top-face corners next to raised neighbors.
	 */
	private void box(BufferBuilder out, float x0, float y0, float z0, float x1, float y1, float z1, int topSlot, int top,
			int sideSlot, int side, int alpha, float noise, boolean cull, boolean ao) {
		if (!(cull && occludes(Direction.UP))) {
			float a00 = 1, a01 = 1, a11 = 1, a10 = 1;
			if (ao) {
				a00 = cornerAo(-1, -1);
				a01 = cornerAo(-1, 1);
				a11 = cornerAo(1, 1);
				a10 = cornerAo(1, -1);
			}
			float s = noise * depthShade(0, 0);
			top(out, x0, y1, z0, x1, z1, topSlot, top, s * a00, s * a01, s * a11, s * a10, alpha);
		}
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			if (cull && occludes(dir)) continue;
			sideFace(out, dir, x0, y0, z0, x1, y1, z1, sideSlot, side, noise, alpha);
		}
	}

	/** A horizontal face at height {@code y}, with a brightness per corner. */
	private void top(BufferBuilder out, float x0, float y, float z0, float x1, float z1, int slot, int rgb, float s00, float s01,
			float s11, float s10, int alpha) {
		vertex(out, x0, y, z0, slot, x0 - bx, z0 - bz, rgb, s00, alpha);
		vertex(out, x0, y, z1, slot, x0 - bx, z1 - bz, rgb, s01, alpha);
		vertex(out, x1, y, z1, slot, x1 - bx, z1 - bz, rgb, s11, alpha);
		vertex(out, x1, y, z0, slot, x1 - bx, z0 - bz, rgb, s10, alpha);
	}

	private void sideFace(BufferBuilder out, Direction dir, float x0, float y0, float z0, float x1, float y1, float z1, int slot,
			int rgb, float noise, int alpha) {
		// A wall is as dark as the space it faces: a ravine's walls darken, an open cliff's don't.
		float s = noise * (dir.getAxis() == Direction.Axis.Z ? SHADE_NS : SHADE_EW) * depthShade(dir.getStepX(), dir.getStepZ());
		// Texture top at the block's top, so a slab shows the lower part of its side texture.
		float v0 = 1 - (y1 - by), v1 = 1 - (y0 - by);
		switch (dir) {
			case NORTH -> wall(out, x0, z0, x1, z0, x0 - bx, x1 - bx, y0, y1, v0, v1, slot, rgb, s, alpha);
			case SOUTH -> wall(out, x1, z1, x0, z1, x1 - bx, x0 - bx, y0, y1, v0, v1, slot, rgb, s, alpha);
			case WEST -> wall(out, x0, z1, x0, z0, z1 - bz, z0 - bz, y0, y1, v0, v1, slot, rgb, s, alpha);
			case EAST -> wall(out, x1, z0, x1, z1, z0 - bz, z1 - bz, y0, y1, v0, v1, slot, rgb, s, alpha);
			default -> {}
		}
	}

	/** A vertical quad from (xa, za) to (xb, zb), spanning y0..y1. */
	private static void wall(BufferBuilder out, float xa, float za, float xb, float zb, float ua, float ub, float y0, float y1,
			float v0, float v1, int slot, int rgb, float shade, int alpha) {
		vertex(out, xa, y1, za, slot, ua, v0, rgb, shade, alpha);
		vertex(out, xa, y0, za, slot, ua, v1, rgb, shade, alpha);
		vertex(out, xb, y0, zb, slot, ub, v1, rgb, shade, alpha);
		vertex(out, xb, y1, zb, slot, ub, v0, rgb, shade, alpha);
	}

	/** Two full-height quads crossing diagonally, like vanilla plants. */
	private void cross(BufferBuilder out, int slot, int rgb, float shade) {
		float lo = PLANT_INSET, hi = 1 - PLANT_INSET;
		wall(out, bx + lo, bz + lo, bx + hi, bz + hi, 0, 1, by, by + 1, 0, 1, slot, rgb, shade, 255);
		wall(out, bx + lo, bz + hi, bx + hi, bz + lo, 0, 1, by, by + 1, 0, 1, slot, rgb, shade, 255);
	}

	private static void vertex(BufferBuilder out, float x, float y, float z, int slot, float u, float v, int rgb, float shade,
			int alpha) {
		out.addVertex(x, y, z).setUv(MiniAtlas.u(slot, u), MiniAtlas.v(slot, v)).setColor(shade(rgb, shade, alpha));
	}

	/**
	 * Works out, for each column of the chunk and the ring around it, the ground level that
	 * surrounds it: its own ground, or higher if it's enclosed. Enclosed means high ground on at
	 * least two sides within {@link #ENCLOSURE_RANGE}: the second-highest of the highest grounds
	 * found looking each way. A pit or ravine is enclosed; the foot of a one-sided cliff isn't.
	 */
	private void computeSurroundings() {
		for (int gz = 0; gz < GROUND_SPAN; gz++) {
			for (int gx = 0; gx < GROUND_SPAN; gx++) {
				int x = baseX - GROUND_MARGIN + gx, z = baseZ - GROUND_MARGIN + gz;
				grounds[gz * GROUND_SPAN + gx] = level.ground(x, z);
			}
		}
		for (int lz = -1; lz <= 16; lz++) {
			for (int lx = -1; lx <= 16; lx++) {
				int gx = lx + GROUND_MARGIN, gz = lz + GROUND_MARGIN;
				int own = grounds[gz * GROUND_SPAN + gx];
				int found = 0;
				for (Direction dir : Direction.Plane.HORIZONTAL) {
					int high = ChunkSnapshot.NO_GROUND;
					for (int step = 1; step <= ENCLOSURE_RANGE; step++) {
						high = Math.max(high, grounds[(gz + dir.getStepZ() * step) * GROUND_SPAN + gx + dir.getStepX() * step]);
					}
					if (high != ChunkSnapshot.NO_GROUND) directionHighs[found++] = high;
				}
				int enclosing = ChunkSnapshot.NO_GROUND;
				if (found >= 2) {
					Arrays.sort(directionHighs, 0, found);
					enclosing = directionHighs[found - 2];
				}
				surroundings[(lz + 1) * 18 + lx + 1] = own == ChunkSnapshot.NO_GROUND ? ChunkSnapshot.NO_GROUND : Math.max(own, enclosing);
			}
		}
	}

	/**
	 * Brightness for the current block, judged against the surroundings of the column at offset
	 * (dx, dz) from it: darker the further it sits below them, as if the light didn't reach.
	 */
	private float depthShade(int dx, int dz) {
		int surface = surroundings[(bz + dz + 1) * 18 + bx + dx + 1];
		if (surface == ChunkSnapshot.NO_GROUND) return 1;
		int depth = surface - by - DEPTH_FREE;
		return depth <= 0 ? 1 : Math.max(DEPTH_MIN, 1 - depth * DEPTH_STEP);
	}

	/** Brightness of the top-face corner toward (dx, dz), from the three blocks above and around it. */
	private float cornerAo(int dx, int dz) {
		boolean a = occluderAt(dx, 1, 0), b = occluderAt(0, 1, dz);
		int level = a && b ? 3 : (a ? 1 : 0) + (b ? 1 : 0) + (occluderAt(dx, 1, dz) ? 1 : 0);
		return AO[level];
	}

	private boolean occludes(Direction dir) {
		return occluderAt(dir.getStepX(), dir.getStepY(), dir.getStepZ());
	}

	/** Whether the block at an offset from {@link #pos} hides faces: an opaque cube, or leaves. */
	private boolean occluderAt(int dx, int dy, int dz) {
		probe.set(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz);
		int lx = probe.getX() - baseX, lz = probe.getZ() - baseZ;
		BlockState state = lx >= 0 && lx < 16 && lz >= 0 && lz < 16 ? chunk.state(lx, probe.getY(), lz) : level.getBlockState(probe);
		return state.isSolidRender(level, probe) || state.getBlock() instanceof LeavesBlock;
	}

	/** {@code rgb} times the block's biome tint for {@code tintIndex} (none if negative). */
	private int tint(int rgb, int tintIndex, BlockState state) {
		if (tintIndex < 0) return rgb;
		int tint = blockColors.getColor(state, level, pos, tintIndex);
		if (tint == -1) return rgb;
		return mul((rgb >> 16) & 0xFF, (tint >> 16) & 0xFF) << 16 | mul((rgb >> 8) & 0xFF, (tint >> 8) & 0xFF) << 8
				| mul(rgb & 0xFF, tint & 0xFF);
	}

	private static int mul(int a, int b) {
		return a * b / 255;
	}

	/** A steady per-block brightness wobble of about ±4%. */
	private float noise() {
		int h = pos.getX() * 73856093 ^ pos.getY() * 19349663 ^ pos.getZ() * 83492791;
		h ^= h >>> 13;
		h *= 0x5bd1e995;
		h ^= h >>> 15;
		return 0.96f + (h & 0xFF) / 255f * 0.08f;
	}

	private static int shade(int rgb, float f, int alpha) {
		int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * f));
		int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * f));
		int b = Math.min(255, (int) ((rgb & 0xFF) * f));
		return alpha << 24 | r << 16 | g << 8 | b;
	}

	@Nullable
	private static VertexBuffer upload(@Nullable MeshData data) {
		if (data == null) return null;
		VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
		buffer.bind();
		buffer.upload(data); // closes data
		VertexBuffer.unbind();
		return buffer;
	}

	@Override
	public void close() {
		opaqueBytes.close();
		translucentBytes.close();
	}
}
