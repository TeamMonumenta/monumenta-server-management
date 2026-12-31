package com.playmonumenta.redissync;

import com.google.errorprone.annotations.MustBeClosed;
import com.playmonumenta.redissync.utils.MMLog;
import io.lettuce.core.AbstractRedisAsyncCommands;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.TransactionResult;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.event.Event;
import io.lettuce.core.event.connection.ConnectionActivatedEvent;
import io.lettuce.core.event.connection.ReconnectFailedEvent;
import io.lettuce.core.protocol.ProtocolVersion;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.Delay;
import io.lettuce.core.resource.NettyCustomizer;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

public class RedisAPI {
	private static final class StringByteCodec implements RedisCodec<String, byte[]> {
		private static final StringByteCodec INSTANCE = new StringByteCodec();
		private static final byte[] EMPTY = new byte[0];
		private final Charset mCharset = StandardCharsets.UTF_8;

		@Override
		public String decodeKey(final ByteBuffer bytes) {
			return mCharset.decode(bytes).toString();
		}

		@Override
		public byte[] decodeValue(final ByteBuffer bytes) {
			return getBytes(bytes);
		}

		@Override
		public ByteBuffer encodeKey(final String key) {
			return mCharset.encode(key);
		}

		@Override
		public ByteBuffer encodeValue(final byte[] value) {
			if (value == null) {
				return ByteBuffer.wrap(EMPTY);
			}

			return ByteBuffer.wrap(value);
		}

		private static byte[] getBytes(final ByteBuffer buffer) {
			final byte[] b = new byte[buffer.remaining()];
			buffer.get(b);
			return b;
		}
	}

