package com.playmonumenta.structures.managers;

import com.fastasyncworldedit.core.util.collection.BlockSet;
import com.fastasyncworldedit.core.util.collection.MemBlockSet;
import com.playmonumenta.common.zones.Zone;
import com.playmonumenta.common.zones.ZoneNamespace;
import com.playmonumenta.structures.StructuresAPI;
import com.playmonumenta.structures.StructuresPlugin;
import com.playmonumenta.structures.events.StructureRespawnEvent;
import com.playmonumenta.structures.utils.MMLog;
import com.playmonumenta.structures.utils.MessagingUtils;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.world.block.BlockType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;

public class RespawningStructure implements Comparable<RespawningStructure> {
	public static class StructureBounds {
		public Vector mLowerCorner;
		public Vector mUpperCorner;

		public StructureBounds(Vector lowerCorner, Vector upperCorner) {
			mLowerCorner = Vector.getMinimum(lowerCorner, upperCorner);
			mUpperCorner = Vector.getMaximum(lowerCorner, upperCorner);
		}

		public boolean within(Vector vec) {
			return vec.getBlockX() >= mLowerCorner.getBlockX() && vec.getBlockX() <= mUpperCorner.getBlockX() &&
				vec.getBlockY() >= mLowerCorner.getBlockY() && vec.getBlockY() <= mUpperCorner.getBlockY() &&
				vec.getBlockZ() >= mLowerCorner.getBlockZ() && vec.getBlockZ() <= mUpperCorner.getBlockZ();
		}
	}

	private enum NearbyState {
		UNKNOWN,
		PLAYER_WITHIN,
		NO_PLAYER_WITHIN
	}

	// Minimum respawn timer value while players are inside a POI to prevent immediate respawns when leaving
	private static final int MIN_TICKS_LEFT_WITH_PLAYERS_INSIDE = 20 * 10;

	private final World mWorld;
	private final Random mRandom;

	protected String mConfigLabel;        // The label used to modify this structure via commands
	private final String mName;                 // What the pretty name of the structure is
	private final Vector mLoadPos;              // Where it will be loaded
	private StructureBounds mInnerBounds; // The bounding box for the structure itself
	private StructureBounds mOuterBounds; // The bounding box for the nearby area around the structure
	private final int mExtraRadius;             // Radius around the structure that still gets messages
	private int mTicksLeft;               // How many ticks remaining until respawn
	private int mRespawnTime;             // How many ticks between respawns
	private @Nullable String mPostRespawnCommand;   // Command run via the console after respawning structure
	private boolean mForcedRespawn;       // Was this set to have a forced respawn via compass
	private NearbyState mPlayerNearbyLastTick; // Was there a player nearby last tick while respawn time was < 0?
	private boolean mConquered;           // Is the POI conquered
	private @Nullable UUID mLastPlayerRespawn; // Player who last forced a respawn
	private int mTimesPlayerSpawned;      // How many times in a row it's been reset through conquered or force respawn

	/**
	 * A block set of structure void blocks in this structure. Coordinates are relative to the structure, e.g. (0,0,0) is the lowest (x,y,z) block in the structure.
	 */
	private @Nullable BlockSet mStructureVoidBlocks = null;

	// Path String -> BlockArrayClipboard maps
	private final List<String> mGenericVariants = new ArrayList<>();
	private final List<String> mSpecialVariants = new ArrayList<>();

	// Which structure will be spawned next
	// If this is null, one of the genericVariants will be chosen randomly
	// If this is a path, it must be one of mSpecialVariants (not in generic variants!)
	private @Nullable String mNextRespawnPath;

	// Which variant is currently spawned
	// Used to select and remake the correct spawnerBreakTrigger
	private @Nullable String mCurrentPath;

	// Represents the currently active spawner break trigger
	// If this is non-null, then some action happens when players break some number of spawners
	private @Nullable SpawnerBreakTrigger mSpawnerBreakTrigger;

