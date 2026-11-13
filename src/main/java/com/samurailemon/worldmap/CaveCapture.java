package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * Cave layers: the world cut through a little above a band of heights, everything over the cut
 * taken away, so caves (and the Nether, which is one big cave) show from above.
 *
 * <p>Layer {@code n} covers Y {@code 16n} to {@code 16n + 15}, cut at {@link #cutY}. Each column
 * of a capture starts at its first open space below the cut (any rock between the cut and that is
 * roof, and goes), then runs down past the floor and past every ledge and overhang, to what can't
 * be seen. Rock beside a cave stands as a wall up to that cave's ceiling, its cut top marked so
 * it's drawn without one; rock away from any cave is left out, but still hides what's beside it.
 */
final class CaveCapture {
	/** {@link MapStore#layer} when the surface is shown rather than a cave layer. */
	static final int SURFACE = Integer.MIN_VALUE;
	/** Heights per layer. */
	static final int LAYER_HEIGHT = 16;
	/** How far above a layer's top the cut is, so the floor of its highest blocks still shows. */
	private static final int CUT_ABOVE = 3;
	/** How far below the cut a column looks for open space before it counts as solid rock. */
	private static final int ROOF_DEPTH = 24;
	/** How thick a ledge can be for the open space under it to still count as part of the cave. */
	private static final int MAX_LEDGE = 6;
	/** Moving this many blocks past a layer's edge switches layer, so standing on the edge doesn't flicker. */
	private static final int LAYER_SLACK = 2;
	/** Overworld: below how many opaque blocks, with no sky light at the head, the player is underground. */
	private static final int ROOF_BLOCKS = 3, ROOF_SEARCH = 32;
	/** Sky light at the head below which a player already underground stays there. */
	private static final int LEAVE_SKY_LIGHT = 6;
	private static final int NONE = Integer.MIN_VALUE;

	private CaveCapture() {}

	/** The Y the layer is cut at: blocks above it are left out. */
	static int cutY(int layer) {
		return layer * LAYER_HEIGHT + LAYER_HEIGHT - 1 + CUT_ABOVE;
	}

	/**
	 * The layer to show for the player: under a ceiling (the Nether) always the cave layer they're
	 * in; with sky light, a cave layer once underground (no sky light at the head and solid rock
	 * above it), the surface again once out; without either (the End), the surface.
	 */
	static int wantedLayer(ClientLevel level, LocalPlayer player, int current) {
		boolean ceiling = level.dimensionType().hasCeiling();
		if (!ceiling) {
			if (!level.dimensionType().hasSkyLight() || !Settings.INSTANCE.caveMode) return SURFACE;
			BlockPos head = BlockPos.containing(player.getEyePosition());
			int sky = level.getBrightness(LightLayer.SKY, head);
			boolean underground = (current == SURFACE ? sky == 0 : sky < LEAVE_SKY_LIGHT) && roofed(level, head);
			if (!underground) return SURFACE;
		}
		int feet = Mth.floor(player.getY());
		if (current != SURFACE && feet >= current * LAYER_HEIGHT - LAYER_SLACK && feet < (current + 1) * LAYER_HEIGHT + LAYER_SLACK) {
			return current;
		}
		return Math.floorDiv(feet, LAYER_HEIGHT);
	}

	/** Whether there are at least {@link #ROOF_BLOCKS} opaque blocks over {@code head}: rock, not a roof of planks. */
	private static boolean roofed(ClientLevel level, BlockPos head) {
		BlockPos.MutableBlockPos pos = head.mutable();
		int found = 0;
		for (int i = 1; i <= ROOF_SEARCH && found < ROOF_BLOCKS; i++) {
			pos.setY(head.getY() + i);
			if (level.getBlockState(pos).isSolidRender(level, pos)) found++;
		}
		return found >= ROOF_BLOCKS;
	}

	@SuppressWarnings("unchecked")
	static ChunkSnapshot capture(ClientLevel level, LevelChunk chunk, int layer) {
		int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
		int minY = level.getMinBuildHeight();
		int cut = Math.min(cutY(layer), level.getMaxBuildHeight() - 1);
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

		// For the chunk and the ring around it: each column's first open space below the cut, and the
		// lowest open space of the cave there.
		int[] airTops = new int[18 * 18], lowest = new int[18 * 18];
		// Only the chunk and the row south and column east of it: the neighbors whose sides face the viewer.
		for (int gz = 1; gz < 18; gz++) {
			for (int gx = 1; gx < 18; gx++) {
				int x = baseX + gx - 1, z = baseZ + gz - 1, g = gz * 18 + gx;
				airTops[g] = lowest[g] = NONE;
				if (!level.hasChunk(x >> 4, z >> 4)) continue;
				// Open space at least two high (one you could stand or look into), or open at the cut
				// itself and so open above it too: hairline cracks in the rock don't count.
				for (int y = cut; y >= Math.max(minY + 1, cut - ROOF_DEPTH); y--) {
					if (open(level.getBlockState(pos.set(x, y, z))) && (y == cut || open(level.getBlockState(pos.set(x, y - 1, z))))) {
						airTops[g] = y;
						break;
					}
				}
				if (airTops[g] == NONE) continue;
				// Down through the cave, under ledges up to MAX_LEDGE thick; a thicker floor ends it.
				int solid = 0;
				for (int y = airTops[g]; y >= minY; y--) {
					if (open(level.getBlockState(pos.set(x, y, z)))) {
						lowest[g] = y;
						solid = 0;
					} else if (++solid > MAX_LEDGE) {
						break;
					}
				}
			}
		}

		Reference2IntOpenHashMap<BlockState> paletteIndex = new Reference2IntOpenHashMap<>();
		List<BlockState> palette = new ArrayList<>();
		Reference2IntOpenHashMap<ResourceKey<Biome>> biomeIndex = new Reference2IntOpenHashMap<>();
		List<ResourceKey<Biome>> biomePalette = new ArrayList<>();
		int[] tops = new int[256], bottoms = new int[256];
		byte[] biomes = new byte[256];
		long[] cutTops = new long[4];
		IntArrayList blocks = new IntArrayList();

		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				int column = lz * 16 + lx, g = (lz + 1) * 18 + lx + 1;
				int x = baseX + lx, z = baseZ + lz;
				// Deep enough for the floor under this column's own cave, and for its sides beside the caves
				// south and east of it (its other sides never face the viewer).
				int south = g + 18, east = g + 1;
				int deepest = lowest[g] == NONE ? NONE : lowest[g] - 1;
				for (int n : new int[] {south, east}) {
					if (lowest[n] != NONE) deepest = deepest == NONE ? lowest[n] : Math.min(deepest, lowest[n]);
				}
				int top = airTops[g];
				if (top == NONE) {
					// Solid rock to below the roof: a wall up to the ceiling of the cave south or east of it,
					// whose side of it faces the viewer; or nothing.
					top = Math.max(airTops[south], airTops[east]);
					if (top == NONE) {
						// Marked cut with nothing in it: solid rock, which hides what's beside it.
						cutTops[column >> 6] |= 1L << (column & 63);
						tops[column] = minY - 1;
						bottoms[column] = minY;
						biomes[column] = (byte) biomeIndex(level, pos.set(x, cut, z), biomeIndex, biomePalette);
						continue;
					}
					cutTops[column >> 6] |= 1L << (column & 63);
				}
				int y = top;
				for (; y >= minY; y--) {
					pos.set(x, y, z);
					BlockState state = chunk.getBlockState(pos);
					int index = paletteIndex.computeIfAbsent(state, s -> {
						palette.add(state);
						return palette.size() - 1;
					});
					blocks.add(index);
					if (y <= deepest && state.isSolidRender(level, pos) && SurfaceCapture.buried(level, pos, probe)) break;
				}
				tops[column] = top;
				bottoms[column] = Math.max(y, minY);
				biomes[column] = (byte) biomeIndex(level, pos.set(x, top, z), biomeIndex, biomePalette);
			}
		}

		return new ChunkSnapshot(chunk.getPos().x, chunk.getPos().z, palette.toArray(new BlockState[0]),
				biomePalette.toArray(new ResourceKey[0]), tops, bottoms, blocks.toIntArray(), biomes, cutTops);
	}

	/** Open space a cave is made of: air, and what stands in it (plants, torches, rails); fluids are floor. */
	private static boolean open(BlockState state) {
		return state.isAir() || state.getFluidState().isEmpty() && !state.canOcclude();
	}

	private static int biomeIndex(ClientLevel level, BlockPos pos, Reference2IntOpenHashMap<ResourceKey<Biome>> index,
			List<ResourceKey<Biome>> palette) {
		ResourceKey<Biome> biome = level.getBiome(pos).unwrapKey().orElse(Biomes.PLAINS);
		return Math.min(255, index.computeIfAbsent(biome, b -> {
			palette.add(biome);
			return palette.size() - 1;
		}));
	}
}
