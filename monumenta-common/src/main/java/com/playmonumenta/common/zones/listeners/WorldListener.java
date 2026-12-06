package com.playmonumenta.common.zones.listeners;

import com.playmonumenta.common.MonumentaCommonPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

public class WorldListener implements Listener {
	private final MonumentaCommonPlugin mPlugin;

	public WorldListener(MonumentaCommonPlugin plugin) {
		mPlugin = plugin;
	}

	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void worldLoadEvent(WorldLoadEvent event) {
		mPlugin.mZoneManager.onLoadWorld(event.getWorld());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void worldUnloadEvent(WorldUnloadEvent event) {
		mPlugin.mZoneManager.onUnloadWorld(event.getWorld());
	}

	/*
	 * Zone leave actions can change the player (tags, abilities, game mode) and can trigger other plugin functionality
	 * This needs to run as early as possible during player quit
	 */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void playerQuitEvent(PlayerQuitEvent event) {
		mPlugin.mZoneManager.unregisterPlayer(event.getPlayer());
	}
}
