package com.playmonumenta.networkchat.commands.chat.player;

import com.playmonumenta.networkchat.NetworkChatPlugin;
import com.playmonumenta.networkchat.PlayerState;
import com.playmonumenta.networkchat.PlayerStateManager;
import com.playmonumenta.networkchat.commands.ChatCommand;
import com.playmonumenta.networkchat.utils.CommandUtils;
import com.playmonumenta.networkchat.utils.MessagingUtils;
import dev.jorel.commandapi.arguments.GreedyStringArgument;
import dev.jorel.commandapi.arguments.LiteralArgument;
import dev.jorel.commandapi.arguments.SafeSuggestions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class ChatPlayerPronounsCommand {
	public static void register() {
		GreedyStringArgument pronounsArg = new GreedyStringArgument("pronouns");
		pronounsArg.replaceSafeSuggestions(SafeSuggestions.suggestCollection(info -> {
			String arg = info.currentArg();
			String[] pronouns = arg.split(" ");
			Set<String> available = new HashSet<>(NetworkChatPlugin.getAvailablePronouns());
			if (pronouns.length == 0) {
				return available;
			}
			boolean emptyLastPronoun = arg.endsWith(" ");
			int n = emptyLastPronoun ? pronouns.length : pronouns.length - 1;
			for (int i = 0; i < n; i++) {
				available.remove(pronouns[i]);
			}
			List<String> suggestions = new ArrayList<>(available.size());
			String lastPronoun = emptyLastPronoun ? "" : pronouns[pronouns.length - 1];
			String beforeLastPronoun = arg.substring(0, arg.length() - lastPronoun.length());
			for (String s : available) {
				if (s.startsWith(lastPronoun)) {
					suggestions.add(beforeLastPronoun + s);
				}
			}
			return suggestions;
		}));

		ChatCommand.getBaseCommand()
			.withArguments(new LiteralArgument("player"))
			.withArguments(new LiteralArgument("pronouns"))
			.withArguments(new LiteralArgument("get"))
			.executesNative((sender, args) -> {
				CommandSender callee = CommandUtils.getCallee(sender);
				if (!(callee instanceof Player target)) {
					throw CommandUtils.fail(sender, "This command can only be run as a player.");
				}

				PlayerState state = PlayerStateManager.getPlayerState(target);
				if (state == null) {
					throw CommandUtils.fail(sender, MessagingUtils.noChatStateStr(target));
				}
				String pronounsDisplay = String.join(" ", state.pronouns());
				if (pronounsDisplay.isEmpty()) {
					target.sendMessage(Component.text("Your pronouns have not been set.", NamedTextColor.GRAY));
				} else {
					target.sendMessage(Component.text("Your pronouns are:", NamedTextColor.GRAY));
					target.sendMessage(Component.text(pronounsDisplay)
						.clickEvent(ClickEvent.suggestCommand("/" + ChatCommand.COMMAND + " player pronouns set " + String.join(" ", state.pronouns()))));
				}

				return pronounsDisplay.length();
			})
			.register();

		ChatCommand.getBaseCommand()
			.withArguments(new LiteralArgument("player"))
			.withArguments(new LiteralArgument("pronouns"))
			.withArguments(new LiteralArgument("set"))
			.executesNative((sender, args) -> {
				CommandSender callee = CommandUtils.getCallee(sender);
				if (!(callee instanceof Player target)) {
					throw CommandUtils.fail(sender, "This command can only be run as a player.");
				}

				PlayerState state = PlayerStateManager.getPlayerState(target);
				if (state == null) {
					throw CommandUtils.fail(sender, MessagingUtils.noChatStateStr(target));
				}
				target.sendMessage(Component.text("Your pronouns have been cleared.", NamedTextColor.GRAY));
				state.resetPronouns();
			})
			.register();

		ChatCommand.getBaseCommand()
			.withArguments(new LiteralArgument("player"))
			.withArguments(new LiteralArgument("pronouns"))
			.withArguments(new LiteralArgument("set"))
			.withArguments(pronounsArg)
			.executesNative((sender, args) -> {
				if (!CommandUtils.hasPermission(sender, "networkchat.setpronouns")) {
					throw CommandUtils.fail(sender, "You do not have permission to run this command.");
				}

				String[] pronouns = Objects.requireNonNull(args.getByArgument(pronounsArg)).split(" ");
				if (pronouns.length > PlayerState.MAX_PRONOUNS) {
					sender.sendMessage(Component.text("You may only set up to %d pronouns in order to prevent obscuring chat".formatted(PlayerState.MAX_PRONOUNS), NamedTextColor.RED));
					return 0;
				}
				boolean unapproved = false;
				for (String s : pronouns) {
					if (!NetworkChatPlugin.getAvailablePronouns().contains(s)) {
						unapproved = true;
						break;
					}
				}
				if (unapproved) {
					sender.sendMessage(Component.text("You may only use pre-approved pronouns, but are free to suggest more to the mod team. (Use command completion and check spelling/capitalization if needed.)", NamedTextColor.RED));
					return 0;
				}

				CommandSender callee = CommandUtils.getCallee(sender);
				if (!(callee instanceof Player target)) {
					throw CommandUtils.fail(sender, "This command can only be run as a player.");
				}

				if (CommandUtils.checkSudoCommandDisallowed(sender)) {
					throw CommandUtils.fail(sender, "You may not change other player's pronouns on this shard.");
				}

				PlayerState state = PlayerStateManager.getPlayerState(target);
				if (state == null) {
					throw CommandUtils.fail(sender, MessagingUtils.noChatStateStr(target));
				}
				target.sendMessage(Component.text("Your profile message has been set to:", NamedTextColor.GRAY));
				state.setPronouns(Arrays.asList(pronouns));
				target.sendMessage(Component.text(String.join(" ", state.pronouns()))
					.clickEvent(ClickEvent.suggestCommand("/" + ChatCommand.COMMAND + " player pronouns set " + String.join(" ", state.pronouns()))));

				return pronouns.length;
			})
			.register();
	}

}
