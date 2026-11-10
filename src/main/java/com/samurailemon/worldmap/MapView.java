package com.samurailemon.worldmap;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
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
 * The remembered world, read through {@link MapStore}'s snapshots as if it were a level, so block
 * shapes and biome tints work the same whether or not the chunk is still loaded. Chunks the map
 * hasn't seen are air. Biome tints blend over the 3x3 columns around a block.
 */
final class MapView implements BlockAndTintGetter {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();

	private final MapStore store;
	private final ClientLevel level;
	private final Registry<Biome> biomes;
	private final Biome fallbackBiome;
	private final Map<ResourceKey<Biome>, Biome> biomeCache = new IdentityHashMap<>();
	/** The last chunk looked up; most lookups land in the chunk being meshed. */
	@Nullable private ChunkSnapshot last;
	private int lastX, lastZ;

	MapView(MapStore store, ClientLevel level) {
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
	}

	/** The remembered column's {@link ChunkSnapshot#ground}, or NO_GROUND where nothing is remembered. */
	int ground(int x, int z) {
		ChunkSnapshot chunk = chunk(x >> 4, z >> 4);
		return chunk == null ? ChunkSnapshot.NO_GROUND : chunk.ground(x & 15, z & 15);
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		ChunkSnapshot chunk = chunk(pos.getX() >> 4, pos.getZ() >> 4);
		return chunk == null ? AIR : chunk.state(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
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

	@Override
	public int getBlockTint(BlockPos pos, ColorResolver resolver) {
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
