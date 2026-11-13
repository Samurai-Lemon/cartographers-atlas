package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;

/**
 * Copies the visible surface of a loaded chunk into a {@link ChunkSnapshot}: each column from its
 * top down past everything that can be seen from above. That's down to the lowest open space the
 * sky reaches beside or in the column (under overhangs, in cave mouths, ravines and pits), then on
 * to the first solid block walled in on all sides. Caves the sky doesn't reach are left out; they're
 * {@link CaveCapture}'s, as are dimensions with a ceiling.
 */
final class SurfaceCapture {
	/** {@link #lowestOpen} of a column with nothing to add: the old rule alone decides. */
	private static final int NONE = Integer.MAX_VALUE;

	private SurfaceCapture() {}

	@SuppressWarnings("unchecked")
	static ChunkSnapshot capture(ClientLevel level, LevelChunk chunk) {
		int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
		int levelMinY = level.getMinBuildHeight();
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

		Reference2IntOpenHashMap<BlockState> paletteIndex = new Reference2IntOpenHashMap<>();
		List<BlockState> palette = new ArrayList<>();
		Reference2IntOpenHashMap<ResourceKey<Biome>> biomeIndex = new Reference2IntOpenHashMap<>();
		List<ResourceKey<Biome>> biomePalette = new ArrayList<>();
		int[] tops = new int[256], bottoms = new int[256];
		byte[] biomes = new byte[256];
		IntArrayList blocks = new IntArrayList();
		// How deep each column must go.
		boolean skyLight = level.dimensionType().hasSkyLight();
		int[] needed = neededDepths(level, chunk, pos);

		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				int column = lz * 16 + lx;
				int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
				// Walls of a pit or ravine are followed all the way down, so the map never shows through them.
				// Without sky light (the End, say) a column needs everything down to its lowest block, the
				// undersides of floating land, and nothing of the void below.
				int floor = !skyLight ? Math.max(levelMinY, Math.min(needed[column], top)) : levelMinY;
				int y = top;
				// Walk down until a solid block walled in on all sides, once past the lowest open space the
				// sky reaches beside it; below that the column can't be seen. This keeps tree trunks, cliff
				// faces, sea floors, and what's under overhangs.
				int deepest = needed[column];
				for (; y >= floor; y--) {
					pos.set(baseX + lx, y, baseZ + lz);
					BlockState state = chunk.getBlockState(pos);
					int index = paletteIndex.computeIfAbsent(state, s -> {
						palette.add(state);
						return palette.size() - 1;
					});
					blocks.add(index);
					if (y <= deepest && state.isSolidRender(level, pos) && buried(level, pos, probe)) break;
				}
				tops[column] = top;
				bottoms[column] = Math.max(y, floor);

				ResourceKey<Biome> biome = level.getBiome(pos.set(baseX + lx, top, baseZ + lz)).unwrapKey().orElse(Biomes.PLAINS);
				int bi = biomeIndex.computeIfAbsent(biome, b -> {
					biomePalette.add(biome);
					return biomePalette.size() - 1;
				});
				biomes[column] = (byte) Math.min(bi, 255);
			}
		}

		return new ChunkSnapshot(chunk.getPos().x, chunk.getPos().z, palette.toArray(new BlockState[0]),
				biomePalette.toArray(new ResourceKey[0]), tops, bottoms, blocks.toIntArray(), biomes, null);
	}

	/**
	 * Per column of the chunk, the lowest Y its run must reach: one below the lowest open space the
	 * sky reaches in it (that space's floor), and level with the lowest in its south and east
	 * neighbors (the wall beside it, on the sides that face the viewer). {@link #NONE} where there's no such space below the top.
	 */
	private static int[] neededDepths(ClientLevel level, LevelChunk chunk, BlockPos.MutableBlockPos pos) {
		int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
		boolean skyLight = level.dimensionType().hasSkyLight();
		if (!skyLight) {
			int[] needed = new int[256];
			for (int lz = 0; lz < 16; lz++) {
				for (int lx = 0; lx < 16; lx++) {
					int x = baseX + lx, z = baseZ + lz;
					needed[lz * 16 + lx] = lowestBlock(level, x, z, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz), pos);
				}
			}
			return needed;
		}
		// The chunk's columns and the row south and column east of it: the only neighbors that matter.
		int[] open = new int[18 * 18];
		for (int gz = 1; gz < 18; gz++) {
			for (int gx = 1; gx < 18; gx++) {
				int x = baseX + gx - 1, z = baseZ + gz - 1;
				if (!level.hasChunk(x >> 4, z >> 4)) {
					open[gz * 18 + gx] = NONE;
					continue;
				}
				int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
				open[gz * 18 + gx] = lowestOpen(level, x, z, top, pos);
			}
		}
		int[] needed = new int[256];
		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				int g = (lz + 1) * 18 + lx + 1;
				int deepest = open[g] == NONE ? NONE : open[g] - 1;
				// Only the south and east neighbors: the column's other sides never face the viewer.
				deepest = Math.min(deepest, Math.min(open[g + 1], open[g + 18]));
				needed[lz * 16 + lx] = deepest;
			}
		}
		return needed;
	}

	/**
	 * The lowest Y in the column, at or below {@code top}, that the sky's light reaches: open space
	 * that can be seen into from above or the side. Sections the sky doesn't reach at all are skipped
	 * whole. {@link #NONE} if there's none below the top.
	 */
	private static int lowestOpen(ClientLevel level, int x, int z, int top, BlockPos.MutableBlockPos pos) {
		LayerLightEventListener sky = level.getLightEngine().getLayerListener(LightLayer.SKY);
		int minY = level.getMinBuildHeight();
		int lowest = NONE;
		for (int sy = SectionPos.blockToSectionCoord(top); sy >= SectionPos.blockToSectionCoord(minY); sy--) {
			DataLayer layer = sky.getDataLayerData(SectionPos.of(x >> 4, sy, z >> 4));
			if (layer != null && layer.isDefinitelyFilledWith(0)) continue;
			int from = Math.min(top, SectionPos.sectionToBlockCoord(sy) + 15), to = Math.max(minY, SectionPos.sectionToBlockCoord(sy));
			for (int y = from; y >= to; y--) {
				int light = layer != null ? layer.get(x & 15, y & 15, z & 15) : sky.getLightValue(pos.set(x, y, z));
				if (light > 0) lowest = y;
			}
		}
		return lowest;
	}

	/** The lowest block in the column at or below {@code top}; {@link #NONE} if it's empty. */
	private static int lowestBlock(ClientLevel level, int x, int z, int top, BlockPos.MutableBlockPos pos) {
		int minY = level.getMinBuildHeight();
		int lowest = NONE;
		for (int y = top; y >= minY; y--) {
			if (!level.getBlockState(pos.set(x, y, z)).isAir()) lowest = y;
		}
		return lowest;
	}

	/**
	 * True if the block can't be seen from the side: its south and east neighbors (the sides that face
	 * the viewer) are solid. A neighbor in an unloaded chunk counts as solid.
	 */
	static boolean buried(ClientLevel level, BlockPos at, BlockPos.MutableBlockPos probe) {
		for (Direction dir : MapView.SEEN_SIDES) {
			probe.setWithOffset(at, dir);
			if (!level.hasChunk(probe.getX() >> 4, probe.getZ() >> 4)) continue;
			if (!level.getBlockState(probe).isSolidRender(level, probe)) return false;
		}
		return true;
	}
}
