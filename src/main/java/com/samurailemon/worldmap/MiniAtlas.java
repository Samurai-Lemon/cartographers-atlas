package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * A small texture holding every block sprite the map uses, shrunk to {@link #TILE}x{@link #TILE}
 * texels, for a chunky pixel-art look at a fraction of the detail. Slot 0 is plain white, for faces
 * colored only by their vertices. Mipmapped down to one texel per tile, so it doesn't shimmer when
 * zoomed out. Tiles may be added from any thread; the texture is uploaded on the render thread.
 */
final class MiniAtlas {
	static final int TILE = 4;
	/** Texels across: room for 128 x 128 = 16384 sprites, enough for big modpacks. */
	private static final int SIZE = 512;
	private static final int PER_ROW = SIZE / TILE;
	private static final int SLOTS = PER_ROW * PER_ROW;
	/** Mip levels below the base: 4x4 → 2x2 → 1x1 per tile. */
	private static final int MAX_LEVEL = 2;
	/** Shrunk texels this transparent or more are cut out entirely; the rest keep their average alpha. */
	private static final int CUTOUT_ALPHA = 90;
	/** Keeps UVs off tile edges, so neighboring tiles never bleed in. */
	private static final float INSET = 0.02f / SIZE;

	private static final Map<SpriteContents, Integer> SLOT_BY_SPRITE = new IdentityHashMap<>();
	private static final NativeImage[] LEVELS = new NativeImage[MAX_LEVEL + 1];
	private static int used;
	private static int textureId = -1;
	private static boolean dirty;

	static {
		for (int l = 0; l <= MAX_LEVEL; l++) LEVELS[l] = new NativeImage(SIZE >> l, SIZE >> l, true);
		reset();
	}

	/** The sprite's tile, adding it on first use; slot 0 (white) once the atlas is full. */
	static synchronized int slot(SpriteContents sprite) {
		Integer slot = SLOT_BY_SPRITE.get(sprite);
		if (slot != null) return slot;
		slot = used < SLOTS ? used++ : 0;
		if (slot != 0) shrink(sprite, slot);
		SLOT_BY_SPRITE.put(sprite, slot);
		return slot;
	}

	static float u(int slot, float frac) {
		return ((slot % PER_ROW) * TILE + TILE * frac) / SIZE + INSET * (1 - 2 * frac);
	}

	static float v(int slot, float frac) {
		return ((slot / PER_ROW) * TILE + TILE * frac) / SIZE + INSET * (1 - 2 * frac);
	}

	/** The tile's average color as RGB: its smallest mip level, one texel per tile. */
	static synchronized int averageColor(int slot) {
		int abgr = LEVELS[MAX_LEVEL].getPixelRGBA(slot % PER_ROW, slot / PER_ROW);
		return (abgr & 0xFF) << 16 | (abgr & 0xFF00) | (abgr >> 16) & 0xFF;
	}

	/** Uploads pending changes and returns the GL texture id. */
	static synchronized int texture() {
		if (textureId == -1) {
			textureId = TextureUtil.generateTextureId();
			TextureUtil.prepareImage(textureId, MAX_LEVEL, SIZE, SIZE);
			dirty = true;
		}
		if (dirty) {
			GlStateManager._bindTexture(textureId);
			for (int l = 0; l <= MAX_LEVEL; l++) {
				LEVELS[l].upload(l, 0, 0, 0, 0, SIZE >> l, SIZE >> l, false, false, true, false);
			}
			// Crisp texels up close; averaged mip levels far away.
			GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_LINEAR);
			GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, MAX_LEVEL);
			dirty = false;
		}
		return textureId;
	}

	/** Forgets every tile; sprites may have changed. */
	static synchronized void reset() {
		SLOT_BY_SPRITE.clear();
		for (NativeImage level : LEVELS) level.fillRect(0, 0, level.getWidth(), level.getHeight(), 0);
		for (int l = 0; l <= MAX_LEVEL; l++) {
			int t = TILE >> l;
			LEVELS[l].fillRect(0, 0, t, t, 0xFFFFFFFF);
		}
		used = 1;
		dirty = true;
	}

	/** Box-filters the sprite's first frame into the slot's tile, then into each mip level. */
	private static void shrink(SpriteContents sprite, int slot) {
		NativeImage source = sprite.originalImage;
		int w = sprite.width(), h = sprite.height();
		int ox = (slot % PER_ROW) * TILE, oy = (slot / PER_ROW) * TILE;
		for (int ty = 0; ty < TILE; ty++) {
			for (int tx = 0; tx < TILE; tx++) {
				int abgr = average(source, tx * w / TILE, ty * h / TILE, (tx + 1) * w / TILE, (ty + 1) * h / TILE);
				if (abgr >>> 24 < CUTOUT_ALPHA) abgr = 0;
				LEVELS[0].setPixelRGBA(ox + tx, oy + ty, abgr);
			}
		}
		for (int l = 1; l <= MAX_LEVEL; l++) {
			NativeImage above = LEVELS[l - 1];
			int t = TILE >> l;
			int lx = ox >> l, ly = oy >> l;
			for (int ty = 0; ty < t; ty++) {
				for (int tx = 0; tx < t; tx++) {
					LEVELS[l].setPixelRGBA(lx + tx, ly + ty, average(above, (lx + tx) * 2, (ly + ty) * 2, (lx + tx) * 2 + 2, (ly + ty) * 2 + 2));
				}
			}
		}
		dirty = true;
	}

	/** ABGR average over [x0, x1) x [y0, y1): alpha-weighted color, mean alpha. */
	private static int average(NativeImage image, int x0, int y0, int x1, int y1) {
		long r = 0, g = 0, b = 0, a = 0;
		int n = 0;
		for (int y = y0; y < Math.max(y1, y0 + 1); y++) {
			for (int x = x0; x < Math.max(x1, x0 + 1); x++) {
				int p = image.getPixelRGBA(x, y);
				int alpha = p >>> 24;
				r += (p & 0xFF) * alpha;
				g += ((p >> 8) & 0xFF) * alpha;
				b += ((p >> 16) & 0xFF) * alpha;
				a += alpha;
				n++;
			}
		}
		if (a == 0) return 0;
		return (int) (a / n) << 24 | (int) (b / a) << 16 | (int) (g / a) << 8 | (int) (r / a);
	}
}
