package com.playmonumenta.redissync;

import com.destroystokyo.paper.event.player.PlayerAdvancementDataLoadEvent;
import com.playmonumenta.redissync.RedisSyncTestHarness.TestPlayer;
import com.playmonumenta.redissync.event.PlayerJoinSetWorldEvent;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.bukkit.event.EventPriority;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Locations set through the API for a player here are written as part of their session: fenced, and in order with their saves. */
@ExtendWith(RedisSyncTestHarness.PerTest.class)
public class LocationWriteTest {
	private static final String ELSEWHERE = "elsewhere:0000";

	private static @Nullable String savedLocation(RedisSyncTestHarness harness, TestPlayer player, String world) throws Exception {
		return harness.redisHashGet(MonumentaRedisSyncAPI.getRedisPerShardDataPath(player), MonumentaRedisSyncAPI.getRedisPerShardDataWorldKey(world));
	}

	/** Set without waiting, just before leaving: the next login has it, as the write is in order with the final save and the release */
	@Test
	void locationSetJustBeforeLeavingIsLoaded(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		MonumentaRedisSyncAPI.setPlayerLocationOnWorld(player, "elsewhere", new Vector(1, 2, 3), 0, 0);
		MonumentaRedisSyncAPI.setPlayerWorldAndLocationOnShard(player, "othershard", "otherworld", new Vector(4, 5, 6), 0, 0);
		harness.disconnect(player);

		TestPlayer next = harness.join("Tester");
		String elsewhere = savedLocation(harness, next, "elsewhere");
		assertTrue(elsewhere != null && elsewhere.contains("[1.0,2.0,3.0]"), "location on this shard: " + elsewhere);
		String other = savedLocation(harness, next, "otherworld");
		assertTrue(other != null && other.contains("[4.0,5.0,6.0]"), "location on another shard: " + other);
	}

	/** An arrival location set while the join world is chosen is where the player loads, even with no shard data yet */
	@Test
	void arrivalLocationSetDuringTheLoadIsUsed(RedisSyncTestHarness harness) throws Exception {
		TestPlayer left = harness.savedAndLeft("Tester", 3);
		harness.redisDelete(MonumentaRedisSyncAPI.getRedisPerShardDataPath(left));
		harness.onEvent(PlayerJoinSetWorldEvent.class, event ->
			MonumentaRedisSyncAPI.setPlayerLocationOnWorld(event.getPlayer(), event.getWorld().getName(), new Vector(7, 8, 9), 0, 0));

		TestPlayer player = harness.join("Tester");
		assertEquals("[7.0,8.0,9.0]", harness.getAdapter().getLiveData(player).get("Pos").toString());
	}

	/** Set on another shard while the player is still loading, a location keeps what else that world's entry holds */
	@Test
	void locationSetWhileLoadingKeepsTheRestOfTheEntry(RedisSyncTestHarness harness) throws Exception {
		TestPlayer left = harness.savedAndLeft("Tester", 3);
		String path = MonumentaRedisSyncAPI.getRedisPerShardDataPath(left);
		String worldKey = MonumentaRedisSyncAPI.getRedisPerShardDataWorldKey("otherworld");
		harness.redisHashSet(path, worldKey, "{\"SpawnX\":5}");
		harness.onEvent(PlayerAdvancementDataLoadEvent.class, EventPriority.MONITOR, event ->
			MonumentaRedisSyncAPI.setPlayerWorldAndLocationOnShard(event.getPlayer(), "othershard", "otherworld", new Vector(4, 5, 6), 0, 0));

		harness.join("Tester");
		harness.awaitPluginCommandsExecuted();
		String entry = harness.redisHashGet(path, worldKey);
		assertTrue(entry != null && entry.contains("\"SpawnX\":5") && entry.contains("[4.0,5.0,6.0]"), entry);
	}

	/** Once another session holds the lease, a location set here is not written */
	@Test
	void locationIsNotWrittenOnceAnotherSessionHoldsTheLease(RedisSyncTestHarness harness) throws Exception {
		TestPlayer player = harness.join("Tester");
		harness.redisSet(SessionLease.key(player.getUniqueId()), ELSEWHERE, 60_000);

		CompletableFuture<Void> write = MonumentaRedisSyncAPI.setPlayerLocationOnWorld(player, "elsewhere", new Vector(1, 2, 3), 0, 0);
		assertThrows(ExecutionException.class, write::get);
		assertNull(savedLocation(harness, player, "elsewhere"));
	}

	/** A fake player has no session, so its location is refused rather than written into the real player's data */
	@Test
	void locationForAFakePlayerIsRefused(RedisSyncTestHarness harness) throws Exception {
		TestPlayer npc = harness.newPlayer("Tester");
		CompletableFuture<Void> write = MonumentaRedisSyncAPI.setPlayerLocationOnWorld(npc, "elsewhere", new Vector(1, 2, 3), 0, 0);
		assertThrows(ExecutionException.class, write::get);
		harness.awaitPluginCommandsExecuted();
		assertNull(savedLocation(harness, npc, "elsewhere"));
	}

	/** A Player from a connection that has closed is refused, rather than written over its account's newer session */
	@Test
	void locationForAnOldConnectionIsRefused(RedisSyncTestHarness harness) throws Exception {
		TestPlayer old = harness.join("Tester");
		harness.disconnect(old);
		harness.join("Tester");

		CompletableFuture<Void> write = MonumentaRedisSyncAPI.setPlayerLocationOnWorld(old, "elsewhere", new Vector(1, 2, 3), 0, 0);
		assertThrows(ExecutionException.class, write::get);
		harness.awaitPluginCommandsExecuted();
		assertNull(savedLocation(harness, old, "elsewhere"));
	}
}
