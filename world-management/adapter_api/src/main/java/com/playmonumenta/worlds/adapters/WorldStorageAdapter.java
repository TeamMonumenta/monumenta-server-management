package com.playmonumenta.worlds.adapters;

import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Reads and writes world files using Minecraft's own classes, so each Minecraft version needs its own implementation.
 * <p>
 * WorldStorageAdapters looks them up by name. They have to be called WorldStorageAdapter_v1_20_R3 (or whatever the
 * version is), be in this package and have a public constructor without arguments.
 */
public interface WorldStorageAdapter {
	/** Opens a file in region/ or entities/ for reading and writing. Only use this on a copy, never on the template itself. */
	RegionAccess openRegion(Path regionFile) throws IOException;

	/** Reads a gzipped NBT file such as level.dat */
	ReadWriteNBT readNbtFile(Path file) throws IOException;

	/** Writes a gzipped NBT file such as level.dat */
	void writeNbtFile(Path file, ReadWriteNBT nbt) throws IOException;
}
