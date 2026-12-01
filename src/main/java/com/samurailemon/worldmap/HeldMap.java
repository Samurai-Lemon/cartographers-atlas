package com.samurailemon.worldmap;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Items;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * The filled map held in first person shows the world map instead of the vanilla one: straight
 * down with north up, centered on the player and following them, drawn every frame into a texture
 * of its own from the same chunk meshes the full-screen map uses. Waypoints on it show as their map
 * markers, as on the full-screen map, and the player's arrow sits in the middle. Maps in item frames
 * are left as they are.
 */
public final class HeldMap {
	/** The picture, in pixels, and how many blocks it spans across. */
	private static final int SIZE = 256, BLOCKS = 128;
	/** The map's face, in the units the game lays a held map out in. */
	private static final float FACE = 128;
	/** The player's arrow, in those units, and the arrow texture (the game's own). */
	private static final float ARROW = 8;
	/** Waypoint markers, in those units: the banner (or another mod's icon) and the death X. */
	private static final float BANNER = 8, DEATH = 7;
	private static final ResourceLocation ARROW_TEXTURE = ResourceLocation.withDefaultNamespace("textures/map/decorations/player.png");
	private static final ResourceLocation TEXTURE = ResourceLocation.fromNamespaceAndPath("cartographers_atlas", "held_map");

	@Nullable private static RenderTarget target;
	/** Whether the picture was drawn this frame and can stand in for the vanilla map. */
	private static boolean ready;

	private HeldMap() {}

	/** Before the world is drawn each frame: redraws the picture if a filled map is in hand. */
	static void update() {
		ready = false;
		Minecraft minecraft = Minecraft.getInstance();
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null || minecraft.screen instanceof WorldMapScreen) return;
		if (!player.getMainHandItem().is(Items.FILLED_MAP) && !player.getOffhandItem().is(Items.FILLED_MAP)) return;
		if (target == null) {
			target = new TextureTarget(SIZE, SIZE, true, Minecraft.ON_OSX);
			target.setFilterMode(org.lwjgl.opengl.GL11.GL_NEAREST);
			RenderTarget texture = target;
			minecraft.getTextureManager().register(TEXTURE, new AbstractTexture() {
				@Override
				public int getId() {
					return texture.getColorTextureId();
				}

				@Override
				public void load(ResourceManager manager) {}

				@Override
				public void releaseId() {} // the target owns it
			});
		}

		float partial = minecraft.getTimer().getGameTimeDeltaPartialTick(true);
		double x = Mth.lerp(partial, player.xo, player.getX()), z = Mth.lerp(partial, player.zo, player.getZ());
		int centerX = Mth.floor(x), centerY = player.getBlockY(), centerZ = Mth.floor(z);
		float scale = SIZE / (float) BLOCKS;
		// Straight down, north up, the player's exact position in the middle.
		Matrix4f view = new Matrix4f()
				.translate(SIZE / 2f, SIZE / 2f, 0)
				.scale(scale, -scale, scale)
				.rotateX(Mth.HALF_PI)
				.translate((float) (centerX - x), 0, (float) (centerZ - z));

