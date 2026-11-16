package com.samurailemon.worldmap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * The waypoints of the current world and dimension, saved as {@code waypoints.json} beside the
 * map's region files. Every change is written straight away, on {@link MapStore}'s IO thread.
 * Client thread only.
 */
final class Waypoints {
	static final Waypoints INSTANCE = new Waypoints();

	private static final Logger LOG = LogUtils.getLogger();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String FILE = "waypoints.json";
	/** Death waypoints kept; the oldest goes when another is added. */
	private static final int MAX_DEATHS = 3;
	/** Colors new waypoints cycle through: dyes that stand apart (see {@link #dyeColor}). */
	static final int[] COLORS = java.util.stream.Stream.of(net.minecraft.world.item.DyeColor.RED, net.minecraft.world.item.DyeColor.ORANGE,
					net.minecraft.world.item.DyeColor.YELLOW, net.minecraft.world.item.DyeColor.LIME, net.minecraft.world.item.DyeColor.CYAN,
					net.minecraft.world.item.DyeColor.LIGHT_BLUE, net.minecraft.world.item.DyeColor.PURPLE, net.minecraft.world.item.DyeColor.PINK)
			.mapToInt(dye -> dye.getTextureDiffuseColor() & 0xFFFFFF).toArray();
	static final int DEATH_COLOR = 0xB71C1C;

	/** The color a dye gives a waypoint: the one the game dyes leather and banners with. */
	static int dyeColor(net.minecraft.world.item.DyeColor dye) {
		return dye.getTextureDiffuseColor() & 0xFFFFFF;
	}

	/** One waypoint. Fields are public for Gson; change them only through {@link #changed}. */
	static final class Waypoint {
		String id = UUID.randomUUID().toString();
		String name = "";
		int x, y, z;
		int color = COLORS[0];
		boolean hidden;
		boolean death;
		/** Added by using a filled map on a banner here ({@link BannerWaypoints}); doing it again removes it. */
		boolean banner;
		/** The mod that added it through {@link WaypointApi}, such as "pilgrims_signpost"; null if none did. */
		@Nullable String source;
		/**
		 * The texture its marker is drawn with instead of the banner, such as
		 * "pilgrims_signpost:textures/map/signpost_marker.png"; null for the banner. Given by the mod
		 * that added it ({@link WaypointApi}).
		 */
		@Nullable String icon;
		/** {@link #icon}, parsed once. Not saved. */
		private transient net.minecraft.resources.@Nullable ResourceLocation iconTexture;
		private transient boolean iconParsed;

		Waypoint() {}

		/** The texture to draw its marker with instead of the banner, or null for the banner. */
		net.minecraft.resources.@Nullable ResourceLocation iconTexture() {
			if (!iconParsed) {
				iconTexture = icon == null || death ? null : net.minecraft.resources.ResourceLocation.tryParse(icon);
				iconParsed = true;
			}
			return iconTexture;
		}

		void setIcon(@Nullable String icon) {
			this.icon = icon;
			iconParsed = false;
		}

		Waypoint(String name, int x, int y, int z, int color) {
			this.name = name;
			this.x = x;
			this.y = y;
			this.z = z;
			this.color = color;
		}
	}

	private final List<Waypoint> waypoints = new ArrayList<>();
	@Nullable private Path file;

	/** Loads the waypoints saved in {@code dir}, the map's folder for this world and dimension. */
	void attach(Path dir) {
		waypoints.clear();
		file = dir.resolve(FILE);
		if (!Files.exists(file)) return;
		try {
			List<Waypoint> loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), new TypeToken<List<Waypoint>>() {}.getType());
			if (loaded != null) {
				for (Waypoint waypoint : loaded) {
					if (waypoint != null && waypoint.id != null && waypoint.name != null) waypoints.add(waypoint);
				}
			}
		} catch (IOException | JsonParseException e) {
			LOG.warn("Couldn't read world map waypoints from {}", file, e);
		}
	}

	void detach() {
		waypoints.clear();
		file = null;
	}

	/** All waypoints, oldest first. Don't modify the list; use {@link #add} and {@link #remove}. */
	List<Waypoint> all() {
		return Collections.unmodifiableList(waypoints);
	}

	boolean attached() {
		return file != null;
	}

	void add(Waypoint waypoint) {
		waypoints.add(waypoint);
		changed();
	}

	void remove(Waypoint waypoint) {
		waypoints.remove(waypoint);
		changed();
	}

	/** A name for a new waypoint: "Waypoint 1", "Waypoint 2", ... whichever is free. */
	String nextName() {
		for (int n = 1; ; n++) {
			String name = "Waypoint " + n;
			if (waypoints.stream().noneMatch(w -> w.name.equals(name))) return name;
		}
	}

	/** A color for a new waypoint, going round {@link #COLORS}. */
	int nextColor() {
		return COLORS[(int) waypoints.stream().filter(w -> !w.death).count() % COLORS.length];
	}

	/** Marks where the player died, dropping the oldest death waypoint beyond {@link #MAX_DEATHS}. */
	void addDeath(int x, int y, int z) {
		List<Waypoint> deaths = waypoints.stream().filter(w -> w.death).toList();
		for (int i = 0; i <= deaths.size() - MAX_DEATHS; i++) waypoints.remove(deaths.get(i));
		Waypoint death = new Waypoint("Death", x, y, z, DEATH_COLOR);
		death.death = true;
		waypoints.add(death);
		changed();
	}

	/** Saves the waypoints; call after changing one. */
	void changed() {
		if (file == null) return;
		Path target = file;
		String json = GSON.toJson(waypoints);
		MapStore.INSTANCE.runIo(() -> {
			try {
				Files.createDirectories(target.getParent());
				Path temp = target.resolveSibling(FILE + ".tmp");
				Files.writeString(temp, json, StandardCharsets.UTF_8);
				Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				LOG.warn("Couldn't save world map waypoints to {}", target, e);
			}
		});
	}
}
