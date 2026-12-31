package com.playmonumenta.worlds.paper;

import com.playmonumenta.worlds.common.MMLog;
import com.playmonumenta.worlds.common.utils.FileUtils;
import com.playmonumenta.worlds.paper.RegionFileRewriter.RegionKind;
import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/*
 * Copies a world folder and gives all entities new UUIDs, so the copy can be loaded at the same time as its template.
 * The world must not be loaded while it's being copied.
 *
 * Only copies level.dat, region/, entities/ and monumenta/. Everything else is left out with a warning, even if it's
 * something new that a later Minecraft version needs. That includes data/, so forceloaded chunks are lost. uid.dat has
 * to be left out, because Bukkit won't load two worlds that have the same one.
 */
public final class WorldCopier {
	private static final Set<String> UNMODIFIED_DIRS = Set.of("monumenta");

	private WorldCopier() {
	}

	/** Replaces dest if it exists, and deletes it again if the copy fails. Slow, call async. */
	public static void copyWorldWithNewUuids(Path source, Path dest) throws IOException {
		MMLog.trace("WorldCopier: copyWorldWithNewUuids source=" + source + " dest=" + dest);
		validateSingleDimension(source);

		// The server may have crashed during an earlier copy
		if (Files.exists(dest)) {
			FileUtils.deleteRecursively(dest);
		}
		try {
			Files.createDirectories(dest);
			try (DirectoryStream<Path> entries = Files.newDirectoryStream(source)) {
				for (Path entry : entries) {
					String name = entry.getFileName().toString();
					Path target = dest.resolve(name);
					if (Files.isDirectory(entry)) {
						if (name.equals("entities")) {
							RegionFileRewriter.copyWithNewUuids(entry, target, RegionKind.ENTITIES);
						} else if (name.equals("region")) {
							RegionFileRewriter.copyWithNewUuids(entry, target, RegionKind.REGION);
						} else if (UNMODIFIED_DIRS.contains(name)) {
							copyDirectory(entry, target);
						} else {
							MMLog.warning("WorldCopier: skipping non-whitelisted directory " + entry);
						}
					} else if (name.equals("level.dat")) {
						copyLevelDatWithNewName(entry, target, dest.getFileName().toString());
					} else {
						MMLog.warning("WorldCopier: skipping non-whitelisted file " + entry);
					}
				}
			}
			MMLog.trace("WorldCopier: copyWorldWithNewUuids completed for dest=" + dest);
		} catch (IOException | RuntimeException | Error ex) {
			MMLog.trace("WorldCopier: copyWorldWithNewUuids failed for dest=" + dest + ": " + ex);
			try {
				FileUtils.deleteRecursively(dest);
			} catch (IOException cleanupEx) {
				ex.addSuppressed(cleanupEx);
			}
			throw ex;
		}
	}

	// Only the dimension at the top of the folder is copied. Any others would be missing from the copy, so refuse those worlds.
	private static void validateSingleDimension(Path source) throws IOException {
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(source)) {
			for (Path entry : entries) {
				if (Files.isDirectory(entry)) {
					String name = entry.getFileName().toString();
					if (!name.equals("entities") && !name.equals("region")) {
						checkNoNestedMatches(entry, "entities", "region");
					}
				}
			}
		}
	}

	private static void checkNoNestedMatches(Path dir, String... names) throws IOException {
		Set<String> targets = Set.of(names);
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
			for (Path entry : entries) {
				if (Files.isDirectory(entry)) {
					if (targets.contains(entry.getFileName().toString())) {
						throw new IOException("Nested '" + entry.getFileName() + "' directory at " + entry
							+ "; multi-dimension/nested templates are not supported");
					}
					checkNoNestedMatches(entry, names);
				}
			}
		}
	}

	// Bukkit also sets LevelName to the folder name when it loads a world, so an old name here does no harm
	private static void copyLevelDatWithNewName(Path src, Path dst, String destWorldName) throws IOException {
		ReadWriteNBT nbt = WorldStorageAdapters.get().readNbtFile(src);
		nbt.getOrCreateCompound("Data").setString("LevelName", destWorldName);
		WorldStorageAdapters.get().writeNbtFile(dst, nbt);
	}

	private static void copyDirectory(Path srcDir, Path dstDir) throws IOException {
		Files.createDirectories(dstDir);
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(srcDir)) {
			for (Path entry : entries) {
				Path target = dstDir.resolve(entry.getFileName().toString());
				if (Files.isDirectory(entry)) {
					copyDirectory(entry, target);
				} else {
					Files.copy(entry, target);
				}
			}
		}
	}
}
