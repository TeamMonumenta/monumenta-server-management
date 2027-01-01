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
import java.util.Iterator;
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
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.Nullable;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

public class WorldManagementListener implements Listener {
	private static final String IDENTIFIER = "MonumentaWorldManagementV1";
	private static final long SAVE_NANOS_PER_TICK = 2_000_000;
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

	/*
	 * Fix player respawn locations being in the overworld when actually instanced
	 */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
	public void playerRespawnEvent(PlayerRespawnEvent event) {
		if (!WorldManagementPlugin.isSortWorldByScoreOnRespawn()) {
			/* Not instanced, don't modify respawn location */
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

			// RESPAWN: The player is respawning in this world after having (probably) died there
			if (info.getRespawnInstanceCommand() != null) {
				Bukkit.getScheduler().runTaskLater(mPlugin, () -> {
					// Note that this will run after the player has been moved to the correct world, since it runs a tick later
					if (Bukkit.getOnlinePlayers().contains(player)) {
						MMLog.debug("Running respawn command on player=" + player.getName() + " thread=" + Thread.currentThread().getName());
						Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "execute as " + player.getUniqueId() + " at @s run " + info.getRespawnInstanceCommand());
					}
				}, 1);
			}

			if (!event.getRespawnLocation().getWorld().equals(world)) {
				/* Modify the event so the player respawns on this same world at spawn */
				event.setRespawnLocation(world.getSpawnLocation());
			}
		} catch (Exception ex) {
			String msg = "Failed to load your assigned world instance " + worldName + ": " + ex.getMessage();
			player.sendMessage(msg);
			MMLog.warning(msg, ex);
		}
	}

	/*
	 * World each player is being placed into while they log in, from PlayerSpawnLocationEvent until PlayerJoinEvent.
	 * On 1.20.4 both events fire in the same synchronous call (PlayerList.placeNewPlayer), which also adds the player
	 * to the world, so the unload task can never see an entry here.
	 * Upgrading: newer Paper chooses the spawn location during the configuration phase (AsyncPlayerSpawnLocationEvent,
	 * off the main thread), possibly ticks before the player is in the world. If the join world is chosen there, this
	 * must be redone: thread safe, and keeping the world recorded until the player is actually in it.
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
				// If not an instanced server, still try to load the player's last world & put them there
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
				sortWorld = getSortWorld(player);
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
			expectedContentWorld = getSortWorld(player, info);
		} catch (Exception ignored) {
			expectedContentWorld = null;
		}
		if (
			WorldManagementPlugin.isSortByContent() && contentData != null && info != null &&
			contentData.getId().equals(info.getContentName()) &&
			sortWorld != null && expectedContentWorld != null &&
			expectedContentWorld.getName().equals(sortWorld.getName())
		) {
			preprocessArrivalContentData(player, contentData, sortWorld.getName(), true);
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
	public void playerInitialSpawnEvent(PlayerSpawnLocationEvent event) {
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
	public void playerJoinedEvent(PlayerJoinEvent event) {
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
			expectedContentWorld = getSortWorld(player, info);
		} catch (Exception ignored) {
			expectedContentWorld = null;
		}
		boolean processContentData = (
			WorldManagementPlugin.isSortByContent() && contentData.getId().equals(info.getContentName()) &&
			expectedContentWorld != null && expectedContentWorld.getName().equals(player.getWorld().getName())
		);
		if (processContentData) {
			processEphemeralContentData(player, contentData, oldWorld.getName());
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
			// JOIN: The player is joining this world for the first time
			command = info.getJoinInstanceCommand();
		} else {
			// REJOIN: The player is joining this world after having most recently left this world
			command = info.getRejoinInstanceCommand();
		}
		if (command != null) {
			MMLog.debug("Running (re)join command on player=" + player.getName() + " thread=" + Thread.currentThread().getName());
			Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), "execute as " + player.getUniqueId() + " at @s run " + command);
		}
	}

	/* Every connection past login ends here, including one that never got as far as joining */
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
	protected CompletableFuture<Void> preprocessArrivalContentData(Player player, ContentData contentData, String arrivalWorld, boolean isLocalWorld) {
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

	protected void processEphemeralContentData(Player player, ContentData contentData, String returnWorld) {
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
							saveThenUnload(world, () -> worldIdleTimes.remove(world.getUID()));
							// Even though it hasn't unloaded yet, reset its idle time so it won't attempt to unload constantly
							worldIdleTimes.put(world.getUID(), 0);
						} else {
							worldIdleTimes.put(world.getUID(), idleTime);
						}
					}
				}
			}, 200, 200);
		}
	}

	/*
	 * Unloading a world saves all its chunks and waits for the disk, which can freeze the shard for a second.
	 * Saving them a few per tick first leaves little to do for that save, which is still needed for what changes meanwhile.
	 */
	private void saveThenUnload(World world, Runnable onUnload) {
		Iterator<Runnable> chunkSaves = WorldStorageAdapters.get().getChunkSaveTasks(world).iterator();
		new BukkitRunnable() {
			@Override
			public void run() {
				// Not the same object if the world was unloaded by something else and loaded again
				if (Bukkit.getWorld(world.getUID()) != world || !world.getPlayers().isEmpty()) {
					MMLog.info("World '" + world.getName() + "' is in use again or already unloaded, not unloading it");
					cancel();
					return;
				}
				long end = System.nanoTime() + SAVE_NANOS_PER_TICK;
				while (chunkSaves.hasNext() && System.nanoTime() < end) {
					chunkSaves.next().run();
				}
				if (chunkSaves.hasNext()) {
					return;
				}
				cancel();
				MonumentaWorldManagementAPI.unloadWorld(world.getName()).whenComplete((unused, ex) -> {
					if (ex != null) {
						MMLog.warning("Failed to unload world '" + world.getName() + "'", ex);
					} else {
						onUnload.run();
						MMLog.info("Unloaded world " + world.getName());
					}
				});
			}
		}.runTaskTimer(mPlugin, 0, 1);
	}

	/**
	 * Gets the world where a player should be sorted to based on their content and instance score.
	 * <p>
	 * Will not actually put the player on this world - need to do this and then also set their location data.
	 * <p>
	 * XXX: This should only be called as a precursor to moving the player to this world immediately afterward on this same tick, otherwise the join/rejoin functions will be called incorrectly!
	 * <p>
	 * Must be called from the main thread
	 * @param player The player whose sorted world we wish to identify
	 * @return The world the player should be sorted to
	 * @throws Exception The player's score is negative, the world failed to load, or the plugin hasn't started. Will trigger instance pregeneration if applicable.
	 */
	protected World getSortWorld(Player player) throws Exception {
		return getSortWorld(player, WorldManagementPlugin.getContentInfo(player));
	}

	/**
	 * Gets the world where a player should be sorted to for specific content based on their instance score.
	 * <p>
	 * Will not actually put the player on this world - need to do this and then also set their location data.
	 * <p>
	 * XXX: This should only be called as a precursor to moving the player to this world immediately afterward on this same tick, otherwise the join/rejoin functions will be called incorrectly!
	 * <p>
	 * Must be called from the main thread
	 * @param player The player whose sorted world we wish to identify
	 * @param info The specific content info to check against, which may not be their current content
	 * @return The world the player should be sorted to
	 * @throws Exception The player's score is negative, the world failed to load, or the plugin hasn't started. Will trigger instance pregeneration if applicable.
	 */
	protected World getSortWorld(Player player, @Nullable ContentInfo info) throws Exception {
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