	// The default spawner config, use if no variant specific config is provided
	private @Nullable Map<String, Object> mDefaultSpawnerBreakConfig;
	// The map of variant specific configs
	private final Map<String, Map<String, Object>> mVariantSpawnerBreakConfigs =
		new LinkedHashMap<>();

	@Override
	public int compareTo(RespawningStructure other) {
		return mConfigLabel.compareTo(other.mConfigLabel);
	}

	public static CompletableFuture<RespawningStructure> fromConfig(StructuresPlugin plugin, World world, String configLabel,
	                                                               ConfigurationSection config, @Nullable ConfigurationSection shardState) {
		CompletableFuture<RespawningStructure> future = new CompletableFuture<>();

		try {
			if (!config.isString("name")) {
				throw new Exception("Invalid name");
			} else if (!config.isList("structure_paths")) {
				throw new Exception("Invalid structure_paths");
			} else if (!config.isInt("x")) {
				throw new Exception("Invalid x value");
			} else if (!config.isInt("y")) {
				throw new Exception("Invalid y value");
			} else if (!config.isInt("z")) {
				throw new Exception("Invalid z value");
			} else if (!config.isInt("respawn_period")) {
				throw new Exception("Invalid respawn_period value");
			} else if (!config.isInt("extra_detection_radius")) {
				throw new Exception("Invalid extra_detection_radius value");
			}

			String postRespawnCommand = null;
			if (config.isString("post_respawn_command")) {
				postRespawnCommand = config.getString("post_respawn_command");
			}

			List<String> specialPaths = null;
			if (config.isList("structure_special_paths")) {
				specialPaths = config.getStringList("structure_special_paths");
			}

			// Runtime state from shard_state.yml, with defaults for fresh/missing state
			int ticksLeft = shardState != null && shardState.isInt("ticks_until_respawn")
				? shardState.getInt("ticks_until_respawn") : 0;

			String nextRespawnPath = shardState != null && shardState.isString("next_respawn_path")
				? shardState.getString("next_respawn_path") : null;

			List<String> genericPaths = config.getStringList("structure_paths");

			if (genericPaths.isEmpty()) {
				throw new Exception("No structures specified for '" + configLabel + "'");
			}

			String currentPath = shardState != null && shardState.isString("current_path")
				? shardState.getString("current_path")
				: genericPaths.getFirst();

			// default spawner break config to fall back on
			@Nullable Map<String, Object> defaultSpawnerBreakConfig = null;
			if (config.getConfigurationSection("spawner_break_trigger") != null) {
				defaultSpawnerBreakConfig = configToMap(config.getConfigurationSection("spawner_break_trigger"));
			}

			// additionally assign the variant spawner map here
			@Nullable Map<String, Map<String, Object>> variantSpawnerBreakConfig = new LinkedHashMap<>();
			if (config.isConfigurationSection("variant_spawner_break_triggers")) {
				ConfigurationSection variantSpawnerBreakSection = config.getConfigurationSection("variant_spawner_break_triggers");
				if (variantSpawnerBreakSection != null) {
					for (String key: variantSpawnerBreakSection.getKeys(false)) {
						variantSpawnerBreakConfig.put(key, configToMap(variantSpawnerBreakSection.getConfigurationSection(key)));
					}
				}
			}

			return withParameters(plugin, world, config.getInt("extra_detection_radius"), configLabel,
					config.getString("name"), genericPaths,
					new Vector(config.getInt("x"), config.getInt("y"), config.getInt("z")),
					config.getInt("respawn_period"), ticksLeft,
					postRespawnCommand, specialPaths, nextRespawnPath, currentPath,
					defaultSpawnerBreakConfig, variantSpawnerBreakConfig).thenApply(structure -> {
					// make sure the spawner_count_remaining is updated
					if (shardState != null && shardState.isInt("spawner_count_remaining")
						&& structure.mSpawnerBreakTrigger != null) {
						int remaining = shardState.getInt("spawner_count_remaining");

						if (remaining >= 0 && remaining <= structure.mSpawnerBreakTrigger.mSpawnerCount) {
							structure.mSpawnerBreakTrigger.mSpawnerCountRemaining = remaining;
						} else {
							MMLog.warning("Invalid spawner_count_remaining for structure '" + configLabel + "'");
						}
					}
					return structure;
				});
		} catch (Exception ex) {
			future.completeExceptionally(ex);
			return future;
		}
	}

