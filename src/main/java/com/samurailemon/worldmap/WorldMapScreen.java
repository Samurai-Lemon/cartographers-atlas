package com.samurailemon.worldmap;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;

/**
 * The full-screen map: the explored world as simplified textured blocks, seen through an orthographic
 * camera tilted 30° down and turned 45°, so a block's top is a 2:1 diamond.
 *
 * <p>The camera looks at the player's block position from when the map opened; dragging pans in
 * screen space, scrolling zooms about the cursor, and Q/E turn the view in 90° steps.
 */
public class WorldMapScreen extends Screen {
	private static final float PITCH = (float) Math.toRadians(30);
	private static final float MIN_SCALE = 0.5f, MAX_SCALE = 48f;
	/** Time spent meshing chunks per frame while the map is open. */
	private static final long MESH_BUDGET_NANOS = 8_000_000;
	private static final int BACKGROUND = 0xFF15161C;

	private boolean opened;
	private int centerX, centerY, centerZ;
	/** GUI pixels per block. */
	private float scale = 4f;
	private float panX, panY;
	/** Quarter turns; 0 looks from the south-east toward the north-west. */
	private int rotation;

	public WorldMapScreen() {
		super(Component.translatable("worldmap.screen.title"));
	}

	@Override
	protected void init() {
		// init() also runs on resize; only set up once.
		if (opened || minecraft.level == null || minecraft.player == null) return;
		opened = true;
		LocalPlayer player = minecraft.player;
		centerX = player.getBlockX();
		centerY = player.getBlockY();
		centerZ = player.getBlockZ();
		MapCache.INSTANCE.open(minecraft.level, player.chunkPosition(), minecraft.options.getEffectiveRenderDistance());
	}

	@Override
	public void removed() {
		MapCache.INSTANCE.close();
	}

