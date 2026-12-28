package com.playmonumenta.redissync;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.playmonumenta.redissync.data.PlayerStats;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Everything a login loads from redis, read at pre-login in the same script that takes the session
 * lease, so the load events on the main thread never wait for redis. Each raw value is null if redis
 * has none, as for a new player.
 *
 * @param token       the lease's token, which the login's session writes with
 * @param stats       the 64-bit stats, empty if none are saved
 * @param serverStats the stats JSON to hand the server in their place, or null if none are saved
 * @param history     which shard made the newest save, and when
 * @param shardData   mutable: it becomes the session's copy of the player's shard data
 */
record LoginData(
	String token, byte @Nullable [] data, @Nullable String advancements, @Nullable String scores, @Nullable String plugins,
	@Nullable String content, PlayerStats stats, @Nullable String serverStats, @Nullable String history,
	Map<String, String> shardData
) {
	/* The lists in the order the script reads them, then the shard data hash */
	static String[] keys(UUID uuid) {
		return new String[] {
			MonumentaRedisSyncAPI.getRedisDataPath(uuid),
			MonumentaRedisSyncAPI.getRedisAdvancementsPath(uuid),
			MonumentaRedisSyncAPI.getRedisScoresPath(uuid),
			MonumentaRedisSyncAPI.getRedisPluginDataPath(uuid),
			MonumentaRedisSyncAPI.getRedisContentPath(uuid),
			MonumentaRedisSyncAPI.getRedisStatsPath(uuid),
			MonumentaRedisSyncAPI.getRedisHistoryPath(uuid),
			MonumentaRedisSyncAPI.getRedisPerShardDataPath(uuid),
		};
	}

	/*
	 * Reads keys(), which follow KEYS[1] and KEYS[2] (the lease and its last writer), into the table `read`: the head of each list,
	 * false if it is empty (a nil would cut the reply short), then the hash, flat.
	 */
	static final String READ_LUA = """
		local read = {}
		for i = 3, #KEYS - 1 do read[#read + 1] = redis.call('LINDEX', KEYS[i], 0) end
		read[#read + 1] = redis.call('HGETALL', KEYS[#KEYS])
		""";

	/**
	 * Parses what {@link #READ_LUA} read, starting at index {@code first} of the reply.
	 *
	 * @throws RuntimeException if the stats cannot be parsed: their 64-bit values are nowhere else,
	 *                          so the login must not go ahead without them
	 */
	static LoginData parse(String token, List<?> reply, int first) {
		Map<String, String> shardData = new HashMap<>();
		if (reply.get(first + 7) instanceof List<?> flat) {
			for (int i = 0; i + 1 < flat.size(); i += 2) {
				shardData.put(string(flat.get(i)), string(flat.get(i + 1)));
			}
		}
		String savedStats = nullableString(reply.get(first + 5));
		PlayerStats stats = new PlayerStats();
		String serverStats = null;
		if (savedStats != null) {
			JsonObject root = JsonParser.parseString(savedStats).getAsJsonObject();
			stats = PlayerStats.load(root);
			serverStats = root.toString();
		}
		return new LoginData(token, (byte[]) reply.get(first), nullableString(reply.get(first + 1)),
			nullableString(reply.get(first + 2)), nullableString(reply.get(first + 3)), nullableString(reply.get(first + 4)), stats, serverStats,
			nullableString(reply.get(first + 6)), shardData);
	}

	/**
	 * Which of playerdata, scores and plugin data were lost, or null if none were. They are saved together with
	 * the history, so a new player has none of the four and everybody else has all of them. Stats and
	 * advancements are saved separately and may be missing.
	 */
	@Nullable String missing() {
		if (data == null && history == null && scores == null && plugins == null) {
			return null;
		}
		List<String> missing = new ArrayList<>();
		if (data == null) {
			missing.add("playerdata");
		}
		if (scores == null) {
			missing.add("scores");
		}
		if (plugins == null) {
			missing.add("plugin data");
		}
		return missing.isEmpty() ? null : String.join(", ", missing);
	}

	private static @Nullable String nullableString(@Nullable Object value) {
		return value == null ? null : string(value);
	}

	private static String string(@Nullable Object value) {
		return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(value);
	}
}
