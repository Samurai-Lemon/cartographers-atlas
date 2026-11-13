package com.samurailemon.worldmap;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fStack;

/**
 * Waypoints in the world: each shown waypoint's name and distance floating over its spot, seen
 * through walls and the same size on screen however far away it is. Labels beyond
 * {@link #MAX_DRAW_DISTANCE} are drawn that far out along the line to them, so they stay inside
 * the view distance.
 */
final class WaypointLabels {
	private static final double MAX_DRAW_DISTANCE = 64;
	/** Text scale at {@link #NEAR} blocks (like a name tag), grown with distance beyond it to keep its size on screen. */
	private static final float SCALE = 0.025f, NEAR = 8;
	/** How high over the waypoint's block the label floats. */
	private static final double LIFT = 1.5;

	private WaypointLabels() {}

	static void render(WorldRenderContext context) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null || minecraft.options.hideGui || !Settings.INSTANCE.waypointLabels || Waypoints.INSTANCE.all().isEmpty()) return;
		Camera camera = context.camera();
		Vec3 eye = camera.getPosition();
		Font font = minecraft.font;
		MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
		int background = (int) (minecraft.options.getBackgroundOpacity(0.25f) * 255) << 24;

		// Draw with exactly the camera's rotation, whatever the model-view holds at this point.
		Matrix4fStack modelView = RenderSystem.getModelViewStack();
		modelView.pushMatrix();
		modelView.set(context.positionMatrix());
		RenderSystem.applyModelViewMatrix();
		PoseStack pose = new PoseStack();

		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.hidden) continue;
			double dx = waypoint.x + 0.5 - eye.x, dy = waypoint.y + LIFT - eye.y, dz = waypoint.z + 0.5 - eye.z;
			double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
			double drawAt = Math.min(distance, MAX_DRAW_DISTANCE);
			double pull = distance > 0 ? drawAt / distance : 0;
			float scale = SCALE * (float) Math.max(1, drawAt / NEAR);

			pose.pushPose();
			pose.translate(dx * pull, dy * pull, dz * pull);
			pose.mulPose(camera.rotation());
			pose.scale(scale, -scale, scale);
			Component text = Component.translatable("cartographers_atlas.waypoint.label", waypoint.name, (int) distance);
			font.drawInBatch(text, -font.width(text) / 2f, 0, 0xFF000000 | waypoint.color, false, pose.last().pose(), buffers,
					Font.DisplayMode.SEE_THROUGH, background, LightTexture.FULL_BRIGHT);
			pose.popPose();
		}
		buffers.endBatch();

		modelView.popMatrix();
		RenderSystem.applyModelViewMatrix();
	}
}
