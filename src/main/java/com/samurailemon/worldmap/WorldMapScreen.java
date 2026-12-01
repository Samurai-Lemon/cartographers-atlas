package com.samurailemon.worldmap;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;

import java.util.ArrayList;
import java.util.List;

/**
 * The full-screen map: the explored world as simplified textured blocks, seen through an orthographic
 * camera tilted 30° down and turned 45°, so a block's top is a 2:1 diamond (the default); or straight
 * down with north up, as other map mods show it ({@link Settings#topDown}).
 *
 * <p>The camera looks at the player's block position from when the map opened; dragging pans in
 * screen space, scrolling zooms about the cursor. Hovering
 * a block highlights it and shows its name, coordinates and biome. Waypoints show as map banners:
 * click one to teleport there (creative or cheats), right-click one to edit it or the ground to
 * add one; the Open Waypoints key (N) or the button lists them. F3 shows a
 * line of stats.
 */
public class WorldMapScreen extends Screen {
	private static final float PITCH = (float) Math.toRadians(30), TOP_DOWN_PITCH = (float) Math.toRadians(90);
	/** Closest zoom, in GUI pixels per block; the farthest is {@link #minScale}, set by how far detail reaches. */
	private static final float MAX_SCALE = 48f;
	private static final int BACKGROUND = 0xFF15161C;
	private static final int HIGHLIGHT = 0x60FFFFFF;
	/** The player's marker: the arrow from the game's own maps, and its size on screen. */
	private static final net.minecraft.resources.ResourceLocation PLAYER_ARROW =
			net.minecraft.resources.ResourceLocation.withDefaultNamespace("textures/map/decorations/player.png");
	private static final int PLAYER_SIZE = 16;
	/** The map's buttons: height, space either side of their words, and distance from the screen's edge. */
	private static final int BUTTON_HEIGHT = 16, BUTTON_PADDING = 8, BUTTON_MARGIN = 6;
	/** The settings button's gear: the mod's own sprite, drawn in the style of the game's button icons. */
	private static final net.minecraft.resources.ResourceLocation SETTINGS_ICON =
			net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("cartographers_atlas", "settings");
	private static final int SETTINGS_ICON_SIZE = 11;
	/** Other players: their skin's face, at twice its pixels, as big as this player's arrow. */
	private static final int OTHER_PLAYER_SIZE = 16;

	/**
	 * Waypoint markers: the game's own white banner map marker tinted with the waypoint's color, its
	 * frame a darker shade of it ({@link BannerMarker}); and for deaths the mod's own small red X,
	 * outlined in a darker red to match. A waypoint another mod added may have its own marker instead
	 * of the banner ({@link Waypoints.Waypoint#icon}), drawn as big and standing as the banner does. Drawn at twice their pixels, three times when hovered.
	 */
	private static final int MARKER_SCALE = 2, MARKER_SCALE_HOVERED = 3, BANNER_PIXELS = 8;
	static final net.minecraft.resources.ResourceLocation DEATH_MARKER =
			net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("cartographers_atlas", "textures/map/death_marker.png");
	static final int DEATH_PIXELS = 7;
	private static final int MARKER_SIZE = BANNER_PIXELS * MARKER_SCALE;
	/** A marker's color is lifted until its brightest channel is at least this, so black cloth stands apart from the outline. */
	private static final int MARKER_MIN_BRIGHTNESS = 0x48;
	/**
	 * Paths between waypoints: dashes of {@link #PATH_DASH} pixels every {@link #PATH_PERIOD}, made of
	 * {@link #PATH_DOT}-pixel parchment squares {@link #PATH_STEP} apart, edged a pixel all round in ink.
	 */
	private static final int PATH_DOT = 2, PATH_STEP = 1, PATH_DASH = 6, PATH_PERIOD = 10;
	private static final int PATH_INK = 0xFF3A2A18, PATH_PAPER = 0xFFEFE2C0;
	/**
	 * How paths wind ({@link #pathPoints}): a bow of up to this share of their length, a sway of this
	 * share, and wiggles of up to {@link #PATH_WIGGLE} blocks about every {@link #PATH_WIGGLE_BLOCKS};
	 * worked out every {@link #PATH_SAMPLE_BLOCKS} blocks.
	 */
	private static final float PATH_BOW = 0.12f, PATH_SWAY = 0.05f, PATH_WIGGLE = 3, PATH_WIGGLE_BLOCKS = 40, PATH_SAMPLE_BLOCKS = 3;
	/** How near the cursor must be to a marker's middle to pick it. */
	private static final float MARKER_PICK = 9;
	/** Chunks of full detail kept past the screen's edge, so panning finds them ready. */
	private static final int DETAIL_MARGIN = 4;
	/** Most blocks a hover ray steps through before giving up. */
	private static final int MAX_PICK_STEPS = 4096;

	private boolean opened;
	private int centerX, centerY, centerZ;
	/** GUI pixels per block. */
	private float scale = 4f;
	/**
	 * The zoom the map was last left at, kept between openings (but not across levels),
	 * so it opens as you left it rather than back at the default.
	 */
	private static float rememberedScale = 4f;
	@Nullable private static net.minecraft.client.multiplayer.ClientLevel rememberedLevel;
	private float panX, panY;
	/** The view this frame was drawn with, for picking with the mouse. */
	private Matrix4f lastView = new Matrix4f();
	/** Whether the map was last drawn top-down, to notice the view being switched in the settings. */
	private boolean drawnTopDown = Settings.INSTANCE.topDown;
	@Nullable private Waypoints.Waypoint hoveredWaypoint;
	/** The waypoint a left click started on, and where: released on it without dragging, it teleports there. */
	@Nullable private Waypoints.Waypoint pressedWaypoint;
	private double pressX, pressY;
	/** Whether the stats line (F3) is showing, and the draw calls counted for it this frame. */
	private boolean stats;
	private int drawCalls;
	/** The remembered world, for finding the block under the cursor. */
	@Nullable private MapView hoverView;

