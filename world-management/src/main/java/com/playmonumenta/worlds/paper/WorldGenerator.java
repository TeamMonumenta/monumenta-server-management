package com.playmonumenta.worlds.paper;

import com.playmonumenta.worlds.common.MMLog;
import com.playmonumenta.worlds.common.utils.FileUtils;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.Nullable;

/*
 * Keeps some copies ("spares") of each template world ready. Creating an instance is then just renaming a folder, which
 * is fast enough to do on the main thread while a player is joining.
 *
 * Only the copying itself is async, and only one world is copied at a time. Everything else is on the main thread.
 *
 * A spare is outdated if its level.dat is older than the template's. This is only checked when the config is loaded, so
 * reload it after changing a template. Outdated spares are still used while there are no new ones.
 */
public class WorldGenerator {
	// Not synchronized, so only change it on the main thread
	private static class TemplateState {
		public final String mName;
		public final int mLimit;
		public final long mTemplateMtime;
		public final Pattern mRegex;
		public final Set<Integer> mFresh = new TreeSet<>();
		public final Set<Integer> mOutdated = new TreeSet<>();
		public int mConsecutiveFailures = 0;

		public TemplateState(String name, int limit, long templateMtime) {
			mName = name;
			mLimit = limit;
			mTemplateMtime = templateMtime;
			mRegex = Pattern.compile(String.format("%s%s(\\d+)", PREGEN_PREFIX, Pattern.quote(name)));
		}

		public boolean reachedMaxFailures() {
			return mConsecutiveFailures >= MAX_PREGEN_SEQUENTIAL_FAILURES;
		}
	}

	private static @Nullable WorldGenerator INSTANCE = null;
	private static final String PREGEN_PREFIX = "pregen_";
	private static final String GENERATING_SUFFIX = ".generating";
	private static final int MAX_PREGEN_SEQUENTIAL_FAILURES = 5;
	private final Map<String, TemplateState> mTemplates = new LinkedHashMap<>();
	private boolean mStopped = true;
	private boolean mCopyInFlight = false;
	// Lets a copy notice that the config was reloaded while it was running, and that its TemplateState is no longer used
	private int mGeneration = 0;
	// So that scanExistingSpares() doesn't delete it
	private @Nullable String mInFlightGeneratingName = null;

	private WorldGenerator() {
		INSTANCE = this;
	}

	public static WorldGenerator getInstance() {
		if (INSTANCE == null) {
			INSTANCE = new WorldGenerator();
		}
		return INSTANCE;
	}

	public void reloadConfig() {
		cancelGeneration(true);
		mGeneration++;
		mTemplates.clear();

		Map<String, Integer> templatePregenLimits = WorldManagementPlugin.getPregeneratedInstanceLimits();
		if (templatePregenLimits.isEmpty()) {
			MMLog.info("No template pregeneration specified, shutting down world generator.");
			return;
		}

		for (Map.Entry<String, Integer> entry : templatePregenLimits.entrySet()) {
			String templateName = entry.getKey();
			int pregenLimit = entry.getValue();

			char finalChar = templateName.charAt(templateName.length() - 1);
			if (finalChar >= '0' && finalChar <= '9') {
				MMLog.severe("templates may not end with a number: " + templateName);
				continue;
			}

			File templateLevelDat = new File(templateName, "level.dat");
			if (!templateLevelDat.isFile()) {
				MMLog.severe("template is not a world: " + templateName);
				continue;
			}

			mTemplates.put(templateName, new TemplateState(templateName, pregenLimit, templateLevelDat.lastModified()));
		}
		if (mTemplates.isEmpty()) {
			MMLog.severe("No valid templates, shutting down world generator.");
			return;
		}

		scanExistingSpares();

		mStopped = false;
		scheduleNext();
	}

