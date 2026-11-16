package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Items;
import org.joml.Matrix4f;

/**
 * A compass across the top of the screen while playing (see {@link Settings#compassMode}): the
 * directions ahead scroll past as the player turns, with ticks every 15 degrees and the eight compass
 * points. Waypoints show on it too if {@link Settings#waypointDisplay} says so, and with a recovery
 * compass the last death.
 */
final class CompassHud {
	/** Degrees shown either side of the heading, and pixels per degree. */
	private static final int HALF_SPAN = 90;
	private static final float PIXELS_PER_DEGREE = 1.2f;
	/** The strip's top edge, and where its ticks and labels sit below that. */
	private static final int TOP = 4, TICK_TOP = TOP + 10, LABEL_Y = TOP;
	/** Within this many degrees of straight ahead, the last death's distance shows. */
	private static final float FACING_DEGREES = 5;
	/** Where the strip fades out toward its ends, as a fraction of the half span. */
	private static final float FADE_START = 0.65f;
	private static final String[] POINTS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
	/** The last death's mark: the treasure-map X from the game's own maps, and its size. */
	private static final net.minecraft.resources.ResourceLocation DEATH_X =
			net.minecraft.resources.ResourceLocation.withDefaultNamespace("textures/map/decorations/red_x.png");
	private static final int DEATH_SIZE = 8;
	/** A waypoint's banner on the strip: its pixels one to one. */
	private static final int BANNER_SIZE = 8;

	private CompassHud() {}

	static void render(GuiGraphics g, DeltaTracker delta) {
		Minecraft minecraft = Minecraft.getInstance();
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.options.hideGui || !shown(player)) return;
		Font font = minecraft.font;
		int middle = g.guiWidth() / 2;

		// Minecraft's yaw is 0 facing south; a compass reads 0 facing north, clockwise.
		float heading = Mth.positiveModulo(player.getViewYRot(delta.getGameTimeDeltaPartialTick(true)) + 180, 360);

		Matrix4f pose = g.pose().last().pose();
		VertexConsumer vc = g.bufferSource().getBuffer(RenderType.gui());
		// Ticks: every 15 degrees, taller on the eight compass points.
		int first = Mth.ceil((heading - HALF_SPAN) / 15) * 15;
		for (int degrees = first; degrees <= heading + HALF_SPAN; degrees += 15) {
			float x = middle + (degrees - heading) * PIXELS_PER_DEGREE;
			int alpha = fade(degrees - heading);
			boolean point = Math.floorMod(degrees, 45) == 0;
			int height = point ? 5 : 3;
			rect(vc, pose, x - 0.5f, TICK_TOP, x + 0.5f, TICK_TOP + height, alpha << 24 | 0xFFFFFF);
		}
		// The middle: a small mark pointing down at the heading.
		rect(vc, pose, middle - 0.5f, TICK_TOP - 1, middle + 0.5f, TICK_TOP + 8, 0xFFFFFFFF);
		g.flush();

		// Labels: the eight compass points only; north stands out.
		for (int degrees = Mth.ceil((heading - HALF_SPAN) / 45) * 45; degrees <= heading + HALF_SPAN; degrees += 45) {
			int bearing = Math.floorMod(degrees, 360);
			int alpha = fade(degrees - heading);
			if (alpha < 8) continue;
			String label = POINTS[bearing / 45];
			float x = middle + (degrees - heading) * PIXELS_PER_DEGREE;
			g.drawString(font, label, Math.round(x - font.width(label) / 2f), LABEL_Y, alpha << 24 | (bearing == 0 ? 0xFF5544 : 0xFFFFFF));
		}

