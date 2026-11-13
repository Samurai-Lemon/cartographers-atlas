package com.samurailemon.worldmap;

import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What the map remembers of one chunk: per column, the run of blocks from its top down to the
 * first block that can't be seen past, and the biome at the surface. Above a column's run is air;
 * below it, stone stands in for the hidden rest. Immutable.
 */
final class ChunkSnapshot {
	/** {@link #ground} of a column with no ground. */
	static final int NO_GROUND = Integer.MIN_VALUE;
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	/** Stand-in for blocks under a column's run: opaque, so faces against it are hidden. */
	private static final BlockState BELOW = Blocks.STONE.defaultBlockState();

	final int chunkX, chunkZ;
	private final BlockState[] palette;
	private final ResourceKey<Biome>[] biomePalette;
	/** Per column (index z * 16 + x): Y of the run's top and bottom block; top < bottom for an empty column. */
	private final int[] tops, bottoms;
	/** Per column, where its run starts in {@link #blocks}, top block first. */
	private final int[] offsets;
	/** Palette indices of every column's run, back to back. */
	private final int[] blocks;
	private final byte[] biomes;
	/**
	 * Per column, one bit: the top block was cut through ({@link CaveCapture}: rock under the cut),
	 * so it has no top face. Null when none is.
	 */
	@org.jetbrains.annotations.Nullable private final long[] cutTops;
	/** Per column, Y of the highest block that's terrain rather than tree or plant; see {@link #ground}. */
	private final int[] grounds = new int[256];

	ChunkSnapshot(int chunkX, int chunkZ, BlockState[] palette, ResourceKey<Biome>[] biomePalette, int[] tops, int[] bottoms,
			int[] blocks, byte[] biomes, @org.jetbrains.annotations.Nullable long[] cutTops) {
		this.chunkX = chunkX;
		this.chunkZ = chunkZ;
		this.palette = palette;
		this.biomePalette = biomePalette;
		this.tops = tops;
		this.bottoms = bottoms;
		this.blocks = blocks;
		this.biomes = biomes;
		this.cutTops = cutTops == null || java.util.Arrays.stream(cutTops).allMatch(bits -> bits == 0) ? null : cutTops;
		offsets = new int[256];
		for (int i = 0, offset = 0; i < 256; i++) {
			offsets[i] = offset;
			offset += Math.max(0, tops[i] - bottoms[i] + 1);
		}
		for (int i = 0; i < 256; i++) {
			grounds[i] = NO_GROUND;
			for (int y = tops[i]; y >= bottoms[i]; y--) {
				if (isGround(palette[blocks[offsets[i] + tops[i] - y]])) {
					grounds[i] = y;
					break;
				}
			}
		}
	}

	/**
	 * Y of the column's highest terrain block: the first from the top that isn't air, leaves, a log
	 * or a plant. A fluid's surface counts. {@link #NO_GROUND} if the run has none.
	 */
	int ground(int lx, int lz) {
		return grounds[lz * 16 + lx];
	}

