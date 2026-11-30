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

/**
 * Paths between two waypoints another mod added, such as a road the player walked from one
 * signpost to another, saved as {@code paths.json} beside {@code waypoints.json}. A path names its
 * ends by source and position, as {@link WaypointApi} does, and is drawn only while both ends'
 * waypoints are there and shown. Client thread only.
 */
final class Paths {
	static final Paths INSTANCE = new Paths();

	private static final Logger LOG = LogUtils.getLogger();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final String FILE = "paths.json";

	/** One path. Fields are public for Gson. */
	static final class PathLine {
		String source = "";
		int x1, y1, z1, x2, y2, z2;

		PathLine() {}

		PathLine(String source, int x1, int y1, int z1, int x2, int y2, int z2) {
			this.source = source;
			this.x1 = x1;
			this.y1 = y1;
			this.z1 = z1;
			this.x2 = x2;
			this.y2 = y2;
			this.z2 = z2;
		}

		/** Whether it joins the same two spots as {@code other}, either way round. */
		boolean sameAs(PathLine other) {
			if (!source.equals(other.source)) return false;
			boolean forward = x1 == other.x1 && y1 == other.y1 && z1 == other.z1 && x2 == other.x2 && y2 == other.y2 && z2 == other.z2;
			boolean backward = x1 == other.x2 && y1 == other.y2 && z1 == other.z2 && x2 == other.x1 && y2 == other.y1 && z2 == other.z1;
			return forward || backward;
		}
	}

	private final List<PathLine> paths = new ArrayList<>();
	@Nullable private Path file;

	/** Loads the paths saved in {@code dir}, the map's folder for this world and dimension. */
	void attach(Path dir) {
		paths.clear();
		file = dir.resolve(FILE);
		if (!Files.exists(file)) return;
		try {
			List<PathLine> loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), new TypeToken<List<PathLine>>() {}.getType());
			if (loaded != null) {
				for (PathLine path : loaded) {
					if (path != null && path.source != null) paths.add(path);
				}
			}
		} catch (IOException | JsonParseException e) {
			LOG.warn("Couldn't read world map paths from {}", file, e);
		}
	}

	void detach() {
		paths.clear();
		file = null;
	}

	boolean attached() {
		return file != null;
	}

	/** All paths. Don't modify the list; use {@link #add}. */
	List<PathLine> all() {
		return Collections.unmodifiableList(paths);
	}

	/** Adds the path, unless one already joins those two spots. Returns whether it was new. */
	boolean add(PathLine path) {
		if (paths.stream().anyMatch(path::sameAs)) return false;
		paths.add(path);
		save();
		return true;
	}

	private void save() {
		if (file == null) return;
		Path target = file;
		String json = GSON.toJson(paths);
		MapStore.INSTANCE.runIo(() -> {
			try {
				Files.createDirectories(target.getParent());
				Path temp = target.resolveSibling(FILE + ".tmp");
				Files.writeString(temp, json, StandardCharsets.UTF_8);
				Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				LOG.warn("Couldn't save world map paths to {}", target, e);
			}
		});
	}
}
