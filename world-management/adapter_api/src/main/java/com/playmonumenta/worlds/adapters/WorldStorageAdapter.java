package com.playmonumenta.worlds.adapters;

import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.bukkit.World;

/*
 * Version-specific access to Minecraft's on-disk world storage.
 *
 * Everything about the Anvil container format - sector allocation, per-chunk compression types,
 * oversized chunks spilling to sibling .mcc files, header and timestamp layout - lives behind this
 * interface; callers see only chunk coordinates and NBT.
 *
 * Implementations are loaded reflectively by CraftBukkit version (see WorldStorageAdapters) and must
 * be named WorldStorageAdapter_<version> in this package with a public no-argument constructor.
 */
public interface WorldStorageAdapter {
	// Opens an existing region file (region/ or entities/) read-write for in-place chunk rewriting.
	// Must be pointed at a copy, never at a template that has to stay untouched.
	RegionAccess openRegion(Path regionFile) throws IOException;

	// Reads a gzip-compressed standalone NBT file, such as level.dat.
	ReadWriteNBT readNbtFile(Path file) throws IOException;

	// Writes a gzip-compressed standalone NBT file, such as level.dat.
	void writeNbtFile(Path file, ReadWriteNBT nbt) throws IOException;

	// One task for each chunk in memory, which does what the server's autosave does for that chunk.
	// They must run on the main thread and don't wait for the disk.
	List<Runnable> getChunkSaveTasks(World world);
}
