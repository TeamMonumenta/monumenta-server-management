package com.playmonumenta.common.zones;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/*
 * Zone build and lookups on src/test/resources/zones/composite.json: two shards' zones merged and rearranged, with names and
 * world regexes replaced. Each group of overlapping zones is moved and reshaped as a unit, and zones are reordered except where
 * they overlap, so the overlaps, nesting, priorities and namespace sizes are like a real shard's, but no zone is where it is in
 * game.
 */
@Tag(ZoneTreeTest.FULL)
class ZoneRealDataTest {
	@AfterEach
	void clearWorlds() {
		ZoneManager.mTestWorldRegexMatcher = null;
	}

	private static void check(ZoneCase zoneCase) throws Exception {
		long start = System.nanoTime();
		ZoneCase.Built built = zoneCase.build();
		System.out.printf("%s: %d zones, %d fragments, max depth %d, built in %.2f s%n", zoneCase.mLabel,
			zoneCase.mZones.size(), built.mTree.fragmentCount(), built.mTree.maxDepth(), (System.nanoTime() - start) / 1e9);
		List<double[]> points = ZoneChecks.edgePoints(zoneCase);
		points.addAll(ZoneChecks.randomPoints(zoneCase, 1, 100000));
		zoneCase.useWorlds();
		new ZoneChecks(zoneCase, built)
			.points(points, 499)
			.boxes(ZoneChecks.randomBoxes(zoneCase, 2, 300))
			.eclipses(built.mMessages)
			.assertNoFailures();
	}

	@ParameterizedTest
	@ValueSource(strings = {"composite"})
	void dataset(String name) throws Exception {
		check(ZoneCase.load(name));
	}

	@Test
	void compositeReversed() throws Exception {
		ZoneCase zoneCase = ZoneCase.load("composite");
		List<ZoneNamespace> namespaces = new ArrayList<>(zoneCase.mNamespaces);
		Collections.reverse(namespaces);
		check(zoneCase.withNamespaceOrder("composite, namespaces reversed", namespaces));
	}
}