	public static CompletableFuture<RespawningStructure> withParameters(
		StructuresPlugin plugin,
		World world,
		int extraRadius,
		String configLabel,
		String name,
		List<String> genericPaths,
		Vector loadPos,
		int respawnTime,
		int ticksLeft,
		@Nullable String postRespawnCommand,
		@Nullable List<String> specialPaths,
		@Nullable String nextRespawnPath,
		@Nullable String currentPath,
		@Nullable Map<String, Object> defaultSpawnerBreakConfig,
		@Nullable Map<String, Map<String, Object>> variantSpawnerBreakConfigs
	) {

		CompletableFuture<RespawningStructure> future = new CompletableFuture<>();

		try {
			if (respawnTime < 200) {
				throw new Exception("Minimum respawn_period value is 200 ticks");
			}

			RespawningStructure structure = new RespawningStructure(world, extraRadius,
				configLabel, name, genericPaths,
				loadPos, respawnTime, ticksLeft,
				postRespawnCommand,
				nextRespawnPath, currentPath,
				defaultSpawnerBreakConfig, variantSpawnerBreakConfigs);

			// Load the first schematic to get its size and structure void blocks, scanning it on the async thread that loaded it
			return StructuresAPI.loadStructure(structure.mGenericVariants.get(0), (clipboard) -> {
				// TODO: Add a check that these are all the same size

				// Determine structure size
				Region clipboardRegion = clipboard.getRegion().clone();
				BlockVector3 structureSize = clipboardRegion.getMaximumPoint().subtract(clipboardRegion.getMinimumPoint());

				// Create a bounding box for the structure itself, plus a slightly larger box to notify nearby players
				structure.mInnerBounds = new StructureBounds(structure.mLoadPos, structure.mLoadPos.clone().add(new Vector(structureSize.x(), structureSize.y(), structureSize.z())));
				Vector extraRadiusVec = new Vector(structure.mExtraRadius, structure.mExtraRadius, structure.mExtraRadius);
				structure.mOuterBounds = new StructureBounds(structure.mInnerBounds.mLowerCorner.clone().subtract(extraRadiusVec),
					structure.mInnerBounds.mUpperCorner.clone().add(extraRadiusVec));

				// save locations of structure void blocks
				int size1 = 1 + (Math.max(clipboard.getDimensions().x(), Math.max(clipboard.getDimensions().y(), clipboard.getDimensions().z())) >> 4);
				MemBlockSet structureVoidBlocks = new MemBlockSet(size1, 0, 0, 0, 32);
				BlockType structureVoid = BlockType.REGISTRY.get("minecraft:structure_void");
				if (structureVoid != null) {
					BlockVector3 minimumPoint = clipboard.getMinimumPoint();
					BlockVector3 dimensions = clipboard.getDimensions();
					// Positions in the set are relative to the clipboard's minimum point
					for (int y = 0; y < dimensions.y(); y++) {
						for (int z = 0; z < dimensions.z(); z++) {
							for (int x = 0; x < dimensions.x(); x++) {
								if (structureVoid.equals(clipboard.getBlock(x + minimumPoint.x(), y + minimumPoint.y(), z + minimumPoint.z()).getBlockType())) {
									structureVoidBlocks.add(x, y, z);
								}
							}
						}
					}
				} else {
					MMLog.warning("Cannot find minecraft:structure_void in registry");
				}
				structure.mStructureVoidBlocks = structureVoidBlocks;

				clipboard.close();

				return structure;
			}).thenApply((loadedStructure) -> {
				if (specialPaths != null) {
					loadedStructure.mSpecialVariants.addAll(specialPaths);
				}

				loadedStructure.registerZone();

				return loadedStructure;
			});
		} catch (Exception ex) {
			future.completeExceptionally(ex);
			return future;
		}
	}

