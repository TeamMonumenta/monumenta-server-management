package com.playmonumenta.structures.commands;

import com.fastasyncworldedit.core.jnbt.streamer.StreamDelegate;
import com.playmonumenta.structures.StructuresPlugin;
import com.playmonumenta.structures.utils.MMLog;
import com.sk89q.jnbt.NBTInputStream;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.extension.platform.Capability;
import dev.jorel.commandapi.CommandAPICommand;
import dev.jorel.commandapi.CommandPermission;
import dev.jorel.commandapi.arguments.TextArgument;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.Nullable;

/*
 * Lists the structures saved at an older DataVersion than the server's, which FAWE upgrades every time they are loaded.
 * Re-saving them from their copy in game brings them up to date.
 */
public class ListStructureVersions {
	private static final String EXTENSION = ".schematic";

	public static void register() {
		TextArgument folderArg = new TextArgument("folder");

		new CommandAPICommand("liststructureversions")
				.withPermission(CommandPermission.fromString("monumenta.structures"))
				.withOptionalArguments(folderArg)
				.executes((sender, args) -> {
					list(sender, args.getByArgument(folderArg));
				})
				.register();
	}

	private static void list(CommandSender sender, @Nullable String folder) {
		StructuresPlugin plugin = StructuresPlugin.getInstance();
		Path base = plugin.getDataFolder().toPath().resolve("structures");
		Path root = folder == null ? base : base.resolve(folder).normalize();
		if (!root.startsWith(base) || !Files.isDirectory(root)) {
			sender.sendMessage(Component.text("No such folder: " + root, NamedTextColor.RED));
			return;
		}
		int current = WorldEdit.getInstance().getPlatformManager().queryCapability(Capability.WORLD_EDITING).getDataVersion();

		Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
			List<String> outdated = new ArrayList<>();
			int total = 0;
			try (Stream<Path> files = Files.walk(root, FileVisitOption.FOLLOW_LINKS)) {
				for (Path file : files.filter(p -> p.toString().endsWith(EXTENSION)).sorted().toList()) {
					total++;
					String name = base.relativize(file).toString();
					name = name.substring(0, name.length() - EXTENSION.length());
					try {
						int version = dataVersion(file);
						if (version < current) {
							outdated.add(name + " " + (version < 0 ? "none" : version));
						}
					} catch (IOException ex) {
						MMLog.warning("Failed to read DataVersion of " + file + ": " + ex.getMessage());
						outdated.add(name + " unreadable");
					}
				}
			} catch (IOException ex) {
				MMLog.severe("Failed to list structure versions", ex);
				Bukkit.getScheduler().runTask(plugin, () -> sender.sendMessage(Component.text("Failed: " + ex.getMessage(), NamedTextColor.RED)));
				return;
			}

			final int checked = total;
			Bukkit.getScheduler().runTask(plugin, () -> {
				for (String line : outdated) {
					sender.sendMessage(line);
				}
				sender.sendMessage(Component.text(outdated.size() + " of " + checked + " structures are older than DataVersion " + current, NamedTextColor.GOLD));
			});
		});
	}

	@SuppressWarnings("removal")
	private static int dataVersion(Path file) throws IOException {
		int[] version = {-1};
		StreamDelegate root = new StreamDelegate();
		root.add("Schematic").add("DataVersion").withInt((i, v) -> version[0] = v);
		try (InputStream in = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)));
			 NBTInputStream nbt = new NBTInputStream(in)) {
			nbt.readNamedTagLazy(root);
		}
		return version[0];
	}
}
