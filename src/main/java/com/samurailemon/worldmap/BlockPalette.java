package com.samurailemon.worldmap;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandlerRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.state.BlockState;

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

	/** Read by every mesher thread at once without locking; filled under the class lock. */
	private static final Map<BlockState, Entry> ENTRIES = new java.util.concurrent.ConcurrentHashMap<>();
	/** Per fluid, its tile and whether it's see-through: worked out once, as for blocks. */
	private static final Map<net.minecraft.world.level.material.Fluid, FluidKind> FLUIDS = new java.util.concurrent.ConcurrentHashMap<>();
	private static final RandomSource RANDOM = RandomSource.create();

	/** Thread-safe; only a block not seen before takes the lock. */
	static Entry get(BlockState state) {
		Entry entry = ENTRIES.get(state);
		return entry != null ? entry : computeLocked(state);
	}

	private static synchronized Entry computeLocked(BlockState state) {
		Entry entry = ENTRIES.get(state);
		if (entry == null) {
			entry = compute(state);
			ENTRIES.put(state, entry);
		}
		return entry;
	}

	/** A fluid's tile, whether it's see-through, and its render handler (null: none) for its tint. */
	private record FluidKind(int slot, boolean translucent, @org.jetbrains.annotations.Nullable FluidRenderHandler handler) {}

	/** How a fluid shows on the map: its tile, its tint at a spot (white for none), and whether it's see-through. */
	record FluidLook(int slot, int color, boolean translucent) {}

	/**
	 * Any fluid, modded ones included, as the game draws it: the still sprite and tint from its
	 * Fabric fluid render handler, and see-through if it draws in the translucent layer. Falls back
	 * to the fluid block's particle sprite if it has no handler.
	 */
	static FluidLook fluid(BlockAndTintGetter view, BlockPos pos, FluidState fluid) {
		FluidKind kind = FLUIDS.get(fluid.getType());
		if (kind == null) kind = fluidKind(view, pos, fluid);
		int tint = -1;
		if (kind.handler() != null) {
			try {
				tint = kind.handler().getFluidColor(view, pos, fluid);
			} catch (RuntimeException e) {
				// A handler that needs a real world: untinted.
			}
		}
		return new FluidLook(kind.slot(), tint == -1 ? 0xFFFFFF : tint & 0xFFFFFF, kind.translucent());
	}

	/** Works out a fluid's tile the first time it's seen: its handler's still sprite, or its block's particle sprite. */
	private static synchronized FluidKind fluidKind(BlockAndTintGetter view, BlockPos pos, FluidState fluid) {
		FluidKind kind = FLUIDS.get(fluid.getType());
		if (kind != null) return kind;
		boolean translucent = ItemBlockRenderTypes.getRenderLayer(fluid) == RenderType.translucent();
		FluidRenderHandler handler = FluidRenderHandlerRegistry.INSTANCE.get(fluid.getType());
		if (handler != null) {
			try {
				TextureAtlasSprite[] sprites = handler.getFluidSprites(view, pos, fluid);
				if (sprites != null && sprites.length > 0 && sprites[0] != null) {
					kind = new FluidKind(MiniAtlas.slot(sprites[0].contents()), translucent, handler);
				}
			} catch (RuntimeException e) {
				// A handler that needs a real world: the block's look below.
			}
		}
		if (kind == null) kind = new FluidKind(particleSlot(fluid.createLegacyBlock()), translucent, handler);
		FLUIDS.put(fluid.getType(), kind);
		return kind;
	}

	/** The tile of a block's particle sprite: water and lava, whose models have no quads. */
	static int particleSlot(BlockState state) {
		TextureAtlasSprite sprite = Minecraft.getInstance().getBlockRenderer().getBlockModelShaper().getParticleIcon(state);
		return MiniAtlas.slot(sprite.contents());
	}

	/** Forgets everything; textures may have changed. */
	static synchronized void clear() {
		ENTRIES.clear();
		FLUIDS.clear();
		MiniAtlas.reset();
	}

	private static Entry compute(BlockState state) {
		BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
		BakedQuad top = firstQuad(model, state, Direction.UP);
		BakedQuad side = firstQuad(model, state, Direction.NORTH);
		if (top == null) top = side;
		if (side == null) side = top;
		if (top == null) {
			// No plain quads: drawn as a block entity, or a model only Fabric's renderer can draw (connected
			// textures, many modded blocks). Its particle sprite stands in, tinted like its faces would be if the
			// block has a color provider; failing that, a plain tile in the block's map color.
			TextureAtlasSprite particle = model.getParticleIcon();
			if (particle != null && !particle.contents().name().getPath().equals("missingno")) {
				int slot = MiniAtlas.slot(particle.contents());
				return new Entry(slot, 0, slot, 0, 0xFFFFFF);
			}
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
