package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.lwjgl.opengl.GL11;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL12;

import java.io.IOException;
import java.io.InputStream;

/**
 * The paper the unexplored world is covered with: the middle of the game's own blank map,
 * {@code textures/map/map_background.png}, without its border, so it reads as Minecraft map paper
 * with no grid of sheets. Taken from the loaded resources (a resource pack's map shows up here
 * too). If it can't be read, an old parchment painted in code stands in. Pixel-sharp up close,
 * mipmapped far away, repeating. Render thread only.
 */
final class PaperTexture {
	private static final ResourceLocation MAP = ResourceLocation.withDefaultNamespace("textures/map/map_background.png");
	private static final int PAINTED_SIZE = 256;
	private static int textureId = -1;

	private PaperTexture() {}

	private static final int FOG_SIZE = 512;
	private static int fogId = -1;

	/**
	 * Fluffy fog: everywhere fairly opaque, so it reads as one solid fog, but billowing: brighter,
	 * thicker puffs with softly shaded hollows between them, from tileable fractal noise. Meant to
	 * be stretched over thousands of blocks, so its repeat is never in view. Linear and mipmapped.
	 */
	static int fog() {
		if (fogId != -1) return fogId;
		NativeImage image = new NativeImage(FOG_SIZE, FOG_SIZE, false);
		for (int y = 0; y < FOG_SIZE; y++) {
			for (int x = 0; x < FOG_SIZE; x++) {
				float n = 0, weight = 1, total = 0;
				for (int o = 0; o < 5; o++) {
					int c = 128 >> o;
					n += weight * wrapNoise((float) x / c, (float) y / c, FOG_SIZE / c, FOG_SIZE / c, 0x6D15 + o);
					total += weight;
					weight *= 0.55f;
				}
				n /= total;
				float puff = smoothstep(0.3f, 0.8f, n);
				int alpha = clamp(255 * (0.55f + 0.27f * puff));
				int light = clamp(255 * (0.85f + 0.15f * puff));
				image.setPixelRGBA(x, y, alpha << 24 | light << 16 | light << 8 | light);
			}
		}
		int maxLevel = 5;
		NativeImage[] levels = new NativeImage[maxLevel + 1];
		levels[0] = image;
		for (int l = 1; l <= maxLevel; l++) levels[l] = halve(levels[l - 1]);
		fogId = TextureUtil.generateTextureId();
		TextureUtil.prepareImage(fogId, maxLevel, FOG_SIZE, FOG_SIZE);
		GlStateManager._bindTexture(fogId);
		for (int l = 0; l <= maxLevel; l++) levels[l].upload(l, 0, 0, 0, 0, FOG_SIZE >> l, FOG_SIZE >> l, true, false, true, true);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, maxLevel);
		return fogId;
	}

	/** Forgets the texture, so it's read again from the resources next time (after a resource reload). */
	static void reset() {
		if (textureId != -1) TextureUtil.releaseTextureId(textureId);
		textureId = -1;
	}

	/** The GL texture, read and uploaded on first use. */
	static int texture() {
		if (textureId != -1) return textureId;
		NativeImage base = loadMap();
		boolean pixelArt = base != null;
		if (base == null) base = paint();

		// Mip levels down to 4 pixels, so the sheets blend to their average when zoomed out.
		int size = base.getWidth();
		int maxLevel = 0;
		while ((size >> (maxLevel + 1)) >= 4) maxLevel++;
		NativeImage[] levels = new NativeImage[maxLevel + 1];
		levels[0] = base;
		for (int l = 1; l <= maxLevel; l++) levels[l] = halve(levels[l - 1]);

		textureId = TextureUtil.generateTextureId();
		TextureUtil.prepareImage(textureId, maxLevel, size, size);
		GlStateManager._bindTexture(textureId);
		for (int l = 0; l <= maxLevel; l++) {
			levels[l].upload(l, 0, 0, 0, 0, size >> l, size >> l, !pixelArt, false, true, true);
		}
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
				pixelArt ? GL11.GL_NEAREST_MIPMAP_LINEAR : GL11.GL_LINEAR_MIPMAP_LINEAR);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, pixelArt ? GL11.GL_NEAREST : GL11.GL_LINEAR);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
		GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, maxLevel);
		return textureId;
	}

	/**
	 * The middle half of the game's blank map, clear of its border: square, opaque, and a power of
	 * two across, so it tiles and mipmaps. Null if it can't be read.
	 */
	@Nullable
	private static NativeImage loadMap() {
		try (InputStream in = Minecraft.getInstance().getResourceManager().open(MAP)) {
			NativeImage image = NativeImage.read(in);
			int size = image.getWidth();
			if (size != image.getHeight() || size < 8 || Integer.bitCount(size) != 1) {
				image.close();
				return null;
			}
			int tile = size / 2, offset = size / 4;
			NativeImage middle = new NativeImage(tile, tile, false);
			for (int y = 0; y < tile; y++) {
				for (int x = 0; x < tile; x++) middle.setPixelRGBA(x, y, image.getPixelRGBA(offset + x, offset + y) | 0xFF000000);
			}
			image.close();
			return middle;
		} catch (IOException | RuntimeException e) {
			LogUtils.getLogger().warn("World map couldn't read {}; using painted parchment", MAP, e);
			return null;
		}
	}

	private static NativeImage paint() {
		final int SIZE = PAINTED_SIZE;
		NativeImage image = new NativeImage(SIZE, SIZE, false);
		for (int y = 0; y < SIZE; y++) {
			for (int x = 0; x < SIZE; x++) {
				// A faint mottle, fine grain, and fibers: all small enough that the repeat doesn't show.
				float mottle = fbm(x, y, 16, 2, 0x22B7);
				float grain = TornEdge.hash(x, y, 0x7733);
				// Fibers: thin streaks along x, from noise stretched across y.
				float fiber = wrapNoise(x / 24f, y / 1.5f, PAINTED_SIZE / 24, PAINTED_SIZE * 2 / 3, 0x3F09);

				float light = 0.96f - 0.04f * mottle + 0.04f * (grain - 0.5f) - 0.05f * smoothstep(0.7f, 1f, fiber);
				// An aged tan rather than cream, so the sheet doesn't glare next to the land.
				int r = clamp(228 * light), g = clamp(204 * light), b = clamp(156 * light);
				image.setPixelRGBA(x, y, 0xFF000000 | b << 16 | g << 8 | r);
			}
		}
		return image;
	}

	/** Tileable fractal noise in [0, 1]: octaves of value noise whose lattice wraps at the texture size. */
	private static float fbm(int x, int y, int cell, int octaves, int seed) {
		float sum = 0, weight = 1, total = 0;
		for (int o = 0; o < octaves; o++) {
			int c = Math.max(1, cell >> o);
			sum += weight * wrapNoise((float) x / c, (float) y / c, PAINTED_SIZE / c, PAINTED_SIZE / c, seed + o);
			total += weight;
			weight *= 0.5f;
		}
		return sum / total;
	}

	private static float wrapNoise(float x, float y, int periodX, int periodY, int seed) {
		int ix = Mth.floor(x), iy = Mth.floor(y);
		float fx = x - ix, fy = y - iy;
		fx = fx * fx * (3 - 2 * fx);
		fy = fy * fy * (3 - 2 * fy);
		int x0 = Math.floorMod(ix, periodX), x1 = Math.floorMod(ix + 1, periodX);
		int y0 = Math.floorMod(iy, periodY), y1 = Math.floorMod(iy + 1, periodY);
		float top = Mth.lerp(fx, TornEdge.hash(x0, y0, seed), TornEdge.hash(x1, y0, seed));
		float bottom = Mth.lerp(fx, TornEdge.hash(x0, y1, seed), TornEdge.hash(x1, y1, seed));
		return Mth.lerp(fy, top, bottom);
	}

	private static NativeImage halve(NativeImage source) {
		int size = source.getWidth() / 2;
		NativeImage image = new NativeImage(size, size, false);
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				int r = 0, g = 0, b = 0, a = 0;
				for (int i = 0; i < 4; i++) {
					int p = source.getPixelRGBA(x * 2 + (i & 1), y * 2 + (i >> 1));
					r += p & 0xFF;
					g += (p >> 8) & 0xFF;
					b += (p >> 16) & 0xFF;
					a += p >>> 24;
				}
				image.setPixelRGBA(x, y, (a / 4) << 24 | (b / 4) << 16 | (g / 4) << 8 | (r / 4));
			}
		}
		return image;
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Mth.clamp((x - edge0) / (edge1 - edge0), 0, 1);
		return t * t * (3 - 2 * t);
	}

	private static int clamp(float v) {
		return Mth.clamp((int) v, 0, 255);
	}
}
