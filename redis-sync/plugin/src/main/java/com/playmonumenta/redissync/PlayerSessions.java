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
 * Every player's {@link PlayerSession} on this shard, and the login and disconnect handling that
 * starts and ends them. This decides whether a load event may load and a save event may save;
 * {@link DataEventListener} does the loading and saving.
 *
 * <p>A login starts at AsyncPlayerPreLoginEvent, which waits for the player's previous session
 * here to finish (its connection closed, and every write it made committed), then takes the
 * session lease and reads everything the login loads. The session starts at the first load
 * event, saves from the tick after PlayerJoinEvent, and ends at PlayerConnectionCloseEvent, which
 * Paper fires after the final save. The ended session stays here until its writes have
 * committed, for a reconnect to wait on.
 *
 * <p>The close event carries only a UUID, which is ambiguous only when a second connection for
 * the account gets past pre-login while the first is still here, which Velocity never causes.
 * The second connection is refused, and its close is told apart from the first's where possible;
 * where not, the first is refused too. The worst case is a refused login, never unsaved play.
 *
 * <p>The static methods are the entry points for the rest of the plugin; the instance methods
 * serve {@link DataEventListener}.
 */
public final class PlayerSessions implements Listener {
	private static final Component LOAD_ERROR_MSG =
		Component.text("Critical error occurred when loading playerdata! Please notify a moderator.", NamedTextColor.RED);
	@SuppressWarnings("NullAway") // Always set while the plugin is enabled
	private static PlayerSessions INSTANCE = null;

	private final Plugin mPlugin;
	private final VersionAdapter mAdapter;
	/* Each player's current session; an ended one until its writes have committed */
	private final ConcurrentMap<UUID, PlayerSession> mSessions = new ConcurrentHashMap<>();

	/*
	 * Logins let through pre-login whose session has not started yet. Guarded by this.
	 *
	 * Only these start a session: NPC plugins construct fake players, which fire load events but
	 * never a connection close, so their session would never end. A login that drops before
	 * loading leaves no session to close either, so a pending login expires, rather than wait for a
	 * later fake player with the UUID to start a session that never ends.
	 */
	private final Map<UUID, PendingLogin> mPendingLogins = new HashMap<>();
	private long mPendingLoginTimeoutMillis = 60_000;
	/* Player data writes made outside any session (stashes, offline edits), for shutdown to wait on */
	private final Set<CompletableFuture<?>> mOtherWrites = ConcurrentHashMap.newKeySet();

	/* Guarded by PlayerSessions */
	private static final class PendingLogin {
		/* Which pre-login made it */
		private final AsyncPlayerPreLoginEvent mEvent;
		/* Null with saving disabled */
		private final @Nullable LoginData mData;
		private final long mExpiresAt;
		/* The server has been handed the stats, which must happen before the session starts */
		private boolean mStatsLoaded = false;
		/* Another session holds the lease */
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

		/* From the main thread, so a hung shard stops renewing too */
		Bukkit.getScheduler().runTaskTimer(plugin, this::renewLeases, SessionLease.HEARTBEAT_TICKS, SessionLease.HEARTBEAT_TICKS);

		/* Anyone online as the plugin starts (it was reloaded under them) has no session, so would never be saved */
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

	/** Schedules work on the main thread from any thread, unless the plugin is being disabled, when there is no one left to do it for */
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

	/** The open session for this exact Player object, or null if there is none or it is another connection's */
	@Nullable PlayerSession current(Player player) {
		PlayerSession session = active(player.getUniqueId());
		return session != null && session.belongsTo(player) ? session : null;
	}

