package com.playmonumenta.common.zones;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.stream.LongStream;
import org.bukkit.Location;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/*
 * Zone build and lookups on small hand-made and generated configurations, each checked against the brute-force
 * reference at points on and around every zone edge. Tests tagged FULL run only in the zoneTest task.
 */
class ZoneTreeTest {
	// Too slow for every build: run by the zoneTest task
	static final String FULL = "zones-full";

	private static final double WORLD_EDGE = 29999984;

	@AfterEach
	void clearWorlds() {
		ZoneManager.mTestWorldRegexMatcher = null;
	}

	private static ZoneCase.Built checkFully(ZoneCase zoneCase) throws Exception {
		ZoneCase.Built built = zoneCase.build();
		check(zoneCase, built);
		return built;
	}

	private static void check(ZoneCase zoneCase, ZoneCase.Built built) {
		zoneCase.useWorlds();
		List<double[]> points = ZoneChecks.edgePoints(zoneCase);
		points.addAll(ZoneChecks.randomPoints(zoneCase, 1, 2000));
		new ZoneChecks(zoneCase, built)
			.points(points, 1)
			.boxes(ZoneChecks.randomBoxes(zoneCase, 2, 200))
			.eclipses(built.mMessages)
			.fragmentsDisjoint()
			.assertNoFailures();
	}

	private static ZoneCase.Builder builder(String label) {
		return new ZoneCase.Builder(label).worlds("alpha", "alpha2", "beta", "quests", "other");
	}

	@Test
	void noZones() throws Exception {
		ZoneCase zoneCase = builder("no zones").build();
		ZoneCase.Built built = zoneCase.build();
		zoneCase.useWorlds();
		assertEquals(0, built.mTree.fragmentCount());
		assertNull(built.mTree.getZoneFragment(new Vector(0, 0, 0)));
		assertTrue(built.mTree.getZones(new Location(ZoneCase.world("alpha"), 0, 0, 0)).isEmpty());
		assertTrue(built.mTree.getZones(ZoneCase.world("alpha"), new BoundingBox(0, 0, 0, 10, 10, 10), true).isEmpty());

		checkFully(builder("empty namespace").ns("a").build());
	}

	@Test
	void oneZone() throws Exception {
		ZoneCase.Built built = checkFully(builder("one zone").ns("a").zone("only", "alpha", 0, 0, 0, 9, 9, 9).build());
		assertEquals(1, built.mTree.fragmentCount());
		checkFully(builder("one block").ns("a").zone("block", "alpha", 5, 64, -3, 5, 64, -3).build());
		checkFully(builder("corners given high to low").ns("a").zone("reversed", "alpha", 9, 70, 9, -9, 60, -9).build());
	}