	private static boolean isGround(BlockState state) {
		if (!state.getFluidState().isEmpty()) return true;
		if (state.isAir() || state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)) return false;
		return !state.canBeReplaced() && !(state.getBlock() instanceof BushBlock);
	}

	/**
	 * Whether the column is solid rock left out of a cave layer: nothing of it is drawn, but it hides
	 * the faces of what's beside it, as the rock would.
	 */
	boolean rock(int lx, int lz) {
		int column = lz * 16 + lx;
		return tops[column] < bottoms[column] && cutTop(lx, lz);
	}

	/** Whether the column's top block was cut through, rather than open to the air above. */
	boolean cutTop(int lx, int lz) {
		int column = lz * 16 + lx;
		return cutTops != null && (cutTops[column >> 6] & 1L << (column & 63)) != 0;
	}

	int top(int lx, int lz) {
		return tops[lz * 16 + lx];
	}

	int bottom(int lx, int lz) {
		return bottoms[lz * 16 + lx];
	}

	BlockState state(int lx, int y, int lz) {
		int column = lz * 16 + lx;
		if (y > tops[column]) return AIR;
		if (y < bottoms[column]) return tops[column] < bottoms[column] ? AIR : BELOW;
		return palette[blocks[offsets[column] + tops[column] - y]];
	}

	ResourceKey<Biome> biome(int lx, int lz) {
		return biomePalette[biomes[lz * 16 + lx] & 0xFF];
	}

	/**
	 * Whether this records exactly what {@code other} does. Captures of an unchanged chunk build
	 * their palettes in the same order, so comparing them entry by entry is enough.
	 */
	boolean sameAs(ChunkSnapshot other) {
		if (other.chunkX != chunkX || other.chunkZ != chunkZ || other.palette.length != palette.length
				|| other.biomePalette.length != biomePalette.length) {
			return false;
		}
		for (int i = 0; i < palette.length; i++) {
			if (other.palette[i] != palette[i]) return false;
		}
		for (int i = 0; i < biomePalette.length; i++) {
			if (!other.biomePalette[i].equals(biomePalette[i])) return false;
		}
		return java.util.Arrays.equals(other.tops, tops) && java.util.Arrays.equals(other.bottoms, bottoms)
				&& java.util.Arrays.equals(other.blocks, blocks) && java.util.Arrays.equals(other.biomes, biomes)
				&& java.util.Arrays.equals(other.cutTops, cutTops);
	}

	CompoundTag save() {
		CompoundTag tag = new CompoundTag();
		tag.putInt("x", chunkX);
		tag.putInt("z", chunkZ);
		ListTag states = new ListTag();
		for (BlockState state : palette) states.add(NbtUtils.writeBlockState(state));
		tag.put("palette", states);
		ListTag biomeKeys = new ListTag();
		for (ResourceKey<Biome> key : biomePalette) biomeKeys.add(StringTag.valueOf(key.location().toString()));
		tag.put("biomePalette", biomeKeys);
		tag.putIntArray("tops", tops);
		tag.putIntArray("bottoms", bottoms);
		tag.putIntArray("blocks", blocks);
		tag.putByteArray("biomes", biomes);
		if (cutTops != null) tag.putLongArray("cutTops", cutTops);
		return tag;
	}

	@SuppressWarnings("unchecked")
	static ChunkSnapshot load(CompoundTag tag, HolderGetter<Block> blockLookup) {
		ListTag states = tag.getList("palette", Tag.TAG_COMPOUND);
		BlockState[] palette = new BlockState[states.size()];
		for (int i = 0; i < palette.length; i++) palette[i] = NbtUtils.readBlockState(blockLookup, states.getCompound(i));
		ListTag biomeKeys = tag.getList("biomePalette", Tag.TAG_STRING);
		ResourceKey<Biome>[] biomePalette = new ResourceKey[biomeKeys.size()];
		for (int i = 0; i < biomePalette.length; i++) {
			biomePalette[i] = ResourceKey.create(Registries.BIOME, ResourceLocation.parse(biomeKeys.getString(i)));
		}
		int[] tops = tag.getIntArray("tops"), bottoms = tag.getIntArray("bottoms"), blocks = tag.getIntArray("blocks");
		byte[] biomes = tag.getByteArray("biomes");
		if (tops.length != 256 || bottoms.length != 256 || biomes.length != 256) throw new IllegalArgumentException("bad chunk snapshot");
		long[] cutTops = tag.contains("cutTops", Tag.TAG_LONG_ARRAY) ? tag.getLongArray("cutTops") : null;
		if (cutTops != null && cutTops.length != 4) throw new IllegalArgumentException("bad chunk snapshot");
		ChunkSnapshot snapshot = new ChunkSnapshot(tag.getInt("x"), tag.getInt("z"), palette, biomePalette, tops, bottoms, blocks, biomes, cutTops);
		for (int block : blocks) {
			if (block < 0 || block >= palette.length) throw new IllegalArgumentException("bad palette index");
		}
		for (byte biome : biomes) {
			if ((biome & 0xFF) >= biomePalette.length) throw new IllegalArgumentException("bad biome index");
		}
		return snapshot;
	}
}
