package com.samurailemon.worldmap;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The remembered world, read through snapshots as if it were a level, so block shapes and biome
 * tints work the same whether or not the chunk is still loaded. Chunks the map hasn't seen are
 * air, and so are columns still under the parchment at a {@link TornEdge torn edge}: see
 * {@link #has}. Biome tints blend over the 3x3 columns around a block.
 *
 * <p>A view isn't thread-safe, but one over a {@link #area fixed area} can be used off the client
 * thread, since snapshots never change.
 */
final class MapView implements BlockAndTintGetter {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();

	/** Where a view gets its snapshots. */
	interface Source {
		@Nullable
		ChunkSnapshot get(int chunkX, int chunkZ);
	}

	/** Chunks around a meshed chunk that its mesh can depend on: tear edges of its neighbors look one chunk further. */
	static final int AREA_RADIUS = 2, AREA_SIDE = AREA_RADIUS * 2 + 1;
	/**
	 * Which sides of a block can ever be seen. The map is always looked at from the same place, up
	 * and to the south-east ({@link WorldMapScreen}'s fixed camera): of the four sides, only the
	 * south and east ones ever face the viewer, so the others are never drawn or recorded for.
	 */
	static final Direction[] SEEN_SIDES = {Direction.SOUTH, Direction.EAST};
	private static final int[] AROUND_X = {-1, 0, 1, -1, 1, -1, 0, 1}, AROUND_Z = {-1, -1, -1, 0, 0, 1, 1, 1};

	/** A source holding just the chunks within {@link #AREA_RADIUS} of (centerX, centerZ), indexed (dz + R) * side + dx + R. */
	static Source area(int centerX, int centerZ, ChunkSnapshot[] area) {
		return (chunkX, chunkZ) -> {
			int dx = chunkX - centerX, dz = chunkZ - centerZ;
			if (Math.abs(dx) > AREA_RADIUS || Math.abs(dz) > AREA_RADIUS) return null;
			return area[(dz + AREA_RADIUS) * AREA_SIDE + dx + AREA_RADIUS];
		};
	}

	private final Source store;
	private final ClientLevel level;
	private final Registry<Biome> biomes;
	private final Biome fallbackBiome;
	private final Map<ResourceKey<Biome>, Biome> biomeCache = new IdentityHashMap<>();
	/** The last chunk looked up; most lookups land in the chunk being meshed. */
	@Nullable private ChunkSnapshot last;
	private int lastX, lastZ;
	/** Per chunk, which of its 8 neighbors are unexplored (bit i for {@link #AROUND_X}[i]); -1 when not yet known. */
	private final Long2IntOpenHashMap unexploredAround = new Long2IntOpenHashMap();

	{
		unexploredAround.defaultReturnValue(-1);
	}

	private long lastMaskKey;
	private int lastMask = -1;

	MapView(Source store, ClientLevel level) {
		this.store = store;
		this.level = level;
		biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
		Biome plains = biomes.get(Biomes.PLAINS);
		fallbackBiome = plains != null ? plains : biomes.iterator().next();
	}

	@Nullable
	private ChunkSnapshot chunk(int chunkX, int chunkZ) {
		if (last == null || lastX != chunkX || lastZ != chunkZ) {
			ChunkSnapshot snapshot = store.get(chunkX, chunkZ);
			if (snapshot == null) return null;
			last = snapshot;
			lastX = chunkX;
			lastZ = chunkZ;
		}
		return last;
	}

	/** Forgets the cached chunk; call when snapshots may have been replaced. */
	void invalidate() {
		last = null;
		unexploredAround.clear();
		lastMask = -1;
		revealedMasks.clear();
		lastRevealed = null;
		tints.clear();
	}

	/**
	 * Whether the column is revealed: the chunk is remembered, and the column is farther from any
	 * unexplored chunk than the {@link TornEdge#depth tear} at that spot.
	 */
	boolean has(int x, int z) {
		int cx = x >> 4, cz = z >> 4;
		if (chunk(cx, cz) == null) return false;
		long[] mask = revealed(cx, cz);
		if (mask == ALL_REVEALED) return true;
		int column = (z & 15) * 16 + (x & 15);
		return (mask[column >> 6] >>> (column & 63) & 1) != 0;
	}

	/** {@link #revealed} for a chunk with no unexplored neighbor. */
	private static final long[] ALL_REVEALED = new long[0];
	/** Per chunk near unexplored land, which of its 256 columns are revealed, as bits; worked out once per view. */
	private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[]> revealedMasks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	private long lastRevealedKey;
	@Nullable private long[] lastRevealed;

	/** The chunk's revealed columns, worked out on first ask: those farther from unexplored land than the tear. */
	private long[] revealed(int cx, int cz) {
		long key = ChunkPos.asLong(cx, cz);
		if (lastRevealed != null && key == lastRevealedKey) return lastRevealed;
		long[] mask = revealedMasks.get(key);
		if (mask == null) {
			int around = unexploredAround(cx, cz);
			if (around == 0) {
				mask = ALL_REVEALED;
			} else {
				mask = new long[4];
				for (int column = 0; column < 256; column++) {
					int lxi = column & 15, lzi = column >> 4;
					float lx = lxi + 0.5f, lz = lzi + 0.5f;
					float nearest = Float.MAX_VALUE;
					for (int i = 0; i < 8; i++) {
						if ((around & 1 << i) == 0) continue;
						float ax = AROUND_X[i] > 0 ? 16 - lx : AROUND_X[i] < 0 ? lx : 0;
						float az = AROUND_Z[i] > 0 ? 16 - lz : AROUND_Z[i] < 0 ? lz : 0;
						nearest = Math.min(nearest, ax * ax + az * az);
					}
					float depth = TornEdge.depth(cx * 16 + lxi, cz * 16 + lzi);
					if (nearest >= depth * depth) mask[column >> 6] |= 1L << (column & 63);
				}
			}
			revealedMasks.put(key, mask);
		}
		lastRevealedKey = key;
		lastRevealed = mask;
		return mask;
	}

	/**
	 * Whether the map shows land at the column, in detail or not: revealed itself, and so is the
	 * middle of its 4x4 {@link Overview} cell. The parchment covers everything else.
	 */
	boolean shown(int x, int z) {
		return has(x, z) && has((x & ~3) + 2, (z & ~3) + 2);
	}

	/** Whether the map remembers the chunk at all. */
	boolean explored(int chunkX, int chunkZ) {
		return chunk(chunkX, chunkZ) != null;
	}

	/** Whether any of the chunk's 8 neighbors is unexplored, so some of its columns may be torn. */
	boolean nearUnexplored(int chunkX, int chunkZ) {
		return unexploredAround(chunkX, chunkZ) != 0;
	}

	private int unexploredAround(int chunkX, int chunkZ) {
		long key = ChunkPos.asLong(chunkX, chunkZ);
		if (key == lastMaskKey && lastMask != -1) return lastMask;
		int mask = unexploredAround.get(key);
		if (mask == -1) {
			mask = 0;
			for (int i = 0; i < 8; i++) {
				if (store.get(chunkX + AROUND_X[i], chunkZ + AROUND_Z[i]) == null) mask |= 1 << i;
			}
			unexploredAround.put(key, mask);
		}
		lastMaskKey = key;
		lastMask = mask;
		return mask;
	}

	/** The surface biome of the remembered column, or null where nothing is remembered. */
	@Nullable
	ResourceKey<Biome> biomeKey(int x, int z) {
		ChunkSnapshot chunk = chunk(x >> 4, z >> 4);
		return chunk == null ? null : chunk.biome(x & 15, z & 15);
	}

	/** The revealed column's {@link ChunkSnapshot#ground}, or NO_GROUND where it isn't revealed. */
	int ground(int x, int z) {
		if (!has(x, z)) return ChunkSnapshot.NO_GROUND;
		return chunk(x >> 4, z >> 4).ground(x & 15, z & 15);
	}

	/** Whether the column is solid rock left out of a cave layer; see {@link ChunkSnapshot#rock}. */
	boolean rock(int x, int z) {
		return has(x, z) && chunk(x >> 4, z >> 4).rock(x & 15, z & 15);
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		if (!has(pos.getX(), pos.getZ())) return AIR;
		return chunk(pos.getX() >> 4, pos.getZ() >> 4).state(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
		return getBlockState(pos).getFluidState();
	}

	@Nullable
	@Override
	public BlockEntity getBlockEntity(BlockPos pos) {
		return null;
	}

	/** Per color resolver (grass, foliage, water), each column's blended tint, worked out once per view. */
	private final it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap<ColorResolver, it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap> tints =
			new it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap<>();

	@Override
	public int getBlockTint(BlockPos pos, ColorResolver resolver) {
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap columns = tints.get(resolver);
		if (columns == null) {
			columns = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
			columns.defaultReturnValue(-1); // tints have no alpha, so never -1
			tints.put(resolver, columns);
		}
		long key = ChunkPos.asLong(pos.getX(), pos.getZ());
		int tint = columns.get(key);
		if (tint == -1) {
			tint = blendTint(pos, resolver);
			columns.put(key, tint);
		}
		return tint;
	}

	/** The tint at the column, averaged over the 3x3 columns around it, as the game blends biome colors. */
	private int blendTint(BlockPos pos, ColorResolver resolver) {
		int r = 0, g = 0, b = 0, n = 0;
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				int x = pos.getX() + dx, z = pos.getZ() + dz;
				ChunkSnapshot chunk = chunk(x >> 4, z >> 4);
				if (chunk == null) continue;
				int color = resolver.getColor(biome(chunk.biome(x & 15, z & 15)), x, z);
				r += (color >> 16) & 0xFF;
				g += (color >> 8) & 0xFF;
				b += color & 0xFF;
				n++;
			}
		}
		if (n == 0) return resolver.getColor(fallbackBiome, pos.getX(), pos.getZ());
		return (r / n) << 16 | (g / n) << 8 | (b / n);
	}

	private Biome biome(ResourceKey<Biome> key) {
		Biome biome = biomeCache.get(key);
		if (biome == null) {
			biome = biomes.get(key);
			if (biome == null) biome = fallbackBiome;
			biomeCache.put(key, biome);
		}
		return biome;
	}

	@Override
	public float getShade(Direction direction, boolean shade) {
		return level.getShade(direction, shade);
	}

	@Override
	public LevelLightEngine getLightEngine() {
		return level.getLightEngine();
	}

	@Override
	public int getHeight() {
		return level.getHeight();
	}

	@Override
	public int getMinBuildHeight() {
		return level.getMinBuildHeight();
	}
}
