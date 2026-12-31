package com.playmonumenta.worlds.adapters;

import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.IOException;
import org.jetbrains.annotations.Nullable;

/**
 * An open region file. Takes world chunk coordinates, but they have to be inside this file's 32x32 chunks.
 * Any others would silently hit the wrong chunk.
 * <p>
 * Only write chunks that you changed, because writing one compresses it again.
 */
public interface RegionAccess extends AutoCloseable {
	/** Returns null if this file doesn't have the chunk, or if the chunk is too damaged to read */
	@Nullable ReadWriteNBT readChunk(int chunkX, int chunkZ) throws IOException;

	void writeChunk(int chunkX, int chunkZ, ReadWriteNBT chunk) throws IOException;

	@Override
	void close() throws IOException;
}