	private RespawningStructure(World world,
								int extraRadius,
								String configLabel,
								String name,
								List<String> genericPaths,
								Vector loadPos,
								int respawnTime,
								int ticksLeft,
								@Nullable String postRespawnCommand,
								@Nullable String nextRespawnPath,
								@Nullable String currentPath,
								@Nullable Map<String, Object> defaultSpawnerBreakConfig,
								@Nullable Map<String, Map<String, Object>> variantSpawnerBreakConfigs) {
		mWorld = world;
		mRandom = new Random();
		mConfigLabel = configLabel;
		mName = name;
		mLoadPos = loadPos;
		mExtraRadius = extraRadius;
		mRespawnTime = respawnTime;
		mTicksLeft = ticksLeft;
		mPostRespawnCommand = postRespawnCommand;
		mSpawnerBreakTrigger = null;
		mCurrentPath = currentPath;
		mDefaultSpawnerBreakConfig = defaultSpawnerBreakConfig;
		if (variantSpawnerBreakConfigs != null) {
			mVariantSpawnerBreakConfigs.putAll(variantSpawnerBreakConfigs);
		}
		setCurrentSpawnerBreakTrigger(mCurrentPath);
		mForcedRespawn = false;
		mPlayerNearbyLastTick = NearbyState.UNKNOWN;
		mConquered = false;
		mLastPlayerRespawn = null;
		mTimesPlayerSpawned = 0;

		mGenericVariants.addAll(genericPaths);

		// Temporary values to be overwritten on first load
		Vector origin = new Vector(0, 0, 0);
		StructureBounds invalidBounds = new StructureBounds(origin, origin);
		mInnerBounds = invalidBounds;
		mOuterBounds = invalidBounds;

		// Set the next respawn path (or not if null)
		activateSpecialStructure(nextRespawnPath);
	}

	public String getInfoString() {
		return "name='" + mName + "' pos=(" + mLoadPos.getBlockX() + " " +
			mLoadPos.getBlockY() + " " + mLoadPos.getBlockZ() +
			") paths={" + String.join(" ", mGenericVariants) + "} period=" + mRespawnTime + " ticksLeft=" +
			mTicksLeft +
			(mPostRespawnCommand == null ? "" : " respawnCmd='" + mPostRespawnCommand + "'") +
			(mSpecialVariants.isEmpty() ? "" : " specialPaths={" + String.join(" ", mSpecialVariants) + "}") +
			(mSpawnerBreakTrigger == null ? "" : " spawnerTrigger={" + mSpawnerBreakTrigger.getInfoString() + "}");
	}

	public void activateSpecialStructure(@Nullable String nextRespawnPath) {
		//TODO: There needs to be a better way to register special versions!
		if (nextRespawnPath != null && !mSpecialVariants.contains(nextRespawnPath)) {
			mSpecialVariants.add(nextRespawnPath);
		}
		//TODO: Check that this structure is the same size!

		mNextRespawnPath = nextRespawnPath;
	}

	private void setCurrentSpawnerBreakTrigger(@Nullable String path) {
		Map<String, Object> config =
			mVariantSpawnerBreakConfigs.getOrDefault(
				path,
				mDefaultSpawnerBreakConfig
			);

		if (config == null) {
			mSpawnerBreakTrigger = null;
			return;
		}

		try {
			mSpawnerBreakTrigger = SpawnerBreakTrigger.fromConfig(config);
		} catch (Exception e) {
			MMLog.severe("Error when setting new spawner break trigger: " + e.getMessage());
			mSpawnerBreakTrigger = null;
		}
	}

