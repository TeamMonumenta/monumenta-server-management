package com.playmonumenta.redissync;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.google.gson.JsonObject;
import com.playmonumenta.redissync.adapters.VersionAdapter;
import com.playmonumenta.redissync.data.ContentData;
import com.playmonumenta.redissync.event.PlayerSessionEndEvent;
import com.playmonumenta.redissync.utils.MMLog;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

/**
 * Starts and ends the {@link PlayerSession} of every player on this shard, and decides whether a load or
 * save event may go ahead. {@link DataEventListener} does the loading and saving.
 *
 * <p>A login waits in AsyncPlayerPreLoginEvent until the player's previous session here is over and saved. It
 * then takes their {@link SessionLease}, which waits for other shards to finish with them, and reads all their
 * data. The session starts at the first load event. It is saved from the tick after PlayerJoinEvent, and
 * ends at PlayerConnectionCloseEvent, which comes after the final save. It stays in here until redis has
 * answered all its writes, so that a quick reconnect can wait for them.
 *
 * <p>PlayerConnectionCloseEvent only has a UUID. If two connections for one account ever got in at the same
 * time, there may be no way to tell which one closed. Velocity shouldn't let that happen. If it does, the second one
 * is refused, and in the worst case the first one too. Refusing a login is better than letting somebody play
 * without being saved.
 */
public final class PlayerSessions implements Listener {
	private static final Component LOAD_ERROR_MSG =
		Component.text("Critical error occurred when loading playerdata! Please notify a moderator.", NamedTextColor.RED);
	@SuppressWarnings("NullAway") // Always set while the plugin is enabled
	private static PlayerSessions INSTANCE = null;

	private final Plugin mPlugin;
	private final VersionAdapter mAdapter;
	/* Includes ended sessions that still have writes on the way */
	private final ConcurrentMap<UUID, PlayerSession> mSessions = new ConcurrentHashMap<>();

	/*
	 * Logins that passed pre-login but haven't loaded anything yet. Guarded by this.
	 *
	 * Only these logins get a session. NPC plugins create fake players which fire load events but never close,
	 * so their session would never end. If a login drops before it loads, there is no event for it. That's why
	 * these expire, or a fake player with the same UUID could use one much later.
	 */
	private final Map<UUID, PendingLogin> mPendingLogins = new HashMap<>();
	private long mPendingLoginTimeoutMillis = 60_000;
	/* Writes made outside any session, such as stashes and offline edits. Shutdown waits for them. */
	private final Set<CompletableFuture<?>> mOtherWrites = ConcurrentHashMap.newKeySet();

	/* Guarded by the PlayerSessions instance */
	private static final class PendingLogin {
		private final AsyncPlayerPreLoginEvent mEvent;
		/* Null if saving is disabled */
		private final @Nullable LoginData mData;
		private final long mExpiresAt;
		/*
		 * Whether the server got the stats in mData. If not, it's using its own stats file, and saving that would
		 * ruin the real stats.
		 */
		private boolean mStatsLoaded = false;
		/* Another session took the lease */
		private boolean mLost = false;

		private PendingLogin(AsyncPlayerPreLoginEvent event, @Nullable LoginData data, long expiresAt) {
			mEvent = event;
			mData = data;
			mExpiresAt = expiresAt;
		}
	}

	PlayerSessions(Plugin plugin, VersionAdapter adapter) {
		mPlugin = plugin;
		mAdapter = adapter;
		INSTANCE = this;

		/* On the main thread on purpose. If the shard hangs, its leases have to run out. */
		Bukkit.getScheduler().runTaskTimer(plugin, this::renewLeases, SessionLease.HEARTBEAT_TICKS, SessionLease.HEARTBEAT_TICKS);

		/* Players who were online during a plugin reload have no session and would never be saved */
		if (!BukkitConfigAPI.getSavingDisabled() && !Bukkit.getOnlinePlayers().isEmpty()) {
			MMLog.severe("Players are online as the plugin starts; kicking them, as their data would not be saved");
			Bukkit.getScheduler().runTask(plugin, () -> {
				for (Player player : Bukkit.getOnlinePlayers()) {
					if (current(player) == null) {
						player.kick(LOAD_ERROR_MSG);
					}
				}
			});
		}
	}

	Plugin getPlugin() {
		return mPlugin;
	}

