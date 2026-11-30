package com.samurailemon.worldmap;

import java.util.Map;
import java.util.function.Consumer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ObjectShare;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import org.jetbrains.annotations.Nullable;

/**
 * Lets other mods put waypoints on the atlas without depending on it, through Fabric Loader's
 * object share. Look an entry up with {@code FabricLoader.getInstance().getObjectShare().get(key)};
 * if it's there, it is a {@code Consumer<Map<String, Object>>} that takes:
 * <ul>
 * <li>{@code "source"} (String): the mod adding it, such as {@code "pilgrims_signpost"}. With the
 *     position it identifies the waypoint, so the mod can find it again.
 * <li>{@code "x"}, {@code "y"}, {@code "z"} (Integer): where it is, in the player's current dimension.
 * <li>{@code "name"} (String).
 * <li>{@code "icon"} (String, optional): a texture to draw the waypoint's marker with instead of
 *     the banner, such as {@code "pilgrims_signpost:textures/map/signpost_marker.png"}; any size,
 *     drawn as the banner is (as big, standing on the spot). Ignored if no resource pack has it.
 * <li>{@code "color"} (Integer, optional): the waypoint's color as 0xRRGGBB (its name in tooltips,
 *     its banner). Without it, a new waypoint gets the next of the atlas's colors.
 * </ul>
 * Entries:
 * <ul>
 * <li>{@value #ADD}: adds the waypoint, or renames it if that source already has one there.
 * <li>{@value #RENAME}: renames that source's waypoint there, if there is one. It doesn't add one,
 *     so a waypoint the player deleted stays deleted.
 * <li>{@value #SHOW}: opens the map centred on {@code "x"}, {@code "y"}, {@code "z"} (the other
 *     fields aren't needed). Close any open screen first.
 * <li>{@value #PATH}: draws a dashed path between two of that source's waypoints, at {@code "x"},
 *     {@code "y"}, {@code "z"} and {@code "toX"}, {@code "toY"}, {@code "toZ"} (Integer; no name
 *     needed). It shows while both waypoints are there and shown. Adding one again does nothing.
 * </ul>
 * Safe to call from any thread; the work happens on the client thread. Requests that are missing a
 * field, or that come while no world is loaded, are ignored.
 */
final class WaypointApi {
	static final String ADD = "cartographers_atlas:add_waypoint";
	static final String RENAME = "cartographers_atlas:rename_waypoint";
	static final String SHOW = "cartographers_atlas:show_on_map";
	static final String PATH = "cartographers_atlas:add_path";

	private WaypointApi() {}

	static void register() {
		ObjectShare share = FabricLoader.getInstance().getObjectShare();
		share.put(ADD, (Consumer<Map<String, Object>>) request -> onClientThread(request, true));
		share.put(RENAME, (Consumer<Map<String, Object>>) request -> onClientThread(request, false));
		share.put(SHOW, (Consumer<Map<String, Object>>) WaypointApi::show);
		share.put(PATH, (Consumer<Map<String, Object>>) WaypointApi::path);
	}

	private record Request(String source, int x, int y, int z, String name, @Nullable String icon, @Nullable Integer color) {
		static @Nullable Request of(Map<String, Object> map) {
			if (map.get("source") instanceof String source && map.get("name") instanceof String name
					&& map.get("x") instanceof Integer x && map.get("y") instanceof Integer y && map.get("z") instanceof Integer z) {
				return new Request(source, x, y, z, name, map.get("icon") instanceof String icon ? icon : null,
						map.get("color") instanceof Integer color ? color & 0xFFFFFF : null);
			}
			return null;
		}

		/** The icon, if it names a texture that exists; otherwise null (the banner). */
		@Nullable String validIcon() {
			if (icon == null) return null;
			ResourceLocation texture = ResourceLocation.tryParse(icon);
			return texture != null && Minecraft.getInstance().getResourceManager().getResource(texture).isPresent() ? icon : null;
		}
	}

	private static void show(Map<String, Object> map) {
		if (map.get("x") instanceof Integer x && map.get("y") instanceof Integer y && map.get("z") instanceof Integer z) {
			Minecraft minecraft = Minecraft.getInstance();
			minecraft.execute(() -> {
				if (minecraft.level == null) return;
				WorldMapScreen screen = new WorldMapScreen();
				minecraft.setScreen(screen);
				screen.centerOn(x + 0.5, y, z + 0.5);
			});
		}
	}

	private static void path(Map<String, Object> map) {
		if (map.get("source") instanceof String source
				&& map.get("x") instanceof Integer x && map.get("y") instanceof Integer y && map.get("z") instanceof Integer z
				&& map.get("toX") instanceof Integer toX && map.get("toY") instanceof Integer toY && map.get("toZ") instanceof Integer toZ) {
			if (x.equals(toX) && y.equals(toY) && z.equals(toZ)) return;
			Minecraft.getInstance().execute(() -> {
				if (Paths.INSTANCE.attached()) Paths.INSTANCE.add(new Paths.PathLine(source, x, y, z, toX, toY, toZ));
			});
		}
	}

	private static void onClientThread(Map<String, Object> map, boolean addIfMissing) {
		Request request = Request.of(map);
		if (request != null) {
			Minecraft.getInstance().execute(() -> apply(request, addIfMissing));
		}
	}

	private static void apply(Request request, boolean addIfMissing) {
		if (!Waypoints.INSTANCE.attached()) return;
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (request.source().equals(waypoint.source)
					&& waypoint.x == request.x() && waypoint.y == request.y() && waypoint.z == request.z()) {
				boolean changed = false;
				if (!waypoint.name.equals(request.name())) {
					waypoint.name = request.name();
					changed = true;
				}
				// Waypoints added before the mod sent an icon get it now.
				String icon = request.validIcon();
				if (icon != null && !icon.equals(waypoint.icon)) {
					waypoint.setIcon(icon);
					changed = true;
				}
				if (request.color() != null && waypoint.color != request.color()) {
					waypoint.color = request.color();
					changed = true;
				}
				if (changed) Waypoints.INSTANCE.changed();
				return;
			}
		}
		if (!addIfMissing) return;
		Waypoints.Waypoint waypoint = new Waypoints.Waypoint(request.name(), request.x(), request.y(), request.z(),
				request.color() != null ? request.color() : Waypoints.INSTANCE.nextColor());
		waypoint.source = request.source();
		waypoint.setIcon(request.validIcon());
		Waypoints.INSTANCE.add(waypoint);
		Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1));
	}
}