	public void respawn() {
		final String respawnPath;

		if (mNextRespawnPath == null) {
			// No specified next path - pick a generic one at random
			respawnPath = mGenericVariants.get(mRandom.nextInt(mGenericVariants.size()));
		} else {
			// Next path was specified - use it
			respawnPath = mNextRespawnPath;

			// Go back to generic versions after spawning this once
			mNextRespawnPath = null;
		}

		mPlayerNearbyLastTick = NearbyState.UNKNOWN;

		mTicksLeft = mRespawnTime;

		// If we are tracking spawners for this structure, reset the count
		/*
		if (mSpawnerBreakTrigger != null) {
			mSpawnerBreakTrigger.resetCount();
		}
		 */

		if (!mForcedRespawn) {
			mLastPlayerRespawn = null;
		}

		if (mConquered) {
			mTimesPlayerSpawned++;
		} else {
			mTimesPlayerSpawned = 0;
		}

		mForcedRespawn = false;
		mConquered = false;

		StructuresAPI.loadAndPasteStructure(respawnPath, new Location(mWorld, mLoadPos.getBlockX(), mLoadPos.getBlockY(), mLoadPos.getBlockZ()), true, false).whenComplete((unused, exception) -> {
			if (exception != null) {
				MMLog.severe("Failed to respawn structure '" + mConfigLabel + "'", exception);
			} else {
				mCurrentPath = respawnPath;
				setCurrentSpawnerBreakTrigger(respawnPath);
				StructureRespawnEvent event = new StructureRespawnEvent(this, mForcedRespawn, mConquered);
				Bukkit.getPluginManager().callEvent(event);
				if (mPostRespawnCommand != null) {
					Bukkit.getServer().dispatchCommand(Bukkit.getConsoleSender(), mPostRespawnCommand);
				}
			}
		});
	}

	public void forcedRespawn(Player player, boolean ignoreDefaultSpawnerCount) {
		if (!isNearby(player)) {
			player.sendMessage(Component.text("You must be nearby the POI to force its respawn.", NamedTextColor.RED, TextDecoration.BOLD));
			return;
		}

		if (mForcedRespawn) {
			player.sendMessage(Component.text(mName + " is already forced to respawn!", NamedTextColor.RED, TextDecoration.BOLD));
		} else {
			if (isConquered() || ignoreDefaultSpawnerCount) {
				if (player.getUniqueId().equals(mLastPlayerRespawn)) {
					player.sendMessage(Component.text("You cannot force a POI to respawn twice in a row.", NamedTextColor.RED, TextDecoration.BOLD));
				} else {
					mLastPlayerRespawn = player.getUniqueId();
					mForcedRespawn = true;
					if (mTicksLeft < 2 * 60 * 20) {
						mTicksLeft = 2 * 60 * 20;
						for (Player p : mWorld.getPlayers()) {
							if (isNearby(p)) {
								p.sendMessage(Component.text(mName + " will forcibly respawn in 2 minutes (timer set)", NamedTextColor.RED, TextDecoration.BOLD));
							}
						}
					} else {
						int minutesLeft = mTicksLeft / (60 * 20);
						for (Player p : mWorld.getPlayers()) {
							if (isNearby(p)) {
								p.sendMessage(Component.text(mName + " will forcibly respawn in "
									+ minutesLeft + " minutes!", NamedTextColor.RED, TextDecoration.BOLD));
							}
						}
					}
				}
			} else {
				player.sendMessage(Component.text("You cannot force a respawn on a Point of Interest that has not been conquered!", NamedTextColor.RED, TextDecoration.BOLD));
			}
		}
	}