	@Override
	public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		// Opaque, and no blur: the map covers the whole screen.
		g.fill(0, 0, width, height, BACKGROUND);
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick);
		MapCache.INSTANCE.work(MESH_BUDGET_NANOS);

		Matrix4f view = viewMatrix();
		g.flush();
		drawTerrain(view);
		// Screens get the frame time, not the partial tick, as partialTick; ask the timer instead.
		drawPlayer(g, view, minecraft.getTimer().getGameTimeDeltaPartialTick(true));

		g.drawCenteredString(font, title, width / 2, 10, 0xFFFFFF);
		int pending = MapCache.INSTANCE.pending();
		if (pending > 0) {
			g.drawCenteredString(font, Component.translatable("worldmap.screen.mapping", pending), width / 2, height - 20, 0xA0A0A0);
		}
	}

	/** World (relative to the center block) to GUI pixels, with depth growing toward the viewer. */
	private Matrix4f viewMatrix() {
		float yaw = (float) Math.toRadians(-45 + 90 * rotation);
		return new Matrix4f()
				.translate(width / 2f + panX, height / 2f + panY, 0)
				.scale(scale, -scale, scale)
				.rotateX(PITCH)
				.rotateY(yaw);
	}

	private void drawTerrain(Matrix4f view) {
		float depth = scale * 4096;
		Matrix4f projection = new Matrix4f().setOrtho(0, width, height, 0, -depth, depth);
		ShaderInstance shader = GameRenderer.getPositionTexColorShader();

		RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
		RenderSystem.enableDepthTest();
		RenderSystem.depthFunc(GL11.GL_LEQUAL);
		RenderSystem.depthMask(true);
		RenderSystem.disableCull();
		RenderSystem.disableBlend();
		RenderSystem.setShaderTexture(0, MiniAtlas.texture());

		Matrix4f model = new Matrix4f();
		Vector3f corner = new Vector3f();
		for (ChunkMesh mesh : MapCache.INSTANCE.meshes()) {
			if (mesh.opaque != null && chunkModel(view, mesh, model, corner)) {
				mesh.opaque.bind();
				mesh.opaque.drawWithShader(model, projection, shader);
			}
		}

		// Water, ice and stained glass after everything opaque, blended and without hiding what's behind them.
		RenderSystem.enableBlend();
		RenderSystem.defaultBlendFunc();
		RenderSystem.depthMask(false);
		for (ChunkMesh mesh : MapCache.INSTANCE.meshes()) {
			if (mesh.translucent != null && chunkModel(view, mesh, model, corner)) {
				mesh.translucent.bind();
				mesh.translucent.drawWithShader(model, projection, shader);
			}
		}
		VertexBuffer.unbind();

		RenderSystem.depthMask(true);
		RenderSystem.disableBlend();
		RenderSystem.enableCull();
		// Let the GUI draw over the terrain regardless of the depths written above.
		RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
	}

	/** Sets {@code model} to the mesh's model-view matrix; false if the chunk is entirely off screen. */
	private boolean chunkModel(Matrix4f view, ChunkMesh mesh, Matrix4f model, Vector3f corner) {
		view.translate(mesh.chunkX * 16 - centerX, -centerY, mesh.chunkZ * 16 - centerZ, model);
		float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
		for (int c = 0; c < 8; c++) {
			model.transformPosition(corner.set((c & 1) * 16, (c & 2) == 0 ? mesh.minY : mesh.maxY, (c & 4) == 0 ? 0 : 16));
			minX = Math.min(minX, corner.x);
			maxX = Math.max(maxX, corner.x);
			minY = Math.min(minY, corner.y);
			maxY = Math.max(maxY, corner.y);
		}
		return maxX >= 0 && minX <= width && maxY >= 0 && minY <= height;
	}

	private void drawPlayer(GuiGraphics g, Matrix4f view, float partialTick) {
		LocalPlayer player = minecraft.player;
		if (player == null) return;
		double x = Mth.lerp(partialTick, player.xo, player.getX());
		double y = Mth.lerp(partialTick, player.yo, player.getY());
		double z = Mth.lerp(partialTick, player.zo, player.getZ());
		// Pin the column the player is over, not the air: when flying or falling, drop to the surface
		// below. Under trees or underground the surface is above the player, so keep their feet.
		int surface = minecraft.level.getHeight(Heightmap.Types.MOTION_BLOCKING, Mth.floor(x), Mth.floor(z));
		y = Math.min(y, surface);
		Vector3f at = view.transformPosition(new Vector3f((float) (x - centerX), (float) (y - centerY), (float) (z - centerZ)));
		float px = at.x, py = at.y;

		Matrix4f pose = g.pose().last().pose();
		VertexConsumer vc = g.bufferSource().getBuffer(RenderType.gui());
		// A pin: white outline, red fill, pointing down at the player's feet. Counter-clockwise on screen.
		quad(vc, pose, px, py - 13, px - 6, py - 7, px, py + 1, px + 6, py - 7, 0xFFFFFFFF);
		quad(vc, pose, px, py - 11, px - 4, py - 7, px, py - 2, px + 4, py - 7, 0xFFE03C31);
		g.flush();
	}

	private static void quad(VertexConsumer vc, Matrix4f pose, float x1, float y1, float x2, float y2, float x3, float y3,
			float x4, float y4, int argb) {
		vc.addVertex(pose, x1, y1, 0).setColor(argb);
		vc.addVertex(pose, x2, y2, 0).setColor(argb);
		vc.addVertex(pose, x3, y3, 0).setColor(argb);
		vc.addVertex(pose, x4, y4, 0).setColor(argb);
	}

	@Override
	public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
		if (button == 0) {
			panX += (float) dragX;
			panY += (float) dragY;
			return true;
		}
		return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
	}

	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
		float newScale = Mth.clamp(scale * (float) Math.pow(1.2, scrollY), MIN_SCALE, MAX_SCALE);
		// Zoom about the cursor: the point under it stays put.
		float ratio = newScale / scale;
		float cx = width / 2f, cy = height / 2f;
		panX = (float) (mouseX - cx - (mouseX - cx - panX) * ratio);
		panY = (float) (mouseY - cy - (mouseY - cy - panY) * ratio);
		scale = newScale;
		return true;
	}

	@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		if (WorldMap.OPEN.matches(keyCode, scanCode)) {
			onClose();
			return true;
		}
		if (keyCode == GLFW.GLFW_KEY_Q || keyCode == GLFW.GLFW_KEY_E) {
			// Turn about the center block, keeping it where it is on screen.
			rotation = Math.floorMod(rotation + (keyCode == GLFW.GLFW_KEY_E ? 1 : -1), 4);
			return true;
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