	/*
	 * Lettuce sends commands again if redis goes away before answering them, except the oldest one when the
	 * connection ends with an error: that one fails. Redis doesn't answer while it saves on shutdown, so that
	 * could be a player's save. This hides the error, so lettuce only sees that the connection closed.
	 */
	private static final class KeepCommandsOnDisconnect extends ChannelInboundHandlerAdapter {
		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			if (cause instanceof IOException) {
				MMLog.debug(() -> "Lost connection to redis: " + cause);
				ctx.close();
			} else {
				ctx.fireExceptionCaught(cause);
			}
		}
	}

	/** Logs an exception every minute that redis isn't reachable, so that it shows up in the exception tracker. */
	private static final class OutageLogger {
		private static final long LOG_INTERVAL_SECONDS = 60;

		private long mDownSince;
		private long mNextLogSeconds;
		private boolean mDown = false;

		private void onEvent(Event event) {
			if (event instanceof ConnectionActivatedEvent) {
				mDown = false;
			} else if (event instanceof ReconnectFailedEvent failed) {
				if (!mDown) {
					mDown = true;
					mDownSince = System.nanoTime();
					mNextLogSeconds = LOG_INTERVAL_SECONDS;
				}
				long downSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - mDownSince);
				if (downSeconds >= mNextLogSeconds) {
					mNextLogSeconds = downSeconds + LOG_INTERVAL_SECONDS;
					MMLog.severe("Redis has been unavailable for " + downSeconds + " seconds, everything sent to it is waiting in memory",
						new IllegalStateException("Can't reconnect to redis", failed.getCause()));
				}
			}
		}
	}

	public static final RedisCodec<String, String> STRING_STRING_CODEC = StringCodec.UTF8;
	public static final RedisCodec<String, byte[]> STRING_BYTE_CODEC = StringByteCodec.INSTANCE;

	private static String callerFrames() {
		StackTraceElement[] stack = Thread.currentThread().getStackTrace();
		// skip: 0=getStackTrace, 1=callerFrames, 2=the RedisAPI entry method itself
		int start = 3;
		int end = Math.min(start + 5, stack.length);
		StringBuilder sb = new StringBuilder();
		for (int i = start; i < end; i++) {
			if (sb.length() > 0) {
				sb.append(" <- ");
			}
			sb.append(stack[i]);
		}
		return sb.toString();
	}

	private static final Duration RECONNECT_DELAY = Duration.ofSeconds(1);

	@SuppressWarnings("NullAway") // Required to avoid many null checks, this class will always be instantiated if this plugin is loaded
	private static RedisAPI INSTANCE = null;

	private final RedisClient mRedisClient;
	private final ClientResources mClientResources;
	private final StatefulRedisConnection<String, String> mConnection;
	private final StatefulRedisConnection<String, byte[]> mStringByteConnection;
	private final ReentrantLock mLock = new ReentrantLock();
	private final ReentrantLock mBytesLock = new ReentrantLock();

	/**
	 * Exclusive, try-with-resources handle to a Redis connection.
	 *
	 * <p>Holds a lock that prevents other threads from interleaving commands on the
	 * shared connection for the lifetime of the block. Always obtain via
	 * {@link RedisAPI#borrow()} or {@link RedisAPI#borrowStringBytes()}.
	 *
	 * <pre>{@code
	 * try (RedisAPI.BorrowedCommands<String, String> conn = RedisAPI.borrow()) {
	 *     conn.hset("my:key", "field", "value").exceptionally(...);
	 * }
	 * }</pre>
	 *
	 * <p>WARNING: Do not store or use this object outside its try-with-resources block.
	 * Do not call {@code multi()}/{@code exec()} directly; use
	 * {@link RedisAPI#multi(Consumer)} instead.
	 */
	public static final class BorrowedCommands<K, V> extends AbstractRedisAsyncCommands<K, V> implements AutoCloseable {
		private final ReentrantLock mLock;

		private BorrowedCommands(StatefulRedisConnection<K, V> connection, RedisCodec<K, V> codec, ReentrantLock lock) {
			super(connection, codec);
			mLock = lock;
		}

		@Override
		public void close() {
			MMLog.trace("[BorrowedCommands] releasing lock");
			mLock.unlock();
			MMLog.trace("[BorrowedCommands] lock released");
		}
	}

	/**
	 * Borrows exclusive access to the String/String Redis connection.
	 * Must be used in a try-with-resources statement.
	 */
	@MustBeClosed
	public static BorrowedCommands<String, String> borrow() {
		RedisAPI api = INSTANCE;
		MMLog.trace(() -> "[borrow] caller: " + callerFrames());
		MMLog.trace("[borrow] acquiring lock...");
		api.mLock.lock();
		MMLog.trace("[borrow] lock acquired");
		return new BorrowedCommands<>(api.mConnection, STRING_STRING_CODEC, api.mLock);
	}

	/**
	 * Borrows exclusive access to the String/byte[] Redis connection.
	 * Must be used in a try-with-resources statement.
	 */
	@MustBeClosed
	public static BorrowedCommands<String, byte[]> borrowStringBytes() {
		RedisAPI api = INSTANCE;
		MMLog.trace(() -> "[borrowStringBytes] caller: " + callerFrames());
		MMLog.trace("[borrowStringBytes] acquiring lock...");
		api.mBytesLock.lock();
		MMLog.trace("[borrowStringBytes] lock acquired");
		return new BorrowedCommands<>(api.mStringByteConnection, STRING_BYTE_CODEC, api.mBytesLock);
	}

	/**
	 * Executes a MULTI/EXEC transaction on the String/String connection.
	 *
	 * <p>Acquires the connection lock, issues MULTI, runs {@code block}, then issues
	 * EXEC automatically. The connection cannot escape the block and EXEC is
	 * guaranteed to be called (or DISCARD on exception).
	 *
	 * <pre>{@code
	 * RedisAPI.multi(conn -> {
	 *     conn.hset("my:key", "field", "a");
	 *     conn.hset("my:key", "field2", "b");
	 * }).whenComplete((result, ex) -> { ... });
	 * }</pre>
	 */
	public static CompletableFuture<TransactionResult> multi(Consumer<BorrowedCommands<String, String>> block) {
		RedisAPI api = INSTANCE;
		MMLog.trace(() -> "[multi] caller: " + callerFrames());
		MMLog.trace("[multi] acquiring lock...");
		api.mLock.lock();
		MMLog.trace("[multi] lock acquired");
		try {
			BorrowedCommands<String, String> conn = new BorrowedCommands<>(api.mConnection, STRING_STRING_CODEC, api.mLock);
			conn.multi();
			block.accept(conn);
			return conn.exec().toCompletableFuture();
		} catch (Exception e) {
			api.mConnection.async().discard();
			throw e;
		} finally {
			MMLog.trace("[multi] releasing lock");
			api.mLock.unlock();
			MMLog.trace("[multi] lock released");
		}
	}

	/**
	 * Executes a MULTI/EXEC transaction on the String/byte[] connection.
	 *
	 * <p>Acquires the connection lock, issues MULTI, runs {@code block}, then issues
	 * EXEC automatically. The connection cannot escape the block and EXEC is
	 * guaranteed to be called (or DISCARD on exception).
	 */
	public static CompletableFuture<TransactionResult> multiStringBytes(Consumer<BorrowedCommands<String, byte[]>> block) {
		RedisAPI api = INSTANCE;
		MMLog.trace(() -> "[multiStringBytes] caller: " + callerFrames());
		MMLog.trace("[multiStringBytes] acquiring lock...");
		api.mBytesLock.lock();
		MMLog.trace("[multiStringBytes] lock acquired");
		try {
			BorrowedCommands<String, byte[]> conn = new BorrowedCommands<>(api.mStringByteConnection, STRING_BYTE_CODEC, api.mBytesLock);
			conn.multi();
			block.accept(conn);
			return conn.exec().toCompletableFuture();
		} catch (Exception e) {
			api.mStringByteConnection.async().discard();
			throw e;
		} finally {
			MMLog.trace("[multiStringBytes] releasing lock");
			api.mBytesLock.unlock();
			MMLog.trace("[multiStringBytes] lock released");
		}
	}

	/** Blocks until redis is up and has loaded its data. */
	protected RedisAPI(String hostname, int port) {
		// OutOfDirectMemoryError workaround: https://github.com/redis/lettuce/issues/2590#issuecomment-1888683541
		// Shared, because each allocator keeps a few MB and every attempt to connect would make another
		PooledByteBufAllocator allocator = new PooledByteBufAllocator(false);
		mClientResources = ClientResources.builder()
			.nettyCustomizer(new NettyCustomizer() {
				@Override
				public void afterBootstrapInitialized(Bootstrap bootstrap) {
					bootstrap.option(ChannelOption.ALLOCATOR, allocator);
				}

				@Override
				public void afterChannelInitialized(Channel channel) {
					channel.pipeline().addFirst(new KeepCommandsOnDisconnect());
				}
			})
			// The default backs off to 30 seconds between attempts
			.reconnectDelay(Delay.constant(RECONNECT_DELAY))
			.build();
		mClientResources.eventBus().get().subscribe(new OutageLogger()::onEvent);
		mRedisClient = RedisClient.create(mClientResources, RedisURI.Builder.redis(hostname, port).build());
		/*
		 * While redis loads its data after a restart it accepts connections, but fails nearly every command.
		 * With RESP2 lettuce pings before it uses a connection, and that ping fails too, so it keeps
		 * the commands and tries again later. With RESP3 it doesn't ping, and every save that waited for
		 * redis to come back would be sent too early and lost.
		 */
		mRedisClient.setOptions(ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2).build());
		mConnection = connectOnceUp(mRedisClient::connect);
		mStringByteConnection = connectOnceUp(() -> mRedisClient.connect(StringByteCodec.INSTANCE));

		INSTANCE = this;
	}

	private static <T> T connectOnceUp(Supplier<T> connect) {
		for (int attempt = 0; ; attempt++) {
			try {
				return connect.get();
			} catch (RedisConnectionException ex) {
				if (attempt % 30 == 0) {
					Throwable cause = ex.getCause() == null ? ex : ex.getCause();
					MMLog.warning("Waiting for redis, can't start without it: " + cause.getMessage());
				}
			}
			try {
				Thread.sleep(RECONNECT_DELAY.toMillis());
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("Interrupted while waiting for redis", ex);
			}
		}
	}

	@SuppressWarnings("NullAway") // Clearing the singleton is intentional; borrow() after shutdown is a bug either way
	protected void shutdown() {
		mConnection.close();
		mStringByteConnection.close();
		mRedisClient.shutdown();
		mClientResources.shutdown();
		if (INSTANCE == this) {
			INSTANCE = null;
		}
	}

	/**
	 * A command inside a MULTI can fail on its own (WRONGTYPE, OOM) without failing the EXEC, and
	 * the rest of the transaction still applies. Returns the first such failure, if any.
	 */
	static @Nullable Throwable firstCommandError(@Nullable TransactionResult result) {
		if (result == null) {
			return null;
		}
		if (result.wasDiscarded()) {
			return new IllegalStateException("transaction was discarded");
		}
		for (Object item : result) {
			if (item instanceof Throwable error) {
				return error;
			}
		}
		return null;
	}

	public static RedisAPI getInstance() {
		return INSTANCE;
	}

	/** @deprecated Use {@link #borrow()} instead. */
	@Deprecated
	public RedisAsyncCommands<String, String> async() {
		MMLog.trace(() -> "[async] caller: " + callerFrames());
		return mConnection.async();
	}

	/** @deprecated Use {@link #borrowStringBytes()} instead. */
	@Deprecated
	public RedisAsyncCommands<String, byte[]> asyncStringBytes() {
		MMLog.trace(() -> "[asyncStringBytes] caller: " + callerFrames());
		return mStringByteConnection.async();
	}

	/** False while redis is down or still loading its data. Commands sent then wait until it's back. */
	public boolean isReady() {
		return mConnection.isOpen() && mStringByteConnection.isOpen();
	}
}
