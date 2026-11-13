package com.samurailemon.worldmap;

import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BannerBlockEntity;

/**
 * Banners marked the vanilla way become waypoints: using a filled map on a banner (which, in
 * vanilla, puts the banner on that map) adds a waypoint there, named after the banner and in its
 * color, the same color as the banner marker it's drawn with. Doing it again takes it off, as it
 * does the map's marker. The game itself goes on to do its part as usual.
 */
final class BannerWaypoints {
	private BannerWaypoints() {}

	static void register() {
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			Minecraft minecraft = Minecraft.getInstance();
			if (level.isClientSide && player == minecraft.player && player.getItemInHand(hand).is(Items.FILLED_MAP)
					&& level.getBlockEntity(hit.getBlockPos()) instanceof BannerBlockEntity banner) {
				toggle(minecraft, hit.getBlockPos(), banner);
			}
			return InteractionResult.PASS;
		});
	}

	private static void toggle(Minecraft minecraft, BlockPos pos, BannerBlockEntity banner) {
		if (!Waypoints.INSTANCE.attached()) return;
		for (Waypoints.Waypoint waypoint : Waypoints.INSTANCE.all()) {
			if (waypoint.banner && waypoint.x == pos.getX() && waypoint.y == pos.getY() && waypoint.z == pos.getZ()) {
				Waypoints.INSTANCE.remove(waypoint);
				minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BOOK_PAGE_TURN, 1));
				return;
			}
		}
		DyeColor color = banner.getBaseColor();
		Component custom = banner.getCustomName();
		// Named: its name. Unnamed: what the game calls it, "Red Banner" and so on.
		String name = custom != null ? custom.getString()
				: Component.translatable("block.minecraft." + color.getName() + "_banner").getString();
		Waypoints.Waypoint waypoint = new Waypoints.Waypoint(name, pos.getX(), pos.getY(), pos.getZ(), Waypoints.dyeColor(color));
		waypoint.banner = true;
		Waypoints.INSTANCE.add(waypoint);
		minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1));
	}
}
