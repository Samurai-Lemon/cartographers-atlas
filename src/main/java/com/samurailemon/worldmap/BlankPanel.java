package com.samurailemon.worldmap;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;

/**
 * The game's blank GUI panel ({@code gui/demo_background.png}: the plain grey window behind the
 * demo screen), stretched to any size without stretching its border.
 */
final class BlankPanel {
	private static final ResourceLocation TEXTURE = ResourceLocation.withDefaultNamespace("textures/gui/demo_background.png");
	/** The panel's size in its 256x256 texture, and how much of each side is border (rounded corners included). */
	private static final int SIZE = 256, W = 248, H = 166, BORDER = 4;
	/** Text on the panel: dark grey, without a shadow, as on the game's container screens. */
	static final int TEXT_COLOR = 0xFF404040;

	private BlankPanel() {}

	static void draw(GuiGraphics g, int x, int y, int w, int h) {
		int b = BORDER, cw = W - 2 * b, ch = H - 2 * b;
		slice(g, x, y, b, b, 0, 0, b, b);
		slice(g, x + w - b, y, b, b, W - b, 0, b, b);
		slice(g, x, y + h - b, b, b, 0, H - b, b, b);
		slice(g, x + w - b, y + h - b, b, b, W - b, H - b, b, b);
		slice(g, x + b, y, w - 2 * b, b, b, 0, cw, b);
		slice(g, x + b, y + h - b, w - 2 * b, b, b, H - b, cw, b);
		slice(g, x, y + b, b, h - 2 * b, 0, b, b, ch);
		slice(g, x + w - b, y + b, b, h - 2 * b, W - b, b, b, ch);
		slice(g, x + b, y + b, w - 2 * b, h - 2 * b, b, b, cw, ch);
	}

	private static void slice(GuiGraphics g, int x, int y, int w, int h, int u, int v, int uw, int vh) {
		if (w > 0 && h > 0) g.blit(TEXTURE, x, y, w, h, u, v, uw, vh, SIZE, SIZE);
	}
}
