package com.playmonumenta.worlds.paper;

import com.playmonumenta.worlds.adapters.RegionAccess;
import com.playmonumenta.worlds.common.MMLog;
import de.tr7zw.nbtapi.NBTType;
import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*
 * Copies a region/ or entities/ folder and gives the entities in the copy new UUIDs.
 *
 * All files are copied first, and then the chunks that need it are changed in the copy. That way the template is
 * never opened for writing, and chunks without any UUIDs stay exactly as they were.
 */
public final class RegionFileRewriter {
	private static final int REGION_WIDTH = 32;
	private static final int CHUNK_COUNT = REGION_WIDTH * REGION_WIDTH;
	private static final Pattern REGION_FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

	// The files in entities/ and region/ have the same names and format, so you can't tell them apart without the folder
	public enum RegionKind {
		ENTITIES,
		REGION
	}

	private RegionFileRewriter() {
	}

	public static void copyWithNewUuids(Path srcDir, Path dstDir, RegionKind kind) throws IOException {
		Files.createDirectories(dstDir);
		// Not just the .mca files, because a chunk that is too big for its region file is in a c.<x>.<z>.mcc file next to it
		List<Path> regionFiles = new ArrayList<>();
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(srcDir)) {
			for (Path entry : entries) {
				if (Files.isDirectory(entry)) {
					throw new IOException("Unexpected subdirectory in " + kind + " folder: " + entry);
				}
				Path target = dstDir.resolve(entry.getFileName().toString());
				Files.copy(entry, target);
				if (REGION_FILE.matcher(entry.getFileName().toString()).matches()) {
					regionFiles.add(target);
				}
			}
		}
		// Changing a chunk can add or delete .mcc files, so don't start before everything is copied
		for (Path regionFile : regionFiles) {
			regenerateFile(regionFile, kind);
		}
	}

	private static void regenerateFile(Path file, RegionKind kind) throws IOException {
		Matcher matcher = REGION_FILE.matcher(file.getFileName().toString());
		if (!matcher.matches()) {
			throw new IOException("Region file name does not encode coordinates: " + file);
		}
		int regionX = Integer.parseInt(matcher.group(1));
		int regionZ = Integer.parseInt(matcher.group(2));

		int rewritten = 0;
		int untouched = 0;
		try (RegionAccess region = WorldStorageAdapters.get().openRegion(file)) {
			for (int i = 0; i < CHUNK_COUNT; i++) {
				int chunkX = regionX * REGION_WIDTH + (i % REGION_WIDTH);
				int chunkZ = regionZ * REGION_WIDTH + (i / REGION_WIDTH);
				ReadWriteNBT chunk = region.readChunk(chunkX, chunkZ);
				if (chunk == null) {
					continue;
				}
				if (regenerateChunk(chunk, kind, file, chunkX, chunkZ)) {
					region.writeChunk(chunkX, chunkZ, chunk);
					rewritten++;
				} else {
					untouched++;
				}
			}
		}
		MMLog.trace("WorldCopier: region " + file.getFileName() + " rewritten=" + rewritten
			+ " untouched=" + untouched);
	}

	// Returns whether anything was changed
	private static boolean regenerateChunk(ReadWriteNBT chunk, RegionKind kind, Path file, int chunkX, int chunkZ)
		throws IOException {
		// Before 1.18 everything was inside "Level". Nothing here looks in there, so the entities would keep their old
		// UUIDs. A template that hasn't been loaded in years can still have chunks like that.
		if (chunk.hasTag("Level")) {
			throw new IOException("Chunk (" + chunkX + "," + chunkZ + ") in " + file
				+ " uses the pre-1.18 'Level' layout; load the template on a modern server to"
				+ " upgrade it before copying");
		}
		String listKey = kind == RegionKind.ENTITIES ? "Entities" : "block_entities";
		if (!chunk.hasTag(listKey) || chunk.getType(listKey) != NBTType.NBTTagList) {
			return false;
		}
		boolean modified = false;
		for (ReadWriteNBT entry : chunk.getCompoundList(listKey)) {
			modified |= kind == RegionKind.ENTITIES
				? EntityUuidRegenerator.regenerateEntity(entry)
				: EntityUuidRegenerator.regenerateBlockEntity(entry);
		}
		return modified;
	}
}
