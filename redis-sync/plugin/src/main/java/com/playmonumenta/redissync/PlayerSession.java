package com.playmonumenta.redissync;

import com.google.gson.JsonObject;
import com.playmonumenta.redissync.adapters.VersionAdapter.ReturnParams;
import com.playmonumenta.redissync.data.ContentData;
import com.playmonumenta.redissync.data.PlayerStats;
import com.playmonumenta.redissync.utils.MMLog;
import io.lettuce.core.TransactionResult;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/**
 * One connection's worth of a player on this shard, from its first load event until Paper fires
 * PlayerConnectionCloseEvent for it. {@link PlayerSessions} starts and ends sessions.
 *
 * <p>A session belongs to one {@link Player} object (Paper makes a new one per connection) and
 * is only used for events carrying that exact object, so a stale Player from an earlier
 * connection can never save over a newer one.
 *
 * <p>What the plugin keeps about a connection lives here, so it all starts and ends together: the
 * session lease, the data cached from redis, the writes handed to redis that have not committed
 * yet, and why the player is leaving ({@link Leaving}), if they are.
 *
 * <p>Every write of the session (its saves, a handoff's replacement, locations set through the
 * API, and last the release of its lease) goes through {@link #write} or {@link #release}, over
 * one redis connection, so redis runs them in the order they were made.
 */
final class PlayerSession {
	/**
	 * <pre>
	 * LOADING --join over--> PLAYING
	 * LOADING --load failed, or superseded--> FAILED
	 * LOADING, PLAYING --lease lost--> FAILED
	 * any --connection closed--> ENDED
	 * </pre>
	 * A login refused as its session starts (its lease lost, or its stats never loaded) gets a
	 * session that is FAILED from the start.
	 */
	enum State {
		/** From the first load event until the join event is over. Not saved: other plugins have not loaded their state yet */
		LOADING,
		/** Saved */
		PLAYING,
		/** The load failed or was refused. Never saved, since that would put partial data over the real thing; the player is refused at login, or kicked */
		FAILED,
		/** The connection has closed */
		ENDED,
	}

	private final Player mPlayer;
	private final String mName;

	/** Why the proxy has been asked to take the player off this shard, until they leave or the request times out */
	sealed interface Leaving permits Transfer, Replacement {
		Departure departure();
	}

	/** To another shard; the return location is applied to every save meanwhile, so the logout save carries it */
	record Transfer(Departure.Transfer departure, @Nullable ReturnParams returnParams) implements Leaving {
	}

	/** Back to this shard with their data replaced: {@code write} is made after their final save, and {@code onWritten} told how it went */
	record Replacement(String what, SessionLease.FencedWrite write, Consumer<@Nullable Throwable> onWritten) implements Leaving {
		@Override
		public Departure departure() {
			return new Departure.Handoff(what);
		}

		@Override
		public String toString() {
			return "Replacement[" + what + "]";
		}
	}

	private volatile State mState = State.LOADING;
	/* Main thread only */
	private @Nullable Leaving mLeaving = null;
	/* Null if the session holds no lease (saving disabled, or refused as it started) */
	private final @Nullable String mLeaseToken;
	/* Guarded by this */
	private boolean mReleased = false;
	/* What pre-login read, until the playerdata load has loaded it. Main thread only */
	private @Nullable LoginData mLoginData;

	/*
	 * Another connection for this account refused while loading, until PlayerLoginEvent refuses it
	 * too, and then the count of such connections whose close is still to come. NPC plugins'
	 * fake players also land here, but never reach PlayerLoginEvent, so never expect a close.
	 * Main thread only.
	 */
	private @Nullable Player mRefusedLogin = null;
	private int mRefusedClosesToCome = 0;

	/*
	 * Keeps the advancements history in step with the other lists, which a playerdata save pushes
	 * together. A full save makes the playerdata save and then the advancements save, but the server
	 * also saves advancements on their own, before a datapack reload. Main thread only.
	 */
	private boolean mAwaitingAdvancementsSave = false;
	/* A playerdata save pushed, and the stats save of the same full save has not come yet */
	private boolean mAwaitingStatsSave = false;
	private boolean mUnpairedAdvancementsAtHead = false;
	/* What the server held as of the login or the last advancements save, for a datapack reload to load back. Main thread only */
	private @Nullable String mAdvancements = null;

