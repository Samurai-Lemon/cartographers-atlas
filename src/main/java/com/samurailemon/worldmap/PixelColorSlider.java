package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.lwjgl.glfw.GLFW;

import java.util.function.IntConsumer;

/**
 * A color slider in pixel-art steps: hues round the wheel, then white, greys and black, with the
 * game's own slider handle, which snaps to a step with a soft click. The track is the game's button
 * texture tinted step by step, so its edges and grain show through and a resource pack restyles it. Only reports a color once moved, so a color that
 * isn't one of its steps survives being shown in it.
 */
final class PixelColorSlider extends AbstractSliderButton {
	private static final ResourceLocation HANDLE = ResourceLocation.withDefaultNamespace("widget/slider_handle");
	private static final ResourceLocation HANDLE_FOCUSED = ResourceLocation.withDefaultNamespace("widget/slider_handle_highlighted");
	private static final ResourceLocation TRACK = ResourceLocation.withDefaultNamespace("widget/button");
	private static final int HANDLE_WIDTH = 8;
	/** Hues round the wheel, how vivid and bright they are, then the neutrals after them. */
	private static final int HUES = 24;
	private static final float SATURATION = 0.8f, BRIGHTNESS = 0.95f;
	private static final int[] NEUTRALS = {0xF0F0F0, 0xA8A8A8, 0x6B6B6B, 0x1E1E1E};
	private static final int[] COLORS = colors();
	/** The step click: high and quiet, so dragging across many steps doesn't clatter. */
	private static final float CLICK_PITCH = 1.8f, CLICK_VOLUME = 0.25f;

	private final IntConsumer onChange;
	private int step;

	PixelColorSlider(int x, int y, int width, int height, int rgb, IntConsumer onChange) {
		super(x, y, width, height, CommonComponents.EMPTY, centerOf(nearest(rgb)));
		this.onChange = onChange;
		step = index();
		updateMessage();
	}

	private static int[] colors() {
		int[] colors = new int[HUES + NEUTRALS.length];
		for (int i = 0; i < HUES; i++) colors[i] = Mth.hsvToRgb((float) i / HUES, SATURATION, BRIGHTNESS) & 0xFFFFFF;
		System.arraycopy(NEUTRALS, 0, colors, HUES, NEUTRALS.length);
		return colors;
	}

	/** The step whose color is closest to {@code rgb}. */
	private static int nearest(int rgb) {
		int best = 0;
		long bestDistance = Long.MAX_VALUE;
		for (int i = 0; i < COLORS.length; i++) {
			long dr = (COLORS[i] >> 16 & 0xFF) - (rgb >> 16 & 0xFF), dg = (COLORS[i] >> 8 & 0xFF) - (rgb >> 8 & 0xFF), db = (COLORS[i] & 0xFF) - (rgb & 0xFF);
			long distance = dr * dr + dg * dg + db * db;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	private static double centerOf(int index) {
		return (index + 0.5) / COLORS.length;
	}

	private int index() {
		return Mth.clamp((int) (value * COLORS.length), 0, COLORS.length - 1);
	}

	@Override
	public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		int x = getX(), y = getY(), w = getWidth(), h = getHeight();
		drawTexturedTrack(g, x, y, w, h);
		boolean lit = isHoveredOrFocused();
		g.blitSprite(lit ? HANDLE_FOCUSED : HANDLE, x + (int) (value * (w - HANDLE_WIDTH)), y, HANDLE_WIDTH, h);
	}

	/**
	 * The game's button texture across the track, then each step's color multiplied over it at
	 * double strength (result = 2 × texture × color): the button's mid grey comes out near the
	 * color itself, its light top edge lighter and its dark bottom edge darker, grain and all.
	 */
	private static void drawTexturedTrack(GuiGraphics g, int x, int y, int w, int h) {
		g.blitSprite(TRACK, x, y, w, h);
		g.flush();
		RenderSystem.enableBlend();
		RenderSystem.blendFunc(GlStateManager.SourceFactor.DST_COLOR, GlStateManager.DestFactor.SRC_COLOR);
		RenderSystem.setShader(GameRenderer::getPositionColorShader);
		Matrix4f pose = g.pose().last().pose();
		BufferBuilder buffer = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
		for (int i = 0; i < COLORS.length; i++) {
			int x0 = x + i * w / COLORS.length, x1 = x + (i + 1) * w / COLORS.length;
			int argb = 0xFF000000 | COLORS[i];
			buffer.addVertex(pose, x0, y, 0).setColor(argb);
			buffer.addVertex(pose, x0, y + h, 0).setColor(argb);
			buffer.addVertex(pose, x1, y + h, 0).setColor(argb);
			buffer.addVertex(pose, x1, y, 0).setColor(argb);
		}
		BufferUploader.drawWithShader(buffer.buildOrThrow());
		RenderSystem.defaultBlendFunc();
		RenderSystem.disableBlend();
	}

	@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		// Arrow keys step a whole block, not a pixel.
		if (keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT) {
			int index = Mth.clamp(index() + (keyCode == GLFW.GLFW_KEY_RIGHT ? 1 : -1), 0, COLORS.length - 1);
			value = centerOf(index);
			applyValue();
			return true;
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	protected void updateMessage() {
		setMessage(Component.translatable("cartographers_atlas.waypoint.color"));
	}

	@Override
	protected void applyValue() {
		// Snap to the middle of the step under the handle, clicking when that's a new step.
		int index = index();
		value = centerOf(index);
		if (index != step) {
			step = index;
			Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), CLICK_PITCH, CLICK_VOLUME));
		}
		onChange.accept(COLORS[index]);
	}
}