		if (Settings.INSTANCE.waypointDisplay.onCompass()) drawWaypoints(g, player, heading, middle, delta);
		if (player.getInventory().contains(stack -> stack.is(Items.RECOVERY_COMPASS))) drawLastDeath(g, player, heading, middle, delta);
	}

	/** Where something at {@code offset} degrees from the heading goes on the strip: there, or just past the nearer end when behind. */
	private static int stripX(float offset, int middle) {
		if (Math.abs(offset) > HALF_SPAN) return Math.round(middle + Math.signum(offset) * (HALF_SPAN * PIXELS_PER_DEGREE + 6));
		return Math.round(middle + offset * PIXELS_PER_DEGREE);
	}

	/**
	 * Each shown waypoint (with {@link Settings.WaypointDisplay#onCompass}) at its direction on the
	 * strip, as its map marker: the banner in its color, or the red X for a death. Behind ones wait
	 * at the nearer end, the way to turn. The one most nearly faced shows its name and distance.
	 */
	private static void drawWaypoints(GuiGraphics g, LocalPlayer player, float heading, int middle, DeltaTracker delta) {
		if (Waypoints.INSTANCE.all().isEmpty()) return;
		float partial = delta.getGameTimeDeltaPartialTick(true);
		double px = Mth.lerp(partial, player.xo, player.getX()), pz = Mth.lerp(partial, player.zo, player.getZ());
		int y = TICK_TOP + 10;
		// With waypoints in the world too, the strip shows only the far ones; the near ones float in the world instead.
		boolean alsoInWorld = Settings.INSTANCE.waypointDisplay.inWorld();
		var eye = player.getEyePosition(partial);
		Waypoints.Waypoint faced = null;
		float facedOffset = FACING_DEGREES;
		int facedX = 0;
		double facedDistance = 0;
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.hidden) continue;
			double dx = waypoint.x + 0.5 - px, dz = waypoint.z + 0.5 - pz;
			double distance = Math.sqrt(dx * dx + dz * dz);
			if (distance < 1) continue; // standing on it: no direction to show
			if (alsoInWorld && eye.distanceTo(new net.minecraft.world.phys.Vec3(waypoint.x + 0.5, waypoint.y + WaypointLabels.LIFT, waypoint.z + 0.5))
					<= WaypointLabels.COMPASS_HANDOFF) {
				continue; // measured as the world measures it, so it's in exactly one of the two
			}
			float offset = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(dx, -dz)) - heading);
			int x = stripX(offset, middle);
			net.minecraft.resources.ResourceLocation icon = waypoint.iconTexture();
			if (waypoint.death) {
				int s = WorldMapScreen.DEATH_PIXELS;
				g.blit(WorldMapScreen.DEATH_MARKER, x - s / 2, y - s / 2, s, s, 0, 0, s, s, s, s);
			} else if (icon != null) {
				// The adding mod's own marker, as big as the banner.
				g.blit(icon, x - BANNER_SIZE / 2, y - BANNER_SIZE / 2, BANNER_SIZE, BANNER_SIZE, 0, 0, 1, 1, 1, 1);
			} else {
				// As on the map: the banner, its cloth the waypoint's color.
				int rgb = WorldMapScreen.markerColor(waypoint.color);
				float cloth = BannerMarker.CLOTH;
				g.setColor((rgb >> 16 & 0xFF) / 255f / cloth, (rgb >> 8 & 0xFF) / 255f / cloth, (rgb & 0xFF) / 255f / cloth, 1);
				g.blit(BannerMarker.texture(), x - BANNER_SIZE / 2, y - BANNER_SIZE / 2, BANNER_SIZE, BANNER_SIZE, 0, 0, 8, 8, 8, 8);
				g.setColor(1, 1, 1, 1);
			}
			if (Math.abs(offset) < facedOffset) {
				faced = waypoint;
				facedOffset = Math.abs(offset);
				facedX = x;
				facedDistance = distance;
			}
		}
		if (faced != null) {
			Font font = Minecraft.getInstance().font;
			String label = faced.name + " · " + (int) facedDistance + "m";
			g.drawString(font, label, facedX - font.width(label) / 2, y + BANNER_SIZE / 2 + 2, 0xFF000000 | faced.color);
		}
	}

	/**
	 * Whether the strip shows, by {@link Settings#compassMode}: never, always, or only while the
	 * player carries a compass or a recovery compass, as a vanilla compass needs holding to be read.
	 */
	static boolean shown(LocalPlayer player) {
		return switch (Settings.INSTANCE.compassMode) {
			case OFF -> false;
			case ALWAYS -> true;
			case WITH_COMPASS -> player.getInventory().contains(stack -> stack.is(Items.COMPASS) || stack.is(Items.RECOVERY_COMPASS));
		};
	}

	/**
	 * With a recovery compass: where the player last died (in this dimension), as the treasure-map X
	 * on the strip, waiting at the nearer end when behind; faced, its distance below it. The
	 * recovery compass points there in vanilla too.
	 */
	private static void drawLastDeath(GuiGraphics g, LocalPlayer player, float heading, int middle, DeltaTracker delta) {
		var death = player.getLastDeathLocation();
		if (death.isEmpty() || !death.get().dimension().equals(player.level().dimension())) return;
		float partial = delta.getGameTimeDeltaPartialTick(true);
		double dx = death.get().pos().getX() + 0.5 - Mth.lerp(partial, player.xo, player.getX());
		double dz = death.get().pos().getZ() + 0.5 - Mth.lerp(partial, player.zo, player.getZ());
		double distance = Math.sqrt(dx * dx + dz * dz);
		if (distance < 1) return;
		float offset = Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(dx, -dz)) - heading);
		boolean behind = Math.abs(offset) > HALF_SPAN;
		float edge = HALF_SPAN * PIXELS_PER_DEGREE;
		int x = Math.round(behind ? middle + Math.signum(offset) * (edge + 6) : middle + offset * PIXELS_PER_DEGREE);
		int y = TICK_TOP + 10;
		g.blit(DEATH_X, x - DEATH_SIZE / 2, y - DEATH_SIZE / 2, DEATH_SIZE, DEATH_SIZE, 0, 0, 8, 8, 8, 8);
		if (!behind && Math.abs(offset) < FACING_DEGREES) {
			String label = (int) distance + "m";
			Font font = Minecraft.getInstance().font;
			g.drawString(font, label, x - font.width(label) / 2, y + DEATH_SIZE / 2 + 2, 0xFFFF5544);
		}
	}

	/** Fully visible near the middle, fading to nothing at the strip's ends. */
	private static int fade(float offsetDegrees) {
		float t = Math.abs(offsetDegrees) / HALF_SPAN;
		float a = t <= FADE_START ? 1 : Mth.clamp(1 - (t - FADE_START) / (1 - FADE_START), 0, 1);
		return (int) (a * 255);
	}

	private static void rect(VertexConsumer vc, Matrix4f pose, float x0, float y0, float x1, float y1, int argb) {
		vc.addVertex(pose, x0, y0, 0).setColor(argb);
		vc.addVertex(pose, x0, y1, 0).setColor(argb);
		vc.addVertex(pose, x1, y1, 0).setColor(argb);
		vc.addVertex(pose, x1, y0, 0).setColor(argb);
	}

}
