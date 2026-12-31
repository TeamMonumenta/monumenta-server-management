package com.playmonumenta.worlds.paper;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.playmonumenta.redissync.MonumentaRedisSyncAPI;
import com.playmonumenta.redissync.data.ContentData;
import com.playmonumenta.redissync.data.OptionalLocation;
import com.playmonumenta.redissync.event.PlayerContentChangeRequestEvent;
import com.playmonumenta.redissync.event.PlayerJoinSetWorldEvent;
import com.playmonumenta.redissync.event.PlayerSaveEvent;
import com.playmonumenta.redissync.event.PlayerSessionEndEvent;
import com.playmonumenta.redissync.event.UpdateAvailableContentIdsEvent;
import com.playmonumenta.worlds.common.MMLog;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.Nullable;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

public class WorldManagementListener implements Listener {
	private static final String IDENTIFIER = "MonumentaWorldManagementV1";
	private static @Nullable WorldManagementListener INSTANCE = null;

	private @Nullable BukkitTask mUnloadTask = null;
	private final Plugin mPlugin;

	protected WorldManagementListener(Plugin plugin) {
		mPlugin = plugin;
		INSTANCE = this;
		reloadConfig();
	}

	protected static WorldManagementListener getInstance() {
		WorldManagementListener instance = INSTANCE;
		if (instance == null) {
			throw new RuntimeException("Attempted to get WorldManagementListener instance before initialization");
		}
		return instance;
	}

