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
 * One player connection on this shard, from its first load event until PlayerConnectionCloseEvent.
 * {@link PlayerSessions} starts and ends sessions.
 *
 * <p>A session belongs to one {@link Player} object, not to a UUID, because Paper makes a new Player for
 * every connection. A plugin still holding the Player from an old connection can't save its old data over
 * the new one.
 *
 * <p>All writes for the player go through {@link #write} and {@link #release}. They use the same redis
 * connection, so redis runs them in the order they were made. A write fails if another session has taken the
 * {@link SessionLease}.
 */
final class PlayerSession {
	/**
	 * <pre>
	 * LOADING --join over--> PLAYING
	 * LOADING --load failed, or player logged in again--> FAILED
	 * LOADING, PLAYING --lease lost--> FAILED
	 * any --connection closed--> ENDED
	 * </pre>
	 * Some logins are refused before they load anything. Their session is FAILED from the start.
	 */
	enum State {
		/** Not saved yet, because other plugins may not have loaded their data */
		LOADING,
		PLAYING,
		/** Never saved, since the data may be incomplete or out of date. The player is refused or kicked. */
		FAILED,
		ENDED,
	}

	private final Player mPlayer;
	private final String mName;

	/** Why the proxy was asked to take the player off this shard. Unset again if the proxy doesn't do it in time. */
	sealed interface Leaving permits Transfer, Replacement {
		Departure departure();
	}

	/**
	 * Going to another shard. Every save until they leave uses the return location, because any of them could be
	 * the last.
	 */
	record Transfer(Departure.Transfer departure, @Nullable ReturnParams returnParams) implements Leaving {
	}

	/**
	 * Coming straight back to this shard with other data, such as a rollback. {@code write} runs after their
	 * final save, and {@code onWritten} gets the error or null.
	 */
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
	/* Null if saving is disabled or the login was refused */
	private final @Nullable String mLeaseToken;
	/* Guarded by this */
	private boolean mReleased = false;
	/* Main thread only */
	private @Nullable LoginData mLoginData;

	/*
	 * A second connection for this account that wasn't allowed to load. PlayerLoginEvent refuses it next, and
	 * then a close event comes for it, which must not end this session. Fake players from NPC plugins can end up
	 * here too, but they never get to PlayerLoginEvent and never close. Main thread only.
	 */
	private @Nullable Player mRefusedLogin = null;
	private int mRefusedClosesToCome = 0;

	/* Which saves of a full save are still to come. Main thread only. */
	private boolean mAwaitingAdvancementsSave = false;
	private boolean mAwaitingStatsSave = false;
	private boolean mUnpairedAdvancementsAtHead = false;
	/* Main thread only */
	private @Nullable String mAdvancements = null;

	private JsonObject mPluginData = new JsonObject();
	private Map<String, String> mShardData = new HashMap<>();
	private ContentData mContentData = new ContentData("");
	private PlayerStats mStats = new PlayerStats();

	private final Set<CompletableFuture<?>> mPendingWrites = ConcurrentHashMap.newKeySet();
	private final CompletableFuture<Void> mEnded = new CompletableFuture<>();

	/**
	 * {@code loginData} is null if this session must never save, because saving is disabled or the login is
	 * refused
	 */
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
		/* Set this now and not in the playerdata load, or a location set in between would be lost */
		mShardData = loginData.shardData();
	}

	@Nullable String getLeaseToken() {
		return mLeaseToken;
	}

	synchronized boolean isReleased() {
		return mReleased;
	}

	/** Null once the playerdata load has used it, or if the session holds no lease */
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

	/** Whether load events may load. PLAYING counts too, because a datapack reload loads advancements again. */
	boolean isLive() {
		return mState == State.LOADING || mState == State.PLAYING;
	}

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

	/** No more saves can be made after this. {@link #finished()} waits for the ones already made. */
	void end() {
		setState(State.ENDED);
		mEnded.complete(null);
	}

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

	/** If this is the second connection that wasn't allowed to load, returns true and expects a close event for it */
	boolean takeRefusedLogin(Player player) {
		if (mRefusedLogin != player) {
			return false;
		}
		mRefusedLogin = null;
		mRefusedClosesToCome++;
		return true;
	}

	/** Returns true if this close event belongs to a refused second connection, so it must not end this session */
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

	/** Locations on all shards and worlds, as last loaded or written. Main thread only. */
	Map<String, String> getShardData() {
		return mShardData;
	}

	ContentData getContentData() {
		return mContentData;
	}

	void setContentData(ContentData contentData) {
		mContentData = contentData;
	}

	PlayerStats getStats() {
		return mStats;
	}

	/* ******************* Writes ******************* */

	/**
	 * Fails if another session has taken the lease. In that case nothing is written, and this session is failed
	 * and the player kicked.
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
	 * Releases the lease, after all writes made so far. Nothing can be written after this. A late write would
	 * take the lease back, because redis still remembers this session as the last writer.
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

	/** Call this when a playerdata save is written. It covers all history lists except stats and advancements. */
	void beginPlayerdataSave() {
		mAwaitingAdvancementsSave = true;
		mAwaitingStatsSave = true;
	}

	/**
	 * Returns whether there was a playerdata save since the last call. If so, the stats list needs a new entry
	 * too.
	 */
	boolean takeAwaitingStatsSave() {
		boolean awaiting = mAwaitingStatsSave;
		mAwaitingStatsSave = false;
		return awaiting;
	}

	/**
	 * Returns whether to replace the newest advancements entry instead of pushing a new one.
	 *
	 * <p>Entry n of every history list has to come from the same save, or a rollback mixes data from different
	 * saves. A full save adds one entry to each list, but before a datapack reload the server saves only the
	 * advancements. That adds an entry which the other lists don't have, so the next advancements save has to
	 * replace it.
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
	 * What the server had at login or at the last advancements save. Null for a new player who hasn't saved yet.
	 *
	 * <p>A datapack reload saves the advancements and loads them again right away, so it has to get them from
	 * here. The save may not be in redis yet, or may have failed.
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

	/** Completes once redis has answered every write made so far, even if some of them failed */
	CompletableFuture<Void> writesCommitted() {
		CompletableFuture<?>[] writes = mPendingWrites.toArray(new CompletableFuture<?>[0]);
		/* trackWrite already logs failures */
		return CompletableFuture.allOf(writes).handle((ignored, ex) -> null);
	}

	boolean hasPendingWrites() {
		/*
		 * Don't use isEmpty() here. A finished write is removed by its own callback, which may run after the code
		 * that waited for it.
		 */
		return mPendingWrites.stream().anyMatch(write -> !write.isDone());
	}

	/** Completes once the session has ended and redis has answered all its writes, even if some of them failed */
	CompletableFuture<Void> finished() {
		return mEnded.thenCompose(ignored -> writesCommitted());
	}

	@Override
	public String toString() {
		return "PlayerSession{name=" + mName + " uuid=" + mPlayer.getUniqueId() + " state=" + mState
			+ (mLeaving != null ? " leaving=" + mLeaving : "") + "}";
	}
}
