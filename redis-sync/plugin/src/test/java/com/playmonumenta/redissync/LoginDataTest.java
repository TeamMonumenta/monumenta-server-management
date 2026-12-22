package com.playmonumenta.redissync;

import com.destroystokyo.paper.event.player.PlayerAdvancementDataLoadEvent;
import com.destroystokyo.paper.event.player.PlayerDataLoadEvent;
import com.destroystokyo.paper.event.player.PlayerDataSaveEvent;
import com.playmonumenta.redissync.MonumentaRedisSyncAPI.RedisPlayerData;
import com.playmonumenta.redissync.RedisSyncTestHarness.TestPlayer;
import com.playmonumenta.redissync.event.PlayerJoinSetWorldEvent;
import java.io.File;
import java.net.InetAddress;
import java.nio.file.Files;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static com.playmonumenta.redissync.RedisSyncTestHarness.UNUSED_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A login's data is read at pre-login with its lease, so its load events, on the main thread, never wait for redis. */
@ExtendWith(RedisSyncTestHarness.PerTest.class)
public class LoginDataTest {
	private static final String ELSEWHERE = "elsewhere:0000";

	/* The history lists a login loads progress from */
	private static final List<Function<UUID, String>> PROGRESS_LISTS = List.of(
		MonumentaRedisSyncAPI::getRedisDataPath, MonumentaRedisSyncAPI::getRedisScoresPath,
		MonumentaRedisSyncAPI::getRedisAdvancementsPath, MonumentaRedisSyncAPI::getRedisStatsPath);

