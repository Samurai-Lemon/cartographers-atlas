package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.glfw.GLFW;

/** Client entrypoint: the key that opens the map, and the hooks that record exploration. */
public class WorldMap implements ClientModInitializer {
	static final KeyMapping OPEN = new KeyMapping("key.worldmap.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M,
			"key.categories.worldmap");

	@Override
	public void onInitializeClient() {
		KeyBindingHelper.registerKeyBinding(OPEN);
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			MapStore.INSTANCE.tick(client);
			while (OPEN.consumeClick()) {
				if (client.screen == null && client.level != null) client.setScreen(new WorldMapScreen());
			}
		});
		// Remember each chunk as it was when it unloads, and save everything when the game closes.
		ClientChunkEvents.CHUNK_UNLOAD.register(MapStore.INSTANCE::onChunkUnload);
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> MapStore.INSTANCE.shutdown());
		// Free the map's GPU buffers when leaving a world.
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(MapCache.INSTANCE::clear));
		// Block colors come from textures, so a resource pack change means recoloring the map.
		ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(new SimpleSynchronousResourceReloadListener() {
			@Override
			public ResourceLocation getFabricId() {
				return ResourceLocation.fromNamespaceAndPath("worldmap", "palette");
			}

			@Override
			public void onResourceManagerReload(ResourceManager manager) {
				BlockPalette.clear();
				MapCache.INSTANCE.clear();
			}
		});
	}
}
