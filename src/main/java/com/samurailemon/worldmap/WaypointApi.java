package com.samurailemon.worldmap;

import java.util.Map;
import java.util.function.Consumer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ObjectShare;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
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
 * </ul>
 * Entries:
 * <ul>
 * <li>{@value #ADD}: adds the waypoint, or renames it if that source already has one there.
 * <li>{@value #RENAME}: renames that source's waypoint there, if there is one. It doesn't add one,
 *     so a waypoint the player deleted stays deleted.
 * </ul>
 * Safe to call from any thread; the work happens on the client thread. Requests that are missing a
 * field, or that come while no world is loaded, are ignored.
 */
final class WaypointApi {
	static final String ADD = "cartographers_atlas:add_waypoint";
	static final String RENAME = "cartographers_atlas:rename_waypoint";

	private WaypointApi() {}

	static void register() {
		ObjectShare share = FabricLoader.getInstance().getObjectShare();
		share.put(ADD, (Consumer<Map<String, Object>>) request -> onClientThread(request, true));
		share.put(RENAME, (Consumer<Map<String, Object>>) request -> onClientThread(request, false));
	}

	private record Request(String source, int x, int y, int z, String name) {
		static @Nullable Request of(Map<String, Object> map) {
			if (map.get("source") instanceof String source && map.get("name") instanceof String name
					&& map.get("x") instanceof Integer x && map.get("y") instanceof Integer y && map.get("z") instanceof Integer z) {
				return new Request(source, x, y, z, name);
			}
			return null;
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
				if (!waypoint.name.equals(request.name())) {
					waypoint.name = request.name();
					Waypoints.INSTANCE.changed();
				}
				return;
			}
		}
		if (!addIfMissing) return;
		Waypoints.Waypoint waypoint = new Waypoints.Waypoint(request.name(), request.x(), request.y(), request.z(),
				Waypoints.INSTANCE.nextColor());
		waypoint.source = request.source();
		Waypoints.INSTANCE.add(waypoint);
		Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1));
	}
}
