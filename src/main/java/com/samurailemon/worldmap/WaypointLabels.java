package com.samurailemon.worldmap;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/**
 * Waypoints in the world, hidden whole when a solid block stands between them and the eye
 * ({@link #inSight}), but drawn whole over plants: each is its map marker (the
 * tinted banner, or the red X for a death), growing as it's approached and smaller the farther away
 * it is, with its name and distance under it. Anything beyond
 * {@link #MAX_DRAW_DISTANCE} is drawn that far out along the line to it, scaled to match, so it
 * stays inside the view distance.
 */
final class WaypointLabels {
	private static final double MAX_DRAW_DISTANCE = 64;
	/** Nearer than this many blocks a marker is a fixed size in the world (growing as it's approached); farther, it shrinks. */
	private static final double SIZE_DISTANCE = 20;
	/** Text scale at {@link #NEAR} blocks (like a name tag), grown with distance beyond it to keep its size on screen. */
	private static final float SCALE = 0.025f, NEAR = 8;
	/**
	 * The marker's height as a fraction of its distance: this big just past {@link #SIZE_DISTANCE},
	 * shrinking to {@link #ICON_FAR} by {@link #ICON_FAR_DISTANCE} blocks and staying that size
	 * beyond, so distant waypoints stay findable.
	 */
	private static final float ICON_NEAR = 0.055f, ICON_FAR = 0.025f;
	private static final double ICON_FAR_DISTANCE = 400;
	/** The most of the view a marker takes up, however close. */
	private static final float ICON_CLOSEST = 0.2f;
	/** How far a line of sight to a waypoint is followed, at most: about the farthest loaded blocks. */
	private static final double SIGHT_RANGE = 256;
	/** Space between the marker and the name under it, as a fraction of the marker's height. */
	private static final float LABEL_GAP = 0.15f;
	/** With waypoints on the compass too, the farthest (in blocks) a waypoint still shows in the world. */
	static final double COMPASS_HANDOFF = 75;
	/** How high over the waypoint's block the marker floats. */
	static final double LIFT = 1.5;

	private WaypointLabels() {}

