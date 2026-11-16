package com.playmonumenta.worlds.adapters;

import de.tr7zw.nbtapi.NBT;
import de.tr7zw.nbtapi.NBTContainer;
import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.jetbrains.annotations.Nullable;

/*
 * i know this name is wrong i know this is stupid bear with me i'll fix it later
 *
 *
 * World storage access for 26.1.2, implemented directly on the server's own Anvil classes.
 *
 * RegionFile is the same class the server uses to load and save chunks, so sector allocation,
 * compression and .mcc spilling are by construction what a running server expects.
 *
 * NBT-API wraps the native CompoundTag in place rather than copying it, so a chunk is decompressed
 * once on read and compressed once on write with no intermediate re-encoding.
 */
@SuppressWarnings("unused")
public class WorldStorageAdapter_craftbukkit implements WorldStorageAdapter {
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

	// NBT-API hands out a live view of the native tag; recovering it avoids a serialization round trip.
	private static CompoundTag unwrap(ReadWriteNBT nbt) {
		if (!(nbt instanceof NBTContainer container)) {
			throw new IllegalArgumentException("Expected a root NBT compound, got " + nbt.getClass().getName());
		}
		return (CompoundTag) container.getCompound();
	}

	private static final class RegionAccessImpl implements RegionAccess {
		private final RegionFile mRegionFile;

		private RegionAccessImpl(Path path) throws IOException {
			// Args:
			// - regionstorageinfo (TBD)
			// - path to region file
			// - path to the directory that oversized chunks spill into as c.<x>.<z>.mcc
			// - write synchronously (disabled because if a crash leaves something half-written
			//   we just delete and retry instead of trying to recover it, since this is only
			//   used for world copying before players ever get access to the chunks)

			// TODO: if we decide to make individual worlds "worlds" instead of dimensions,
			// TODO: most of this needs to change, this assumes a hardcoded path and that all
			// TODO: worlds are dimensions of the main world named `world`
			String world = "world";
			Matcher matcher = Pattern.compile("world/dimensions/minecraft/([a-zA-Z0-9_-]+)/([a-zA-Z0-9_-]+)/")
				.matcher(path.toString());
			String level = matcher.group(1);
			String type = matcher.group(2); // should be only ever `entities` or `region`
			if (level == null) {
				throw new IOException("Unable to find world name for path \"%s\"".formatted(path));
			}
			ResourceKey<Level> levelKey = ResourceKey.create(Registries.DIMENSION, new ResourceLocation("minecraft:" + level));
			RegionStorageInfo info = new RegionStorageInfo("world", levelKey, type);
			mRegionFile = new RegionFile(path, path.getParent(), false);
		}

		@Override
		public @Nullable ReadWriteNBT readChunk(int chunkX, int chunkZ) throws IOException {
			try (DataInputStream in = mRegionFile.getChunkDataInputStream(new ChunkPos(chunkX, chunkZ))) {
				return in == null ? null : NBT.wrapNMSTag(NbtIo.read(in));
			}
		}

		@Override
		public void writeChunk(int chunkX, int chunkZ, ReadWriteNBT chunk) throws IOException {
			// Closing the stream is what commits the chunk to the region file.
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