	private record Hit(BlockPos pos, BlockState state) {}

	public WorldMapScreen() {
		super(Component.translatable("cartographers_atlas.screen.title"));
	}

	@Override
	protected void init() {
		// init() also runs on resize and on coming back from the waypoint screens; set the view up once.
		if (!opened && minecraft.level != null && minecraft.player != null) {
			opened = true;
			LocalPlayer player = minecraft.player;
			centerX = player.getBlockX();
			centerY = player.getBlockY();
			centerZ = player.getBlockZ();
			hoverView = new MapView(MapStore.INSTANCE::get, minecraft.level);
			if (rememberedLevel == minecraft.level) scale = rememberedScale;
			// Unfolding the map: the sound of a page turning, as a book makes.
			minecraft.getSoundManager().play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
					net.minecraft.sounds.SoundEvents.BOOK_PAGE_TURN, 1));
			// Never farther out than detail reaches (the window may have grown since).
			scale = Math.max(scale, Math.min(minScale(), MAX_SCALE));
		}
		// Small buttons, just wide enough for their words: Waypoints at the top right, Settings at the bottom right.
		Component waypoints = Component.translatable("cartographers_atlas.waypoints.button");
		int waypointsWidth = font.width(waypoints) + 2 * BUTTON_PADDING;
		addRenderableWidget(Button.builder(waypoints, b -> openWaypoints())
				.bounds(width - waypointsWidth - BUTTON_MARGIN, BUTTON_MARGIN, waypointsWidth, BUTTON_HEIGHT).build());
		// Settings: a square vanilla button with just a gear on it (named in its tooltip and for the narrator).
		Component settings = Component.translatable("cartographers_atlas.settings.button");
		net.minecraft.client.gui.components.SpriteIconButton gear = net.minecraft.client.gui.components.SpriteIconButton
				.builder(settings, b -> minecraft.setScreen(new SettingsScreen(this)), true)
				.sprite(SETTINGS_ICON, SETTINGS_ICON_SIZE, SETTINGS_ICON_SIZE)
				.size(BUTTON_HEIGHT, BUTTON_HEIGHT)
				.build();
		gear.setPosition(width - BUTTON_HEIGHT - BUTTON_MARGIN, height - BUTTON_HEIGHT - BUTTON_MARGIN);
		gear.setTooltip(net.minecraft.client.gui.components.Tooltip.create(settings));
		addRenderableWidget(gear);
	}

	/** The map was closed or covered by a waypoint screen: remember its zoom for next time. */
	@Override
	public void removed() {
		rememberedScale = scale;
		rememberedLevel = minecraft.level;
	}

	/**
	 * After the view was switched in the settings: keeps the ground that was in the middle of the
	 * screen there, and the zoom within reach of detail, which differs between the views.
	 */
	private void followViewSetting() {
		boolean topDown = Settings.INSTANCE.topDown;
		if (topDown == drawnTopDown) return;
		Vector3f ground = groundAtCenter(viewMatrix(drawnTopDown));
		drawnTopDown = topDown;
		if (ground != null) centerOn(ground.x + centerX, ground.y + centerY, ground.z + centerZ);
		scale = Math.max(scale, Math.min(minScale(), MAX_SCALE));
	}

	private void openWaypoints() {
		minecraft.setScreen(new WaypointListScreen(this));
	}

	/** Pans the view so that world position (x, y, z) is in the middle of the screen. */
	void centerOn(double x, double y, double z) {
		panX = 0;
		panY = 0;
		Vector3f at = viewMatrix().transformPosition(new Vector3f((float) (x - centerX), (float) (y - centerY), (float) (z - centerZ)));
		panX = width / 2f - at.x;
		panY = height / 2f - at.y;
	}

	@Override
	public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		// Opaque, and no blur: the map covers the whole screen. The map itself is the background, so
		// the buttons draw on top of it.
		g.fill(0, 0, width, height, BACKGROUND);
		// Everything is kept ready in the background; this just keeps it moving while the map is up.
		MapCache.INSTANCE.work(MapCache.FRAME_BUDGET_NANOS, true);
		followViewSetting();
		lastView = viewMatrix();
		followView(lastView);
		g.flush();
		drawCalls = drawTerrain(lastView, width, height, centerX, centerY, centerZ);
	}

	@Override
	public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		super.render(g, mouseX, mouseY, partialTick); // the map (as background), then the buttons
		Matrix4f view = lastView;
		boolean dragging = minecraft.mouseHandler.isLeftPressed();
		hoveredWaypoint = dragging ? null : waypointAt(view, mouseX, mouseY);
		Hit hit = dragging || hoveredWaypoint != null ? null : pick(view, mouseX, mouseY);
		if (hit != null) drawHighlight(g, view, hit.pos());
		drawWaypoints(g, view);
		// Screens get the frame time, not the partial tick, as partialTick; ask the timer instead.
		float tickDelta = minecraft.getTimer().getGameTimeDeltaPartialTick(true);
		net.minecraft.client.player.AbstractClientPlayer hoveredPlayer = drawOtherPlayers(g, view, tickDelta, dragging || hoveredWaypoint != null ? -1 : mouseX, mouseY);
		if (hoveredPlayer != null) hit = null;
		drawPlayer(g, view, tickDelta);

		// The title, and on a cave layer (the Nether) its heights: in the same F3-style strip as the position.
		int layer = MapStore.INSTANCE.layer();
		labelCentered(g, title, 10);
		if (layer != CaveCapture.SURFACE) {
			labelCentered(g, Component.translatable("cartographers_atlas.layer.slice", layer * CaveCapture.LAYER_HEIGHT,
					layer * CaveCapture.LAYER_HEIGHT + CaveCapture.LAYER_HEIGHT - 1), 22);
		}
		// The player's position, bottom left (not with Reduced Debug Info, as F3 hides it then).
		boolean showPosition = minecraft.player != null && !coordinatesHidden();
		if (showPosition) {
			BlockPos at = minecraft.player.blockPosition();
			label(g, Component.translatable("cartographers_atlas.position", at.getX(), at.getY(), at.getZ()), 6, height - 14);
		}
		if (stats) drawStats(g, showPosition ? height - 26 : height - 14);
		if (hoveredWaypoint != null) g.renderComponentTooltip(font, describe(hoveredWaypoint), mouseX, mouseY);
		else if (hoveredPlayer != null) g.renderComponentTooltip(font, describe(hoveredPlayer), mouseX, mouseY);
		else if (hit != null && Settings.INSTANCE.blockInfo) g.renderComponentTooltip(font, describe(hit), mouseX, mouseY);
	}

	/**
	 * The map alone, as the backdrop of a menu opened over it: the land, the waypoint markers and the
	 * player, with no hover highlight, tooltip, title or buttons. Leaves the depth buffer cleared,
	 * so the menu draws on top whatever depth its pieces use.
	 */
	void renderBackdrop(GuiGraphics g, float partialTick) {
		renderBackground(g, -1, -1, partialTick);
		hoveredWaypoint = null;
		drawWaypoints(g, lastView);
		drawPlayer(g, lastView, minecraft.getTimer().getGameTimeDeltaPartialTick(true));
		g.flush();
		clearDepth();
	}

	/** Clears the depth buffer, so whatever's drawn next lands on top of everything before it. */
	static void clearDepth() {
		RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
	}

	/** Where a waypoint sits on screen: the middle of its block, at its height. */
	private Vector3f screenPos(Matrix4f view, Waypoints.Waypoint waypoint) {
		return view.transformPosition(new Vector3f(waypoint.x + 0.5f - centerX, waypoint.y - centerY, waypoint.z + 0.5f - centerZ));
	}

	/** The shown waypoint whose marker is under the cursor, nearest first; null if none. */
	@Nullable
	private Waypoints.Waypoint waypointAt(Matrix4f view, double mouseX, double mouseY) {
		Waypoints.Waypoint best = null;
		double bestDistance = MARKER_PICK * MARKER_PICK;
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.hidden) continue;
			Vector3f at = screenPos(view, waypoint);
			// A banner stands above its point, a death X sits on it; aim at its middle.
			double dx = mouseX - at.x, dy = mouseY - (waypoint.death ? at.y : at.y - MARKER_SIZE / 2f);
			if (dx * dx + dy * dy < bestDistance) {
				best = waypoint;
				bestDistance = dx * dx + dy * dy;
			}
		}
		return best;
	}

	/**
	 * Each shown waypoint as a map marker on its spot: a banner in its color with the pole's foot on
	 * the spot, or for a death the red X centered on it. Names show only in the tooltip when
	 * hovered. The hovered marker is drawn last, on top.
	 */
	private void drawWaypoints(GuiGraphics g, Matrix4f view) {
		drawPaths(g, view);
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (!waypoint.hidden && waypoint != hoveredWaypoint) drawMarker(g, view, waypoint, MARKER_SCALE);
		}
		if (hoveredWaypoint != null && !hoveredWaypoint.hidden) drawMarker(g, view, hoveredWaypoint, MARKER_SCALE_HOVERED);
	}

	/**
	 * Each path ({@link Paths}) whose two waypoints are both shown, as a dashed road winding between
	 * their spots ({@link #pathPoints}): parchment dashes edged in dark ink, so they read on any
	 * ground. Under the markers; none with the Paths setting off.
	 */
	private void drawPaths(GuiGraphics g, Matrix4f view) {
		List<Paths.PathLine> paths = Paths.INSTANCE.all();
		if (paths.isEmpty() || !Settings.INSTANCE.paths) return;
		java.util.Map<String, Waypoints.Waypoint> ends = new java.util.HashMap<>();
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.source != null && !waypoint.hidden) ends.put(endKey(waypoint.source, waypoint.x, waypoint.y, waypoint.z), waypoint);
		}
		List<float[]> lines = new ArrayList<>();
		for (Paths.PathLine path : paths) {
			Waypoints.Waypoint from = ends.get(endKey(path.source, path.x1, path.y1, path.z1));
			Waypoints.Waypoint to = ends.get(endKey(path.source, path.x2, path.y2, path.z2));
			if (from == null || to == null) continue;
			float[] world = pathPoints(from, to);
			float[] screen = new float[world.length / 3 * 2];
			Vector3f point = new Vector3f();
			for (int i = 0, j = 0; i < world.length; i += 3, j += 2) {
				view.transformPosition(point.set(world[i] - centerX, world[i + 1] - centerY, world[i + 2] - centerZ));
				screen[j] = point.x;
				screen[j + 1] = point.y;
			}
			lines.add(screen);
		}
		// The ink first, then the parchment over it, so where dashes meet they share one edge.
		for (float[] line : lines) drawDashedLine(g, line, PATH_DOT + 2, PATH_INK);
		for (float[] line : lines) drawDashedLine(g, line, PATH_DOT, PATH_PAPER);
	}

	private static String endKey(String source, int x, int y, int z) {
		return source + ' ' + x + ' ' + y + ' ' + z;
	}

	/**
	 * The road between two waypoints, as world points {x, y, z, x, y, z, ...} from one's spot to the
	 * other's: the straight line pushed sideways by a gentle bow, a slower sway and small wiggles
	 * every few dozen blocks, all fading to nothing at the ends. The same two spots always give the
	 * same road, whichever end it's drawn from, so it keeps its shape as the map moves.
	 */
	private static float[] pathPoints(Waypoints.Waypoint a, Waypoints.Waypoint b) {
		// Always from the same end, so the road doesn't depend on which way it was walked.
		if (a.x > b.x || a.x == b.x && a.z > b.z) {
			Waypoints.Waypoint swap = a;
			a = b;
			b = swap;
		}
		float ax = a.x + 0.5f, az = a.z + 0.5f, dx = b.x - a.x, dz = b.z - a.z, dy = b.y - a.y;
		float length = (float) Math.sqrt(dx * dx + dz * dz);
		int count = Mth.clamp(Math.round(length / PATH_SAMPLE_BLOCKS), 8, 256);
		float[] points = new float[(count + 1) * 3];
		if (length < 1) {
			for (int i = 0; i <= count; i++) {
				points[i * 3] = ax;
				points[i * 3 + 1] = a.y + dy * i / count;
				points[i * 3 + 2] = az;
			}
			return points;
		}
		// Sideways, to the left of the way from a to b.
		float sideX = -dz / length, sideZ = dx / length;
		net.minecraft.util.RandomSource random = net.minecraft.util.RandomSource.create(
				((long) a.x * 31 + a.z) * 1_000_003L ^ ((long) b.x * 31 + b.z) * 998_244_353L);
		float bow = (random.nextFloat() * 2 - 1) * PATH_BOW;
		float swayTurns = 1 + random.nextFloat() * 1.5f, swayPhase = random.nextFloat() * Mth.TWO_PI;
		float wiggleTurns = Math.max(1, length / PATH_WIGGLE_BLOCKS), wigglePhase = random.nextFloat() * Mth.TWO_PI;
		for (int i = 0; i <= count; i++) {
			float t = (float) i / count;
			float fade = Mth.sin(t * Mth.PI);
			float sideways = fade * (length * (bow + PATH_SWAY * Mth.sin(t * swayTurns * Mth.TWO_PI + swayPhase))
					+ Math.min(PATH_WIGGLE, length * 0.05f) * Mth.sin(t * wiggleTurns * Mth.TWO_PI + wigglePhase));
			points[i * 3] = ax + dx * t + sideX * sideways;
			points[i * 3 + 1] = a.y + dy * t;
			points[i * 3 + 2] = az + dz * t + sideZ * sideways;
		}
		return points;
	}

	/** Dashes along a screen line {x, y, x, y, ...}, counted from its start so they run on unbroken round its bends. */
	private void drawDashedLine(GuiGraphics g, float[] line, int size, int argb) {
		float travelled = 0;
		for (int i = 0; i + 3 < line.length; i += 2) {
			float dx = line[i + 2] - line[i], dy = line[i + 3] - line[i + 1];
			drawDashes(g, line[i], line[i + 1], dx, dy, travelled, size, argb);
			travelled += (float) Math.sqrt(dx * dx + dy * dy);
		}
	}

	/**
	 * Squares of {@code size} along the segment from (x1, y1) by (dx, dy), in dashes of
	 * {@link #PATH_DASH} pixels every {@link #PATH_PERIOD}, counted from {@code travelled} pixels
	 * along the line. Only the part on screen is drawn.
	 */
	private void drawDashes(GuiGraphics g, float x1, float y1, float dx, float dy, float travelled, int size, int argb) {
		float length = (float) Math.sqrt(dx * dx + dy * dy);
		if (length < 0.01f) return;
		// Liang–Barsky: the stretch of the segment, as fractions of it, inside the screen (plus a margin).
		float margin = size, t0 = 0, t1 = 1;
		float[] p = {-dx, dx, -dy, dy};
		float[] q = {x1 + margin, width + margin - x1, y1 + margin, height + margin - y1};
		for (int i = 0; i < 4; i++) {
			if (p[i] == 0) {
				if (q[i] < 0) return;
			} else {
				float t = q[i] / p[i];
				if (p[i] < 0) t0 = Math.max(t0, t);
				else t1 = Math.min(t1, t);
			}
		}
		if (t0 >= t1) return;
		float ux = dx / length, uy = dy / length;
		int half = size / 2;
		// Steps on whole pixels of the line as a whole, so neighbouring segments don't double up.
		for (float along = (float) Math.ceil(travelled + t0 * length); along < travelled + t1 * length; along += PATH_STEP) {
			if (along % PATH_PERIOD >= PATH_DASH) continue;
			float d = along - travelled;
			int x = Math.round(x1 + ux * d), y = Math.round(y1 + uy * d);
			g.fill(x - half, y - half, x - half + size, y - half + size, argb);
		}
	}

	private void drawMarker(GuiGraphics g, Matrix4f view, Waypoints.Waypoint waypoint, int scale) {
		Vector3f at = screenPos(view, waypoint);
		g.pose().pushPose();
		g.pose().translate(Math.round(at.x), Math.round(at.y), 0);
		net.minecraft.resources.ResourceLocation icon = waypoint.iconTexture();
		if (waypoint.death) {
			// The X, centered on the spot.
			int size = DEATH_PIXELS * scale;
			g.blit(DEATH_MARKER, -size / 2, -size / 2, size, size, 0, 0, DEATH_PIXELS, DEATH_PIXELS, DEATH_PIXELS, DEATH_PIXELS);
		} else if (icon != null) {
			// The adding mod's own marker, standing on the spot as the banner would.
			int size = BANNER_PIXELS * scale;
			g.blit(icon, -size / 2, -size, size, size, 0, 0, 1, 1, 1, 1);
		} else {
			int size = BANNER_PIXELS * scale;
			int rgb = markerColor(waypoint.color);
			// Divided by the cloth's grey, so the cloth comes out the waypoint's color exactly.
			float cloth = BannerMarker.CLOTH;
			g.setColor((rgb >> 16 & 0xFF) / 255f / cloth, (rgb >> 8 & 0xFF) / 255f / cloth, (rgb & 0xFF) / 255f / cloth, 1);
			g.blit(BannerMarker.texture(), -size / 2, -size, size, size, 0, 0, 8, 8, 8, 8);
			g.setColor(1, 1, 1, 1);
		}
		g.pose().popPose();
	}

	/** A waypoint's color for its banner: very dark colors lifted, so the cloth doesn't vanish into the black outline. */
	static int markerColor(int rgb) {
		int r = rgb >> 16 & 0xFF, gr = rgb >> 8 & 0xFF, b = rgb & 0xFF;
		int lift = MARKER_MIN_BRIGHTNESS - Math.max(r, Math.max(gr, b));
		if (lift <= 0) return rgb & 0xFFFFFF;
		return (r + lift) << 16 | (gr + lift) << 8 | (b + lift);
	}

	private List<Component> describe(Waypoints.Waypoint waypoint) {
		List<Component> lines = new ArrayList<>();
		lines.add(Component.literal(waypoint.name).withColor(waypoint.color));
		if (!coordinatesHidden()) lines.add(Component.literal(waypoint.x + ", " + waypoint.y + ", " + waypoint.z).withStyle(ChatFormatting.GRAY));
		if (minecraft.player != null) {
			int distance = (int) Math.sqrt(minecraft.player.distanceToSqr(waypoint.x + 0.5, waypoint.y, waypoint.z + 0.5));
			lines.add(Component.translatable("cartographers_atlas.waypoint.distance", distance).withStyle(ChatFormatting.GRAY));
		}
		if (WaypointTeleport.allowed(minecraft)) {
			lines.add(Component.translatable("cartographers_atlas.waypoint.hint.teleport").withStyle(ChatFormatting.DARK_GRAY));
		}
		lines.add(Component.translatable("cartographers_atlas.waypoint.hint").withStyle(ChatFormatting.DARK_GRAY));
		return lines;
	}

	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		if (super.mouseClicked(mouseX, mouseY, button)) return true;
		if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
			// Maybe a click on a waypoint (to teleport), maybe the start of a drag: told apart on release.
			pressedWaypoint = WaypointTeleport.allowed(minecraft) ? waypointAt(lastView, mouseX, mouseY) : null;
			pressX = mouseX;
			pressY = mouseY;
			return false;
		}
		if (button != GLFW.GLFW_MOUSE_BUTTON_RIGHT) return false;
		// Right-click: edit the waypoint under the cursor, or drop a new one on the block there.
		Waypoints.Waypoint waypoint = waypointAt(lastView, mouseX, mouseY);
		if (waypoint != null) {
			minecraft.setScreen(WaypointEditScreen.edit(this, waypoint));
			return true;
		}
		Hit hit = pick(lastView, mouseX, mouseY);
		if (hit != null && Waypoints.INSTANCE.attached()) {
			minecraft.setScreen(WaypointEditScreen.create(this, hit.pos().getX(), hit.pos().getY() + 1, hit.pos().getZ()));
			return true;
		}
		return false;
	}

	/**
	 * Keeps everything on screen in full detail: works out the ground at the middle of the screen
	 * and how far the screen reaches at this zoom, and has the cache follow.
	 */
	private void followView(Matrix4f view) {
		if (minecraft.level == null) return;
		Vector3f ground = groundAtCenter(view);
		if (ground == null) return;
		int x = Mth.floor(ground.x) + centerX, z = Mth.floor(ground.z) + centerZ;
		MapCache.INSTANCE.follow(new ChunkPos(x >> 4, z >> 4), Mth.ceil(reach(scale) / 16) + DETAIL_MARGIN);
	}

	/** Where the line through the middle of the screen meets the parchment's level, relative to the center block. */
	@Nullable
	private Vector3f groundAtCenter(Matrix4f view) {
		Matrix4f inverse = new Matrix4f(view).invert();
		Vector3f origin = inverse.transformPosition(new Vector3f(width / 2f, height / 2f, 0));
		Vector3f dir = inverse.transformDirection(new Vector3f(0, 0, -1));
		if (dir.y >= 0) return null;
		float t = (MapStore.INSTANCE.paperY() - centerY - origin.y) / dir.y;
		return origin.add(dir.mul(t));
	}

	/**
	 * How far the screen reaches from its middle, in blocks, at a zoom: its half-diagonal; in 3D with
	 * the ground foreshortened to half height by the tilt.
	 */
	private float reach(float scale) {
		float h = Settings.INSTANCE.topDown ? height : 2f * height;
		return (float) Math.sqrt(width * width + h * h) / 2 / scale;
	}

	/**
	 * The farthest zoom: where the whole screen is still within {@link MapCache#MAX_RADIUS} of its
	 * middle, so everything on screen is always in full detail.
	 */
	private float minScale() {
		return reach(1) / ((MapCache.MAX_RADIUS - DETAIL_MARGIN) * 16f);
	}

	/**
	 * The first solid block shown on the map along the line of sight under the cursor (see
	 * {@link #hoverable}), or null if the line meets the parchment first. The view is orthographic, so that line runs parallel to the
	 * view direction; it's walked block by block from the top of the world down.
	 */
	@Nullable
	private Hit pick(Matrix4f view, double mouseX, double mouseY) {
		if (hoverView == null || minecraft.level == null) return null;
		Matrix4f inverse = new Matrix4f(view).invert();
		Vector3f origin = inverse.transformPosition(new Vector3f((float) mouseX, (float) mouseY, 0));
		Vector3f dir = inverse.transformDirection(new Vector3f(0, 0, -1)).normalize();
		if (dir.y >= 0) return null;

		// Start where the line enters the top of the world.
		double top = minecraft.level.getMaxBuildHeight() - 1e-3;
		double t = (top - (origin.y + centerY)) / dir.y;
		double x = origin.x + centerX + dir.x * t, y = top, z = origin.z + centerZ + dir.z * t;

		// Step through the blocks the line crosses (Amanatides & Woo).
		int ix = Mth.floor(x), iy = Mth.floor(y), iz = Mth.floor(z);
		int sx = dir.x > 0 ? 1 : -1, sy = -1, sz = dir.z > 0 ? 1 : -1;
		double dx = Math.abs(dir.x), dy = Math.abs(dir.y), dz = Math.abs(dir.z);
		double nextX = dx == 0 ? Double.MAX_VALUE : (sx > 0 ? ix + 1 - x : x - ix) / dx;
		double nextY = (y - iy) / dy;
		double nextZ = dz == 0 ? Double.MAX_VALUE : (sz > 0 ? iz + 1 - z : z - iz) / dz;
		double stepX = dx == 0 ? Double.MAX_VALUE : 1 / dx, stepY = 1 / dy, stepZ = dz == 0 ? Double.MAX_VALUE : 1 / dz;

		int bottom = minecraft.level.getMinBuildHeight();
		int paperY = MapStore.INSTANCE.paperY();
		hoverView.invalidate();
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int i = 0; i < MAX_PICK_STEPS && iy >= bottom; i++) {
			// Parchment covers columns not shown (torn or unexplored): nothing to hit there above the
			// sheet, and the sheet itself stops the line.
			boolean covered = !hoverView.shown(ix, iz);
			if (covered && iy < paperY) return null;
			BlockState state = covered ? null : hoverView.getBlockState(pos.set(ix, iy, iz));
			if (state != null && hoverable(state, pos)) return new Hit(pos.immutable(), state);
			if (nextX < nextY && nextX < nextZ) {
				ix += sx;
				nextX += stepX;
			} else if (nextY < nextZ) {
				iy += sy;
				nextY += stepY;
			} else {
				iz += sz;
				nextZ += stepZ;
			}
		}
		return null;
	}

	/**
	 * Whether hovering stops at a block: solid ones (anything with a collision shape) and water,
	 * not air or what's walked through, like grass, flowers, saplings and torches.
	 */
	private boolean hoverable(BlockState state, BlockPos pos) {
		if (state.isAir()) return false;
		if (!state.getFluidState().isEmpty()) return true;
		return hoverView != null && !state.getCollisionShape(hoverView, pos).isEmpty();
	}

	/** A translucent sheet over the top of the hovered block. */
	private void drawHighlight(GuiGraphics g, Matrix4f view, BlockPos pos) {
		float x0 = pos.getX() - centerX, y = pos.getY() + 1 - centerY, z0 = pos.getZ() - centerZ;
		Vector3f a = view.transformPosition(new Vector3f(x0, y, z0));
		Vector3f b = view.transformPosition(new Vector3f(x0, y, z0 + 1));
		Vector3f c = view.transformPosition(new Vector3f(x0 + 1, y, z0 + 1));
		Vector3f d = view.transformPosition(new Vector3f(x0 + 1, y, z0));
		Matrix4f pose = g.pose().last().pose();
		VertexConsumer vc = g.bufferSource().getBuffer(RenderType.gui());
		// Both windings: which one faces the screen depends on the view.
		quad(vc, pose, a.x, a.y, b.x, b.y, c.x, c.y, d.x, d.y, HIGHLIGHT);
		quad(vc, pose, a.x, a.y, d.x, d.y, c.x, c.y, b.x, b.y, HIGHLIGHT);
		g.flush();
	}

	/**
	 * Whether coordinates are kept out of sight: with the Reduced Debug Info game rule (or the
	 * accessibility option), as F3 hides them, so the map can't be used to get around it.
	 */
	static boolean coordinatesHidden() {
		LocalPlayer player = Minecraft.getInstance().player;
		return player != null && player.isReducedDebugInfo();
	}

	private List<Component> describe(Hit hit) {
		List<Component> lines = new ArrayList<>();
		lines.add(hit.state().getBlock().getName());
		BlockPos pos = hit.pos();
		if (!coordinatesHidden()) lines.add(Component.literal(pos.getX() + ", " + pos.getY() + ", " + pos.getZ()).withStyle(ChatFormatting.GRAY));
		ResourceKey<Biome> biome = hoverView == null ? null : hoverView.biomeKey(pos.getX(), pos.getZ());
		if (biome != null) {
			lines.add(Component.translatable(Util.makeDescriptionId("biome", biome.location())).withStyle(ChatFormatting.GRAY));
		}
		return lines;
	}

	/** One line of numbers for tuning: frame rate, draw calls, and what the map holds. */
	private void drawStats(GuiGraphics g, int y) {
		MapCache cache = MapCache.INSTANCE;
		String line = String.format(java.util.Locale.ROOT,
				"%d fps · %d draws · %d detailed (%.0f MB) · %d low-detail regions · %d pending · %d remembered",
				minecraft.getFps(), drawCalls, cache.meshes().size(), cache.meshBytes() / 1048576.0, cache.overview().regions(),
				cache.pending(), MapStore.INSTANCE.size());
		label(g, Component.literal(line), 6, y);
	}

	/** Text as F3 draws its lines: light, on a translucent grey strip, so it reads over any land. */
	private void label(GuiGraphics g, Component text, int x, int y) {
		g.fill(x - 2, y - 1, x + font.width(text) + 2, y + font.lineHeight - 1, 0x90505050);
		g.drawString(font, text, x, y, 0xFFE0E0E0, false);
	}

	/** A line of text centered across the screen, in the strip {@link #label} draws. */
	private void labelCentered(GuiGraphics g, Component text, int y) {
		label(g, text, (width - font.width(text)) / 2, y);
	}


	/**
	 * World (relative to the center block) to GUI pixels, with depth growing toward the viewer: tilted
	 * and turned so south-east faces the viewer, or straight down with north up.
	 */
	private Matrix4f viewMatrix() {
		return viewMatrix(Settings.INSTANCE.topDown);
	}

	private Matrix4f viewMatrix(boolean topDown) {
		return new Matrix4f()
				.translate(width / 2f + panX, height / 2f + panY, 0)
				.scale(scale, -scale, scale)
				.rotateX(topDown ? TOP_DOWN_PITCH : PITCH)
				.rotateY(topDown ? 0 : (float) Math.toRadians(-45));
	}

	/**
	 * Draws the land, the parchment and its fog into the bound framebuffer, {@code width} by
	 * {@code height} GUI pixels, through {@code view} (world relative to the center block to
	 * pixels); also used for the {@link HeldMap map in hand}. Returns the draw calls made.
	 */
	static int drawTerrain(Matrix4f view, int width, int height, int centerX, int centerY, int centerZ) {
		// Deep enough for the whole explored world and the parchment around it.
		float depth = view.getScale(new Vector3f()).x * 65536;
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
		// One shader set-up for all the chunks; between them only the model-view matrix changes.
		int drawCalls = 0;
		Batch.begin(shader, projection);
		for (ChunkMesh mesh : MapCache.INSTANCE.meshes()) {
			if (mesh.opaque != null && chunkModel(view, mesh, model, width, height, centerX, centerY, centerZ)) {
				Batch.draw(shader, mesh.opaque, model);
				drawCalls++;
			}
		}
		Batch.end(shader);

		// Low detail stands in only for chunks whose detailed mesh is still being built.
		MapCache.INSTANCE.overview().draw(view, projection, shader, centerX, centerY, centerZ);

		// The parchment over everything unexplored, with its holes torn where land has been mapped.
		MapCache.INSTANCE.paper().draw(view, projection, shader, centerX, centerY, centerZ);
		RenderSystem.setShaderTexture(0, MiniAtlas.texture());

		// Water, ice and stained glass after everything opaque, blended and without hiding what's behind them.
		RenderSystem.enableBlend();
		RenderSystem.defaultBlendFunc();
		RenderSystem.depthMask(false);
		Batch.begin(shader, projection);
		for (ChunkMesh mesh : MapCache.INSTANCE.meshes()) {
			if (mesh.translucent != null && chunkModel(view, mesh, model, width, height, centerX, centerY, centerZ)) {
				Batch.draw(shader, mesh.translucent, model);
				drawCalls++;
			}
		}
		Batch.end(shader);

		// Fog over the paper, after the land so land rising above it hides it.
		MapCache.INSTANCE.paper().drawMist(view, projection, shader, centerX, centerY, centerZ);

		RenderSystem.depthMask(true);
		RenderSystem.disableBlend();
		RenderSystem.enableCull();
		// Let the GUI draw over the terrain regardless of the depths written above.
		RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
		return drawCalls;
	}

	/**
	 * Sets {@code model} to the mesh's model-view matrix; false if the chunk is entirely off screen.
	 */
	private static boolean chunkModel(Matrix4f view, ChunkMesh mesh, Matrix4f model, int width, int height, int centerX, int centerY, int centerZ) {
		// The chunk's box on screen, from its middle and half-sizes: the view is linear, so a few
		// multiplications instead of projecting all eight corners.
		float hx = 8, hy = (mesh.maxY - mesh.minY) / 2f, hz = 8;
		float x = mesh.chunkX * 16 + hx - centerX, y = mesh.minY + hy - centerY, z = mesh.chunkZ * 16 + hz - centerZ;
		float sx = view.m00() * x + view.m10() * y + view.m20() * z + view.m30();
		float sy = view.m01() * x + view.m11() * y + view.m21() * z + view.m31();
		float ex = Math.abs(view.m00()) * hx + Math.abs(view.m10()) * hy + Math.abs(view.m20()) * hz;
		float ey = Math.abs(view.m01()) * hx + Math.abs(view.m11()) * hy + Math.abs(view.m21()) * hz;
		if (sx + ex < 0 || sx - ex > width || sy + ey < 0 || sy - ey > height) return false;
		view.translate(mesh.chunkX * 16 - centerX, -centerY, mesh.chunkZ * 16 - centerZ, model);
		return true;
	}

	/**
	 * Where a player is drawn on the map: on the column they're over, not in the air; when flying or
	 * falling, dropped to the surface below. Under trees or underground the surface is above them, so
	 * their feet are kept.
	 */
	private Vector3f playerOnMap(Matrix4f view, net.minecraft.world.entity.player.Player player, float partialTick) {
		double x = Mth.lerp(partialTick, player.xo, player.getX());
		double y = Mth.lerp(partialTick, player.yo, player.getY());
		double z = Mth.lerp(partialTick, player.zo, player.getZ());
		int surface = minecraft.level.getHeight(Heightmap.Types.MOTION_BLOCKING, Mth.floor(x), Mth.floor(z));
		y = Math.min(y, surface);
		return view.transformPosition(new Vector3f((float) (x - centerX), (float) (y - centerY), (float) (z - centerZ)));
	}

	/**
	 * Every other player the game knows of nearby (as a vanilla map shows the players near it), as
	 * their skin's face, the way the player list shows them. Players hidden from this one (invisible,
	 * or spectating while this one isn't) are left out.
	 *
	 * @return the one under the cursor at ({@code mouseX}, {@code mouseY}), if any; none when mouseX is negative
	 */
	@Nullable
	private net.minecraft.client.player.AbstractClientPlayer drawOtherPlayers(GuiGraphics g, Matrix4f view, float partialTick, int mouseX, int mouseY) {
		LocalPlayer self = minecraft.player;
		if (self == null) return null;
		net.minecraft.client.player.AbstractClientPlayer hovered = null;
		float bestDistance = OTHER_PLAYER_SIZE * OTHER_PLAYER_SIZE / 4f;
		for (net.minecraft.client.player.AbstractClientPlayer other : minecraft.level.players()) {
			if (other == self || other.isInvisibleTo(self) || other.isSpectator() && !self.isSpectator()) continue;
			Vector3f at = playerOnMap(view, other, partialTick);
			int half = OTHER_PLAYER_SIZE / 2;
			net.minecraft.client.gui.components.PlayerFaceRenderer.draw(g, other.getSkin(), Math.round(at.x) - half, Math.round(at.y) - half,
					OTHER_PLAYER_SIZE);
			float dx = mouseX - at.x, dy = mouseY - at.y;
			if (mouseX >= 0 && dx * dx + dy * dy < bestDistance) {
				bestDistance = dx * dx + dy * dy;
				hovered = other;
			}
		}
		return hovered;
	}

	private List<Component> describe(net.minecraft.client.player.AbstractClientPlayer other) {
		List<Component> lines = new ArrayList<>();
		lines.add(other.getDisplayName());
		int distance = (int) Math.sqrt(minecraft.player.distanceToSqr(other));
		lines.add(Component.translatable("cartographers_atlas.waypoint.distance", distance).withStyle(ChatFormatting.GRAY));
		return lines;
	}

	private void drawPlayer(GuiGraphics g, Matrix4f view, float partialTick) {
		LocalPlayer player = minecraft.player;
		if (player == null) return;
		Vector3f at = playerOnMap(view, player, partialTick);

		// Which way the player faces, on screen: their look direction along the ground, through the camera.
		float yaw = (float) Math.toRadians(player.getViewYRot(partialTick));
		Vector3f facing = view.transformDirection(new Vector3f(-Mth.sin(yaw), 0, Mth.cos(yaw)));
		float angle = (float) Math.atan2(facing.y, facing.x) + Mth.HALF_PI; // the texture's arrow points up

		// The arrow from the game's own maps, turned to match.
		g.pose().pushPose();
		g.pose().translate(at.x, at.y, 0);
		g.pose().mulPose(com.mojang.math.Axis.ZP.rotation(angle));
		g.blit(PLAYER_ARROW, -PLAYER_SIZE / 2, -PLAYER_SIZE / 2, PLAYER_SIZE, PLAYER_SIZE, 0, 0, 8, 8, 8, 8);
		g.pose().popPose();
	}


	private static void quad(VertexConsumer vc, Matrix4f pose, float x1, float y1, float x2, float y2, float x3, float y3,
			float x4, float y4, int argb) {
		vc.addVertex(pose, x1, y1, 0).setColor(argb);
		vc.addVertex(pose, x2, y2, 0).setColor(argb);
		vc.addVertex(pose, x3, y3, 0).setColor(argb);
		vc.addVertex(pose, x4, y4, 0).setColor(argb);
	}

	/** How far the mouse may move between press and release for it to count as a click, not a drag. */
	private static final double CLICK_SLOP = 4;

	@Override
	public boolean mouseReleased(double mouseX, double mouseY, int button) {
		Waypoints.Waypoint pressed = pressedWaypoint;
		pressedWaypoint = null;
		if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT && pressed != null && Math.hypot(mouseX - pressX, mouseY - pressY) <= CLICK_SLOP
				&& WaypointTeleport.allowed(minecraft)) {
			// Clicked a waypoint, in creative or with cheats: go there, and close the map to see it.
			WaypointTeleport.teleport(minecraft, pressed);
			onClose();
			return true;
		}
		return super.mouseReleased(mouseX, mouseY, button);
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
		float newScale = Mth.clamp(scale * (float) Math.pow(1.2, scrollY), Math.min(minScale(), MAX_SCALE), MAX_SCALE);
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
		if (WorldMap.WAYPOINTS.matches(keyCode, scanCode)) {
			openWaypoints();
			return true;
		}
		if (keyCode == GLFW.GLFW_KEY_F3) {
			stats = !stats;
			return true;
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
