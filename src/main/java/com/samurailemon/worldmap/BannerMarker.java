package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * The waypoint banner: the game's own white banner map marker
 * ({@code textures/map/decorations/white_banner.png}, so a resource pack's shows up here), with
 * every pixel lightened toward {@link #FRAME} grey. Its black crossbar, sides and pole become a
 * mid grey and its cloth stays near white, so tinting it with a waypoint's color gives the cloth
 * that color and the frame a darker shade of it, rather than black. Render thread only.
 */
final class BannerMarker {
	private static final Logger LOG = LogUtils.getLogger();
	private static final ResourceLocation SOURCE = ResourceLocation.withDefaultNamespace("textures/map/decorations/white_banner.png");
	private static final ResourceLocation TEXTURE = ResourceLocation.fromNamespaceAndPath("cartographers_atlas", "dynamic/banner_marker");
	/** What black becomes, as a fraction of white: the frame ends up this dark relative to the cloth. */
	private static final float FRAME = 0.45f;
	/** The vanilla banner's cloth grey, before lightening. */
	private static final int SOURCE_CLOTH = 0xEE;
	/** The cloth's grey after lightening; tints are divided by it so the cloth comes out the exact color. */
	static final float CLOTH = lighten(SOURCE_CLOTH) / 255f;

	private static boolean ready;
	private static ResourceLocation texture = SOURCE;

	private BannerMarker() {}

	/** The texture to draw: the lightened banner, or the game's own if it couldn't be read. */
	static ResourceLocation texture() {
		if (!ready) {
			ready = true;
			texture = build() ? TEXTURE : SOURCE;
		}
		return texture;
	}

	/** Builds it again from the resources next time (after a resource reload). */
	static void reset() {
		ready = false;
	}

	private static boolean build() {
		Minecraft minecraft = Minecraft.getInstance();
		Optional<net.minecraft.server.packs.resources.Resource> resource = minecraft.getResourceManager().getResource(SOURCE);
		if (resource.isEmpty()) return false;
		try (InputStream in = resource.get().open()) {
			NativeImage image = NativeImage.read(in);
			for (int y = 0; y < image.getHeight(); y++) {
				for (int x = 0; x < image.getWidth(); x++) {
					int abgr = image.getPixelRGBA(x, y);
					int a = abgr >>> 24, b = abgr >> 16 & 0xFF, g = abgr >> 8 & 0xFF, r = abgr & 0xFF;
					image.setPixelRGBA(x, y, a << 24 | lighten(b) << 16 | lighten(g) << 8 | lighten(r));
				}
			}
			// Registering under the same name again replaces (and frees) the last one.
			minecraft.getTextureManager().register(TEXTURE, new DynamicTexture(image));
			return true;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Couldn't build the world map's waypoint banner from {}", SOURCE, e);
			return false;
		}
	}

	/** A channel moved from 0..255 to FRAME..255. */
	private static int lighten(int channel) {
		return Math.round(255 * FRAME + channel * (1 - FRAME));
	}
}
