package com.playmonumenta.redissync;

import com.destroystokyo.paper.event.player.ServerStatsDataLoadEvent;
import com.playmonumenta.redissync.adapters.VersionAdapter;
import com.playmonumenta.redissync.commands.ContentCommand;
import com.playmonumenta.redissync.commands.PlayerHistory;
import com.playmonumenta.redissync.commands.PlayerLoadFromPlayer;
import com.playmonumenta.redissync.commands.PlayerRollback;
import com.playmonumenta.redissync.commands.PlayerTransferHistory;
import com.playmonumenta.redissync.commands.RboardCommand;
import com.playmonumenta.redissync.commands.RemoteDataCommand;
import com.playmonumenta.redissync.commands.SetLocationOnShardCommand;
import com.playmonumenta.redissync.commands.Stash;
import com.playmonumenta.redissync.commands.TransferServer;
import com.playmonumenta.redissync.commands.UpgradeAllPlayers;
import com.playmonumenta.redissync.utils.MMLog;
import java.io.File;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class MonumentaRedisSync extends JavaPlugin {
	private static @Nullable MonumentaRedisSync INSTANCE = null;
	private @Nullable RedisAPI mRedisAPI = null;
	private @Nullable VersionAdapter mVersionAdapter = null;

	private void loadVersionAdapter() {
		/* From https://github.com/mbax/AbstractionExamplePlugin */

		String packageName = this.getServer().getClass().getPackage().getName();
		String version = packageName.substring(packageName.lastIndexOf('.') + 1);

		try {
			final Class<?> clazz = Class.forName("com.playmonumenta.redissync.adapters.VersionAdapter_" + version);
			// Check if we have a valid adapter class at that location.
			if (VersionAdapter.class.isAssignableFrom(clazz)) {
				mVersionAdapter = (VersionAdapter) clazz.getConstructor(org.apache.logging.log4j.Logger.class).newInstance(MMLog.getLog().asLogger());
			}
		} catch (final Exception e) {
			MMLog.severe("Server version " + version + " is not supported!", e);
			return;
		}
		MMLog.info("Loading support for " + version);
	}

	@Override
	public void onLoad() {
		MMLog.init(getName());
		com.playmonumenta.common.MMLogPaper.registerCommand(MMLog.getLog());

		loadVersionAdapter();

		/*
		 * CommandAPI commands which register directly and are usable in functions
		 *
		 * These need to register immediately on load to prevent function loading errors
		 */
		TransferServer.register();
		SessionLeaseCommand.register();
		Stash.register();
		PlayerHistory.register(this);
		PlayerRollback.register();
		PlayerLoadFromPlayer.register();
		PlayerTransferHistory.register(this);
		UpgradeAllPlayers.register(this);
		RboardCommand.register(this);
		RemoteDataCommand.register(this);
		ContentCommand.register();
		SetLocationOnShardCommand.register();
	}

	@Override
	public void onEnable() {
		/* Refuse to enable without a version adapter */
		if (mVersionAdapter == null) {
			Bukkit.getPluginManager().disablePlugin(this);
			return;
		}

		/* Needed to tell Netty where it moved to */
		System.setProperty("com.playmonumenta.redissync.internal.io.netty", "com.playmonumenta.redissync.internal");

		INSTANCE = this;

		if (getServer().getPluginManager().isPluginEnabled("MonumentaNetworkRelay")) {
			try {
				getServer().getPluginManager().registerEvents(new NetworkRelayIntegration(), this);
			} catch (Exception ex) {
				MMLog.severe("Failed to enable MonumentaNetworkRelay integration", ex);
			}
		}

		/*
		 * This jar carries a copy of the stats events to compile against, so they always resolve. Only the
		 * server's own copy fires: if this jar's is the one found, the mixins don't have them, no stats would
		 * ever load, and every login would be refused
		 */
		if (ServerStatsDataLoadEvent.class.getClassLoader() == MonumentaRedisSync.class.getClassLoader()) {
			throw new IllegalStateException("MonumentaRedisSync needs a monumenta-mixins with the player stats load and save events");
		}

		loadConfig();
		mRedisAPI = new RedisAPI(BukkitConfigAPI.getRedisHost(), BukkitConfigAPI.getRedisPort());
		registerPlayerDataListeners(this, mVersionAdapter);
		getServer().getPluginManager().registerEvents(AccountTransferManager.getInstance(), this);
		if (BukkitConfigAPI.getTicksPerPlayerAutosave() > 0) {
			getServer().getPluginManager().registerEvents(new AutoSaveListener(this, mVersionAdapter), this);
		}

		this.getServer().getMessenger().registerOutgoingPluginChannel(this, "BungeeCord");
		this.getServer().getMessenger().registerOutgoingPluginChannel(this, CleanSwitchListener.RECONNECT_CHANNEL);
	}

	@Override
	public void onDisable() {
		INSTANCE = null;
		AccountTransferManager.onDisable();
		if (mRedisAPI != null) {
			/* Before redis closes: the last players' final saves may still be in flight */
			PlayerSessions.onDisable();
			mRedisAPI.shutdown();
		}
		mRedisAPI = null;
		getServer().getScheduler().cancelTasks(this);
	}

	/* Everything that loads, saves and tracks player data; tests register it the same way */
	static void registerPlayerDataListeners(Plugin plugin, VersionAdapter adapter) {
		PlayerSessions sessions = new PlayerSessions(plugin, adapter);
		plugin.getServer().getPluginManager().registerEvents(sessions, plugin);
		plugin.getServer().getPluginManager().registerEvents(new DataEventListener(plugin, adapter, sessions), plugin);
	}

	public static MonumentaRedisSync getInstance() {
		MonumentaRedisSync instance = INSTANCE;
		if (instance == null) {
			throw new RuntimeException("MonumentaRedisSync is not enabled yet");
		}
		return instance;
	}

	public VersionAdapter getVersionAdapter() {
		VersionAdapter versionAdapter = mVersionAdapter;
		if (versionAdapter == null) {
			throw new RuntimeException("MonumentaRedisSync is not enabled yet");
		}
		return versionAdapter;
	}

	private void loadConfig() {
		File configFile = new File(this.getDataFolder(), "config.yml");
		/* TODO: Default file if not exist */
		FileConfiguration config = YamlConfiguration.loadConfiguration(configFile);
		String redisHost = config.getString("redis_host", "redis");
		int redisPort = config.getInt("redis_port", 6379);
		String serverDomain = config.getString("server_domain", "default_domain");

		/* Get default shard name from network relay if enabled */
		String shardName = NetworkRelayIntegration.getShardName();
		if (shardName == null) {
			shardName = "default_shard";
		}
		shardName = config.getString("shard_name", shardName);

		int historyAmount = config.getInt("history_amount", 20);
		int ticksPerPlayerAutosave = config.getInt("ticks_per_player_autosave", 6060);
		boolean savingDisabled = config.getBoolean("saving_disabled", false);
		boolean scoreboardCleanupEnabled = config.getBoolean("scoreboard_cleanup_enabled", true);
		boolean contentArgumentsRestricted = config.getBoolean("content_arguments_restricted", false);
		String notifyContentPermission = config.getString("notify_content_permission", "monumenta.redissync.contentnotify");
		if (notifyContentPermission.equals("null") || notifyContentPermission.isEmpty()) {
			notifyContentPermission = null;
		}

		new BukkitConfigAPI(
			getLogger(), redisHost, redisPort, serverDomain, shardName, historyAmount, ticksPerPlayerAutosave,
			savingDisabled, scoreboardCleanupEnabled, contentArgumentsRestricted, notifyContentPermission
		);
	}

	/** @deprecated Use {@link MMLog} static methods instead. */
	@Deprecated
	@Override
	public @NotNull Logger getLogger() {
		return super.getLogger();
	}
}