	/** Data changed in redis behind the plugin's back after pre-login is not what loads: the loads read nothing */
	@Test
	void loadsComeFromWhatPreLoginRead(RedisSyncTestHarness harness) throws Exception {
		harness.savedAndLeft("Tester", 5);
		TestPlayer other = harness.savedAndLeft("Other", 9);

		TestPlayer player = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.preLogin(player));
		for (Function<UUID, String> list : PROGRESS_LISTS) {
			harness.redisSetListEntry(list.apply(player.getUniqueId()), 0, Objects.requireNonNull(harness.redisListEntry(list.apply(other.getUniqueId()), 0)));
		}
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.completeLogin(player));

		assertEquals(5, harness.progress(player));
	}

	/** An offline edit made after pre-login is refused, as the login holds the lease, so the data it read is still the newest */
	@Test
	void offlineEditAfterPreLoginIsRefused(RedisSyncTestHarness harness) throws Exception {
		TestPlayer left = harness.savedAndLeft("Tester", 5);
		RedisPlayerData edit = MonumentaRedisSyncAPI.getOfflinePlayerData(left.getUniqueId()).get();

		TestPlayer player = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.preLogin(player));
		assertFalse(MonumentaRedisSyncAPI.saveOfflinePlayerData(edit).get());
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.completeLogin(player));

		assertEquals(5, harness.progress(player));
		assertEquals(1, harness.redisListLength(MonumentaRedisSyncAPI.getRedisDataPath(player)));
	}

	/** A login whose lease another session takes before it loads is refused, rather than playing on data it no longer owns */
	@Test
	void loginIsRefusedIfItsLeaseIsTakenBeforeItLoads(RedisSyncTestHarness harness) throws Exception {
		harness.savedAndLeft("Tester", 5);
		TestPlayer player = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.preLogin(player));

		harness.redisSet(SessionLease.key(player.getUniqueId()), ELSEWHERE, 60_000);
		harness.tick((int) SessionLease.HEARTBEAT_TICKS);
		harness.awaitWithTicks("the heartbeat finds the lease lost", () -> PlayerSessions.isPendingLoginLost(player.getUniqueId()));

		/* Refused as it loads; like every load refusal, it is kicked as soon as it can be, at the join */
		harness.completeLogin(player);
		harness.awaitWithTicks("kicked", () -> !player.isPlaced());
		assertEquals(ELSEWHERE, harness.leaseHolder(player.getUniqueId()), "not released, as it was never this login's");
	}

	/** A fake player (an NPC plugin's, or an offline inventory view) gets nothing from redis, even with a real player's UUID */
	@Test
	void fakePlayerLoadsNothing(RedisSyncTestHarness harness) throws Exception {
		harness.savedAndLeft("Tester", 5);
		TestPlayer npc = harness.newPlayer("Tester");

		PlayerAdvancementDataLoadEvent advancements = new PlayerAdvancementDataLoadEvent(npc, UNUSED_PATH);
		harness.callEvent(advancements);
		PlayerDataLoadEvent data = new PlayerDataLoadEvent(npc, UNUSED_PATH);
		harness.callEvent(data);

		assertNull(advancements.getJsonData());
		assertNull(data.getData());
	}

	/**
	 * A datapack reload saves advancements alone, then loads them again: from what it saved, kept on
	 * the session. pauseRedisWrites holds up every command, reads included, so a read from redis
	 * would make the reload wait.
	 */
	@Test
	void datapackReloadDoesNotWaitForRedis(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		harness.setProgress(player, 1);
		MonumentaRedisSyncAPI.savePlayer(player);
		harness.awaitSaved(player);

		harness.setProgress(player, 2);
		harness.pauseRedisWrites(3000);
		long startTime = System.currentTimeMillis();
		harness.reloadDatapacks();
		long elapsed = System.currentTimeMillis() - startTime;

		assertTrue(elapsed < 1000, "the reload waited " + elapsed + "ms");
		assertEquals(2, harness.progress(player));
		harness.awaitSaved(player);
		assertEquals(List.of(2, 1), harness.savedProgressHistory(player), "the reload's full save took the place of the lone advancements save");
	}

	/** A datapack reload after a save of playerdata alone (Player#saveData) still gets back what the server held */
	@Test
	void datapackReloadAfterAPlayerdataOnlySaveKeepsPlaying(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		harness.setProgress(player, 1);
		harness.callEvent(new PlayerDataSaveEvent(player, UNUSED_PATH, harness.getAdapter().getLiveData(player).deepCopy()));
		harness.setProgress(player, 3);

		harness.reloadDatapacks();
		harness.awaitPluginCommandsExecuted();
		assertTrue(player.isPlaced(), "still playing");
		assertEquals(3, harness.progressExceptStats(player));
	}

	/** Between the playerdata load and the join, a datapack reload loads back the login's advancements */
	@Test
	void advancementsLoadedAgainWhileLoadingAreTheLogins(RedisSyncTestHarness harness) throws Exception {
		TestPlayer left = harness.savedAndLeft("Tester", 5);
		String saved = harness.redisListEntry(MonumentaRedisSyncAPI.getRedisAdvancementsPath(left), 0);
		AtomicBoolean reload = new AtomicBoolean(true);
		AtomicReference<String> reloaded = new AtomicReference<>();
		harness.onEvent(PlayerJoinSetWorldEvent.class, event -> {
			if (reload.getAndSet(false)) {
				PlayerAdvancementDataLoadEvent again = new PlayerAdvancementDataLoadEvent(event.getPlayer(), UNUSED_PATH);
				harness.callEvent(again);
				reloaded.set(again.getJsonData());
			}
		});

		TestPlayer player = harness.join("Tester");
		assertEquals(saved, reloaded.get());
		assertEquals(5, harness.progress(player));
	}

	/**
	 * Another plugin calling Player#loadData fires the playerdata load again. The player plays on with
	 * what they have, and the server must not read its own file for them in place of the missing data.
	 */
	@Test
	void secondPlayerdataLoadChangesNothing(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		harness.setProgress(player, 7);

		File serversFile = File.createTempFile("playerdata", ".dat");
		try {
			PlayerDataLoadEvent again = new PlayerDataLoadEvent(player, serversFile);
			harness.callEvent(again);
			assertNull(again.getData());
			assertFalse(again.getPath().exists(), "the server is not left to read its own file");
		} finally {
			Files.delete(serversFile.toPath());
		}

		harness.tick(2);
		assertTrue(player.isPlaced(), "still playing");
		harness.disconnect(player);
		assertEquals(7, harness.progress(harness.join("Tester")), "and saved");
	}

	/** A login whose stats load never came is refused, rather than play with stats the server got elsewhere, and releases its lease */
	@Test
	void loginWhoseStatsLoadNeverCameIsRefused(RedisSyncTestHarness harness) throws Exception {
		harness.savedAndLeft("Tester", 5);
		TestPlayer player = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.preLogin(player));

		harness.callEvent(new PlayerAdvancementDataLoadEvent(player, UNUSED_PATH));
		PlayerLoginEvent login = new PlayerLoginEvent(player, "localhost", InetAddress.getLoopbackAddress());
		harness.callEvent(login);
		assertNotEquals(PlayerLoginEvent.Result.ALLOWED, login.getResult());
		harness.awaitWithTicks("lease released", () -> harness.leaseHolder(player.getUniqueId()) == null);
	}

	/** A pre-login refused after another one for the same player was let through leaves that one's pending login alone */
	@Test
	void refusedPreLoginLeavesAnotherLoginAlone(RedisSyncTestHarness harness) throws Exception {
		harness.savedAndLeft("Tester", 5);
		TestPlayer player = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.preLogin(player));
		String lease = harness.leaseHolder(player.getUniqueId());

		AsyncPlayerPreLoginEvent refused = new AsyncPlayerPreLoginEvent(player.getName(), InetAddress.getLoopbackAddress(), player.getUniqueId(), false);
		refused.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("refused"));
		Thread worker = new Thread(() -> harness.callEvent(refused), "refused-prelogin");
		worker.start();
		worker.join();

		assertEquals(lease, harness.leaseHolder(player.getUniqueId()));
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.completeLogin(player));
		assertEquals(5, harness.progress(player));
	}
}
