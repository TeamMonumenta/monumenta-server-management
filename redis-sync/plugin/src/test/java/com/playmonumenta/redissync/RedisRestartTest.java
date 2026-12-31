package com.playmonumenta.redissync;

import com.playmonumenta.redissync.utils.MMLog;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.embedded.RedisServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Redis stops and comes back, and takes a few seconds to load its data, during which it fails most commands. */
public class RedisRestartTest {
	private static final int KEYS = 60;

	@TempDir
	@SuppressWarnings("NullAway.Init")
	private Path mDir;
	private int mPort;

	@BeforeEach
	void setUp() throws Exception {
		MMLog.init("MonumentaRedisSyncTest");
		shutdownRedisAPI();
		try (ServerSocket probe = new ServerSocket(0)) {
			mPort = probe.getLocalPort();
		}
	}

	/* The next test's harness makes a new one */
	@AfterEach
	void shutdownRedisAPI() {
		@SuppressWarnings("NullAway") // Null if no test has connected yet
		boolean connected = RedisAPI.getInstance() != null;
		if (connected) {
			RedisAPI.getInstance().shutdown();
		}
	}

	@Test
	void writesDuringARestartAreAllKept() throws Exception {
		RedisServer redis = redis();
		redis.start();
		new RedisAPI("localhost", mPort);
		fill();

		List<CompletableFuture<Long>> writes = new ArrayList<>();
		CompletableFuture<Void> restarted = CompletableFuture.runAsync(() -> {
			saveAndShutDown();
			restart(redis);
		});
		try {
			/* Until well after it has loaded */
			for (int i = 0; i < 100; i++) {
				Thread.sleep(100);
				writes.add(push(i));
			}
			for (int i = 0; i < writes.size(); i++) {
				assertEquals(i + 1, writes.get(i).get(10, TimeUnit.SECONDS));
			}
			assertTrue(RedisAPI.getInstance().isReady());
		} finally {
			restarted.join();
			redis.stop();
		}
	}

	@Test
	void startingWaitsForRedisToLoad() throws Exception {
		RedisServer redis = redis();
		redis.start();
		new RedisAPI("localhost", mPort);
		fill();
		shutdownRedisAPI();
		saveAndShutDown();

		CompletableFuture<Void> connected = CompletableFuture.runAsync(() -> new RedisAPI("localhost", mPort));
		assertThrows(TimeoutException.class, () -> connected.get(2, TimeUnit.SECONDS));
		assertFalse(connected.isDone());
		CompletableFuture<Void> started = CompletableFuture.runAsync(() -> restart(redis));
		try {
			connected.get(20, TimeUnit.SECONDS);
			try (RedisAPI.BorrowedCommands<String, byte[]> conn = RedisAPI.borrowStringBytes()) {
				assertEquals(KEYS, conn.dbsize().get(1, TimeUnit.SECONDS));
			}
		} finally {
			started.join();
			redis.stop();
		}
	}

	/* Takes about 3 seconds to save KEYS as it stops, and to load them. It only answers clients every 2 MB while loading, so they have to be big */
	private RedisServer redis() throws Exception {
		return RedisServer.newRedisServer().port(mPort).setting("save ''").setting("dir " + mDir)
			.setting("rdbcompression no").setting("rdb-key-save-delay 50000").setting("key-load-delay 50000").build();
	}

	private static void restart(RedisServer redis) {
		try {
			/* It has exited, but this class still counts it as running */
			redis.stop();
			redis.start();
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void fill() throws Exception {
		try (RedisAPI.BorrowedCommands<String, String> conn = RedisAPI.borrow()) {
			for (int i = 0; i < KEYS - 1; i++) {
				conn.set("key" + i, "x".repeat(1_000_000));
			}
			conn.set("key" + (KEYS - 1), "x").get(10, TimeUnit.SECONDS);
		}
	}

	/* Not through lettuce, which would send it again after the restart */
	private void saveAndShutDown() {
		try (Socket socket = new Socket("localhost", mPort)) {
			socket.getOutputStream().write("SHUTDOWN SAVE\r\n".getBytes(StandardCharsets.UTF_8));
			assertEquals(-1, socket.getInputStream().read());
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static CompletableFuture<Long> push(int value) {
		try (RedisAPI.BorrowedCommands<String, byte[]> conn = RedisAPI.borrowStringBytes()) {
			return conn.rpush("list", SessionLease.bytes(Integer.toString(value))).toCompletableFuture();
		}
	}
}
