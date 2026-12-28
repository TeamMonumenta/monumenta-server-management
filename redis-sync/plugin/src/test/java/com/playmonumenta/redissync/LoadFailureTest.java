package com.playmonumenta.redissync;

import com.playmonumenta.redissync.RedisSyncTestHarness.TestPlayer;
import java.util.List;
import java.util.UUID;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failed load fails closed: the player is not let play with whatever partial state they ended
 * up with, because saving that would overwrite their real data. Nor are they locked out: once
 * whatever broke is fixed, they can log in.
 */
@ExtendWith(RedisSyncTestHarness.PerTest.class)
public class LoadFailureTest {
	@Test
	void playerdataThatFailsToLoadIsNeitherPlayedNorSavedOver(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		String dataPath = MonumentaRedisSyncAPI.getRedisDataPath(saved);
		String good = harness.redisListEntry(dataPath, 0);
		harness.redisSetListEntry(dataPath, 0, "not valid data");

		TestPlayer failed = harness.newPlayer("Tester");
		assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(failed));
		assertFalse(harness.getAdapter().getLiveData(failed).has("XpLevel"), "nothing loaded");
		harness.awaitWithTicks("player kicked", () -> !failed.isPlaced());
		harness.awaitPluginCommandsExecuted();
		assertEquals(1, harness.redisListLength(dataPath), "the kick's save did not push over the stored data");