	@Test
	void nestedInOneNamespace() throws Exception {
		checkFully(builder("inner zone first").ns("a")
			.zone("inner", "alpha", 3, 3, 3, 6, 6, 6)
			.zone("outer", "alpha", 0, 0, 0, 9, 9, 9)
			.build());
		ZoneCase.Built built = checkFully(builder("outer zone first").ns("a")
			.zone("outer", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("inner", "alpha", 3, 3, 3, 6, 6, 6)
			.build());
		assertEquals(List.of("Total eclipse of zone inner by outer"), built.mMessages);
		checkFully(builder("nested, different worlds").ns("a")
			.zone("outer", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("inner", "beta", 3, 3, 3, 6, 6, 6)
			.zone("innermost", "alpha", 4, 4, 4, 5, 5, 5)
			.build());
	}

	@Test
	void identicalBoxes() throws Exception {
		ZoneCase.Built built = checkFully(builder("identical boxes").ns("a")
			.zone("first", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("same world", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("other world", "beta", 0, 0, 0, 9, 9, 9)
			.zone("every world", ".*", 0, 0, 0, 9, 9, 9)
			.ns("b")
			.zone("first", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("other world", "beta", 0, 0, 0, 9, 9, 9)
			.build());
		assertEquals(List.of("Total eclipse of zone same world by first"), built.mMessages);
	}

	@Test
	void sameNameAndBox() throws Exception {
		ZoneCase.Built built = checkFully(builder("same name and box, different worlds").ns("a")
			.zone("copy", "alpha", 0, 0, 0, 9, 9, 9, "first")
			.zone("copy", "^alpha\\d*$", 0, 0, 0, 9, 9, 9, "second")
			.zone("copy", "beta", 0, 0, 0, 9, 9, 9, "third")
			.zone("other", "alpha", 5, 5, 5, 14, 14, 14)
			.build());
		assertEquals(List.of(), built.mMessages);
		checkFully(builder("same name in two namespaces").ns("inside")
			.zone("structure", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("other", "alpha", 20, 0, 0, 29, 9, 9)
			.ns("nearby")
			.zone("structure", "alpha", -5, -5, -5, 14, 14, 14)
			.zone("other", "alpha", 15, -5, -5, 34, 14, 14)
			.build());
	}

	@Test
	void rebuildIsIndependentOfOldTree() throws Exception {
		ZoneCase zoneCase = generate(3, 4);
		ZoneCase.Built old = zoneCase.build();
		ZoneCase.Built rebuilt = zoneCase.build();
		old.mTree.invalidate();
		check(zoneCase, rebuilt);
	}

	@Test
	void eclipseMessages() throws Exception {
		ZoneCase.Built built = checkFully(builder("eclipse messages").ns("a")
			.zone("left", "alpha", 0, 0, 0, 4, 9, 9)
			.zone("right", "alpha", 5, 0, 0, 9, 9, 9)
			.zone("under two", "alpha", 2, 2, 2, 7, 7, 7)
			.zone("top", "alpha", 0, 10, 0, 9, 10, 9)
			.zone("under three", "alpha", 3, 5, 3, 6, 10, 6)
			.zone("partly", "alpha", 8, 8, 8, 12, 12, 12)
			.build());
		List<String> messages = new ArrayList<>(built.mMessages);
		Collections.sort(messages);
		assertEquals(List.of(
			"Total eclipse of zone under three by left, right, and top",
			"Total eclipse of zone under two by left and right"), messages);
	}

	@Test
	void touchingZones() throws Exception {
		checkFully(builder("touching faces and edges").ns("a")
			.zone("a", "alpha", 0, 0, 0, 4, 4, 4)
			.zone("b", "alpha", 5, 0, 0, 9, 4, 4)
			.zone("c", "alpha", 5, 5, 5, 9, 9, 9)
			.ns("b")
			.zone("d", "alpha", 0, 5, 0, 4, 9, 4)
			.zone("e", "alpha", -5, -5, -5, -1, -1, -1)
			.build());
	}

	@Test
	void namespacesOverlap() throws Exception {
		checkFully(builder("three namespaces in a chain").ns("a")
			.zone("a1", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("a2", "beta", 5, 5, 5, 14, 14, 14)
			.ns("b")
			.zone("b1", "alpha", 5, 0, 0, 14, 9, 9)
			.zone("b2", "alpha", 7, 2, 2, 12, 6, 6)
			.ns("c")
			.zone("c1", "alpha", 10, 0, 0, 19, 9, 9)
			.zone("c2", "beta", -3, -3, -3, 3, 3, 3)
			.build());
	}

	@Test
	void worldSizedZones() throws Exception {
		checkFully(builder("world-sized zones").ns("small")
			.zone("hub", "alpha", -40, 60, -40, 40, 120, 40)
			.zone("arena", "alpha2", 100, 0, 100, 160, 40, 160)
			.zone("beta spawn", "beta", -5, 60, -5, 5, 70, 5)
			.ns("content")
			.zone("alpha world", "alpha", -WORLD_EDGE, -WORLD_EDGE, -WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, WORLD_EDGE)
			.zone("alpha2 world", "alpha2", -WORLD_EDGE, -WORLD_EDGE, -WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, WORLD_EDGE)
			.zone("beta world", "beta", -WORLD_EDGE, -WORLD_EDGE, -WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, WORLD_EDGE)
			.ns("quests")
			.zone("quests box", "quests", -999999, -999999, -999999, 999999, 999999, 999999)
			.ns("bounds")
			.zone("hub inside", "alpha", -30, 64, -30, 30, 100, 30)
			.zone("out of bounds", "alpha", -WORLD_EDGE, -WORLD_EDGE, -WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, WORLD_EDGE)
			.build());
	}

	@Test
	void worldRegexes() throws Exception {
		checkFully(builder("world regexes").ns("a")
			.zone("numbered", "^alpha\\d*$", 0, 0, 0, 9, 9, 9)
			.zone("exact", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("either", "beta|quests", 3, 3, 3, 12, 12, 12)
			.zone("any", ".*", 5, 5, 5, 14, 14, 14)
			.zone("word", "\\bquests\\b", 6, 0, 0, 8, 20, 8)
			.build());
	}

	@Test
	void properties() throws Exception {
		ZoneCase zoneCase = builder("properties").ns("a")
			.zone("safe", "alpha", 0, 0, 0, 4, 9, 9, "safe", "no mobs")
			.zone("pvp", "alpha", 0, 0, 0, 9, 9, 9, "pvp")
			.zone("beta safe", "beta", 0, 0, 0, 9, 9, 9, "safe")
			.ns("b")
			.zone("music", ".*", 2, 2, 2, 7, 7, 7, "music")
			.build();
		ZoneTreeBase tree = checkFully(zoneCase).mTree;
		Location inSafe = new Location(ZoneCase.world("alpha"), 1, 1, 1);
		Location inPvp = new Location(ZoneCase.world("alpha"), 6, 1, 1);
		assertTrue(tree.hasProperty(inSafe, "a", "safe"));
		assertTrue(tree.hasProperty(inSafe, "a", "!pvp"));
		assertTrue(tree.hasProperty(inPvp, "a", "pvp"));
		assertTrue(tree.hasProperty(inPvp, "a", "!safe"));
		assertFalse(tree.hasProperty(new Location(ZoneCase.world("alpha"), 20, 1, 1), "a", "!safe"));
	}

	@Test
	void invalidatedTreeFindsNothing() throws Exception {
		ZoneCase zoneCase = builder("invalidate").ns("a")
			.zone("a", "alpha", 0, 0, 0, 9, 9, 9)
			.zone("b", "alpha", 5, 5, 5, 14, 14, 14)
			.build();
		ZoneTreeBase tree = zoneCase.build().mTree;
		ZoneFragment fragment = Objects.requireNonNull(tree.getZoneFragment(new Vector(1, 1, 1)));
		assertTrue(fragment.within(new Vector(1, 1, 1)));
		tree.invalidate();
		assertNull(tree.getZoneFragment(new Vector(1, 1, 1)));
		assertFalse(fragment.within(new Vector(1, 1, 1)));
	}

	@Test
	void namespaceOrder() throws Exception {
		checkNamespaceOrders(1);
	}

	@Tag(FULL)
	@ParameterizedTest
	@ValueSource(longs = {2, 3, 4, 5, 6, 7, 8, 9})
	void namespaceOrderFull(long seed) throws Exception {
		checkNamespaceOrders(seed);
	}

	/*
	 * Lookups don't depend on the order namespaces are given in, though the fragments do.
	 */
	private static void checkNamespaceOrders(long seed) throws Exception {
		ZoneCase zoneCase = generate(seed, 5);
		for (int shuffle = 0; shuffle < 4; shuffle++) {
			List<ZoneNamespace> namespaces = new ArrayList<>(zoneCase.mNamespaces);
			Collections.shuffle(namespaces, new Random(seed * 100 + shuffle));
			checkFully(zoneCase.withNamespaceOrder("seed " + seed + " order " + shuffle, namespaces));
		}
	}

	@ParameterizedTest
	@ValueSource(longs = {10, 11, 12, 13, 14})
	void generated(long seed) throws Exception {
		checkGenerated(seed);
	}

	@Tag(FULL)
	@ParameterizedTest
	@MethodSource("moreSeeds")
	void generatedFull(long seed) throws Exception {
		checkGenerated(seed);
	}

	static LongStream moreSeeds() {
		return LongStream.range(15, 215);
	}

	private static void checkGenerated(long seed) throws Exception {
		checkFully(generate(seed, 1 + (int) (seed % 4)));
	}

	/*
	 * Dense random zones on a small grid, so that most of them overlap each other, in up to the given number of
	 * namespaces and three worlds, with an occasional world-sized zone.
	 */
	static ZoneCase generate(long seed, int maxNamespaces) {
		Random random = new Random(seed);
		String[] regexes = {"alpha", "^alpha\\d*$", "beta", ".*"};
		ZoneCase.Builder builder = builder("generated, seed " + seed);
		int namespaces = 1 + random.nextInt(maxNamespaces);
		for (int n = 0; n < namespaces; n++) {
			builder.ns("ns" + n);
			int zones = 1 + random.nextInt(12);
			for (int z = 0; z < zones; z++) {
				String regex = regexes[random.nextInt(regexes.length)];
				String name = "n" + n + "z" + z;
				String[] properties = random.nextBoolean() ? new String[] {"p" + random.nextInt(3)} : new String[0];
				if (random.nextInt(15) == 0) {
					builder.zone(name, regex, -WORLD_EDGE, -WORLD_EDGE, -WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, WORLD_EDGE, properties);
				} else {
					builder.zone(name, regex, random.nextInt(24) - 4, random.nextInt(24) - 4, random.nextInt(24) - 4,
						random.nextInt(24) - 4, random.nextInt(24) - 4, random.nextInt(24) - 4, properties);
				}
			}
		}
		return builder.build();
	}
}
