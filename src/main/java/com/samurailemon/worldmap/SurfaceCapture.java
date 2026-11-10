package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;

/** Copies the visible surface of a loaded chunk into a {@link ChunkSnapshot}. */
final class SurfaceCapture {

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

		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				int column = lz * 16 + lx;
				int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
				// Walls of a pit or ravine are followed all the way down, so the map never shows through them.
				int floor = levelMinY;
				int y = top;
				// Walk down until a solid block walled in on all sides; below that the column can't be seen.
				// This keeps tree trunks, cliff faces and sea floors.
				for (; y >= floor; y--) {
					pos.set(baseX + lx, y, baseZ + lz);
					BlockState state = chunk.getBlockState(pos);
					int index = paletteIndex.computeIfAbsent(state, s -> {
						palette.add(state);
						return palette.size() - 1;
					});
					blocks.add(index);
					if (state.isSolidRender(level, pos) && buried(level, pos, probe)) break;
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
				biomePalette.toArray(new ResourceKey[0]), tops, bottoms, blocks.toIntArray(), biomes);
	}

	/** True if all four horizontal neighbors are solid; a neighbor in an unloaded chunk counts as solid. */
	private static boolean buried(ClientLevel level, BlockPos at, BlockPos.MutableBlockPos probe) {
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			probe.setWithOffset(at, dir);
			if (!level.hasChunk(probe.getX() >> 4, probe.getZ() >> 4)) continue;
			if (!level.getBlockState(probe).isSolidRender(level, probe)) return false;
		}
		return true;
	}
}
