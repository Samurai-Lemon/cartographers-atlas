package com.samurailemon.worldmap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.mojang.logging.LogUtils;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * The mod's settings, the same in every world, saved as {@code config/cartographers_atlas.json}. Fields are
 * read directly; change them, then call {@link #save}. Client thread only.
 */
final class Settings {
	private static final Logger LOG = LogUtils.getLogger();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("cartographers_atlas.json");

	static Settings INSTANCE = load();

	/** When the compass strip shows across the top of the screen while playing. */
	CompassMode compassMode = CompassMode.WITH_COMPASS;
	/** Where waypoints show besides the map (always there): in the world, on the compass, both or neither. */
	WaypointDisplay waypointDisplay = WaypointDisplay.WORLD;
	/** A waypoint where the player dies. */
	boolean deathWaypoints = true;
	/** Underground in the Overworld (and dimensions like it), show the caves around the player instead of the surface. */
	boolean caveMode = true;
	/** Paths between waypoints that other mods add, such as roads walked between signposts, show on the map. */
	boolean paths = true;
	/** Hovering the map shows the block's name, position and biome. */
	boolean blockInfo = true;
	/** How the land is drawn. */
	MapStyle mapStyle = MapStyle.TEXTURED;

	enum CompassMode {
		OFF,
		/** Only while a compass (or recovery compass) is in the inventory. */
		WITH_COMPASS,
		ALWAYS
	}

	enum WaypointDisplay {
		WORLD, COMPASS, BOTH, OFF;

		boolean inWorld() {
			return this == WORLD || this == BOTH;
		}

		boolean onCompass() {
			return this == COMPASS || this == BOTH;
		}
	}

	enum MapStyle {
		/** Each block with its own texture, shrunk. */
		TEXTURED,
		/** Each block one flat color, the one a vanilla filled map gives it. */
		VANILLA
	}

	private static Settings load() {
		if (!Files.exists(FILE)) return new Settings();
		try {
			Settings loaded = GSON.fromJson(Files.readString(FILE, StandardCharsets.UTF_8), Settings.class);
			if (loaded == null) return new Settings();
			// Unknown or missing values (from an older file) fall back to the defaults.
			Settings defaults = new Settings();
			if (loaded.compassMode == null) loaded.compassMode = defaults.compassMode;
			if (loaded.mapStyle == null) loaded.mapStyle = defaults.mapStyle;
			if (loaded.waypointDisplay == null) loaded.waypointDisplay = defaults.waypointDisplay;
			return loaded;
		} catch (IOException | JsonParseException e) {
			LOG.warn("Couldn't read world map settings from {}; using the defaults", FILE, e);
			return new Settings();
		}
	}

	/** Writes the settings, on the map's IO thread. */
	void save() {
		String json = GSON.toJson(this);
		MapStore.INSTANCE.runIo(() -> {
			try {
				Files.createDirectories(FILE.getParent());
				Path temp = FILE.resolveSibling("cartographers_atlas.json.tmp");
				Files.writeString(temp, json, StandardCharsets.UTF_8);
				Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				LOG.warn("Couldn't save world map settings to {}", FILE, e);
			}
		});
	}
}