		harness.redisSetListEntry(dataPath, 0, String.valueOf(good));
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is repaired");
	}

	/**
	 * The advancement load runs before the player has a game connection, when a kick does nothing
	 * (CraftPlayer.kick returns early). So the login has to be refused outright.
	 */
	@Test
	void advancementsThatFailToLoadRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		String advancementsPath = MonumentaRedisSyncAPI.getRedisAdvancementsPath(saved);
		harness.redisRename(advancementsPath, advancementsPath + ".good");
		harness.redisBreakKey(advancementsPath);

		assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(harness.newPlayer("Tester")));

		harness.redisRename(advancementsPath + ".good", advancementsPath);
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is repaired");
	}

	/**
	 * Stats are read at pre-login with the rest of the login's data, so a failure to read them
	 * refuses the login. Otherwise the server's fallback stats would overwrite the ones in redis.
	 */
	@Test
	void statsThatFailToLoadRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		String statsPath = MonumentaRedisSyncAPI.getRedisStatsPath(saved);
		harness.redisRename(statsPath, statsPath + ".good");
		harness.redisBreakKey(statsPath);

		assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(harness.newPlayer("Tester")));

		harness.redisDelete(statsPath);
		harness.redisRename(statsPath + ".good", statsPath);
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is repaired");
	}

	@Test
	void missingScoresOrPluginDataRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		UUID uuid = saved.getUniqueId();
		String scoresPath = MonumentaRedisSyncAPI.getRedisScoresPath(uuid);
		String pluginsPath = MonumentaRedisSyncAPI.getRedisPluginDataPath(uuid);
		for (List<String> lost : List.of(List.of(scoresPath), List.of(pluginsPath), List.of(scoresPath, pluginsPath))) {
			for (String path : lost) {
				harness.redisRename(path, path + ".good");
			}

			assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(harness.newPlayer("Tester")), "missing " + lost);
			harness.awaitWithTicks("lease released", () -> harness.leaseHolder(uuid) == null);
			assertEquals(1, harness.redisListLength(MonumentaRedisSyncAPI.getRedisDataPath(uuid)), "nothing saved");

			for (String path : lost) {
				assertEquals(0, harness.redisListLength(path), "nothing saved");
				harness.redisRename(path + ".good", path);
			}
		}
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is restored");
	}

	@Test
	void missingPlayerdataRefusesTheLoginOfAnEstablishedPlayer(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		UUID uuid = saved.getUniqueId();
		List<String> together = List.of(MonumentaRedisSyncAPI.getRedisDataPath(uuid), MonumentaRedisSyncAPI.getRedisHistoryPath(uuid),
			MonumentaRedisSyncAPI.getRedisScoresPath(uuid), MonumentaRedisSyncAPI.getRedisPluginDataPath(uuid));
		for (String left : together.subList(1, together.size())) {
			for (String path : together) {
				if (!path.equals(left)) {
					harness.redisRename(path, path + ".good");
				}
			}

			assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(harness.newPlayer("Tester")), "only " + left);
			harness.awaitWithTicks("lease released", () -> harness.leaseHolder(uuid) == null);
			assertEquals(1, harness.redisListLength(left), "nothing saved");

			for (String path : together) {
				if (!path.equals(left)) {
					assertEquals(0, harness.redisListLength(path), "nothing saved");
					harness.redisRename(path + ".good", path);
				}
			}
		}
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is restored");
	}

	/** Only playerdata, history, scores and plugin data show that a player isn't new */
	@Test
	void leftoverDataSavedSeparatelyDoesNotRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisDataPath(saved));
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisHistoryPath(saved));
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisScoresPath(saved));
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisPluginDataPath(saved));

		assertTrue(harness.join("Tester").isPlaced());
	}

	/** A player without any scores or plugin data has them saved as {} */
	@Test
	void emptyObjectsDoNotRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		harness.redisSetListEntry(MonumentaRedisSyncAPI.getRedisScoresPath(saved), 0, "{}");
		harness.redisSetListEntry(MonumentaRedisSyncAPI.getRedisPluginDataPath(saved), 0, "{}");

		assertTrue(harness.join("Tester").isPlaced());
	}

	@Test
	void emptyScoresOrPluginDataAreNotSavedOver(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		for (String path : List.of(MonumentaRedisSyncAPI.getRedisScoresPath(saved), MonumentaRedisSyncAPI.getRedisPluginDataPath(saved))) {
			String good = harness.redisListEntry(path, 0);
			assertNotNull(good);
			for (String empty : List.of("", "null")) {
				harness.redisSetListEntry(path, 0, empty);
				TestPlayer failed = harness.newPlayer("Tester");
				harness.login(failed);
				harness.awaitWithTicks("player kicked", () -> !failed.isPlaced());
				harness.awaitPluginCommandsExecuted();
				assertEquals(1, harness.redisListLength(path), "nothing saved");
			}
			harness.redisSetListEntry(path, 0, good);
		}
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is restored");
	}

	/** Older players have no stats, and a first save that was cut short can lack advancements */
	@Test
	void missingStatsOrAdvancementsDoNotRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisStatsPath(saved));
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisAdvancementsPath(saved));

		TestPlayer player = harness.join("Tester");
		assertTrue(player.isPlaced());
		assertTrue(harness.hasScores(player));
	}

	/** Stats that cannot be parsed refuse the login: their 64-bit values are nowhere else, so starting from none would lose them */
	@Test
	void statsThatCannotBeParsedRefuseTheLogin(RedisSyncTestHarness harness) throws Exception {
		TestPlayer saved = harness.savedAndLeft("Tester", 9);
		String statsPath = MonumentaRedisSyncAPI.getRedisStatsPath(saved);
		String good = harness.redisListEntry(statsPath, 0);
		assertNotNull(good);
		harness.redisSetListEntry(statsPath, 0, "not json {");

		assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, harness.login(harness.newPlayer("Tester")));
		harness.awaitPluginCommandsExecuted();
		assertEquals(1, harness.redisListLength(statsPath), "nothing saved over them");

		harness.redisSetListEntry(statsPath, 0, good);
		assertEquals(9, harness.progress(harness.join("Tester")), "logs in once the data is repaired");
	}

	/**
	 * A datapack reload saves each player's advancements, then loads them again from what it saved,
	 * kept on the session. If that save fails, the player still gets back what they had, rather
	 * than older advancements from redis.
	 */
	@Test
	void reloadKeepsAdvancementsWhoseSaveFailed(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		harness.setProgress(player, 9);
		MonumentaRedisSyncAPI.savePlayer(player);
		harness.awaitSaved(player);
		String advancementsPath = MonumentaRedisSyncAPI.getRedisAdvancementsPath(player);
		harness.redisBreakKey(advancementsPath);

		harness.setProgress(player, 10);
		harness.reloadDatapacks();
		harness.awaitPluginCommandsExecuted();

		assertTrue(player.isPlaced(), "still playing");
		assertEquals(10, harness.progressExceptStats(player));
	}
}