	public void tellRespawnTime(Player player) {
		Component message = Component.text(
			mTicksLeft <= MIN_TICKS_LEFT_WITH_PLAYERS_INSIDE && !mForcedRespawn && mNextRespawnPath == null
				? mName + " will respawn once all players have left the area."
				: mName + " is respawning in " + MessagingUtils.durationToString(mTicksLeft) + (mForcedRespawn || mNextRespawnPath != null ? "" : " once all players have left the area."),
			mTicksLeft <= 600 ? NamedTextColor.RED : NamedTextColor.GREEN
		).decorate(TextDecoration.BOLD);

		boolean within = isWithin(player);
		if (within) {
			message = message.append(Component.text(" [Within]"));
		}

		if (mForcedRespawn || mNextRespawnPath != null) {
			message = message.append(Component.text(" [Forced Respawn]", NamedTextColor.RED).decorate(TextDecoration.BOLD));
		}

		player.sendMessage(message);
		if (within) {
			long otherPlayersWithin = player.getWorld().getPlayers().stream()
				.filter(p -> p != player && isWithin(p) && p.getGameMode() != GameMode.SPECTATOR && p.getGameMode() != GameMode.CREATIVE)
				.count();
			if (otherPlayersWithin > 0) {
				player.sendMessage(Component.text((otherPlayersWithin == 1 ? "There is one other player here." : "There are " + otherPlayersWithin + " other players here."), NamedTextColor.AQUA).decoration(TextDecoration.BOLD, false));
			}
		}
		if (mConquered && !mForcedRespawn) {
			player.sendMessage(Component.text("[Force " + mName + " to respawn]", NamedTextColor.LIGHT_PURPLE)
				.clickEvent(ClickEvent.runCommand("/compassrespawn " + mConfigLabel)));
		}
	}

	public int getTicksLeft() {
		return mTicksLeft;
	}

	public boolean isNearby(Player player) {
		return isNearby(player.getLocation());
	}

	public boolean isNearby(Location location) {
		return mWorld.equals(location.getWorld()) && mOuterBounds.within(location.toVector());
	}

	public boolean isWithin(Player player) {
		return isWithin(player.getLocation());
	}

	public boolean isWithin(Location location) {
		Vector playerLoc = location.toVector();
		return mWorld.equals(location.getWorld()) && mInnerBounds.within(playerLoc)
			&& (mStructureVoidBlocks == null || !mStructureVoidBlocks.contains(playerLoc.getBlockX() - mInnerBounds.mLowerCorner.getBlockX(),
			playerLoc.getBlockY() - mInnerBounds.mLowerCorner.getBlockY(), playerLoc.getBlockZ() - mInnerBounds.mLowerCorner.getBlockZ()));
	}

	public void tellRespawnTimeIfNearby(Player player) {
		if (isNearby(player)) {
			tellRespawnTime(player);
		}
	}

	public void setRespawnTimer(int ticksUntilRespawn) {
		if (ticksUntilRespawn <= 0) {
			mForcedRespawn = true;
			respawn();
		} else {
			mTicksLeft = ticksUntilRespawn;
		}
	}

	public void setRespawnTimerPeriod(int ticksUntilRespawn) {
		mRespawnTime = ticksUntilRespawn;
	}

	public void setPostRespawnCommand(@Nullable String postRespawnCommand) {
		mPostRespawnCommand = postRespawnCommand;
	}

	public Map<String, Object> getConfig() {
		Map<String, Object> configMap = new LinkedHashMap<>();
		configMap.put("name", mName);
		configMap.put("structure_paths", mGenericVariants);
		configMap.put("x", mLoadPos.getBlockX());
		configMap.put("y", mLoadPos.getBlockY());
		configMap.put("z", mLoadPos.getBlockZ());
		configMap.put("extra_detection_radius", mExtraRadius);
		configMap.put("respawn_period", mRespawnTime);
		if (mPostRespawnCommand != null) {
			configMap.put("post_respawn_command", mPostRespawnCommand);
		}
		if (!mSpecialVariants.isEmpty()) {
			configMap.put("structure_special_paths", mSpecialVariants);
		}
		/*
		if (mSpawnerBreakTrigger != null) {
			configMap.put("spawner_break_trigger", mSpawnerBreakTrigger.getConfig());
		}
		*/
		if (mDefaultSpawnerBreakConfig != null) {
			configMap.put("spawner_break_trigger", mDefaultSpawnerBreakConfig);
		}
		if (!mVariantSpawnerBreakConfigs.isEmpty()) {
			configMap.put(
				"variant_spawner_break_triggers",
				mVariantSpawnerBreakConfigs
			);
		}
		return configMap;
	}