	// Also deletes failed copies and spares above the limit
	private void scanExistingSpares() {
		File root = new File(".");
		String[] childPaths = root.list();
		if (childPaths == null) {
			MMLog.severe("Failed to list pregenerated worlds");
			return;
		}

		for (String name : childPaths) {
			if (!name.startsWith(PREGEN_PREFIX)) {
				continue;
			}
			if (name.endsWith(GENERATING_SUFFIX)) {
				// This copy was started before the reload and is still running
				if (name.equals(mInFlightGeneratingName)) {
					continue;
				}
				MMLog.info("Deleting failed generating world " + name);
				deleteWorldFolder(new File(root, name));
				continue;
			}

			for (TemplateState state : mTemplates.values()) {
				Matcher matcher = state.mRegex.matcher(name);
				if (!matcher.matches()) {
					continue;
				}
				int index = Integer.parseInt(matcher.group(1));
				File spareDir = new File(root, name);
				if (index >= state.mLimit) {
					MMLog.info("Deleting pregenerated world " + name + " beyond configured limit " + state.mLimit);
					deleteWorldFolder(spareDir);
				} else if (new File(spareDir, "level.dat").lastModified() >= state.mTemplateMtime) {
					MMLog.info("Detected up to date pregenerated world " + name);
					state.mFresh.add(index);
				} else {
					MMLog.info("Detected outdated pregenerated world " + name
						+ "; will use as fallback while generating a replacement");
					state.mOutdated.add(index);
				}
				break;
			}
		}
	}

	public float progress() {
		int completed = 0;
		int limit = 0;
		for (TemplateState state : mTemplates.values()) {
			if (state.mLimit <= 0) {
				continue;
			}
			completed += Math.min(state.mFresh.size(), state.mLimit);
			limit += state.mLimit;
		}
		if (limit == 0) {
			return 1.0f;
		}
		return (float) completed / (float) limit;
	}

	public static boolean worldExists(String name) {
		File target = new File(name);
		return target.isDirectory() && new File(target, "level.dat").isFile();
	}

	/**
	 * Renames a spare to worldName, or does nothing if that world already exists. Main thread only.
	 * @throws Exception If there is no spare. Making one now would freeze the server for too long.
	 */
	public void getWorldInstance(String worldName, String templateName) throws Exception {
		MMLog.debug("Preparing world " + worldName);
		if (worldExists(worldName)) {
			MMLog.debug("World already exists: " + worldName);
			return;
		}

		TemplateState state = mTemplates.get(templateName);
		if (state == null) {
			throw new Exception("No such template world " + templateName);
		}

		Integer index = pollAny(state.mFresh);
		boolean outdated = index == null;
		if (outdated) {
			index = pollAny(state.mOutdated);
		}
		if (index == null) {
			// So that there may be one next time
			scheduleNext();
			throw new Exception("No pregenerated worlds are currently available");
		}

		String pregenName = pregenName(state, index);
		if (outdated) {
			MMLog.warning("Using outdated pregenerated world " + pregenName + " due to lack of updated instances");
		}

		MMLog.info("Moving " + pregenName + " to " + worldName);
		File oldPath = new File(pregenName);
		File target = new File(worldName);
		if (!oldPath.renameTo(target)) {
			if (worldExists(pregenName)) {
				// The spare is still there, so it can be used later
				(outdated ? state.mOutdated : state.mFresh).add(index);
				MMLog.severe("Failed to rename " + pregenName + " to " + worldName + "; original directory still exists");
			} else if (worldExists(worldName)) {
				MMLog.severe("Failed to rename " + pregenName + " to " + worldName + "; destination directory exists but renameTo() reported failure");
			} else {
				MMLog.severe("Failed to rename " + pregenName + " to " + worldName + "; neither source or destination exist");
			}
			throw new Exception("Failed to rename " + pregenName + " to " + worldName);
		}

		scheduleNext();
	}

	// Starts copying the next missing spare, unless a copy is already running. Each copy calls this again when it's done.
	public void scheduleNext() {
		if (!Bukkit.isPrimaryThread()) {
			Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(), this::scheduleNext);
			return;
		}
		if (mStopped || mCopyInFlight) {
			return;
		}

		// Pick the template with the fewest spares, so that they all get some before one of them gets everything
		TemplateState target = null;
		int index = -1;
		for (TemplateState state : mTemplates.values()) {
			if (state.reachedMaxFailures() || state.mFresh.size() >= state.mLimit) {
				continue;
			}
			int free = nextFreeIndex(state);
			if (free < 0) {
				continue;
			}
			if (target == null || state.mFresh.size() < target.mFresh.size()) {
				target = state;
				index = free;
			}
		}
		if (target == null) {
			// All of them are full, or have failed too often
			return;
		}