	private JsonObject mPluginData = new JsonObject();
	private Map<String, String> mShardData = new HashMap<>();
	private ContentData mContentData = new ContentData("");
	private PlayerStats mStats = new PlayerStats();

	private final Set<CompletableFuture<?>> mPendingWrites = ConcurrentHashMap.newKeySet();
	private final CompletableFuture<Void> mEnded = new CompletableFuture<>();

	/** A login's session, with what it read at pre-login; null for a session that never writes (saving is disabled, or the login is refused) */
	PlayerSession(Player player, @Nullable LoginData loginData) {
		mPlayer = player;
		mName = player.getName();
		mLoginData = loginData;
		if (loginData == null) {
			mLeaseToken = null;
			return;
		}
		mLeaseToken = loginData.token();
		mStats = loginData.stats();
		mAdvancements = loginData.advancements();
		/* From the start, so a location set during the load builds on it */
		mShardData = loginData.shardData();
	}

	@Nullable String getLeaseToken() {
		return mLeaseToken;
	}

	synchronized boolean isReleased() {
		return mReleased;
	}

	/** What pre-login read, or null once the playerdata load has taken it, or if the session holds no lease */
	@Nullable LoginData getLoginData() {
		return mLoginData;
	}

	void dropLoginData() {
		mLoginData = null;
	}

	boolean belongsTo(Player player) {
		return mPlayer == player;
	}

	Player getPlayer() {
		return mPlayer;
	}

	String getName() {
		return mName;
	}

	/* ******************* State ******************* */

	State getState() {
		return mState;
	}

	boolean isEnded() {
		return mState == State.ENDED;
	}

	/** Loading or playing: its load events load (a datapack reload re-fires the advancement load), and it can still fail */
	boolean isLive() {
		return mState == State.LOADING || mState == State.PLAYING;
	}

	/** The join event is over, so saving can start, unless the session has failed meanwhile */
	void joined() {
		if (mState == State.LOADING) {
			setState(State.PLAYING);
		}
	}

	void fail() {
		if (isLive()) {
			setState(State.FAILED);
		}
	}

	private void setState(State state) {
		State previous = mState;
		mState = state;
		MMLog.debug(() -> "Session player=" + mName + " " + previous + " -> " + state);
	}

	/**
	 * The connection has closed. No save can be made after this, so {@link #finished()} completes
	 * once the writes already made have committed.
	 */
	void end() {
		setState(State.ENDED);
		mEnded.complete(null);
	}

	/** Whether the session's saves are written: it has loaded and joined */
	boolean canSave() {
		return mState == State.PLAYING;
	}

	/* ******************* Departure ******************* */

	@Nullable Leaving getLeaving() {
		return mLeaving;
	}

	void setLeaving(@Nullable Leaving leaving) {
		mLeaving = leaving;
	}

	boolean isLeaving() {
		return mLeaving != null;
	}

	@Nullable ReturnParams getReturnParams() {
		return mLeaving instanceof Transfer transfer ? transfer.returnParams() : null;
	}

	/* ******************* Other connections for this account ******************* */

	void refusedLoad(Player player) {
		mRefusedLogin = player;
	}

	/** Whether this is the other connection refused while loading; if so its close is now expected */
	boolean takeRefusedLogin(Player player) {
		if (mRefusedLogin != player) {
			return false;
		}
		mRefusedLogin = null;
		mRefusedClosesToCome++;
		return true;
	}

	/** Takes a connection close as a refused connection's, if one is to come: it must not end this session */
	boolean takeRefusedClose() {
		if (mRefusedClosesToCome == 0) {
			return false;
		}
		mRefusedClosesToCome--;
		return true;
	}

	/* ******************* Cached data ******************* */

	JsonObject getPluginData() {
		return mPluginData;
	}

	void setPluginData(JsonObject pluginData) {
		mPluginData = pluginData;
	}

	/** The player's locations on every shard and world, as last loaded or written. Main thread only */
	Map<String, String> getShardData() {
		return mShardData;
	}

	ContentData getContentData() {
		return mContentData;
	}

	void setContentData(ContentData contentData) {
		mContentData = contentData;
	}

	/** The player's 64-bit stats, and the values the server was handed in their place */
	PlayerStats getStats() {
		return mStats;
	}

	/* ******************* Writes ******************* */

