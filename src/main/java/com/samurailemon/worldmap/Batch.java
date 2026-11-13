package com.samurailemon.worldmap;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;

/**
 * Draws many vertex buffers with one shader set-up: {@link VertexBuffer#drawWithShader} applies
 * every uniform and texture each time, while between buffers only the model-view matrix changes.
 * The same way the game draws its own chunk sections. Render thread only.
 */
final class Batch {
	private Batch() {}

	/** Sets the shader up with the bound textures, the render state and {@code projection}. */
	static void begin(ShaderInstance shader, Matrix4f projection) {
		shader.setDefaultUniforms(VertexFormat.Mode.QUADS, new Matrix4f(), projection, Minecraft.getInstance().getWindow());
		shader.apply();
	}

	static void draw(ShaderInstance shader, VertexBuffer buffer, Matrix4f modelView) {
		if (shader.MODEL_VIEW_MATRIX != null) {
			shader.MODEL_VIEW_MATRIX.set(modelView);
			shader.MODEL_VIEW_MATRIX.upload();
		}
		buffer.bind();
		buffer.draw();
	}

	static void end(ShaderInstance shader) {
		shader.clear();
		VertexBuffer.unbind();
	}
}