	/**
	 * The session a connection's load event should load into, or null if it must load nothing: a
	 * fake player, or a connection refused here, which is kicked. Paper fires the advancement load
	 * first, as the player is constructed, and the playerdata load later, so either may start the
	 * session; a datapack reload re-fires the advancement load for a player already playing.
	 */
	@Nullable PlayerSession sessionForLoad(Player player) {
		UUID uuid = player.getUniqueId();
		PlayerSession existing = mSessions.get(uuid);
		if (existing != null && existing.belongsTo(player)) {
			/* Possibly ended, if another connection's close (which carries only the UUID) was taken for this one's: then it does not load */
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
			/* A fake player from an NPC plugin, say, or a login that never loaded in time */
			MMLog.debug(() -> "Not loading " + player.getName() + " uuid=" + uuid + ", who has no pending login");
			return null;
		}
		if (existing != null && existing.hasPendingWrites()) {
			/* Pre-login waits for these, so this is a bug; the previous session stays, for the next login to wait on */
			releasePendingLease(uuid, login);
			return refuse(player, "the previous session's saves are still in flight, so loading now would read stale data");
		}
		String failure = login.mLost ? "another session took the lease before this login loaded"
			: login.mData != null && !login.mStatsLoaded ? "the server did not load the stats read for this login" : null;
		if (failure != null) {
			releasePendingLease(uuid, login);
			/* Kept, though failed, so PlayerLoginEvent refuses the connection */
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

	/* For a login that will not load. Does nothing if another session has taken the lease */
	private static void releasePendingLease(UUID uuid, @Nullable PendingLogin login) {
		if (login != null && login.mData != null) {
			MMLog.debug(() -> "Releasing session lease of a login that will not load uuid=" + uuid);
			SessionLease.release(uuid, login.mData.token());
		}
	}

	/**
	 * What the pending login for this player read, for the server's stats load, which carries only a
	 * UUID and fires before the session starts. Null if no login is pending, or saving is disabled.
	 * Not taken: another plugin may read the stats of the same UUID first, and each gets the same.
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

	/**
	 * Fails a load that cannot safely complete, so nothing the session holds is ever saved over the
	 * player's good data, and kicks the player. The session ends when the connection closes.
	 */
	void abortLoad(PlayerSession session, String reason) {
		Player player = session.getPlayer();
		MMLog.severe("Aborting load for player=" + player.getName() + " uuid=" + player.getUniqueId() + ": " + reason + ". Kicking to prevent data loss!");
		session.fail();
		runOnMainThread(() -> player.kick(LOAD_ERROR_MSG));
	}

	/** The session a save event should save into, or null if it must be skipped */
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
	 * The first event of a login, on an async thread before anything loads: the one place a login
	 * can wait for the player's previous connection here to be over.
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
		 * A player reconnecting straight after leaving can get here before their previous connection
		 * has closed, or before its final save has committed. Loading now would hand them the save
		 * before that one, which they would then save back over their progress.
		 *
		 * If the previous connection is still open (the client dropped and came back before this
		 * server noticed), the newest login wins, as in vanilla. It is closed here, before this login
		 * loads anything, so that its final save is what this login gets.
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
	 * Closes a previous connection for a player who is logging in again. One playing is kicked, which
	 * saves it as any disconnect does. One still loading has nothing worth saving and may not be
	 * kickable yet (there is no game connection during configuration), so it is failed: it never
	 * saves, and is kicked as soon as it joins. Either way its session ends when the connection
	 * closes, which the new login is waiting for.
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
	 * Takes the lease, waiting for the previous session anywhere to release it, and reads the login's
	 * data with it. After waitForPreviousSession, whose release it may need.
	 */
	@EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
	public void acquireLease(AsyncPlayerPreLoginEvent event) {
		UUID uuid = event.getPlayerProfile().getId();
		if (uuid == null || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
			return;
		}
		/*
		 * The newest login wins, as over a session here. An earlier one that has not loaded has most
		 * likely dropped, which nothing reports, and this one would wait for its lease until it expires.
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
			/* The script may still run after this gave up on it; this runs after it, on the same connection */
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
		String missing = data.missing();
		if (missing != null) {
			/*
			 * The exception tracker only gets log lines with an exception, and alerts once for each
			 * different message. The name is in the message so that every player gets an alert.
			 */
			MMLog.severe("Refusing login for uuid=" + uuid + " name=" + event.getName() + ": missing from redis: " + missing,
				new IllegalStateException("Player data of " + event.getName() + " is damaged, and they can't log in until it is restored. Missing: " + missing));
			SessionLease.release(uuid, token);
			event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Some of your player data is missing. Please notify a moderator, so that it can be restored.", NamedTextColor.RED));
			return;
		}
		MMLog.debug(() -> "Took session lease for " + event.getName() + " token=" + token + " after waiting " + waited + "ms");
		addPendingLogin(uuid, new PendingLogin(event, data, expiresAt));
	}

	private synchronized void addPendingLogin(UUID uuid, PendingLogin login) {
		/* Any login this replaces has lost the lease, as only one holds it */
		mPendingLogins.put(uuid, login);
	}

	/* Last: a login refused after it took the lease will never load to release it */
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

	/* The pending login for this player, or null if there is none, or it has expired, when its lease is released */
	private synchronized @Nullable PendingLogin pendingLogin(UUID uuid) {
		PendingLogin login = mPendingLogins.get(uuid);
		if (login != null && login.mExpiresAt < System.currentTimeMillis()) {
			mPendingLogins.remove(uuid);
			releasePendingLease(uuid, login);
			return null;
		}
		return login;
	}

	/* The heartbeat: renews the lease of every session and pending login here, in one script */
	private void renewLeases() {
		/* A lease that went missing is taken again for a session, but not for a login that may never load */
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

	/** The session or login holding {@code token} has lost the lease to another session: fail and kick it, or refuse it as it loads. Main thread */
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
	 * Refuses a connection that must not play: its session failed, or ended because another
	 * connection's close was taken for its own, or it has none, as a second connection for an account
	 * already here, or a login that loaded too late or after a newer one replaced it. The advancement
	 * load runs before this event, while the player has no game connection, so a kick would do nothing.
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
			/* The kick scheduled when the load failed did nothing if it ran before the player had a game connection */
			player.kick(LOAD_ERROR_MSG);
		} else {
			/*
			 * Other plugins load their own state in their join handlers, and a save before they have
			 * would write their empty state. Their MONITOR handlers may still run after this one, so
			 * saving starts on the next tick, once the join event is certainly over.
			 */
			Bukkit.getScheduler().runTask(mPlugin, session::joined);
		}
	}

	/* ******************* Disconnect ******************* */

	/* A player without a kept session (saving disabled, or joined without one) is never saved, so their quit is their end */
	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
	public void playerQuitEvent(PlayerQuitEvent event) {
		Player player = event.getPlayer();
		if (current(player) == null) {
			Bukkit.getPluginManager().callEvent(new PlayerSessionEndEvent(player, null));
		}
	}

	/*
	 * The end of every connection past pre-login, including ones that never joined. Paper fires it
	 * after the quit event and the final save, so nothing of the session is still needed. It is not
	 * always fired on the main thread.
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
		 * Before the in-game check, which would also ignore this close: the refused connection's
		 * close must be taken now, or this session's own close would later be taken for it.
		 */
		if (session.takeRefusedClose()) {
			MMLog.debug(() -> "Taking connection close for uuid=" + uuid + " as a refused duplicate login's");
			return;
		}
		/* Paper takes a player out of the game before their connection's close, so this is another connection's */
		if (Bukkit.getPlayer(uuid) == session.getPlayer()) {
			MMLog.debug(() -> "Ignoring connection close for uuid=" + uuid + " whose session's player is still in the game");
			return;
		}

		MMLog.debug(() -> "Ending session " + session);
		writeReplacement(session);
		PlayerSession.Leaving leaving = session.getLeaving();
		/* Before the session ends, which every later login of this player (here or anywhere) waits for */
		Bukkit.getPluginManager().callEvent(new PlayerSessionEndEvent(session.getPlayer(), leaving == null ? null : leaving.departure()));
		try {
			session.release();
		} finally {
			/* Whatever happens, so the next login can never wait on this one forever */
			session.end();
		}
		/* Only this session: a new login may already have replaced it */
		session.finished().whenComplete((ignored, ex) -> mSessions.remove(uuid, session));
		if (BukkitConfigAPI.getScoreboardCleanupEnabled()) {
			mAdapter.resetPlayerScores(session.getName(), Bukkit.getScoreboardManager().getMainScoreboard());
		}
	}