	/**
	 * Writes {@code write} if the session still holds its lease. A write that finds the lease lost
	 * fails, and the session is failed and its player kicked.
	 */
	synchronized CompletableFuture<Long> write(SessionLease.FencedWrite write, String failureMessage) {
		String token = mLeaseToken;
		if (token == null || mReleased) {
			String why = token == null ? "the session holds no lease" : "the session has released its lease";
			MMLog.severe(failureMessage + ": " + why);
			return CompletableFuture.failedFuture(new IllegalStateException(why));
		}
		UUID uuid = mPlayer.getUniqueId();
		CompletableFuture<Long> result = SessionLease.fencedWrite(uuid, token, write);
		trackWrite(result, () -> failureMessage);
		result.whenComplete((ignored, ex) -> {
			if (SessionLease.isLeaseLost(ex)) {
				PlayerSessions.runOnMainThread(() -> PlayerSessions.leaseLost(uuid, token));
			}
		});
		return result;
	}

	/**
	 * Sends the release of the lease as the session's last write. Redis runs it after the others,
	 * so it is sent without waiting for them. Nothing is written after it, since a write from this
	 * session, the last writer, could take the lease again.
	 */
	synchronized void release() {
		String token = mLeaseToken;
		if (token == null || mReleased) {
			return;
		}
		mReleased = true;
		CompletableFuture<Long> release = SessionLease.release(mPlayer.getUniqueId(), token);
		trackWrite(release, () -> "Failed to release session lease for player=" + mName + "; it expires on its own");
		release.thenAccept(released -> MMLog.debug(() -> "Released session lease for player=" + mName + " released=" + released));
	}

	/** A playerdata save is being made. It pushes onto every history list except stats and advancements, whose saves follow it */
	void beginPlayerdataSave() {
		mAwaitingAdvancementsSave = true;
		mAwaitingStatsSave = true;
	}

	/**
	 * A stats save is being made, or the full save is ending. Returns whether a playerdata save
	 * pushed since the last call, so the stats list needs an entry to match it.
	 */
	boolean takeAwaitingStatsSave() {
		boolean awaiting = mAwaitingStatsSave;
		mAwaitingStatsSave = false;
		return awaiting;
	}

	/**
	 * An advancements save is being made. Returns whether it should replace the newest advancements
	 * entry rather than push a new one: it should if that entry was pushed by an advancements save
	 * that was not part of a full save, and so has no matching entry on the other lists.
	 */
	boolean beginAdvancementsSave(String json) {
		boolean replaceHead = mUnpairedAdvancementsAtHead;
		boolean lone = !mAwaitingAdvancementsSave;
		mUnpairedAdvancementsAtHead = lone;
		mAwaitingAdvancementsSave = false;
		mAdvancements = json;
		return replaceHead;
	}

	/**
	 * The advancements the server held as of the login or the last advancements save; null for a
	 * new player who has not saved yet. A datapack reload saves advancements and then loads them
	 * again, so this is what it gets back, even if the save failed.
	 */
	@Nullable String getAdvancements() {
		return mAdvancements;
	}

	private void trackWrite(CompletableFuture<?> write, Supplier<String> failureMessage) {
		mPendingWrites.add(write);
		write.whenComplete((result, ex) -> {
			mPendingWrites.remove(write);
			Throwable failure = ex != null ? ex : result instanceof TransactionResult transaction ? RedisAPI.firstCommandError(transaction) : null;
			if (failure != null) {
				MMLog.severe(failureMessage.get(), failure);
			}
		});
	}

	/** Completes once every write made so far has been acknowledged by redis, successfully or not */
	CompletableFuture<Void> writesCommitted() {
		CompletableFuture<?>[] writes = mPendingWrites.toArray(new CompletableFuture<?>[0]);
		/* Failures are logged as they happen; waiting only needs to know the write is over */
		return CompletableFuture.allOf(writes).handle((ignored, ex) -> null);
	}

	boolean hasPendingWrites() {
		/* Not isEmpty(): a write leaves the set in its own completion callback, which can run after something waiting on it */
		return mPendingWrites.stream().anyMatch(write -> !write.isDone());
	}

	/** Completes once the session has ended and every write it made (the release last) has been acknowledged by redis */
	CompletableFuture<Void> finished() {
		return mEnded.thenCompose(ignored -> writesCommitted());
	}

	@Override
	public String toString() {
		return "PlayerSession{name=" + mName + " uuid=" + mPlayer.getUniqueId() + " state=" + mState
			+ (mLeaving != null ? " leaving=" + mLeaving : "") + "}";
	}
}
