package com.playmonumenta.worlds.paper;

import com.playmonumenta.worlds.common.MMLog;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.apache.logging.log4j.Level;

/*
 * Runs WorldCopier for world_copy_tests/run_java_test.py, without needing Redis.
 *
 * If MONUMENTA_WORLD_COPY_TEST is set, WorldManagementPlugin.onLoad() calls this. It copies every world in the inputs
 * folder and then stops the server. It has to be in onLoad(), because MonumentaRedisSync connects to Redis when it's
 * enabled. This only checks that copying doesn't throw. validate.py looks at the copies afterwards.
 */
public final class WorldCopyTestHarness {
	private static final String ENABLE_ENV = "MONUMENTA_WORLD_COPY_TEST";
	private static final String INPUTS_ENV = "MONUMENTA_WORLD_COPY_TEST_INPUTS";
	private static final String OUTPUTS_ENV = "MONUMENTA_WORLD_COPY_TEST_OUTPUTS";
	// Optional: TRACE|DEBUG|INFO|WARN|ERROR. With TRACE, WorldCopier logs every region file.
	private static final String LOG_LEVEL_ENV = "MONUMENTA_WORLD_COPY_TEST_LOG_LEVEL";
	private static final String LOG_PREFIX = "[world-copy-test] ";

	public static boolean isEnabled() {
		String value = System.getenv(ENABLE_ENV);
		return value != null && !value.isEmpty();
	}

	/** Never returns, because it stops the server */
	public static void runAndExit() {
		int exitCode;
		try {
			exitCode = run();
		} catch (RuntimeException | IOException ex) {
			MMLog.severe(LOG_PREFIX + "harness aborted", ex);
			exitCode = 2;
		}
		System.exit(exitCode);
	}

	private static int run() throws IOException {
		applyLogLevel();
		Path inputs = requireDir(INPUTS_ENV);
		Path outputs = Path.of(requireEnv(OUTPUTS_ENV));
		Files.createDirectories(outputs);
		MMLog.info(LOG_PREFIX + "copying fixtures from " + inputs + " to " + outputs);

		List<Path> fixtures = new ArrayList<>();
		try (DirectoryStream<Path> entries = Files.newDirectoryStream(inputs)) {
			for (Path entry : entries) {
				if (Files.isDirectory(entry)) {
					fixtures.add(entry);
				}
			}
		}
		Collections.sort(fixtures);

		int passed = 0;
		int failed = 0;
		for (Path fixture : fixtures) {
			String name = fixture.getFileName().toString();
			try {
				WorldCopier.copyWorldWithNewUuids(fixture, outputs.resolve(name));
				MMLog.info(LOG_PREFIX + "PASS " + name);
				passed++;
			} catch (IOException | RuntimeException | Error ex) {
				MMLog.severe(LOG_PREFIX + "FAIL " + name, ex);
				failed++;
			}
		}

		MMLog.info(LOG_PREFIX + "done: " + passed + " copied, " + failed + " failed");
		return failed == 0 ? 0 : 1;
	}

	private static void applyLogLevel() {
		String value = System.getenv(LOG_LEVEL_ENV);
		if (value == null || value.isEmpty()) {
			return;
		}
		Level level = Level.getLevel(value.toUpperCase(java.util.Locale.ROOT));
		if (level == null) {
			MMLog.warning(LOG_PREFIX + LOG_LEVEL_ENV + "=" + value + " is not a valid log level; ignoring");
			return;
		}
		MMLog.setLevel(level);
		MMLog.info(LOG_PREFIX + "log level for WorldManagement set to " + level);
	}

	private static Path requireDir(String envName) throws IOException {
		Path dir = Path.of(requireEnv(envName));
		if (!Files.isDirectory(dir)) {
			throw new IOException(envName + "=" + dir + " is not a directory");
		}
		return dir;
	}

	private static String requireEnv(String envName) {
		String value = System.getenv(envName);
		if (value == null || value.isEmpty()) {
			throw new IllegalStateException("Required env var " + envName + " is not set");
		}
		return value;
	}
}
