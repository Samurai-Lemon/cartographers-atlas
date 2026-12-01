package com.samurailemon.worldmap.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.MapRenderer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** A filled map held in first person shows the world map ({@code HeldMap}) instead of its vanilla picture. */
@Mixin(ItemInHandRenderer.class)
abstract class ItemInHandRendererMixin {
	@Redirect(method = "renderMap", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/MapRenderer;render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/level/saveddata/maps/MapId;Lnet/minecraft/world/level/saveddata/maps/MapItemSavedData;ZI)V"))
	private void cartographersAtlas$drawWorldMap(MapRenderer renderer, PoseStack pose, MultiBufferSource buffers, MapId id,
			MapItemSavedData data, boolean active, int light) {
		if (!com.samurailemon.worldmap.HeldMap.render(pose, buffers, light)) renderer.render(pose, buffers, id, data, active, light);
	}
}