	/** Can be called from any thread. Does nothing if the plugin is already disabled. */
	static void runOnMainThread(Runnable task) {
		if (!INSTANCE.mPlugin.isEnabled()) {
			MMLog.trace("Dropping main thread task scheduled while the plugin is disabled");
			return;
		}
		Bukkit.getScheduler().runTask(INSTANCE.mPlugin, task);
	}

	/* ******************* Finding sessions ******************* */

	private @Nullable PlayerSession active(UUID uuid) {
		PlayerSession session = mSessions.get(uuid);
		return session == null || session.isEnded() ? null : session;
	}

	/** Null if there is no open session, or if it belongs to another connection of the same player */
	@Nullable PlayerSession current(Player player) {
		PlayerSession session = active(player.getUniqueId());
		return session != null && session.belongsTo(player) ? session : null;
	}

	/**
	 * Returns the session to load into, and starts it if this is the first load event of a login. The session
	 * may already have failed or ended, so check {@link PlayerSession#isLive}. Null for fake players and for
	 * connections that are refused here.
	 */
	@Nullable PlayerSession sessionForLoad(Player player) {
		UUID uuid = player.getUniqueId();
		PlayerSession existing = mSessions.get(uuid);
		if (existing != null && existing.belongsTo(player)) {
			/* This may have ended already, if another connection's close event was mistaken for this one's */
			return existing;
		}
		if (existing != null && !existing.isEnded()) {
			existing.refusedLoad(player);
			return refuse(player, "another connection for this account is already loaded here");
		}

		PendingLogin login;
		synchronized (this) {
			login = pendingLogin(uuid);
			if (login != null) {
				mPendingLogins.remove(uuid);
			}
		}
		if (login == null) {
			/* Probably a fake player from an NPC plugin, or a login that took too long to load */
			MMLog.debug(() -> "Not loading " + player.getName() + " uuid=" + uuid + ", who has no pending login");
			return null;
		}
		if (existing != null && existing.hasPendingWrites()) {
			/*
			 * Pre-login waits for these, so getting here is a bug. Keep the previous session so that the next login
			 * still waits for it.
			 */
			releasePendingLease(uuid, login);
			return refuse(player, "the previous session's saves are still in flight, so loading now would read stale data");
		}
		String failure = login.mLost ? "another session took the lease before this login loaded"
			: login.mData != null && !login.mStatsLoaded ? "the server did not load the stats read for this login" : null;
		if (failure != null) {
			releasePendingLease(uuid, login);
			/* Too early to kick here, so keep the failed session for PlayerLoginEvent to refuse */
			PlayerSession failed = new PlayerSession(player, null);
			mSessions.put(uuid, failed);
			abortLoad(failed, failure);
			return failed;
		}
		PlayerSession session = new PlayerSession(player, login.mData);
		mSessions.put(uuid, session);
		MMLog.debug(() -> "Started session " + session);
		return session;
	}

	/* For a login that will never load. Safe to call if another session has the lease by now. */
	private static void releasePendingLease(UUID uuid, @Nullable PendingLogin login) {
		if (login != null && login.mData != null) {
			MMLog.debug(() -> "Releasing session lease of a login that will not load uuid=" + uuid);
			SessionLease.release(uuid, login.mData.token());
		}
	}

	/**
	 * The server loads stats before there is a Player, so only the UUID is known. Null if no login is pending
	 * or saving is disabled.
	 *
	 * <p>This leaves the login pending. Another plugin may ask for the stats of the same UUID first, and the
	 * real login still needs them after that.
	 */
	synchronized @Nullable LoginData loginDataForStats(UUID uuid) {
		PendingLogin login = pendingLogin(uuid);
		if (login == null || login.mData == null) {
			return null;
		}
		login.mStatsLoaded = true;
		return login.mData;
	}

	private @Nullable PlayerSession refuse(Player player, String reason) {
		MMLog.severe("Refusing load for player=" + player.getName() + " uuid=" + player.getUniqueId() + ": " + reason + ". Kicking to prevent data loss!");
		runOnMainThread(() -> player.kick(LOAD_ERROR_MSG));
		return null;
	}

	/** Fails the session so that it can never save over good data, and kicks the player */
	void abortLoad(PlayerSession session, String reason) {
		Player player = session.getPlayer();
		MMLog.severe("Aborting load for player=" + player.getName() + " uuid=" + player.getUniqueId() + ": " + reason + ". Kicking to prevent data loss!");
		session.fail();
		runOnMainThread(() -> player.kick(LOAD_ERROR_MSG));
	}