	private static Map<String, Object> configToMap(ConfigurationSection config) {
		Map<String, Object> map = new LinkedHashMap<>();
		if (config == null) {
			return map;
		}
		for (String key : config.getKeys(false)) {
			map.put(key, config.get(key));
		}
		return map;
	}

	public Map<String, Object> getShardState() {
		Map<String, Object> stateMap = new LinkedHashMap<>();
		stateMap.put("ticks_until_respawn", mTicksLeft);
		if (mNextRespawnPath != null) {
			stateMap.put("next_respawn_path", mNextRespawnPath);
		}
		// Need to store current path so mSpawnerBreakTrigger can be reconstructed.
		if (mCurrentPath != null) {
			stateMap.put("current_path", mCurrentPath);
		}
		if (mSpawnerBreakTrigger != null) {
			stateMap.put("spawner_count_remaining", mSpawnerBreakTrigger.mSpawnerCountRemaining);
		}
		return stateMap;
	}

	public void tick(int ticks) {
		if (!mName.isEmpty() &&
			((mTicksLeft >= 2400 && (mTicksLeft - ticks) < 2400) ||
				(mTicksLeft >= 600 && (mTicksLeft - ticks) < 600))) {
			for (Player player : mWorld.getPlayers()) {
				if (isNearby(player)) {
					tellRespawnTime(player);
				}
			}
		}

		boolean isPlayerNearby = false;
		boolean isPlayerWithin = false;
		for (Player player : mWorld.getPlayers()) {
			if (player.getGameMode() != GameMode.SPECTATOR) {
				if (isWithin(player)) {
					isPlayerNearby = true;
					isPlayerWithin = true;
					break;
				} else if (isNearby(player)) {
					isPlayerNearby = true;
					/* Don't break - another player might still be within */
				}
			}
		}

		boolean shouldRespawn = shouldRespawn(isPlayerNearby, isPlayerWithin);

		if (isPlayerWithin && !shouldRespawn) {
			// With players inside and no (forced) respawn happening, stop the timer before it gets to zero
			mTicksLeft = Math.max(MIN_TICKS_LEFT_WITH_PLAYERS_INSIDE, mTicksLeft - ticks);
		} else {
			mTicksLeft -= ticks;
		}

		if (mTicksLeft < 0) {
			mPlayerNearbyLastTick = isPlayerNearby ? NearbyState.PLAYER_WITHIN : NearbyState.NO_PLAYER_WITHIN;

			if (shouldRespawn) {
				respawn();
			}
		}
	}

	private boolean shouldRespawn(boolean isPlayerNearby, boolean isPlayerWithin) {
		boolean isAmped = mNextRespawnPath != null;
		/*
		 * To respawn, a player must be nearby (within the outer detection zone)
		 * AND one of the following conditions
		 */
		// The POI was force to respawn by a player
		// The POI is amplified for the next spawn
		// There was no player nearby last check (they teleported in)
		// There is no player within the POI itself, just nearby OR respawn is forced
		return isPlayerNearby &&
			(mForcedRespawn || // The POI was force to respawn by a player
				isAmped || // The POI is amplified for the next spawn
				mPlayerNearbyLastTick == NearbyState.NO_PLAYER_WITHIN || // There was no player nearby last check (they teleported in)
				!isPlayerWithin);
	}

	// This event is called every time a spawner is broken anywhere
	// Have to test that it was within this structure
	public void spawnerBreakEvent(Location loc) {
		// Only care about tracking spawners if there is a trigger
		if (mSpawnerBreakTrigger != null && mWorld.equals(loc.getWorld()) && mInnerBounds.within(loc.toVector())) {
			mSpawnerBreakTrigger.spawnerBreakEvent(this, loc);
		}
	}

