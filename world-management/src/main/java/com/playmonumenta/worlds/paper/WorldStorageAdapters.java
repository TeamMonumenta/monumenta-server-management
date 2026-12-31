package com.playmonumenta.worlds.paper;

import com.playmonumenta.worlds.adapters.WorldStorageAdapter;
import com.playmonumenta.worlds.common.MMLog;
import de.tr7zw.nbtapi.NBT;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.Nullable;

/*
 * Finds the WorldStorageAdapter for this server's version, the same way MonumentaRedisSync finds its VersionAdapter
 */
public final class WorldStorageAdapters {
	private static @Nullable WorldStorageAdapter mAdapter = null;

	private WorldStorageAdapters() {
	}

	/** Throws if there is no adapter for this server's version */
	public static void load() {
		String packageName = Bukkit.getServer().getClass().getPackage().getName();
		String version = packageName.substring(packageName.lastIndexOf('.') + 1);
		try {
			Class<?> clazz = Class.forName("com.playmonumenta.worlds.adapters.WorldStorageAdapter_" + version);
			mAdapter = (WorldStorageAdapter) clazz.getConstructor().newInstance();
		} catch (ReflectiveOperationException | ClassCastException ex) {
			throw new IllegalStateException("No world storage adapter for server version " + version, ex);
		}
		// NBT-API sets itself up when it's first used. That isn't thread safe, so do it now and not in an async copy.
		NBT.preloadApi();
		MMLog.info("Loaded world storage adapter for " + version);
	}

	public static WorldStorageAdapter get() {
		WorldStorageAdapter adapter = mAdapter;
		if (adapter == null) {
			throw new IllegalStateException("World storage adapter has not been loaded");
		}
		return adapter;
	}
}