	/** Null if this save must be skipped */
	@Nullable PlayerSession sessionForSave(Player player, String what) {
		String playerName = player.getName();
		PlayerSession session = current(player);
		if (session == null) {
			MMLog.warning("Skipping " + what + " save for player=" + playerName + " because this connection has no session on this shard");
			return null;
		}
		if (session.canSave()) {
			return session;
		}
		switch (session.getState()) {
			case LOADING -> MMLog.debug("Skipping " + what + " save for player=" + playerName + " because their playerdata is still loading");
			case FAILED -> MMLog.warning("Skipping " + what + " save for player=" + playerName + " because their playerdata failed to load");
			default -> throw new IllegalStateException("current() never returns an ended session, and a playing one saves");
		}
		return null;
	}

	/* ******************* Login ******************* */

	/*
	 * Pre-login runs on an async thread, so this is the only place where a login can wait for the player's old
	 * connection
	 */
	@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
	public void waitForPreviousSession(AsyncPlayerPreLoginEvent event) {
		if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
			return;
		}
		PlayerProfile profile = event.getPlayerProfile();
		UUID uuid = profile.getId();
		if (uuid == null) {
			MMLog.warning(() -> "A player uuid=null name=" + profile.getName() + " tried to login without a UUID! Preventing duplicate uuid stupidity");
			event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.translatable("multiplayer.disconnect.unverified_username"));
			return;
		}

		/*
		 * Somebody who reconnects quickly can get here before their final save is in redis. Loading now would
		 * give them older data, which would later be saved over their progress.
		 *
		 * Their old connection may even still be open, if the client dropped and the server hasn't noticed. The
		 * newest login wins, as in vanilla, but the old one has to close before this login loads anything.
		 */
		PlayerSession previous = mSessions.get(uuid);
		if (previous != null) {
			if (!previous.isEnded()) {
				MMLog.debug(() -> "Login for " + profile.getName() + " while their previous connection is still open here; closing it");
				runOnMainThread(() -> supersede(previous));
			}
			long startTime = System.currentTimeMillis();
			try {
				previous.finished().get(MonumentaRedisSyncAPI.TIMEOUT_SECONDS, TimeUnit.SECONDS);
				MMLog.debug(() -> "Login for " + profile.getName() + " waited " + (System.currentTimeMillis() - startTime) + "ms for their previous session to finish saving");
			} catch (InterruptedException | ExecutionException | TimeoutException ex) {
				MMLog.warning(() -> "Refusing login for uuid=" + uuid + " name=" + profile.getName() + ": their previous connection here did not close and finish saving in time");
				event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.translatable("multiplayer.disconnect.duplicate_login"));
				return;
			}
		}

		if (Bukkit.getPlayer(uuid) != null) {
			MMLog.warning(() -> "A player uuid=" + uuid + " name=" + profile.getName() + " tried to login while online here! Preventing duplicate uuid stupidity");
			event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.translatable("multiplayer.disconnect.duplicate_login"));
		}
	}

	/*
	 * Kicking a player who is in the game saves them as usual. One who is still loading has nothing worth
	 * saving, and during the configuration phase a kick does nothing. Mark that session as failed so that it never
	 * saves, and playerJoinEvent kicks them if they get that far. The new login waits until the old connection
	 * has closed.
	 */
	private void supersede(PlayerSession session) {
		if (session.isEnded()) {
			return;
		}
		if (session.getState() == PlayerSession.State.LOADING) {
			session.fail();
		}
		session.getPlayer().kick(Component.translatable("multiplayer.disconnect.duplicate_login"), PlayerKickEvent.Cause.DUPLICATE_LOGIN);
	}

	/*
	 * Has to run after waitForPreviousSession. An old connection on this shard may still hold the lease, and
	 * that's what closes it.
	 */
	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void acquireLease(AsyncPlayerPreLoginEvent event) {
		UUID uuid = event.getPlayerProfile().getId();
		if (uuid == null || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
			return;
		}
		/*
		 * An earlier login that never loaded has probably dropped, but there is no event for that. Release its
		 * lease, or this login has to wait for it to expire.
		 */
		PendingLogin earlier;
		synchronized (this) {
			earlier = mPendingLogins.remove(uuid);
		}
		releasePendingLease(uuid, earlier);

		long expiresAt = System.currentTimeMillis() + mPendingLoginTimeoutMillis;
		if (BukkitConfigAPI.getSavingDisabled()) {
			addPendingLogin(uuid, new PendingLogin(event, null, expiresAt));
			return;
		}
		String token = SessionLease.newToken();
		long startTime = System.currentTimeMillis();
		SessionLease.Acquired acquired;
		try {
			acquired = SessionLease.acquire(uuid, token);
		} catch (Exception ex) {
			MMLog.severe("Refusing login for uuid=" + uuid + " name=" + event.getName() + ": could not take their session lease and read their data", ex);
			/*
			 * This login gave up waiting, but redis may still run the script and take the lease. This release uses the same
			 * connection, so it runs after that.
			 */
			SessionLease.release(uuid, token);
			event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Could not load your player data, please try again", NamedTextColor.RED));
			return;
		}
		long waited = System.currentTimeMillis() - startTime;
		LoginData data = acquired.data();
		if (data == null) {
			MMLog.warning("Refusing login for uuid=" + uuid + " name=" + event.getName() + ": their session lease is still held by " + acquired.holder() + " after " + waited + "ms");
			event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Your previous session is still saving. Please try again in a minute.", NamedTextColor.RED));
			return;
		}
		MMLog.debug(() -> "Took session lease for " + event.getName() + " token=" + token + " after waiting " + waited + "ms");
		addPendingLogin(uuid, new PendingLogin(event, data, expiresAt));
	}

	private synchronized void addPendingLogin(UUID uuid, PendingLogin login) {
		/* If there was another login here, it has already lost its lease to this one */
		mPendingLogins.put(uuid, login);
	}

	/*
	 * At MONITOR to catch logins that another plugin refused after the lease was taken. They'll never load, so
	 * nothing else releases it.
	 */
	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void dropRefusedLogin(AsyncPlayerPreLoginEvent event) {
		UUID uuid = event.getPlayerProfile().getId();
		if (uuid == null || event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
			return;
		}
		PendingLogin login;
		synchronized (this) {
			login = mPendingLogins.get(uuid);
			if (login == null || login.mEvent != event) {
				return;
			}
			mPendingLogins.remove(uuid);
		}
		releasePendingLease(uuid, login);
	}

	/* Null if there is none or it has expired. Releases the lease of an expired one. */
	private synchronized @Nullable PendingLogin pendingLogin(UUID uuid) {
		PendingLogin login = mPendingLogins.get(uuid);
		if (login != null && login.mExpiresAt < System.currentTimeMillis()) {
			mPendingLogins.remove(uuid);
			releasePendingLease(uuid, login);
			return null;
		}
		return login;
	}

	private void renewLeases() {
		/*
		 * If a lease is missing in redis, a session takes it again. A pending login doesn't, because it may never
		 * load.
		 */
		Map<UUID, String> retakable = new HashMap<>();
		Map<UUID, String> extendOnly = new HashMap<>();
		synchronized (this) {
			for (UUID uuid : Set.copyOf(mPendingLogins.keySet())) {
				PendingLogin login = pendingLogin(uuid);
				if (login != null && login.mData != null) {
					extendOnly.put(uuid, login.mData.token());
				}
			}
		}
		for (PlayerSession session : mSessions.values()) {
			String token = session.getLeaseToken();
			if (token != null && !session.isReleased()) {
				retakable.put(session.getPlayer().getUniqueId(), token);
			}
		}
		Map<UUID, String> leases = new HashMap<>(extendOnly);
		leases.putAll(retakable);
		long startTime = System.currentTimeMillis();
		SessionLease.renew(retakable, extendOnly).whenComplete((lost, ex) -> {
			if (ex != null) {
				MMLog.severe("Failed to renew " + leases.size() + " session leases", ex);
				return;
			}
			MMLog.trace(() -> "Renewed " + leases.size() + " session leases in " + (System.currentTimeMillis() - startTime) + "ms");
			if (!lost.isEmpty()) {
				runOnMainThread(() -> lost.forEach(uuid -> leaseLost(uuid, leases.get(uuid))));
			}
		});
	}

	/**
	 * Call this when another session has taken the lease. Kicks the player, or refuses them when they load if
	 * they are still logging in. Main thread only.
	 */
	static void leaseLost(UUID uuid, @Nullable String token) {
		if (token == null) {
			return;
		}
		synchronized (INSTANCE) {
			PendingLogin login = INSTANCE.mPendingLogins.get(uuid);
			if (login != null && login.mData != null && token.equals(login.mData.token())) {
				MMLog.severe("Session lease for the login of uuid=" + uuid + " is held by another session; refusing it as it loads");
				login.mLost = true;
				return;
			}
		}
		PlayerSession session = INSTANCE.active(uuid);
		if (session == null || !token.equals(session.getLeaseToken())) {
			return;
		}
		MMLog.severe("Session lease for player=" + session.getName() + " is held by another session; kicking them, and none of their saves here can be written");
		session.fail();
		session.getPlayer().kick(Component.text("Your session moved to another server. Please reconnect.", NamedTextColor.RED));
	}

	/*
	 * Advancements load before this event. If that failed, the player couldn't be kicked because they had no game
	 * connection yet, so refuse them here. This also catches connections without a session, such as a second one
	 * for the same account or a login that took too long to load.
	 */
	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void refuseFailedLogin(PlayerLoginEvent event) {
		Player player = event.getPlayer();
		PlayerSession session = mSessions.get(player.getUniqueId());
		boolean allowed;
		if (session != null && session.belongsTo(player)) {
			allowed = session.isLive();
		} else {
			boolean second = session != null && session.takeRefusedLogin(player);
			allowed = !second && BukkitConfigAPI.getSavingDisabled();
		}
		if (!allowed) {
			event.disallow(PlayerLoginEvent.Result.KICK_OTHER, LOAD_ERROR_MSG);
		}
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerJoinEvent(PlayerJoinEvent event) {
		Player player = event.getPlayer();
		PlayerSession session = current(player);
		if (session == null) {
			if (!BukkitConfigAPI.getSavingDisabled()) {
				MMLog.severe("Player " + player.getName() + " joined without a session; kicking, as their data would not be saved");
				player.kick(LOAD_ERROR_MSG);
			}
		} else if (session.getState() == PlayerSession.State.FAILED) {
			/* The first kick did nothing if the load failed before the player had a game connection */
			player.kick(LOAD_ERROR_MSG);
		} else {
			/*
			 * Other plugins load their data in their own join handlers, and saving before that would save empty data.
			 * Some of their MONITOR handlers may run after this one, so wait a tick.
			 */
			Bukkit.getScheduler().runTask(mPlugin, session::joined);
		}
	}

	/* ******************* Disconnect ******************* */

	/*
	 * Without a session nothing happens when the connection closes, so fire the event here. That's usually
	 * somebody who was just kicked for joining without one.
	 */
	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerQuitEvent(PlayerQuitEvent event) {
		Player player = event.getPlayer();
		if (current(player) == null) {
			Bukkit.getPluginManager().callEvent(new PlayerSessionEndEvent(player, null));
		}
	}

	/*
	 * Paper fires this for every connection that got past pre-login, even if the player never joined. It comes
	 * after the quit event and the final save. Don't count on it being on the main thread.
	 */
	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerConnectionCloseEvent(PlayerConnectionCloseEvent event) {
		UUID uuid = event.getPlayerUniqueId();
		if (Bukkit.isPrimaryThread()) {
			connectionClosed(uuid);
		} else {
			Bukkit.getScheduler().runTask(mPlugin, () -> connectionClosed(uuid));
		}
	}

	@SuppressWarnings("ReferenceEquality") // Which connection's Player object is the question
	private void connectionClosed(UUID uuid) {
		PlayerSession session = active(uuid);
		if (session == null) {
			return;
		}
		/*
		 * Check this before the check for players in the game. That one ignores the close event too, but it
		 * would still be expected here, and the close of the real session would be ignored later.
		 */
		if (session.takeRefusedClose()) {
			MMLog.debug(() -> "Taking connection close for uuid=" + uuid + " as a refused duplicate login's");
			return;
		}
		/*
		 * Paper removes a player from the game before it fires their close event, so this one is from another
		 * connection
		 */
		if (Bukkit.getPlayer(uuid) == session.getPlayer()) {
			MMLog.debug(() -> "Ignoring connection close for uuid=" + uuid + " whose session's player is still in the game");
			return;
		}

		MMLog.debug(() -> "Ending session " + session);
		writeReplacement(session);
		PlayerSession.Leaving leaving = session.getLeaving();
		/*
		 * Fire this before the lease is released, or the player could already be logging in again while plugins
		 * clean up
		 */
		Bukkit.getPluginManager().callEvent(new PlayerSessionEndEvent(session.getPlayer(), leaving == null ? null : leaving.departure()));
		try {
			session.release();
		} finally {
			/* Always end the session, or the player's next login here waits for it and is refused */
			session.end();
		}
		/* A new login may have replaced this session already, so only remove this one */
		session.finished().whenComplete((ignored, ex) -> mSessions.remove(uuid, session));
		if (BukkitConfigAPI.getScoreboardCleanupEnabled()) {
			mAdapter.resetPlayerScores(session.getName(), Bukkit.getScoreboardManager().getMainScoreboard());
		}
	}

	/*
	 * For stash get, rollback and loadFromPlayer. Must come after the final save, or the final save would
	 * replace this as the newest data.
	 */
	private static void writeReplacement(PlayerSession session) {
		if (!(session.getLeaving() instanceof PlayerSession.Replacement replacement)) {
			return;
		}
		MMLog.info(() -> "Writing " + replacement.what() + " for player=" + session.getName() + " as they leave");
		String failureMessage = "Failed to write " + replacement.what() + " for player=" + session.getName();
		try {
			session.write(replacement.write(), failureMessage).whenComplete((ignored, ex) -> replacement.onWritten().accept(ex));
		} catch (RuntimeException ex) {
			MMLog.severe(failureMessage, ex);
		}
	}

	/* ******************* Departures ******************* */

	/**
	 * Asks the proxy to take the player off this shard. If they are still connected after {@code timeoutTicks},
	 * the request is dropped and {@code onTimeout} runs. Main thread only.
	 *
	 * @throws RuntimeException if the message could not be sent. The player isn't leaving then.
	 */
	@SuppressWarnings("ReferenceEquality") // The same request, not an equal one
	static void depart(PlayerSession session, PlayerSession.Leaving leaving, String channel, byte[] message, int timeoutTicks, Runnable onTimeout) {
		Player player = session.getPlayer();
		MMLog.debug(() -> "Asking the proxy to move player=" + session.getName() + " for " + leaving);
		session.setLeaving(leaving);
		try {
			player.sendPluginMessage(INSTANCE.mPlugin, channel, message);
		} catch (RuntimeException ex) {
			session.setLeaving(null);
			throw ex;
		}
		Bukkit.getScheduler().runTaskLater(INSTANCE.mPlugin, () -> {
			if (session.getLeaving() != leaving || INSTANCE.current(player) != session) {
				return;
			}
			if (!INSTANCE.mAdapter.isConnected(player)) {
				/* Disconnected already, the server just hasn't handled the quit yet */
				return;
			}
			MMLog.warning("Proxy did not act on " + leaving + " for player=" + session.getName() + " in time");
			session.setLeaving(null);
			onTimeout.run();
		}, timeoutTicks);
	}

	/** Null if there is no open session, or if it belongs to another connection of the same player */
	static @Nullable PlayerSession currentSession(Player player) {
		return INSTANCE.current(player);
	}

	/* ******************* Waiting for saves ******************* */

	/**
	 * Completes once redis has answered every save made so far for this player, even if some of them failed.
	 * Also works just after they left.
	 */
	static CompletableFuture<Void> writesCommitted(Player player) {
		PlayerSession session = INSTANCE.mSessions.get(player.getUniqueId());
		return session == null ? CompletableFuture.completedFuture(null) : session.writesCommitted();
	}

	/**
	 * Runs {@code callback} after the saves made so far for this player, on the main thread if {@code sync}. It
	 * also runs if a save failed or the wait timed out, so the newest data in redis may still be an older save.
	 */
	static void waitForSaves(Player player, Runnable callback, boolean sync) {
		if (!hasPendingWrites(player) && !BukkitConfigAPI.getSavingDisabled()) {
			MMLog.warning("Got request to wait for save commit but no pending save operations found. This might be a bug with the plugin that uses MonumentaRedisSync");
		}
		long startTime = System.currentTimeMillis();
		writesCommitted(player).orTimeout(MonumentaRedisSyncAPI.TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((ignored, ex) -> {
			if (ex != null) {
				MMLog.severe("Got timeout waiting to commit transactions for player '" + player.getName() + "'. This is very bad!", ex);
			}
			MMLog.trace(() -> "Committing save took " + (System.currentTimeMillis() - startTime) + " milliseconds");
			if (sync) {
				runOnMainThread(callback);
			} else if (INSTANCE.mPlugin.isEnabled()) {
				Bukkit.getScheduler().runTaskAsynchronously(INSTANCE.mPlugin, callback);
			}
		});
	}

	static boolean hasPendingWrites(Player player) {
		PlayerSession session = INSTANCE.mSessions.get(player.getUniqueId());
		return session != null && session.hasPendingWrites();
	}

	/** For writes made outside any session, so that shutdown waits for them too */
	static <T> CompletableFuture<T> trackOtherWrite(CompletableFuture<T> write) {
		INSTANCE.mOtherWrites.add(write);
		write.whenComplete((ignored, ex) -> INSTANCE.mOtherWrites.remove(write));
		return write;
	}

	/* For tests */
	static boolean isPendingLoginLost(UUID uuid) {
		synchronized (INSTANCE) {
			PendingLogin login = INSTANCE.mPendingLogins.get(uuid);
			return login != null && login.mLost;
		}
	}

	/* For tests */
	static void setPendingLoginTimeoutMillis(long millis) {
		INSTANCE.mPendingLoginTimeoutMillis = millis;
	}

	/*
	 * Must run before redis is closed. A shard can stop right after its last player left, so their final save
	 * may still be on the way, and closing redis would drop it.
	 *
	 * Players who are online at shutdown don't get a close event, so their handoff data is written and their
	 * lease released here.
	 */
	@SuppressWarnings("NullAway") // INSTANCE is null if enabling failed before it was created
	static void onDisable() {
		if (INSTANCE == null) {
			return;
		}
		for (PlayerSession session : INSTANCE.mSessions.values()) {
			if (!session.isEnded()) {
				writeReplacement(session);
			}
			session.release();
		}
		Map<UUID, String> pendingLeases = new HashMap<>();
		synchronized (INSTANCE) {
			INSTANCE.mPendingLogins.forEach((uuid, login) -> {
				if (login.mData != null) {
					pendingLeases.put(uuid, login.mData.token());
				}
			});
		}
		CompletableFuture<?>[] writes = Stream.of(
				INSTANCE.mSessions.values().stream().map(PlayerSession::writesCommitted),
				INSTANCE.mOtherWrites.stream(),
				Stream.of(SessionLease.release(pendingLeases)))
			.flatMap(stream -> stream)
			.toArray(CompletableFuture<?>[]::new);
		long startTime = System.currentTimeMillis();
		try {
			CompletableFuture.allOf(writes).get(MonumentaRedisSyncAPI.TIMEOUT_SECONDS, TimeUnit.SECONDS);
			MMLog.info(() -> "Waited " + (System.currentTimeMillis() - startTime) + "ms for player data writes to commit before closing redis");
		} catch (InterruptedException | ExecutionException | TimeoutException ex) {
			MMLog.severe("Player data writes still in flight when closing redis may be lost; leases not released expire on their own in "
				+ SessionLease.TTL_MILLIS / 1000 + "s", ex);
		}
	}

	/* ******************* Cached data, for the API ******************* */

	/** Blank if the player has no session here. Changes to that blank one aren't saved. */
	static ContentData getContentData(UUID uuid) {
		PlayerSession session = INSTANCE.active(uuid);
		return session == null ? new ContentData("") : session.getContentData();
	}

	static void setContentData(UUID uuid, ContentData contentData) {
		PlayerSession session = INSTANCE.active(uuid);
		if (session == null) {
			MMLog.warning("Ignoring content data change for uuid=" + uuid + " who has no session on this shard");
			return;
		}
		session.setContentData(contentData);
	}

	static @Nullable JsonObject getPluginData(UUID uuid) {
		PlayerSession session = INSTANCE.active(uuid);
		return session == null ? null : session.getPluginData();
	}

	static @Nullable Map<String, String> getShardData(UUID uuid) {
		PlayerSession session = INSTANCE.active(uuid);
		return session == null ? null : session.getShardData();
	}
}