	static void render(WorldRenderContext context) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null || minecraft.options.hideGui || !Settings.INSTANCE.waypointDisplay.inWorld() || Waypoints.INSTANCE.all().isEmpty()) return;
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
		// Only while the compass strip is actually up (with a compass in hand, say): otherwise nothing would point to the far ones.
		boolean alsoOnCompass = Settings.INSTANCE.waypointDisplay.onCompass() && minecraft.player != null && CompassHud.shown(minecraft.player);

		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.hidden) continue;
			double dx = waypoint.x + 0.5 - eye.x, dy = waypoint.y + LIFT - eye.y, dz = waypoint.z + 0.5 - eye.z;
			double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
			// With the compass showing waypoints too, the world shows only the near ones; the compass points to the rest.
			if (alsoOnCompass && distance > COMPASS_HANDOFF) continue;
			double drawAt = Math.min(distance, MAX_DRAW_DISTANCE);
			double pull = distance > 0 ? drawAt / distance : 0;
			if (!inSight(minecraft, eye, dx, dy, dz, distance)) continue;

			pose.pushPose();
			pose.translate(dx * pull, dy * pull, dz * pull);
			pose.mulPose(camera.rotation());
			// The marker. Past SIZE_DISTANCE, smaller with distance: its share of the view shrinks from ICON_NEAR to
			// ICON_FAR. Closer, a fixed size in the world (as big as it is at SIZE_DISTANCE), so it grows as it's
			// approached, like a real thing would, up to ICON_CLOSEST of the view.
			float size;
			if (distance > SIZE_DISTANCE) {
				float t = (float) Mth.clamp(Math.log(distance / SIZE_DISTANCE) / Math.log(ICON_FAR_DISTANCE / SIZE_DISTANCE), 0, 1);
				size = Mth.lerp(t, ICON_NEAR, ICON_FAR) * (float) drawAt;
			} else {
				size = Math.min(ICON_NEAR * (float) SIZE_DISTANCE, ICON_CLOSEST * (float) drawAt);
			}
			pose.pushPose();
			pose.scale(size, -size, size);
			drawMarker(pose.last().pose(), buffers, waypoint);
			pose.popPose();
			{
				// Its name and distance, just under the marker, the same size on screen at any distance.
				pose.translate(0, -size * (0.5f + LABEL_GAP), 0);
				float scale = SCALE * (float) Math.max(1, drawAt / NEAR);
				pose.scale(scale, -scale, scale);
				Component text = Component.translatable("cartographers_atlas.waypoint.label", waypoint.name, (int) distance);
				font.drawInBatch(text, -font.width(text) / 2f, 0, 0xFF000000 | waypoint.color, false, pose.last().pose(), buffers,
						Font.DisplayMode.SEE_THROUGH, background, LightTexture.FULL_BRIGHT);
			}
			pose.popPose();
		}
		buffers.endBatch();

		modelView.popMatrix();
		RenderSystem.applyModelViewMatrix();
	}

	/**
	 * Whether the waypoint can be seen from the eye: no solid block (one you'd bump into) on the line
	 * to it, up to {@link #SIGHT_RANGE}. Plants, flowers and the like don't block it, so it's drawn
	 * whole over them rather than cut up by them; walls and hills hide it entirely.
	 */
	private static boolean inSight(Minecraft minecraft, Vec3 eye, double dx, double dy, double dz, double distance) {
		if (distance < 0.5) return true;
		double reach = Math.min(distance, SIGHT_RANGE) / distance;
		Vec3 to = eye.add(dx * reach, dy * reach, dz * reach);
		return minecraft.level.clip(new net.minecraft.world.level.ClipContext(eye, to, net.minecraft.world.level.ClipContext.Block.COLLIDER,
				net.minecraft.world.level.ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty())).getType()
				== net.minecraft.world.phys.HitResult.Type.MISS;
	}

	/** The waypoint's map marker, one unit tall and centered: the death X, the adding mod's own marker, or the banner in its color. */
	private static void drawMarker(Matrix4f matrix, MultiBufferSource buffers, Waypoints.Waypoint waypoint) {
		ResourceLocation texture;
		int argb;
		ResourceLocation icon = waypoint.iconTexture();
		if (waypoint.death) {
			texture = WorldMapScreen.DEATH_MARKER;
			argb = 0xFFFFFFFF;
		} else if (icon != null) {
			texture = icon; // The adding mod's own marker, untinted.
			argb = 0xFFFFFFFF;
		} else {
			texture = BannerMarker.texture();
			// As on the map: the cloth comes out the waypoint's color exactly (as near as a vertex color allows).
			int rgb = WorldMapScreen.markerColor(waypoint.color);
			argb = 0xFF000000 | cloth(rgb >> 16 & 0xFF) << 16 | cloth(rgb >> 8 & 0xFF) << 8 | cloth(rgb & 0xFF);
		}
		VertexConsumer out = buffers.getBuffer(RenderType.textSeeThrough(texture));
		float h = 0.5f;
		vertex(out, matrix, -h, -h, 0, 0, argb);
		vertex(out, matrix, -h, h, 0, 1, argb);
		vertex(out, matrix, h, h, 1, 1, argb);
		vertex(out, matrix, h, -h, 1, 0, argb);
	}

	private static int cloth(int channel) {
		return Math.min(255, Math.round(channel / BannerMarker.CLOTH));
	}

	private static void vertex(VertexConsumer out, Matrix4f matrix, float x, float y, float u, float v, int argb) {
		out.addVertex(matrix, x, y, 0).setColor(argb).setUv(u, v).setLight(LightTexture.FULL_BRIGHT);
	}
}
