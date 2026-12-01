package com.samurailemon.worldmap;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;

/** Client entrypoint: the keys and the filled map that open the map, and the hooks that record exploration. */
public class WorldMap implements ClientModInitializer {
	static final KeyMapping OPEN = new KeyMapping("key.cartographers_atlas.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M,
			"key.categories.cartographers_atlas");
	static final KeyMapping WAYPOINTS = new KeyMapping("key.cartographers_atlas.waypoints", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_N,
			"key.categories.cartographers_atlas");
	static final KeyMapping ADD_WAYPOINT = new KeyMapping("key.cartographers_atlas.waypoint", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B,
			"key.categories.cartographers_atlas");
	/** Whether the player was dead last tick, to drop a death waypoint once per death. */
	private static boolean wasDead;

	/** Whether the player carries a filled map anywhere in their inventory, as the compass strip needs a compass: the map only opens then. */
	static boolean carriesMap(net.minecraft.world.entity.player.Player player) {
		return player.getInventory().contains(stack -> stack.is(Items.FILLED_MAP));
	}

	@Override
	public void onInitializeClient() {
		KeyBindingHelper.registerKeyBinding(OPEN);
		KeyBindingHelper.registerKeyBinding(ADD_WAYPOINT);
		KeyBindingHelper.registerKeyBinding(WAYPOINTS);
		WorldRenderEvents.LAST.register(WaypointLabels::render);
		// The map in hand shows the world map: drawn before the world, while nothing else is bound.
		WorldRenderEvents.START.register(context -> HeldMap.update());
		HudRenderCallback.EVENT.register(CompassHud::render);
		BannerWaypoints.register();
		// Using a filled map (in the air: on a banner it marks the banner) opens the world map. In
		// vanilla that does nothing, so the game is left to carry on as usual.
		UseItemCallback.EVENT.register((player, level, hand) -> {
			Minecraft client = Minecraft.getInstance();
			if (level.isClientSide && player == client.player && client.screen == null
					&& player.getItemInHand(hand).is(Items.FILLED_MAP)) {
				client.setScreen(new WorldMapScreen());
			}
			return InteractionResultHolder.pass(player.getItemInHand(hand));
		});
		WaypointApi.register();
		// Teleports to waypoints happen without a word in chat.
		net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents.ALLOW_GAME.register(WaypointTeleport::allowMessage);
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			MapStore.INSTANCE.tick(client);
			MapCache.INSTANCE.tick(client);
			while (OPEN.consumeClick()) {
				// Only with a filled map in the inventory, as the compass strip needs a compass.
				if (client.screen == null && client.level != null && client.player != null && carriesMap(client.player)) {
					client.setScreen(new WorldMapScreen());
				}
			}
			while (WAYPOINTS.consumeClick()) {
				if (client.screen == null && client.level != null && Waypoints.INSTANCE.attached()) client.setScreen(new WaypointListScreen(null));
			}
			while (ADD_WAYPOINT.consumeClick()) {
				if (client.screen == null && client.player != null && Waypoints.INSTANCE.attached()) {
					client.setScreen(WaypointEditScreen.create(null, client.player.getBlockX(), client.player.getBlockY(), client.player.getBlockZ()));
				}
			}
			// Mark where the player died, once per death.
			boolean dead = client.player != null && client.player.isDeadOrDying();
			if (dead && !wasDead && Waypoints.INSTANCE.attached()) {
				Waypoints.INSTANCE.addDeath(client.player.getBlockX(), client.player.getBlockY(), client.player.getBlockZ());
			}
			wasDead = dead;
		});
		// Remember chunks as they load and as they were when they unload; save everything when the game closes.
		ClientChunkEvents.CHUNK_LOAD.register(MapStore.INSTANCE::onChunkLoad);
		ClientChunkEvents.CHUNK_UNLOAD.register(MapStore.INSTANCE::onChunkUnload);
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> MapStore.INSTANCE.shutdown());
		// Free the map's GPU buffers when leaving a world.
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(MapCache.INSTANCE::clear));
		// Block colors come from textures, so a resource pack change means recoloring the map.
		ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(new SimpleSynchronousResourceReloadListener() {
			@Override
			public ResourceLocation getFabricId() {
				return ResourceLocation.fromNamespaceAndPath("cartographers_atlas", "palette");
			}

			@Override
			public void onResourceManagerReload(ResourceManager manager) {
				BlockPalette.clear();
				PaperTexture.reset();
				BannerMarker.reset();
				MapCache.INSTANCE.clear();
			}
		});
	}
}
