package com.samurailemon.worldmap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * How each block state looks on the map: a {@link MiniAtlas} tile for its top and for its sides,
 * taken from the first quad of its model facing that way. Biome tint isn't included;
 * {@link Entry#topTint}/{@link Entry#sideTint} give the tint index to apply, or -1 for none.
 */
final class BlockPalette {
	/** {@code color} multiplies both faces: white, except for blocks with no model, which get their map color. */
	record Entry(int topSlot, int topTint, int sideSlot, int sideTint, int color) {}

	private static final Map<BlockState, Entry> ENTRIES = new IdentityHashMap<>();
	private static final RandomSource RANDOM = RandomSource.create();

	static Entry get(BlockState state) {
		Entry entry = ENTRIES.get(state);
		if (entry == null) {
			entry = compute(state);
			ENTRIES.put(state, entry);
		}
		return entry;
	}

	/** The tile of a block's particle sprite: water and lava, whose models have no quads. */
	static int particleSlot(BlockState state) {
		TextureAtlasSprite sprite = Minecraft.getInstance().getBlockRenderer().getBlockModelShaper().getParticleIcon(state);
		return MiniAtlas.slot(sprite.contents());
	}

	/** Forgets everything; textures may have changed. */
	static void clear() {
		ENTRIES.clear();
		MiniAtlas.reset();
	}

	private static Entry compute(BlockState state) {
		BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
		BakedQuad top = firstQuad(model, state, Direction.UP);
		BakedQuad side = firstQuad(model, state, Direction.NORTH);
		if (top == null) top = side;
		if (side == null) side = top;
		if (top == null) {
			// No model quads (e.g. drawn as a block entity): plain white tile in the vanilla map color.
			return new Entry(0, -1, 0, -1, state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col);
		}
		return new Entry(MiniAtlas.slot(top.getSprite().contents()), top.isTinted() ? top.getTintIndex() : -1,
				MiniAtlas.slot(side.getSprite().contents()), side.isTinted() ? side.getTintIndex() : -1, 0xFFFFFF);
	}

	/** The model's first quad facing {@code dir}, or else its first unculled quad (crosses, plants). */
	private static BakedQuad firstQuad(BakedModel model, BlockState state, Direction dir) {
		List<BakedQuad> quads = model.getQuads(state, dir, RANDOM);
		if (quads.isEmpty()) quads = model.getQuads(state, null, RANDOM);
		return quads.isEmpty() ? null : quads.get(0);
	}
}
