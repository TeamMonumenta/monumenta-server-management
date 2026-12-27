package com.playmonumenta.worlds.paper;

import com.playmonumenta.redissync.MonumentaRedisSyncAPI;
import com.playmonumenta.redissync.data.ContentData;
import com.playmonumenta.worlds.common.MMLog;
import com.playmonumenta.worlds.common.utils.FileUtils;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.World.Environment;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

public class MonumentaWorldManagementAPI {

	private static String[] AVAILABLE_WORLDS_CACHE = new String[0];

	/** Same as {@link #isWorldAvailable}, but uses a cache and is fast enough for the main thread */
	public static boolean isCachedWorldAvailable(String worldName) {
		for (String name : AVAILABLE_WORLDS_CACHE) {
			if (name.equals(worldName)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether there is a world folder with this name. The world doesn't have to be loaded.
	 * <p>
	 * Slow because it reads the disk, so try to call it async
	 */
	public static boolean isWorldAvailable(String worldName) {
		File test = new File(worldName);
		return test.isDirectory() && new File(test, "level.dat").isFile();
	}

	/** Same as {@link #getAvailableWorlds}, but uses a cache and is fast enough for the main thread */
	public static String[] getCachedAvailableWorlds() {
		return AVAILABLE_WORLDS_CACHE;
	}

	/**
	 * Gets the names of all world folders, whether they are loaded or not. Also updates the cache about a tick later.
	 * <p>
	 * Slow because it reads the disk, so try to call it async
	 */
	public static String[] getAvailableWorlds() {
		File root = new File(".");
		String[] directories = root.list((current, name) -> {
			File test = new File(current, name);
			return test.isDirectory() && new File(test, "level.dat").isFile();
		});
		Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), () -> AVAILABLE_WORLDS_CACHE = directories);
		return directories;
	}

	/** Updates the cache on an async thread, which can take several ticks. Can be called from any thread */
	public static void refreshCachedAvailableWorlds() {
		Bukkit.getScheduler().runTaskAsynchronously(WorldManagementPlugin.getInstance(), MonumentaWorldManagementAPI::getAvailableWorlds);
	}

	/**
	 * Moves a player to the world where their content and instance score say they should be.
	 * <p>
	 * Saves the player first, and loads the world or creates it from a pregenerated instance if needed.
	 * This doesn't run the join or rejoin commands. Those only run when a player logs in.
	 * <p>
	 * Must be called from the main thread
	 * @throws Exception If the player can't be saved, or their world can't be loaded or created
	 */
	public static void sortWorld(Player player) throws Exception {
		WorldManagementListener listener;
		try {
			listener = WorldManagementListener.getInstance();
		} catch (RuntimeException ex) {
			throw new Exception("WorldManagementListener is not initialized", ex);
		}

		// Remember the player's previous world for later
		World oldWorld = player.getWorld();

		// Remembers where they are in the world they're leaving. Don't use Player#saveData here, because it doesn't save
		// advancements and stats, and rollbacks need every history list in redis to get a new entry.
		MonumentaRedisSyncAPI.savePlayer(player);

		World newWorld = listener.getSortWorld(player);
		MMLog.debug("MonumentaWorldManagementAPI.sortWorld(Player " + player.getName() + "): newWorld = " + newWorld.getName());

		ContentInfo info = WorldManagementPlugin.getContentInfo(player);
		MMLog.debug("MonumentaWorldManagementAPI.sortWorld(Player " + player.getName() + "): info = " + (info == null ? "null" : info.getContentName()));
		ContentData contentData = MonumentaRedisSyncAPI.getPlayerContentData(player);
		MMLog.debug("MonumentaWorldManagementAPI.sortWorld(Player " + player.getName() + "): contentData = " + (contentData == null ? "null" : contentData.getId()));
		World expectedContentWorld;
		try {
			expectedContentWorld = listener.getSortWorld(player, info);
		} catch (Exception ignored) {
			expectedContentWorld = null;
		}
		MMLog.debug("MonumentaWorldManagementAPI.sortWorld(Player " + player.getName() + "): expectedContentWorld = " + (expectedContentWorld == null ? "null" : expectedContentWorld.getName()));
		boolean processContentData = (
			WorldManagementPlugin.isSortByContent() && contentData != null && info != null &&
			contentData.getId().equals(info.getContentName()) &&
			expectedContentWorld != null && expectedContentWorld.getName().equals(newWorld.getName())
		);
		MMLog.debug("MonumentaWorldManagementAPI.sortWorld(Player " + player.getName() + "): processContentData = " + processContentData);

		CompletableFuture<Void> preprocessArrivalDataFuture;
		if (processContentData) {
			preprocessArrivalDataFuture = WorldManagementListener.getInstance().preprocessArrivalContentData(player, contentData, newWorld.getName(), true);
		} else {
			preprocessArrivalDataFuture = CompletableFuture.completedFuture(null);
		}
		preprocessArrivalDataFuture.whenComplete((ignored, ex) -> {
			if (ex != null) {
				MMLog.severe("Unable to set world arrival data for " + player.getName() + " on " + newWorld.getName(), ex);
			}

			// Where they last were in that world, or its spawn if they have never been there
			MonumentaRedisSyncAPI.getPlayerWorldData(player, newWorld).applyToPlayer(player);

			if (processContentData) {
				listener.processEphemeralContentData(player, contentData, oldWorld.getName());
			}
		});
	}

	/**
	 * Gets the specified world, loading and optionally creating it if needed.
	 * <p>
	 * Will always return a non-null world, or throw an exception if the request is not possible.
	 * <p>
	 * If world is already loaded will return it (fast).
	 * If world already exists but is not loaded, will load that world (slow, maybe a few ticks on good hardware).
	 * If world does not exist and templateName is not null, will rename a pregenerated world to that name and load it.
	 * <p>
	 * Must be called from the main thread.
	 *
	 * @param worldName    The world name to ensure is loaded
	 * @param templateName If not null, the template to use to create worldName if it does not exist
	 * @return The loaded world
	 * @throws Exception If the world could not be loaded or generated
	 */
	public static World ensureWorldLoaded(String worldName, @Nullable String templateName) throws Exception {
		WorldManagementPlugin plugin = WorldManagementPlugin.getInstance();
		if (plugin == null) {
			throw new Exception("MonumentaWorldManagement plugin is not loaded");
		}
		MMLog.debug("ensureWorldLoaded enter: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());

		World newWorld = Bukkit.getWorld(worldName);
		if (newWorld != null) {
			MMLog.debug("ensureWorldLoaded found existing unlocked: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());
			return newWorld;
		}

		MMLog.debug("ensureWorldLoaded world not loaded: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());

		//TODO Check redis to make sure world isn't loaded or created elsewhere

		File worldFolder = new File(worldName);
		if (worldFolder.isDirectory()) {
			MMLog.debug("ensureWorldLoaded folder exists: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());
		} else {
			if (templateName == null) {
				throw new Exception("World '" + worldName + "' does not exist and templateName is null");
			}

			plugin.getWorldGenerator().getWorldInstance(worldName, templateName);

			AVAILABLE_WORLDS_CACHE = Arrays.copyOf(AVAILABLE_WORLDS_CACHE, AVAILABLE_WORLDS_CACHE.length + 1);
			AVAILABLE_WORLDS_CACHE[AVAILABLE_WORLDS_CACHE.length - 1] = worldName;

			MMLog.debug("ensureWorldLoaded created new: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());
		}

		MMLog.debug("ensureWorldLoaded sync loadworld: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());
		newWorld = new WorldCreator(worldName).type(WorldType.NORMAL).generateStructures(false).environment(Environment.NORMAL).createWorld();

		MMLog.debug("ensureWorldLoaded loaded world: worldName=" + worldName + " templateName=" + templateName + " thread=" + Thread.currentThread().getName());

		if (newWorld == null) {
			throw new Exception("Failed to create world '" + worldName + "' - world is somehow null after creating which should never happen");
		}
		return newWorld;
	}

	public static CompletableFuture<Void> unloadWorld(String worldName) {
		CompletableFuture<Void> future = new CompletableFuture<>();
		WorldManagementListener listener;
		try {
			listener = WorldManagementListener.getInstance();
		} catch (RuntimeException ex) {
			future.completeExceptionally(new Exception("WorldManagementListener is not initialized", ex));
			return future;
		}

		World world = Bukkit.getWorld(worldName);
		if (world == null) {
			future.completeExceptionally(new Exception("World '" + worldName + "' is not loaded"));
			return future;
		}

		if (Bukkit.getWorlds().getFirst().equals(world)) {
			future.completeExceptionally(new Exception("Can't unload main world '" + worldName + "'"));
			return future;
		}

		//TODO Mark world as unloaded in redis

		if (!world.getPlayers().isEmpty()) {
			future.completeExceptionally(new Exception("Can't unload world '" + worldName + "' because there are still players in it"));
			return future;
		}

		// Dead players are missing from World.getPlayers() until they respawn, but not from Bukkit.getOnlinePlayers()
		for (final var tempPlayer : Bukkit.getOnlinePlayers()) {
			if (tempPlayer == null) {
				continue;
			}
			final var tempWorld = tempPlayer.getWorld();
			if (tempWorld.getName().equals(worldName)) {
				future.completeExceptionally(new Exception("Can't unload world '" + worldName + "' because there are still players in it (getOnlinePlayers check)"));
				return future;
			}
		}

		for (final var joiningPlayerWorldName : listener.mJoiningPlayerWorlds.values()) {
			if (worldName.equals(joiningPlayerWorldName)) {
				future.completeExceptionally(new Exception("Can't unload world '" + worldName + "' because a player is joining it"));
				return future;
			}
		}

		world.setKeepSpawnInMemory(false);
		for (Chunk chunk : world.getLoadedChunks()) {
			world.unloadChunkRequest(chunk.getX(), chunk.getZ());
		}

		if (Bukkit.unloadWorld(world, true)) {
			future.complete(null);
		} else {
			future.completeExceptionally(new Exception("Unloading world '" + worldName + "' failed, unknown reason"));
		}

		return future;
	}

	/**
	 * Copies a world that isn't loaded, and gives the entities in the copy new UUIDs.
	 * <p>
	 * Call this from the main thread. The copying is done async, and the future completes on the main thread.
	 */
	public static CompletableFuture<Void> copyWorld(String fromWorldName, String newWorldName) {
		CompletableFuture<Void> future = new CompletableFuture<>();

		if (isWorldAvailable(newWorldName)) {
			future.completeExceptionally(new Exception("World '" + newWorldName + "' already exists, this command is for creating new worlds"));
			return future;
		}

		if (!isWorldAvailable(fromWorldName)) {
			future.completeExceptionally(new Exception("Copy-from world '" + fromWorldName + "' does not exist"));
			return future;
		}

		if (Bukkit.getWorld(fromWorldName) != null) {
			future.completeExceptionally(new Exception("Copy-from world '" + fromWorldName + "' is already loaded, must unload it first"));
			return future;
		}

		Bukkit.getScheduler().runTaskAsynchronously(WorldManagementPlugin.getInstance(), () -> {
			// Rename it once it's finished, so that nobody can load a world that is still being copied
			File tempWorld = new File(newWorldName + ".generating");
			try {
				WorldCopier.copyWorldRegenUuids(new File(fromWorldName).toPath(), tempWorld.toPath());

				File finalWorld = new File(newWorldName);
				if (!tempWorld.renameTo(finalWorld)) {
					throw new IOException("Failed to move copied world '" + tempWorld + "' to '" + finalWorld + "'");
				}

				getAvailableWorlds(); // Update the cache

				Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), () -> future.complete(null));
			} catch (Exception ex) {
				if (tempWorld.exists()) {
					try {
						FileUtils.deleteRecursively(tempWorld.toPath());
					} catch (IOException cleanupEx) {
						MMLog.severe("Failed to clean up partial world copy '" + tempWorld + "'", cleanupEx);
					}
				}
				MMLog.severe("Failed to copy world", ex);
				// Callers use Bukkit in whenComplete(), so this has to be on the main thread too
				Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), () -> future.completeExceptionally(ex));
			}
		});

		return future;
	}

	/**
	 * Deletes a world that isn't loaded.
	 * <p>
	 * Call this from the main thread. The deleting is done async, and the future completes on the main thread.
	 */
	public static CompletableFuture<Void> deleteWorld(String worldName) {
		CompletableFuture<Void> future = new CompletableFuture<>();
		if (!isWorldAvailable(worldName)) {
			future.completeExceptionally(new Exception("Can't delete world '" + worldName + "' which either doesn't exist or is not a world"));
			return future;
		}

		World world = Bukkit.getWorld(worldName);
		if (world != null) {
			future.completeExceptionally(new Exception("Can't delete world '" + worldName + "' which is loaded"));
			return future;
		}

		Bukkit.getScheduler().runTaskAsynchronously(WorldManagementPlugin.getInstance(), () -> {
			try {
				// World folders normally aren't nested deeper than this, so if this one is, it may be something else
				final int maxDepth = 2;
				final Path rootPath = Paths.get(worldName);
				final int rootPathDepth = rootPath.getNameCount();
				try (Stream<Path> stream = Files.walk(rootPath)) {
					boolean tooManyLevels = stream.anyMatch((e) -> e.getNameCount() - rootPathDepth > maxDepth);
					if (tooManyLevels) {
						throw new Exception("Can't delete world '" + worldName + "' which has folder depth > " + maxDepth);
					}
				}

				// This doesn't follow symbolic links
				Files.walkFileTree(rootPath, new SimpleFileVisitor<>() {
				   @Override
				   public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					   Files.delete(file);
					   return FileVisitResult.CONTINUE;
				   }

				   @Override
				   public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
					   Files.delete(dir);
					   return FileVisitResult.CONTINUE;
				   }
				});

				getAvailableWorlds(); // Update the cache

				Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), () -> future.complete(null));
			} catch (Exception ex) {
				MMLog.severe("Failed to delete world", ex);
				// Callers use Bukkit in whenComplete(), so this has to be on the main thread too
				Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), () -> future.completeExceptionally(ex));
			}
		});

		return future;
	}
}
