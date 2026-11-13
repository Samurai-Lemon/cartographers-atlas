package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.VertexBuffer;
import org.jetbrains.annotations.Nullable;

/**
 * One chunk's surface on the GPU. Vertices are relative to the chunk's north-west corner
 * horizontally and use world Y vertically. Either buffer is null when that pass has nothing.
 */
final class ChunkMesh implements AutoCloseable {
	final int chunkX, chunkZ;
	/** World Y range the mesh spans, for culling chunks that are off screen. */
	final int minY, maxY;
	@Nullable final VertexBuffer opaque;
	@Nullable final VertexBuffer translucent;
	/** Bytes of vertex data on the GPU, for the stats line. */
	final int bytes;

	ChunkMesh(int chunkX, int chunkZ, int minY, int maxY, @Nullable VertexBuffer opaque, @Nullable VertexBuffer translucent, int bytes) {
		this.chunkX = chunkX;
		this.chunkZ = chunkZ;
		this.minY = minY;
		this.maxY = maxY;
		this.opaque = opaque;
		this.translucent = translucent;
		this.bytes = bytes;
	}

	@Override
	public void close() {
		if (opaque != null) opaque.close();
		if (translucent != null) translucent.close();
	}
}
