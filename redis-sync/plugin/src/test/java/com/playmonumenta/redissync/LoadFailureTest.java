package com.playmonumenta.redissync;

import com.playmonumenta.redissync.RedisSyncTestHarness.TestPlayer;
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
