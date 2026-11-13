package com.samurailemon.worldmap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;
import java.util.UUID;

/**
 * Teleporting to a waypoint, for players allowed to: with command permission (cheats on, or an
 * operator), or in creative in one's own singleplayer world. Never otherwise (survival without
 * cheats, or creative on someone else's server). Quietly, without a word in chat: in singleplayer
 * the player is moved on the world's own server directly, with no command at all; on a server it
 * takes the ordinary {@code /tp} command, so the server checks it as it would anyone's, and the
 * "Teleported" reply to it is kept out of chat.
 */
final class WaypointTeleport {
	/** The permission level {@code /tp} needs. */
	private static final int COMMAND_LEVEL = 2;
	/** How long after sending {@code /tp} its reply is waited for, to be kept out of chat. */
	private static final long REPLY_WAIT_MILLIS = 5000;
	/** Until when (wall clock) a reply to our {@code /tp} is expected; 0 when none is. */
	private static long expectReplyUntil;

	private WaypointTeleport() {}

	static boolean allowed(Minecraft minecraft) {
		LocalPlayer player = minecraft.player;
		if (player == null) return false;
		return player.hasPermissions(COMMAND_LEVEL) || minecraft.getSingleplayerServer() != null && player.isCreative();
	}

	/** Moves the player to the middle of the waypoint's block, at its height, in the current dimension. */
	static void teleport(Minecraft minecraft, Waypoints.Waypoint waypoint) {
		LocalPlayer player = minecraft.player;
		if (player == null || !allowed(minecraft)) return;
		double x = waypoint.x + 0.5, y = waypoint.y, z = waypoint.z + 0.5;
		// The sound of a chorus fruit's teleport, heard at once.
		minecraft.getSoundManager().play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
				net.minecraft.sounds.SoundEvents.CHORUS_FRUIT_TELEPORT, 1));
		IntegratedServer server = minecraft.getSingleplayerServer();
		if (server != null) {
			// Our own world: its server is right here, so move the player there, with nothing said.
			UUID id = player.getUUID();
			server.execute(() -> {
				ServerPlayer target = server.getPlayerList().getPlayer(id);
				if (target != null && (target.isCreative() || target.hasPermissions(COMMAND_LEVEL))) {
					target.teleportTo(target.serverLevel(), x, y, z, target.getYRot(), target.getXRot());
				}
			});
			return;
		}
		expectReplyUntil = System.currentTimeMillis() + REPLY_WAIT_MILLIS;
		player.connection.sendCommand(String.format(Locale.ROOT, "tp @s %.1f %d %.1f", x, waypoint.y, z));
	}

	/**
	 * For every game message arriving: false (keep it out of chat) for the server's "Teleported"
	 * reply to a {@code /tp} we just sent. Only the first such reply after sending is caught, so a
	 * teleport the player does themselves still shows.
	 */
	static boolean allowMessage(Component message, boolean overlay) {
		if (expectReplyUntil == 0) return true;
		if (System.currentTimeMillis() > expectReplyUntil) {
			expectReplyUntil = 0;
			return true;
		}
		if (message.getContents() instanceof TranslatableContents translatable && translatable.getKey().startsWith("commands.teleport.success")) {
			expectReplyUntil = 0;
			return false;
		}
		return true;
	}
}
