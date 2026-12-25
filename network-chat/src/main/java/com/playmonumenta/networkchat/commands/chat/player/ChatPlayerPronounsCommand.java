package com.playmonumenta.networkchat.commands.chat.player;

import com.playmonumenta.networkchat.NetworkChatPlugin;
import com.playmonumenta.networkchat.PlayerState;
import com.playmonumenta.networkchat.PlayerStateManager;
import com.playmonumenta.networkchat.commands.ChatCommand;
import com.playmonumenta.networkchat.utils.CommandUtils;
import com.playmonumenta.networkchat.utils.MessagingUtils;
import dev.jorel.commandapi.arguments.ArgumentSuggestions;
import dev.jorel.commandapi.arguments.GreedyStringArgument;
import dev.jorel.commandapi.arguments.LiteralArgument;
import java.util.Objects;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class ChatPlayerPronounsCommand {
	public static void register() {
		GreedyStringArgument pronounsArg = new GreedyStringArgument("pronouns");
		pronounsArg.replaceSuggestions(ArgumentSuggestions.stringCollection(info -> NetworkChatPlugin.getAvailablePronouns()));

		ChatCommand.getBaseCommand()
			.withArguments(new LiteralArgument("player"))
			.withArguments(new LiteralArgument("pronouns"))
			.withArguments(new LiteralArgument("get"))
			.executesNative((sender, args) -> {
				String pronouns;
				CommandSender callee = CommandUtils.getCallee(sender);
				if (!(callee instanceof Player target)) {
					throw CommandUtils.fail(sender, "This command can only be run as a player.");
				}

				PlayerState state = PlayerStateManager.getPlayerState(target);
				if (state == null) {
					throw CommandUtils.fail(sender, MessagingUtils.noChatStateStr(target));
				}
				pronouns = state.pronouns();
				if (pronouns.isEmpty()) {
					target.sendMessage(Component.text("Your pronouns have not been set.", NamedTextColor.GRAY));
				} else {
					target.sendMessage(Component.text("Your pronouns are:", NamedTextColor.GRAY));
					target.sendMessage(Component.text(pronouns)
						.clickEvent(ClickEvent.suggestCommand("/" + ChatCommand.COMMAND + " player pronouns set " + pronouns)));
				}

				return pronouns.length();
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
				state.pronouns("");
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

				String pronouns = Objects.requireNonNull(args.getByArgument(pronounsArg));
				if (!NetworkChatPlugin.getAvailablePronouns().contains(pronouns)) {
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
				state.pronouns(pronouns);
				target.sendMessage(Component.text(pronouns)
					.clickEvent(ClickEvent.suggestCommand("/" + ChatCommand.COMMAND + " pronouns set " + pronouns)));

				return pronouns.length();
			})
			.register();
	}
}
