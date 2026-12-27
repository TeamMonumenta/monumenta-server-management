package com.playmonumenta.worlds.adapters;

import de.tr7zw.nbtapi.NBT;
import de.tr7zw.nbtapi.NBTContainer;
import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import org.jetbrains.annotations.Nullable;

/*
 * For 1.20.4. The server loads and saves its own chunks with RegionFile too. That takes care of compression, and of
 * oversized chunks, which go into .mcc files next to the region file.
 */
public class WorldStorageAdapter_v1_20_R3 implements WorldStorageAdapter {
	@Override
	public RegionAccess openRegion(Path regionFile) throws IOException {
		return new RegionAccessImpl(regionFile);
	}

	@Override
	public ReadWriteNBT readNbtFile(Path file) throws IOException {
		return NBT.wrapNMSTag(NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()));
	}

	@Override
	public void writeNbtFile(Path file, ReadWriteNBT nbt) throws IOException {
		NbtIo.writeCompressed(unwrap(nbt), file);
	}

	// NBT-API is only a wrapper around Minecraft's CompoundTag, so that can be taken out again without converting anything
	private static CompoundTag unwrap(ReadWriteNBT nbt) {
		if (!(nbt instanceof NBTContainer container)) {
			throw new IllegalArgumentException("Expected a root NBT compound, got " + nbt.getClass().getName());
		}
		return (CompoundTag) container.getCompound();
	}

	private static final class RegionAccessImpl implements RegionAccess {
		private final RegionFile mRegionFile;

		private RegionAccessImpl(Path path) throws IOException {
			// With dsync (StandardOpenOption.DSYNC), every write waits until the data is really on the disk, so a crash
			// can't lose it. That's slow, and not needed here: if the server crashes while copying a world,
			// the unfinished copy is deleted and a new one is made.
			boolean dsync = false;
			mRegionFile = new RegionFile(path, path.getParent(), dsync);
		}

		@Override
		public @Nullable ReadWriteNBT readChunk(int chunkX, int chunkZ) throws IOException {
			try (DataInputStream in = mRegionFile.getChunkDataInputStream(new ChunkPos(chunkX, chunkZ))) {
				return in == null ? null : NBT.wrapNMSTag(NbtIo.read(in));
			}
		}

		@Override
		public void writeChunk(int chunkX, int chunkZ, ReadWriteNBT chunk) throws IOException {
			// Nothing is written to the file until the stream is closed
			try (DataOutputStream out = mRegionFile.getChunkDataOutputStream(new ChunkPos(chunkX, chunkZ))) {
				NbtIo.write(unwrap(chunk), out);
			}
		}

		@Override
		public void close() throws IOException {
			mRegionFile.close();
		}
	}
}