	/* Writes the data a handoff replaces the player's with, if they are leaving for one. After their final save, which redis runs first, as both go over the same connection */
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
	 * Asks the proxy, over the player's own connection, to take them off this shard for
	 * {@code leaving}. If they are still here and connected after {@code timeoutTicks}, the proxy
	 * never acted: the request is dropped and {@code onTimeout} runs. Main thread only.
	 *
	 * @throws RuntimeException if the message could not be sent; then nothing is left pending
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
				/* The proxy has acted; the quit is on its way */
				return;
			}
			MMLog.warning("Proxy did not act on " + leaving + " for player=" + session.getName() + " in time");
			session.setLeaving(null);
			onTimeout.run();
		}, timeoutTicks);
	}

	/** The open session for this exact Player object, or null */
	static @Nullable PlayerSession currentSession(Player player) {
		return INSTANCE.current(player);
	}

	/* ******************* Waiting for saves ******************* */

	/** Completes once every save made so far for this player, by their current or just-ended session, has committed */
	static CompletableFuture<Void> writesCommitted(Player player) {
		PlayerSession session = INSTANCE.mSessions.get(player.getUniqueId());
		return session == null ? CompletableFuture.completedFuture(null) : session.writesCommitted();
	}

	/** Runs {@code callback} (on the main thread if {@code sync}, else async) once every save made so far for this player has committed */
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

	/** Records a player data write made outside any session, so shutdown waits for it. Returns it. */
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
	 * Called while the plugin is being disabled, before redis is closed. Sessions removed at
	 * shutdown get no close event, so their pending handoffs are written and their leases released
	 * here, behind their saves, as at any session's end. Then waits, up to the usual timeout, for
	 * every write of player data handed to redis to commit: the shard stops as soon as it is empty,
	 * so the last player's final save may well still be in flight.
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

	/** The player's content data, or empty content data, not kept, if they have no session here */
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
