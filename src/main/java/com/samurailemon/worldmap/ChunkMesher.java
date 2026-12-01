package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;

import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;

import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;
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
 * <li>blocks sunk below the ground around them (pits, ravines, cave mouths, deep sea floors) darken with depth;
 * seen straight down ({@link Settings#topDown}), where that reads as smudges, tops are instead shaded by height against
 * the block north of them, as other map mods and filled maps do;</li>
 * <li>columns still under the parchment at a {@link TornEdge torn edge} are left out, and land beside the tear is
 * shaded and faded toward the paper's color;</li>
 * <li>each block's brightness is nudged by a positional hash, so repeated tiles don't read as a grid;</li>
 * <li>plants (grass, ferns, flowers, saplings) are a cross of two quads; water is one flat translucent surface.</li>
 * </ul>
 * Bottom faces are never emitted: the camera always looks down; nor north or west sides, which
 * always face away from it ({@link MapView#SEEN_SIDES}).
 */
final class ChunkMesher {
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

	/** How many blocks of topsoil the walls at torn edges show before stone. */
	private static final int BASE_SOIL = 3;
	/** Brightness of the walls at torn edges, at their top and bottom. */
	private static final float BASE_TOP_SHADE = 0.85f, BASE_BOTTOM_SHADE = 0.4f;
	/** Land within this many blocks of a torn edge fades toward the parchment, as hand-coloring thins out on an old map. */
	private static final int FADE_RANGE = 8;
	/** How much of the way to {@link #FADE_COLOR} land right at the tear goes. */
	private static final float FADE_STRENGTH = 0.8f;
	/** Pale and warm: it washes out biome tint while the block textures still show through. */
	private static final int FADE_COLOR = 0xF2DDB2;
	private static final int FADE_SPAN = 16 + 2 * FADE_RANGE;
	/** Shadow the parchment casts on land within one and two blocks of a torn edge. */
	private static final float PAPER_SHADOW_NEAR = 0.75f, PAPER_SHADOW_FAR = 0.88f;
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
	/** Vanilla map colors ({@link Settings.MapStyle#VANILLA}): flat color per block instead of textures. */
	private boolean mapColors;
	/** Vanilla map shading of a top face: lower than the block north of it, level with it, higher. */
	private static final float MAP_LOW = 180 / 255f, MAP_NORMAL = 220 / 255f, MAP_HIGH = 1f;
	/** The white tile: color comes from the vertices alone. */
	private static final int WHITE = 0;
	/** Top-down relief: a top lower than the block north of it, level with it, higher. */
	private static final float RELIEF_LOW = 0.8f, RELIEF_LEVEL = 0.92f, RELIEF_HIGH = 1f;
	/** Whether the map is seen straight down: relief shading on tops instead of depth darkening. */
	private boolean topDown;
	/** Whether blocks sunk below their surroundings darken; off on cave layers and seen straight down. */
	private boolean depthShading = true;
	/** {@link #paperShadow} of the column being drawn. */
	private float shadow = 1;
	/** How far the column being drawn fades into the parchment, 0 to 1; see {@link #computeFades}. */
	private float paperFade;
	private final float[] fades = new float[256];
	private final boolean[] revealed = new boolean[FADE_SPAN * FADE_SPAN];

	/**
	 * A chunk's vertices, ready to upload. Owns its buffers: {@link #upload} or {@link #close} it.
	 * Either mesh is null when its pass has nothing.
	 */
	record Built(int chunkX, int chunkZ, int minY, int maxY, @Nullable MeshData opaque, @Nullable MeshData translucent,
			ByteBufferBuilder opaqueBytes, ByteBufferBuilder translucentBytes) implements AutoCloseable {
		/** Render thread only. */
		ChunkMesh upload() {
			try {
				int bytes = bytes(opaque) + bytes(translucent); // before uploading, which frees the data
				return new ChunkMesh(chunkX, chunkZ, minY, maxY, ChunkMesher.upload(opaque), ChunkMesher.upload(translucent), bytes);
			} finally {
				opaqueBytes.close();
				translucentBytes.close();
			}
		}

		private static int bytes(@Nullable MeshData data) {
			return data == null ? 0 : data.drawState().vertexCount() * data.drawState().format().getVertexSize();
		}

		@Override
		public void close() {
			if (opaque != null) opaque.close();
			if (translucent != null) translucent.close();
			opaqueBytes.close();
			translucentBytes.close();
		}
	}

	/**
	 * Meshes the blocks of each column's run in {@code chunk}, plus walls along its torn edges
	 * reaching the parchment at {@code paperY}. Any thread, but one mesher per thread; {@code view} must only
	 * read snapshots that won't change.
	 */
	Built mesh(MapView view, ChunkSnapshot chunk, int paperY, boolean caves, boolean mapColors, boolean topDown) {
		ByteBufferBuilder opaqueBytes = new ByteBufferBuilder(1 << 16);
		ByteBufferBuilder translucentBytes = new ByteBufferBuilder(1 << 12);
		try {
			this.level = view;
			this.chunk = chunk;
			view.invalidate();
			blockColors = Minecraft.getInstance().getBlockColors();
			baseX = chunk.chunkX * 16;
			baseZ = chunk.chunkZ * 16;
			BufferBuilder opaque = new BufferBuilder(opaqueBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
			BufferBuilder translucent = new BufferBuilder(translucentBytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
			// Depth darkening is for pits in the surface; in a cave everything is below the walls around it.
			// Seen straight down, it shows as dark smudges beside every hill: relief shading stands in.
			depthShading = !caves && !topDown;
			this.topDown = topDown;
			this.mapColors = mapColors;
			if (depthShading) computeSurroundings();
			computeFades();

			int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;

			for (int lz = 0; lz < 16; lz++) {
				for (int lx = 0; lx < 16; lx++) {
					if (!view.has(baseX + lx, baseZ + lz)) continue; // still under the parchment
					shadow = paperShadow(baseX + lx, baseZ + lz);
					paperFade = fades[lz * 16 + lx];
					for (int y = chunk.top(lx, lz); y >= chunk.bottom(lx, lz); y--) {
						BlockState state = chunk.state(lx, y, lz);
						if (state.isAir()) continue;
						pos.set(baseX + lx, y, baseZ + lz);
						bx = lx;
						by = y;
						bz = lz;

						boolean drew = false;
						FluidState fluid = state.getFluidState();
						try {
							if (!fluid.isEmpty()) drew = fluid(fluid, opaque, translucent);
							drew |= block(state, opaque, translucent);
						} catch (RuntimeException e) {
							// A modded block that expects a real world (for its shape, say): leave it off the map
							// rather than lose the whole chunk.
						}
						if (drew) {
							minY = Math.min(minY, y);
							maxY = Math.max(maxY, y);
						}
					}
					minY = Math.min(minY, base(lx, lz, paperY, opaque));
				}
			}

			this.level = null;
			this.chunk = null;
			return new Built(chunk.chunkX, chunk.chunkZ, minY, maxY + 1, opaque.build(), translucent.build(), opaqueBytes, translucentBytes);
		} catch (RuntimeException | Error e) {
			opaqueBytes.close();
			translucentBytes.close();
			throw e;
		}
	}

	/**
	 * Where the column borders the parchment, closes the gap between its land and the paper's
	 * edge (at {@code paperY}): land above the paper gets a wall under it down to the paper, a few
	 * blocks of topsoil then stone; land below the paper gets a wall above it, up to the paper's
	 * edge, so looking into the hole never shows under the sheet. Walls darken downward.
	 *
	 * @return the lowest Y drawn, or {@link Integer#MAX_VALUE} if nothing was
	 */
	private int base(int lx, int lz, int paperY, BufferBuilder out) {
		if (chunk.top(lx, lz) < chunk.bottom(lx, lz)) return Integer.MAX_VALUE;
		boolean edge = false;
		for (Direction dir : MapView.SEEN_SIDES) {
			edge |= !level.has(baseX + lx + dir.getStepX(), baseZ + lz + dir.getStepZ());
		}
		if (!edge) return Integer.MAX_VALUE;
		int ground = chunk.ground(lx, lz);
		if (ground == ChunkSnapshot.NO_GROUND) ground = chunk.top(lx, lz);

		// The wall's span, top block first, and the level its strata count down from.
		int from, to, surface;
		if (ground >= paperY) {
			from = chunk.bottom(lx, lz) - 1; // the run's own blocks already show their sides
			to = paperY;
			surface = ground;
		} else {
			from = paperY - 1;
			to = chunk.top(lx, lz) + 1; // above everything in the run, trees and water included
			surface = paperY - 1;
		}
		if (from < to) return Integer.MAX_VALUE;

		boolean sandy = chunk.state(lx, ground, lz).is(BlockTags.SAND);
		int soil = BlockPalette.get((sandy ? Blocks.SAND : Blocks.DIRT).defaultBlockState()).sideSlot();
		int stone = BlockPalette.get((sandy ? Blocks.SANDSTONE : Blocks.STONE).defaultBlockState()).sideSlot();

		bx = lx;
		bz = lz;
		for (Direction dir : MapView.SEEN_SIDES) {
			if (level.has(baseX + lx + dir.getStepX(), baseZ + lz + dir.getStepZ())) continue;
			float side = dir.getAxis() == Direction.Axis.Z ? SHADE_NS : SHADE_EW;
			for (int y = from; y >= to; y--) {
				by = y;
				float fade = (float) (from - y) / Math.max(1, from - to);
				float shade = side * Mth.lerp(fade, BASE_TOP_SHADE, BASE_BOTTOM_SHADE);
				boolean soilHere = surface - y < BASE_SOIL;
				int slot = mapColors ? WHITE : soilHere ? soil : stone;
				int color = !mapColors ? 0xFFFFFF : (soilHere ? (sandy ? MapColor.SAND : MapColor.DIRT) : MapColor.STONE).col;
				float x0 = lx, z0 = lz, x1 = lx + 1, z1 = lz + 1;
				switch (dir) {
					case SOUTH -> wall(out, x1, z1, x0, z1, 1, 0, y, y + 1, 0, 1, slot, color, shade, 255);
					case EAST -> wall(out, x1, z0, x1, z1, 0, 1, y, y + 1, 0, 1, slot, color, shade, 255);
					default -> {}
				}
			}
		}
		return to;
	}

	/** Draws the block at {@link #pos}: plants as a cross, everything else as its outline's bounding box. */
	private boolean block(BlockState state, BufferBuilder opaque, BufferBuilder translucent) {
		if (mapColors) return mapColorBlock(state, opaque);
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

	/**
	 * The block at {@link #pos} in its vanilla map color, as a filled map shows it: plants as a
	 * cross, the rest as its outline's bounding box, flat colored, its top lighter or darker by its
	 * height against the block north of it, as a map shades. Blocks a map leaves out (glass, air)
	 * aren't drawn.
	 */
	private boolean mapColorBlock(BlockState state, BufferBuilder out) {
		MapColor color = state.getMapColor(level, pos);
		if (color == MapColor.NONE) return false;
		int rgb = color.col;
		if (state.getBlock() instanceof BushBlock) {
			cross(out, WHITE, rgb, SHADE_PLANT * depthShade(0, 0));
			return true;
		}
		if (state.canBeReplaced() && !(state.getBlock() instanceof SnowLayerBlock)) return false;
		float x0 = bx, y0 = by, z0 = bz, x1 = bx + 1, y1 = by + 1, z1 = bz + 1;
		boolean full = state.isSolidRender(level, pos);
		if (!full) {
			VoxelShape shape = state.getShape(level, pos);
			if (shape.isEmpty()) return false;
			AABB box = shape.bounds();
			x0 += (float) box.minX;
			y0 += (float) box.minY;
			z0 += (float) box.minZ;
			x1 = bx + (float) box.maxX;
			y1 = by + (float) box.maxY;
			z1 = bz + (float) box.maxZ;
		}
		// North higher than this block: lower; north open at this height: higher; else level.
		float height = occluderAt(0, 1, -1) ? MAP_LOW : occluderAt(0, 0, -1) ? MAP_NORMAL : MAP_HIGH;
		box(out, x0, y0, z0, x1, y1, z1, WHITE, scale(rgb, height), WHITE, scale(rgb, MAP_NORMAL), 255, 1, full, false);
		return true;
	}

	/** A fluid's map color: the game's, but lava orange rather than the game's fire red. */
	static MapColor fluidMapColor(FluidState fluid, net.minecraft.world.level.BlockGetter level, BlockPos pos) {
		if (fluid.is(net.minecraft.tags.FluidTags.LAVA)) return MapColor.COLOR_ORANGE;
		return fluid.createLegacyBlock().getMapColor(level, pos);
	}

	private static int scale(int rgb, float f) {
		return (int) ((rgb >> 16 & 0xFF) * f) << 16 | (int) ((rgb >> 8 & 0xFF) * f) << 8 | (int) ((rgb & 0xFF) * f);
	}

	/** Water as a flat surface just below the block top, with sides only where it meets open air. */
	private boolean fluid(FluidState fluid, BufferBuilder opaque, BufferBuilder translucent) {
		boolean covered = level.getFluidState(probe.setWithOffset(pos, Direction.UP)).getType().isSame(fluid.getType());
		// Any fluid, modded ones too, with the sprite and tint the game draws it with.
		BlockPalette.FluidLook look = BlockPalette.fluid(level, pos, fluid);
		int slot = look.slot(), color = look.color();
		if (mapColors) {
			// The fluid's map color, as a filled map shows water and lava.
			MapColor mapColor = fluidMapColor(fluid, level, pos);
			slot = WHITE;
			color = mapColor == MapColor.NONE ? look.color() : scale(mapColor.col, MAP_NORMAL);
		}
		BufferBuilder out = look.translucent() ? translucent : opaque;
		int alpha = look.translucent() ? WATER_ALPHA : 255;

		float x0 = bx, z0 = bz, x1 = bx + 1, z1 = bz + 1, y1 = by + (covered ? 1 : WATER_SURFACE);
		float shade = depthShade(0, 0) * shadow;
		if (!covered) top(out, x0, y1, z0, x1, z1, slot, color, shade, shade, shade, shade, alpha);
		for (Direction dir : MapView.SEEN_SIDES) {
			BlockState next = level.getBlockState(probe.setWithOffset(pos, dir));
			if (!next.getFluidState().isEmpty() || next.isSolidRender(level, probe) || next.isAir() && level.rock(probe.getX(), probe.getZ())) continue;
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
		// Rock cut through on a cave layer has no top: the cave's walls show only toward the cave, so
		// it reads as carved out of the dark, and nearer walls never hide what's inside.
		boolean cutThrough = by == chunk.top(bx, bz) && chunk.cutTop(bx, bz);
		if (!(cull && occludes(Direction.UP)) && !cutThrough) {
			float a00 = 1, a01 = 1, a11 = 1, a10 = 1;
			if (ao) {
				a00 = cornerAo(-1, -1);
				a01 = cornerAo(-1, 1);
				a11 = cornerAo(1, 1);
				a10 = cornerAo(1, -1);
			}
			float s = noise * depthShade(0, 0);
			if (topDown && ao) s *= relief();
			top(out, x0, y1, z0, x1, z1, topSlot, top, s * a00, s * a01, s * a11, s * a10, alpha);
		}
		for (Direction dir : MapView.SEEN_SIDES) {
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
			case SOUTH -> wall(out, x1, z1, x0, z1, x1 - bx, x0 - bx, y0, y1, v0, v1, slot, rgb, s, alpha);
			case EAST -> wall(out, x1, z0, x1, z1, z0 - bz, z1 - bz, y0, y1, v0, v1, slot, rgb, s, alpha);
			default -> {}
		}
	}

	/** A vertical quad from (xa, za) to (xb, zb), spanning y0..y1. */
	private void wall(BufferBuilder out, float xa, float za, float xb, float zb, float ua, float ub, float y0, float y1,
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

	private void vertex(BufferBuilder out, float x, float y, float z, int slot, float u, float v, int rgb, float shade,
			int alpha) {
		int color = shade(rgb, shade, alpha);
		if (paperFade > 0) color = mix(color, shade(FADE_COLOR, shade, alpha), paperFade);
		out.addVertex(x, y, z).setUv(MiniAtlas.u(slot, u), MiniAtlas.v(slot, v)).setColor(color);
	}

	/** Blends the RGB of two ARGB colors, keeping the first's alpha. */
	private static int mix(int a, int b, float t) {
		int r = (int) Mth.lerp(t, (a >> 16) & 0xFF, (b >> 16) & 0xFF);
		int g = (int) Mth.lerp(t, (a >> 8) & 0xFF, (b >> 8) & 0xFF);
		int bl = (int) Mth.lerp(t, a & 0xFF, b & 0xFF);
		return (a & 0xFF000000) | r << 16 | g << 8 | bl;
	}

	/**
	 * Works out how far each column fades into the parchment: by its distance to the nearest
	 * column still under the paper, fully faded beside it and not at all {@link #FADE_RANGE} away.
	 * Chunks with no tear anywhere near skip the work.
	 */
	private void computeFades() {
		Arrays.fill(fades, 0);
		boolean nearTear = false;
		for (int dz = -1; dz <= 1 && !nearTear; dz++) {
			for (int dx = -1; dx <= 1 && !nearTear; dx++) nearTear = level.nearUnexplored(chunk.chunkX + dx, chunk.chunkZ + dz);
		}
		if (!nearTear) return;

		for (int gz = 0; gz < FADE_SPAN; gz++) {
			for (int gx = 0; gx < FADE_SPAN; gx++) {
				revealed[gz * FADE_SPAN + gx] = level.has(baseX - FADE_RANGE + gx, baseZ - FADE_RANGE + gz);
			}
		}
		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				int nearest = Integer.MAX_VALUE;
				for (int dz = -FADE_RANGE; dz <= FADE_RANGE; dz++) {
					for (int dx = -FADE_RANGE; dx <= FADE_RANGE; dx++) {
						if (!revealed[(lz + dz + FADE_RANGE) * FADE_SPAN + lx + dx + FADE_RANGE]) nearest = Math.min(nearest, dx * dx + dz * dz);
					}
				}
				if (nearest == Integer.MAX_VALUE) continue;
				float t = Mth.clamp(1 - (Mth.sqrt(nearest) - 1) / (FADE_RANGE - 1), 0, 1);
				fades[lz * 16 + lx] = FADE_STRENGTH * t * t * (3 - 2 * t);
			}
		}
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
		if (!depthShading) return 1;
		int surface = surroundings[(bz + dz + 1) * 18 + bx + dx + 1];
		if (surface == ChunkSnapshot.NO_GROUND) return 1;
		int depth = surface - by - DEPTH_FREE;
		return depth <= 0 ? 1 : Math.max(DEPTH_MIN, 1 - depth * DEPTH_STEP);
	}

	/** Top-down shading of the current block's top: darker below the block north of it, lighter above it. */
	private float relief() {
		return occluderAt(0, 1, -1) ? RELIEF_LOW : occluderAt(0, 0, -1) ? RELIEF_LEVEL : RELIEF_HIGH;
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
		// Through the view even inside this chunk: columns torn away under the parchment count as air.
		BlockState state = level.getBlockState(probe);
		if (state.isSolidRender(level, probe) || state.getBlock() instanceof LeavesBlock) return true;
		// Rock left out of a cave layer reads as air, but hides what's beside it.
		return state.isAir() && level.rock(probe.getX(), probe.getZ());
	}

	/** {@code rgb} times the block's biome tint for {@code tintIndex} (none if negative). */
	private int tint(int rgb, int tintIndex, BlockState state) {
		if (tintIndex < 0) return rgb;
		int tint;
		try {
			tint = blockColors.getColor(state, level, pos, tintIndex);
		} catch (RuntimeException e) {
			return rgb; // a modded color provider that expects a real world
		}
		if (tint == -1) return rgb;
		return mul((rgb >> 16) & 0xFF, (tint >> 16) & 0xFF) << 16 | mul((rgb >> 8) & 0xFF, (tint >> 8) & 0xFF) << 8
				| mul(rgb & 0xFF, tint & 0xFF);
	}

	private static int mul(int a, int b) {
		return a * b / 255;
	}

	/** A steady per-block brightness wobble of about ±4%, times the column's paper shadow. */
	private float noise() {
		int h = pos.getX() * 73856093 ^ pos.getY() * 19349663 ^ pos.getZ() * 83492791;
		h ^= h >>> 13;
		h *= 0x5bd1e995;
		h ^= h >>> 15;
		return (0.96f + (h & 0xFF) / 255f * 0.08f) * shadow;
	}

	/** Darker within two blocks of a torn edge, as if the parchment's edge shades the land beside it. */
	private float paperShadow(int x, int z) {
		float shade = 1;
		for (int dz = -2; dz <= 2; dz++) {
			for (int dx = -2; dx <= 2; dx++) {
				if ((dx | dz) == 0 || level.has(x + dx, z + dz)) continue;
				if (Math.max(Math.abs(dx), Math.abs(dz)) == 1) return PAPER_SHADOW_NEAR;
				shade = PAPER_SHADOW_FAR;
			}
		}
		return shade;
	}

	private static int shade(int rgb, float f, int alpha) {
		int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * f));
		int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * f));
		int b = Math.min(255, (int) ((rgb & 0xFF) * f));
		return alpha << 24 | r << 16 | g << 8 | b;
	}

	@Nullable
	static VertexBuffer upload(@Nullable MeshData data) {
		if (data == null) return null;
		VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
		buffer.bind();
		buffer.upload(data); // closes data
		VertexBuffer.unbind();
		return buffer;
	}

}
