package com.samurailemon.worldmap;

import net.minecraft.util.Mth;

/**
 * The shape of the tear between explored land and the parchment covering the rest: a column near
 * unexplored land is revealed only if it's farther from it than {@link #depth}, which wanders with
 * smooth noise so the edge looks torn rather than cut along chunk lines. Pure functions of the
 * world position, so every thread and every rebuild agrees on the same edge.
 */
final class TornEdge {
	/** Deepest the tear reaches into explored land, in blocks; must stay under 16 (one chunk). */
	static final float MAX_DEPTH = 14;
	private static final float MIN_DEPTH = 1;

	private TornEdge() {}

	/** How far from unexplored land, in blocks, the paper still covers at this column. */
	static float depth(int x, int z) {
		// Broad bites, smaller notches within them, and a fine ragged fringe.
		float n = 0.55f * noise(x / 22f, z / 22f, 0x1F2E3D) + 0.3f * noise(x / 8f, z / 8f, 0x4C5B6A)
				+ 0.15f * noise(x / 2.5f, z / 2.5f, 0x7A3C19);
		// Spread the middle out, so deep bites and shallow edges are both common.
		n = Mth.clamp((n - 0.5f) * 1.6f + 0.5f, 0, 1);
		return MIN_DEPTH + n * (MAX_DEPTH - MIN_DEPTH);
	}

	/** Smooth value noise in [0, 1]. */
	static float noise(float x, float z, int seed) {
		int ix = Mth.floor(x), iz = Mth.floor(z);
		float fx = smooth(x - ix), fz = smooth(z - iz);
		float top = Mth.lerp(fx, hash(ix, iz, seed), hash(ix + 1, iz, seed));
		float bottom = Mth.lerp(fx, hash(ix, iz + 1, seed), hash(ix + 1, iz + 1, seed));
		return Mth.lerp(fz, top, bottom);
	}

	/** A steady pseudo-random value in [0, 1) for a lattice point. */
	static float hash(int x, int z, int seed) {
		int h = x * 0x27D4EB2D ^ z * 0x165667B1 ^ seed * 0x9E3779B9;
		h ^= h >>> 15;
		h *= 0x85EBCA6B;
		h ^= h >>> 13;
		h *= 0xC2B2AE35;
		h ^= h >>> 16;
		return (h & 0xFFFFFF) / (float) 0x1000000;
	}

	private static float smooth(float t) {
		return t * t * (3 - 2 * t);
	}
}