	/* Without this, players could respawn in the main world instead of in their instance */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void playerRespawnEvent(PlayerRespawnEvent event) {
		if (!WorldManagementPlugin.isSortWorldByScoreOnRespawn()) {
			return;
		}

		Player player = event.getPlayer();

		ContentInfo info = WorldManagementPlugin.getContentInfo(player);
		if (info == null) {
			MMLog.severe("sort-world-by-score-on-respawn is True but no instancing content info exists");
			return;
		}

		String worldName = info.getWorldName(player);
		if (worldName == null) {
			player.sendMessage(Component.text("You respawned on an instanced world without an instance assigned to you. Unless you are an operator, this is probably a bug", NamedTextColor.RED));
			return;
		}

		String templateName = info.getVariant(player);
		try {
			World world = MonumentaWorldManagementAPI.ensureWorldLoaded(worldName, templateName);

			if (info.getRespawnInstanceCommand() != null) {
				Bukkit.getScheduler().runTaskLater(mPlugin, () -> {
					// This is a tick later, so the player is in the right world by now
					if (Bukkit.getOnlinePlayers().contains(player)) {
						MMLog.debug("Running respawn command on player=" + player.getName() + " thread=" + Thread.currentThread().getName());
						Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "execute as " + player.getUniqueId() + " at @s run " + info.getRespawnInstanceCommand());
					}
				}, 1);
			}

			if (!event.getRespawnLocation().getWorld().equals(world)) {
				event.setRespawnLocation(world.getSpawnLocation());
			}
		} catch (Exception ex) {
			String msg = "Failed to load your assigned world instance " + worldName + ": " + ex.getMessage();
			player.sendMessage(msg);
			MMLog.warning(msg, ex);
		}
	}

	/*
	 * The world each player is about to join, so that it isn't unloaded before they are in it.
	 *
	 * On 1.20.4 this is always empty when the unload task runs, because PlayerList.placeNewPlayer calls both events and
	 * adds the player to the world without a break in between. Newer versions of Paper choose the spawn location earlier,
	 * in AsyncPlayerSpawnLocationEvent. That one isn't on the main thread, and the player may only be in the world some
	 * ticks later. If the world is picked there after an update, this has to be thread safe, and the entry has to stay
	 * until the player is really in the world.
	 */
	public final Map<UUID, String> mJoiningPlayerWorlds = new HashMap<>();

	// TODO: replace with PlayerSpawnLocationEvent
	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void playerJoinSetWorldEvent(PlayerJoinSetWorldEvent event) {
		Player player = event.getPlayer();
		MMLog.debug("playerJoinSetWorldEvent: player=" + player.getName() + " thread=" + Thread.currentThread().getName());

		World sortWorld = null;
		if (!WorldManagementPlugin.isSortWorldByScoreOnJoin()) {
			MMLog.debug("playerJoinSetWorldEvent: player=" + player.getName() + " Not attempting to sort the player by world, this is disabled on join");
			String lastSavedWorldName = event.getLastSavedWorldName();

			if (lastSavedWorldName != null) {
				// Their last world may have been unloaded since then
				try {
					World world = MonumentaWorldManagementAPI.ensureWorldLoaded(lastSavedWorldName, null);
					event.setWorld(world);
				} catch (Exception ex) {
					String msg = "Failed to load the last world you were on (" + lastSavedWorldName + "): " + ex.getMessage();
					player.sendMessage(msg);
					MMLog.warning(msg, ex);
				}
			}
		} else {
			MMLog.debug("playerJoinSetWorldEvent: player=" + player.getName() + " Attempting to sort the player by world");
			try {
				sortWorld = getOrLoadSortWorld(player);
				event.setWorld(sortWorld);
				MMLog.debug("playerJoinSetWorldEvent: player=" + player.getName() + " sorted the player by score into " + sortWorld.getName());
			} catch (Exception ex) {
				MMLog.warning("Failed to set world for player " + player.getName(), ex);
			}
		}

		ContentInfo info = WorldManagementPlugin.getContentInfo(player);
		ContentData contentData = MonumentaRedisSyncAPI.getPlayerContentData(player);
		World expectedContentWorld;
		try {
			expectedContentWorld = getOrLoadSortWorld(player, info);
		} catch (Exception ignored) {
			expectedContentWorld = null;
		}
		if (
			WorldManagementPlugin.isSortByContent() && contentData != null && info != null &&
			contentData.getId().equals(info.getContentName()) &&
			sortWorld != null && expectedContentWorld != null &&
			expectedContentWorld.getName().equals(sortWorld.getName())
		) {
			setArrivalLocation(player, contentData, sortWorld.getName(), true);
		}

		if (WorldManagementPlugin.getNotifyWorldPermission() != null && player.hasPermission(WorldManagementPlugin.getNotifyWorldPermission())) {
			Bukkit.getScheduler().runTaskLater(mPlugin, () -> {
				if (Bukkit.getOnlinePlayers().contains(player)) {
					player.sendMessage(Component.text("Joined world " + event.getWorld().getName(), NamedTextColor.GREEN));
				}
			}, 1);
		}
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void recordJoiningWorld(PlayerSpawnLocationEvent event) {
		// get world
		final var loc = event.getSpawnLocation();
		final var world = loc.getWorld();
		if (world == null) {
			return;
		}
		final var uuid = event.getPlayer().getUniqueId();
		final var name = world.getName();
		mJoiningPlayerWorlds.put(uuid, name);
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void forgetJoiningWorld(PlayerJoinEvent event) {
		mJoiningPlayerWorlds.remove(event.getPlayer().getUniqueId());
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void playerJoinEvent(PlayerJoinEvent event) {
		Player player = event.getPlayer();
		World oldWorld = player.getWorld();
		ContentInfo info = WorldManagementPlugin.getContentInfo(player);
		if (info == null) {
			return;
		}

		ContentData contentData = MonumentaRedisSyncAPI.getPlayerContentData(player);
		if (WorldManagementPlugin.shouldSetDefaultContent() && contentData.getId().isEmpty()) {
			contentData = new ContentData(info.getContentName());
			// Saves as-is, doesn't create a cycle
			MonumentaRedisSyncAPI.savePlayerContent(player.getUniqueId(), contentData);
		}
		World expectedContentWorld;
		try {
			expectedContentWorld = getOrLoadSortWorld(player, info);
		} catch (Exception ignored) {
			expectedContentWorld = null;
		}
		boolean processContentData = (
			WorldManagementPlugin.isSortByContent() && contentData.getId().equals(info.getContentName()) &&
			expectedContentWorld != null && expectedContentWorld.getName().equals(player.getWorld().getName())
		);
		if (processContentData) {
			applyOneTimeContentData(player, contentData, oldWorld.getName());
		}

		String instanceObjective = info.getInstanceObjective();
		if (instanceObjective.isEmpty()) {
			return;
		}

		int score = ScoreboardUtils.getScoreboardValue(player, instanceObjective).orElse(0);
		if (score <= 0) {
			return;
		}

		JsonObject pluginData = MonumentaRedisSyncAPI.getPlayerPluginData(player.getUniqueId(), IDENTIFIER);
		boolean firstJoin = true;
		if (pluginData != null) {
			JsonObject lastJoinedWorlds = pluginData.getAsJsonObject("LastJoinedWorlds");
			if (lastJoinedWorlds != null) {
				JsonPrimitive lastJoinedWorldJson = lastJoinedWorlds.getAsJsonPrimitive(instanceObjective);
				if (lastJoinedWorldJson != null && lastJoinedWorldJson.isNumber()) {
					int lastJoinedWorld = lastJoinedWorldJson.getAsInt();
					firstJoin = lastJoinedWorld != score;
				}
			}
		}

		String command;
		if (firstJoin) {
			// This also happens if they come back from a different instance, since only the last one is stored
			command = info.getJoinInstanceCommand();
		} else {
			command = info.getRejoinInstanceCommand();
		}
		if (command != null) {
			MMLog.debug("Running (re)join command on player=" + player.getName() + " thread=" + Thread.currentThread().getName());
			Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "execute as " + player.getUniqueId() + " at @s run " + command);
		}
	}

	/* For players who disconnect before PlayerJoinEvent */
	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void playerSessionEndEvent(PlayerSessionEndEvent event) {
		mJoiningPlayerWorlds.remove(event.getPlayer().getUniqueId());
	}

	@EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
	public void playerSaveEvent(PlayerSaveEvent event) {
		Player player = event.getPlayer();
		ContentInfo info = WorldManagementPlugin.getContentInfo(player);
		UUID playerId = player.getUniqueId();
		String instanceObjective = info == null ? "" : info.getInstanceObjective();
		int score = ScoreboardUtils.getScoreboardValue(player, instanceObjective).orElse(0);

		JsonObject pluginData = MonumentaRedisSyncAPI.getPlayerPluginData(playerId, IDENTIFIER);
		if (pluginData == null) {
			pluginData = new JsonObject();
		}
		JsonObject lastJoinedWorlds = pluginData.getAsJsonObject("LastJoinedWorlds");
		if (lastJoinedWorlds == null) {
			lastJoinedWorlds = new JsonObject();
			pluginData.add("LastJoinedWorlds", lastJoinedWorlds);
		}
		if (!instanceObjective.isEmpty()) {
			if (score <= 0) {
				lastJoinedWorlds.remove(instanceObjective);
			} else {
				lastJoinedWorlds.addProperty(instanceObjective, score);
			}
		}

		event.setPluginData(IDENTIFIER, pluginData);
	}

	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void playerChangedWorldEvent(PlayerChangedWorldEvent event) {
		Player player = event.getPlayer();
		if (WorldManagementPlugin.getNotifyWorldPermission() != null && player.hasPermission(WorldManagementPlugin.getNotifyWorldPermission())) {
			player.sendMessage(Component.text("Changed to world " + player.getLocation().getWorld().getName(), NamedTextColor.GREEN));
		}
	}

	@EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = false)
	public void updateAvailableContentIdsEvent(UpdateAvailableContentIdsEvent event) {
		event.registerContent(WorldManagementPlugin.getRemoteContentIds());
	}

	@EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = false)
	public void playerContentChangeRequestEvent(PlayerContentChangeRequestEvent event) {
		Player player = event.getPlayer();
		ContentData contentData = event.getContent();
		Set<Player> others = event.getOthers();

		Map<String, ContentInfo> remoteInfo = WorldManagementPlugin.getRemoteContentInfoByContent(contentData.getId());
		for (ContentInfo info : remoteInfo.values()) {
			contentData.setFallbackContentId(info.getFallbackContentName());
			break;
		}

		MonumentaRedisSyncAPI.savePlayerContent(player.getUniqueId(), contentData);
		for (Player other : others) {
			MonumentaRedisSyncAPI.savePlayerContent(other.getUniqueId(), contentData);
		}

		try {
			// Need to sort the first player first, so that when the world can
			// be on other shards, their proxy ping is taken into account
			MonumentaWorldManagementAPI.sortWorld(player);

			for (Player other : others) {
				MonumentaWorldManagementAPI.sortWorld(other);
			}
		} catch (Exception ex) {
			MMLog.severe("Attempted to sort " + player.getName() + " and " + others.size() + " others before WorldManagementPlugin initialized its listener", ex);
		}
	}

	/**
	 * Process arrival location, and any other data that must be set before sending the player to that location
	 * @param player       The player being moved
	 * @param contentData  The content data matching that world
	 * @param arrivalWorld The world name that was determined
	 * @return A future indicating the application of the arrival location, and any other pre-teleport data
	 */
	@SuppressWarnings("SameParameterValue") // isLocalWorld will be false when handling other shards later
	protected CompletableFuture<Void> setArrivalLocation(Player player, ContentData contentData, String arrivalWorld, boolean isLocalWorld) {
		OptionalLocation arrivalLocation = contentData.getArrivalLocation();
		if (arrivalLocation == null) {
			return CompletableFuture.completedFuture(null);
		}
		CompletableFuture<Void> future = MonumentaRedisSyncAPI.setPlayerLocationOnWorld(
			player, arrivalWorld, arrivalLocation.positionBukkit(), arrivalLocation.yaw(), arrivalLocation.pitch()
		);
		if (isLocalWorld) {
			// No need to wait for completion - at least in this case, since it's mirrored locally
			contentData.setArrivalLocation(null);
			return CompletableFuture.completedFuture(null);
		}

		// Remote world, need to wait for redis to accept the data first
		future.thenAccept(ignored -> contentData.setArrivalLocation(null));
		return future;
	}

	protected void applyOneTimeContentData(Player player, ContentData contentData, String returnWorld) {
		// Player is joining the content they're assigned to;
		// check for any post-arrival data, apply it, then clear temporary data

		// Player has already arrived; process location data and clear it
		OptionalLocation returnLocation = contentData.getReturnLocation();
		if (!returnWorld.equals(player.getWorld().getName()) && returnLocation != null) {
			// The player just left - no need to delay on this
			MonumentaRedisSyncAPI.setPlayerLocationOnWorld(
				player, returnWorld, returnLocation.positionBukkit(), returnLocation.yaw(), returnLocation.pitch()
			);
		}
		contentData.setReturnLocation(null);

		// Command to run on arrival
		NamespacedKey mcfunctionOnArrival = contentData.getMcfunctionOnArrival();
		if (mcfunctionOnArrival != null) {
			MMLog.debug("Running content mcfunctionOnArrival command on player=" + player.getName() + " thread=" + Thread.currentThread().getName());
			Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "execute as " + player.getUniqueId() + " at @s run function " + mcfunctionOnArrival.asString());

			// Command has been run, clear it
			contentData.setMcfunctionOnArrival(null);
		}

		MonumentaRedisSyncAPI.savePlayerContent(player.getUniqueId(), contentData);
	}

	protected void reloadConfig() {
		if (mUnloadTask != null && !mUnloadTask.isCancelled()) {
			mUnloadTask.cancel();
			mUnloadTask = null;
		}

		if (WorldManagementPlugin.getUnloadInactiveWorldAfterTicks() > 0) {
			Map<UUID, Integer> worldIdleTimes = new HashMap<>();

			mUnloadTask = Bukkit.getScheduler().runTaskTimer(mPlugin, () -> {
				// Dead players are left out of World.getPlayers() until they respawn
				Set<World> occupiedWorlds = new HashSet<>();
				for (Player player : Bukkit.getOnlinePlayers()) {
					occupiedWorlds.add(player.getWorld());
				}
				List<World> worlds = Bukkit.getWorlds();
				for (int i = 1; i < worlds.size(); i++) { // Ignore the primary world
					World world = worlds.get(i);

					if (!world.getPlayers().isEmpty() || occupiedWorlds.contains(world)) {
						worldIdleTimes.put(world.getUID(), 0);
					} else {
						int idleTime = worldIdleTimes.getOrDefault(world.getUID(), 0) + 200;
						if (idleTime > WorldManagementPlugin.getUnloadInactiveWorldAfterTicks()) {
							MMLog.info("Unloading world '" + world.getName() + "' which has had no players for " + idleTime + " ticks");
							MonumentaWorldManagementAPI.unloadWorld(world.getName()).whenComplete((unused, ex) -> {
								if (ex != null) {
									MMLog.warning("Failed to unload world '" + world.getName() + "'", ex);
								} else {
									worldIdleTimes.remove(world.getUID());
									MMLog.info("Unloaded world " + world.getName());
								}
							});
							// If this failed, don't try again every 10 seconds
							worldIdleTimes.put(world.getUID(), 0);
						} else {
							worldIdleTimes.put(world.getUID(), idleTime);
						}
					}
				}
			}, 200, 200);
		}
	}

	/** Same as {@link #getOrLoadSortWorld(Player, ContentInfo)}, with the player's current content */
	protected World getOrLoadSortWorld(Player player) throws Exception {
		return getOrLoadSortWorld(player, WorldManagementPlugin.getContentInfo(player));
	}

	/**
	 * Gets the player's world for this content, and loads or creates it if needed. Doesn't move the player.
	 * If they have no instance, this is the main world.
	 * <p>
	 * Must be called from the main thread
	 * @throws Exception If info is null, or the world can't be loaded or created
	 */
	protected World getOrLoadSortWorld(Player player, @Nullable ContentInfo info) throws Exception {
		if (info == null) {
			throw new Exception("Tried to get sort world for player but no instancing content info exists");
		}

		String worldName = info.getWorldName(player);
		int score = ScoreboardUtils.getScoreboardValue(player, info.getInstanceObjective()).orElse(0);
		if (worldName == null) {
			List<World> worlds = Bukkit.getWorlds();
			if (worlds.isEmpty()) {
				throw new Exception("There are no loaded worlds; has the server started?");
			}
			return worlds.getFirst();
		} else if (score < 0) {
			throw new Exception("Tried to sort player but instance score is negative");
		}

		String templateName;
		if (WorldManagementPlugin.allowInstanceAutocreation()) {
			templateName = info.getVariant(player);
		} else {
			templateName = null;
		}

		return MonumentaWorldManagementAPI.ensureWorldLoaded(worldName, templateName);
	}
}