	public void setSpawnerBreakTrigger(@Nullable SpawnerBreakTrigger trigger) {
		mDefaultSpawnerBreakConfig = trigger == null ? null : trigger.getConfig(); // We love ternary operators
	}

	public void setVariantSpawnerBreakTrigger(String path, @Nullable SpawnerBreakTrigger trigger) {
		if (trigger == null) {
			mVariantSpawnerBreakConfigs.remove(path);
		} else {
			mVariantSpawnerBreakConfigs.put(path, trigger.getConfig());
		}
	}

	public void conquerStructure() {
		if (mForcedRespawn) {
			// POI was already scheduled to respawn forcibly - conquering does nothing at this point, no reason to increase timer
			return;
		}

		// Count how long it took to conquer POI, only set to zero if greater than minimum respawn time
		int playerCausedDelay = mTimesPlayerSpawned * 5 * 60 * 20;
		mTicksLeft = Math.min(playerCausedDelay, (mRespawnTime / 2));

		int minutesLeft = mTicksLeft / (60 * 20);
		String minutesPlural = (minutesLeft > 1) ? "s" : "";

		mConquered = true;
		for (Player player : mWorld.getPlayers()) {
			if (player.getGameMode() != GameMode.SPECTATOR &&
				isNearby(player)) {
				if (mTicksLeft <= 0) {
					player.sendMessage(Component.text(mName + " has been conquered! It will respawn once all players leave the area.", NamedTextColor.GOLD, TextDecoration.BOLD));
				} else {
					player.sendMessage(Component.text(mName + " has been conquered! It will respawn in " +
						minutesLeft + " minute" + minutesPlural + "!", NamedTextColor.GOLD, TextDecoration.BOLD));
				}
			}
		}
	}

	public boolean isConquered() {
		return mConquered;
	}

	public boolean isForced() {
		return mForcedRespawn;
	}

	public void undoForce() {
		mForcedRespawn = false;
	}

	public int getRespawnTime() {
		return mRespawnTime;
	}

	public World getWorld() {
		return mWorld;
	}

	public StructureBounds getInnerBounds() {
		return mInnerBounds;
	}

	public StructureBounds getOuterBounds() {
		return mOuterBounds;
	}

	public int getSpawnerCount() {
		return mSpawnerBreakTrigger != null ? mSpawnerBreakTrigger.mSpawnerCount : -1;
	}

	public int getSpawnerRemaining() {
		return mSpawnerBreakTrigger != null ? mSpawnerBreakTrigger.mSpawnerCountRemaining : -1;
	}

	public String getSpawnerInfoString() {
		return mSpawnerBreakTrigger != null ? mSpawnerBreakTrigger.getInfoString() : "";
	}

	/**
	 * The display name of this structure
	 */
	public String getName() {
		return mName;
	}

	/**
	 * The label of this structure, e.g. used in commands
	 */
	public String getConfigLabel() {
		return mConfigLabel;
	}

	public void registerZone() {
		RespawnManager respawnManager = StructuresPlugin.getRespawnManager();
		ZoneNamespace zoneNamespaceInside = respawnManager.mZoneNamespaceInside;
		ZoneNamespace zoneNamespaceNearby = respawnManager.mZoneNamespaceNearby;

		Zone insideZone = new Zone(
			zoneNamespaceInside,
			Pattern.quote(mWorld.getName()),
			mInnerBounds.mLowerCorner.clone(),
			mInnerBounds.mUpperCorner.clone(),
			mName,
			new LinkedHashSet<>()
		);
		Zone nearbyZone = new Zone(
			zoneNamespaceNearby,
			Pattern.quote(mWorld.getName()),
			mOuterBounds.mLowerCorner.clone(),
			mOuterBounds.mUpperCorner.clone(),
			mName,
			new LinkedHashSet<>()
		);
		zoneNamespaceInside.addZone(insideZone);
		zoneNamespaceNearby.addZone(nearbyZone);

		respawnManager.registerRespawningStructureZone(insideZone, this);
		respawnManager.registerRespawningStructureZone(nearbyZone, this);
	}
}