		target.setClearColor(0, 0, 0, 0);
		target.clear(Minecraft.ON_OSX);
		target.bindWrite(true);
		WorldMapScreen.drawTerrain(view, SIZE, SIZE, centerX, centerY, centerZ);
		minecraft.getMainRenderTarget().bindWrite(true);
		RenderSystem.setShaderTexture(0, 0);
		ready = true;
	}

	/**
	 * In place of the vanilla map's picture and markers, where the game draws a held map: the world
	 * map, then the player's arrow. False if there's no picture this frame, to draw the vanilla one.
	 */
	public static boolean render(PoseStack pose, MultiBufferSource buffers, int light) {
		if (!ready) return false;
		Matrix4f matrix = pose.last().pose();
		// As the game lays out a map's picture, but a framebuffer's rows run bottom up: v flipped.
		VertexConsumer face = buffers.getBuffer(RenderType.text(TEXTURE));
		face.addVertex(matrix, 0, FACE, -0.01f).setColor(-1).setUv(0, 0).setLight(light);
		face.addVertex(matrix, FACE, FACE, -0.01f).setColor(-1).setUv(1, 0).setLight(light);
		face.addVertex(matrix, FACE, 0, -0.01f).setColor(-1).setUv(1, 1).setLight(light);
		face.addVertex(matrix, 0, 0, -0.01f).setColor(-1).setUv(0, 1).setLight(light);

		drawWaypoints(pose, buffers, light);

		// The player's arrow in the middle, turned the way they face (the texture points up, north).
		LocalPlayer player = Minecraft.getInstance().player;
		float yaw = player == null ? 0 : player.getViewYRot(Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(true));
		pose.pushPose();
		pose.translate(FACE / 2, FACE / 2, -0.02f);
		pose.mulPose(com.mojang.math.Axis.ZP.rotationDegrees(yaw + 180));
		Matrix4f arrowMatrix = pose.last().pose();
		VertexConsumer arrow = buffers.getBuffer(RenderType.text(ARROW_TEXTURE));
		float h = ARROW / 2;
		arrow.addVertex(arrowMatrix, -h, h, 0).setColor(-1).setUv(0, 1).setLight(light);
		arrow.addVertex(arrowMatrix, h, h, 0).setColor(-1).setUv(1, 1).setLight(light);
		arrow.addVertex(arrowMatrix, h, -h, 0).setColor(-1).setUv(1, 0).setLight(light);
		arrow.addVertex(arrowMatrix, -h, -h, 0).setColor(-1).setUv(0, 0).setLight(light);
		pose.popPose();
		return true;
	}

	/** Each shown waypoint on the map's face at its spot, just under the arrow; those off the face are left out. */
	private static void drawWaypoints(PoseStack pose, MultiBufferSource buffers, int light) {
		Minecraft minecraft = Minecraft.getInstance();
		LocalPlayer player = minecraft.player;
		if (player == null || !Waypoints.INSTANCE.attached()) return;
		float partial = minecraft.getTimer().getGameTimeDeltaPartialTick(true);
		double px = Mth.lerp(partial, player.xo, player.getX()), pz = Mth.lerp(partial, player.zo, player.getZ());
		float perBlock = FACE / BLOCKS;
		Matrix4f matrix = pose.last().pose();
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.hidden) continue;
			float x = FACE / 2 + (float) (waypoint.x + 0.5 - px) * perBlock;
			float y = FACE / 2 + (float) (waypoint.z + 0.5 - pz) * perBlock;
			if (x < 0 || x > FACE || y < 0 || y > FACE) continue;
			ResourceLocation icon = waypoint.iconTexture();
			if (waypoint.death) {
				// The X, centered on the spot.
				marker(buffers, matrix, WorldMapScreen.DEATH_MARKER, x - DEATH / 2, y - DEATH / 2, DEATH, -1, light);
			} else if (icon != null) {
				// The adding mod's own marker, standing on the spot as the banner would.
				marker(buffers, matrix, icon, x - BANNER / 2, y - BANNER, BANNER, -1, light);
			} else {
				// The banner in the waypoint's color: divided by the cloth's grey, so the cloth comes out that color.
				int rgb = WorldMapScreen.markerColor(waypoint.color);
				int r = Math.min(255, Math.round((rgb >> 16 & 0xFF) / BannerMarker.CLOTH));
				int g = Math.min(255, Math.round((rgb >> 8 & 0xFF) / BannerMarker.CLOTH));
				int b = Math.min(255, Math.round((rgb & 0xFF) / BannerMarker.CLOTH));
				marker(buffers, matrix, BannerMarker.texture(), x - BANNER / 2, y - BANNER, BANNER, 0xFF000000 | r << 16 | g << 8 | b, light);
			}
		}
	}

	/** A square marker, {@code size} across from (x, y), just in front of the map's face. */
	private static void marker(MultiBufferSource buffers, Matrix4f matrix, ResourceLocation texture, float x, float y, float size,
			int argb, int light) {
		VertexConsumer out = buffers.getBuffer(RenderType.text(texture));
		float z = -0.015f;
		out.addVertex(matrix, x, y + size, z).setColor(argb).setUv(0, 1).setLight(light);
		out.addVertex(matrix, x + size, y + size, z).setColor(argb).setUv(1, 1).setLight(light);
		out.addVertex(matrix, x + size, y, z).setColor(argb).setUv(1, 0).setLight(light);
		out.addVertex(matrix, x, y, z).setColor(argb).setUv(0, 0).setLight(light);
	}
}