		mCopyInFlight = true;
		final TemplateState state = target;
		final int spareIndex = index;
		final int generation = mGeneration;
		mInFlightGeneratingName = pregenName(state, spareIndex) + GENERATING_SUFFIX;
		Bukkit.getScheduler().runTaskAsynchronously(WorldManagementPlugin.getInstance(), () -> {
			Exception failure = null;
			try {
				copyOne(state, spareIndex);
			} catch (Exception ex) {
				failure = ex;
			}
			final Exception finalFailure = failure;
			Bukkit.getScheduler().runTask(WorldManagementPlugin.getInstance(),
				() -> onCopyComplete(state, spareIndex, generation, finalFailure));
		});
	}

	private static String pregenName(TemplateState state, int index) {
		return PREGEN_PREFIX + state.mName + index;
	}

	// There can still be an outdated spare with this index. Returns -1 if no spares are missing.
	private int nextFreeIndex(TemplateState state) {
		for (int i = 0; i < state.mLimit; i++) {
			if (!state.mFresh.contains(i)) {
				return i;
			}
		}
		return -1;
	}

	// Slow, call async
	private void copyOne(TemplateState state, int index) throws Exception {
		if (!worldExists(state.mName)) {
			throw new Exception("Template world does not exist: " + state.mName);
		}

		String pregenName = pregenName(state, index);
		MMLog.info("Starting pregeneration of " + pregenName
			+ " (" + (state.mFresh.size() + 1) + "/" + state.mLimit
			+ ", " + (int) (100 * progress()) + "% total)");

		String generatingName = pregenName + GENERATING_SUFFIX;
		WorldCopier.copyWorldRegenUuids(new File(state.mName).toPath(), new File(generatingName).toPath());

		// This is the outdated spare that is being replaced
		File pregenDir = new File(pregenName);
		if (pregenDir.exists()) {
			FileUtils.deleteRecursively(pregenDir.toPath());
		}
		if (!new File(generatingName).renameTo(pregenDir)) {
			throw new Exception("Failed to move pregenerating world " + generatingName + " to " + pregenName);
		}
	}

	private void onCopyComplete(TemplateState state, int index, int generation, @Nullable Exception failure) {
		mCopyInFlight = false;
		mInFlightGeneratingName = null;

		if (generation != mGeneration) {
			// This spare is forgotten for now. The next copy with this index replaces it, or the next reload finds it.
			MMLog.info("Discarding pregeneration result for " + pregenName(state, index)
				+ " from before the last config reload");
		} else if (failure != null) {
			state.mConsecutiveFailures++;
			MMLog.severe("Error pregenerating " + state.mName + " (failure count=" + state.mConsecutiveFailures + ")", failure);
			if (state.reachedMaxFailures()) {
				MMLog.severe("Template " + state.mName + " pregeneration failures exceed threshold; not trying again until config is reloaded");
			}
		} else {
			state.mConsecutiveFailures = 0;
			state.mOutdated.remove(index);
			state.mFresh.add(index);
			MMLog.info("Finished pregenerating " + pregenName(state, index)
				+ " (" + state.mFresh.size() + "/" + state.mLimit
				+ ", " + (int) (100 * progress()) + "% total)");
		}

		if (!mStopped) {
			scheduleNext();
		}
	}

	/** Doesn't stop a copy that is already running */
	public void cancelGeneration(boolean stopGenerating) {
		mStopped = stopGenerating;
	}

	private static @Nullable Integer pollAny(Set<Integer> set) {
		var it = set.iterator();
		if (!it.hasNext()) {
			return null;
		}
		Integer value = it.next();
		it.remove();
		return value;
	}

	private void deleteWorldFolder(File dir) {
		try {
			FileUtils.deleteRecursively(dir.toPath());
		} catch (IOException ex) {
			MMLog.severe("Failed to delete " + dir.getName(), ex);
		}
	}
}
