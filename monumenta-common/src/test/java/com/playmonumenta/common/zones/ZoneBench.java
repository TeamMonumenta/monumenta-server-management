package com.playmonumenta.common.zones;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.util.Vector;

/*
 * Times the zone build and lookups on the test datasets. Not a test: run it before and after a change.
 *
 *   ./gradlew :monumenta-common:zoneBench [--args="[runs] [dataset...]"]
 *
 * Each build is timed after one untimed warm-up build; lookups are timed on the last tree.
 */
public final class ZoneBench {
	private static final int LOOKUPS = 2_000_000;

	private ZoneBench() {
	}

	public static void main(String[] args) throws Exception {
		int runs = 5;
		List<String> datasets = new ArrayList<>();
		for (String arg : args) {
			if (arg.matches("\\d+")) {
				runs = Math.max(1, Integer.parseInt(arg));
			} else {
				datasets.add(arg);
			}
		}
		if (datasets.isEmpty()) {
			datasets = List.of("composite");
		}

		System.out.printf("%-8s %6s %10s %6s %10s %10s %10s %14s %14s%n",
			"dataset", "zones", "fragments", "depth", "build min", "build med", "build max", "fragment/op", "zones/op");
		for (String dataset : datasets) {
			bench(ZoneCase.load(dataset), runs);
		}
	}

	private static void bench(ZoneCase zoneCase, int runs) throws Exception {
		zoneCase.build();
		double[] seconds = new double[runs];
		ZoneTreeBase tree = null;
		for (int run = 0; run < runs; run++) {
			long start = System.nanoTime();
			tree = zoneCase.build().mTree;
			seconds[run] = (System.nanoTime() - start) / 1e9;
		}
		Arrays.sort(seconds);

		zoneCase.useWorlds();
		List<double[]> points = ZoneChecks.randomPoints(zoneCase, 7, 100_000);
		Vector[] vectors = new Vector[points.size()];
		Location[] locations = new Location[points.size()];
		Random random = new Random(7);
		for (int i = 0; i < points.size(); i++) {
			double[] p = points.get(i);
			vectors[i] = new Vector(p[0], p[1], p[2]);
			World world = ZoneCase.world(zoneCase.mWorldNames.get(random.nextInt(zoneCase.mWorldNames.size())));
			locations[i] = new Location(world, p[0], p[1], p[2]);
		}
		ZoneTreeBase finalTree = Objects.requireNonNull(tree);
		double fragmentLookup = timeLookups(i -> finalTree.getZoneFragment(vectors[i % vectors.length]) != null);
		double zonesLookup = timeLookups(i -> !finalTree.getZones(locations[i % locations.length]).isEmpty());
		ZoneManager.mTestWorldRegexMatcher = null;

		System.out.printf("%-8s %6d %10d %6d %9.3fs %9.3fs %9.3fs %11.0f ns %11.0f ns%n", zoneCase.mLabel, zoneCase.mZones.size(),
			finalTree.fragmentCount(), finalTree.maxDepth(), seconds[0], seconds[runs / 2], seconds[runs - 1], fragmentLookup, zonesLookup);
	}

	private interface Lookup {
		boolean found(int i);
	}

	/*
	 * Nanoseconds per lookup, best of three passes.
	 */
	private static double timeLookups(Lookup lookup) {
		double best = Double.MAX_VALUE;
		int found = 0;
		for (int pass = 0; pass < 3; pass++) {
			long start = System.nanoTime();
			for (int i = 0; i < LOOKUPS; i++) {
				if (lookup.found(i)) {
					found++;
				}
			}
			best = Math.min(best, (System.nanoTime() - start) / (double) LOOKUPS);
		}
		// Never true; using the results keeps the JIT from dropping the lookups
		if (found < 0) {
			System.out.println(found);
		}
		return best;
	}
}
