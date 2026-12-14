package com.playmonumenta.common.zones;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Assertions;

/*
 * Compares a built zone tree with the brute-force reference, through every lookup the zone API offers.
 *
 * Zones are compared by identity (Zone.equals ignores the world regex and properties), except where the API itself
 * returns a Set<Zone>.
 */
final class ZoneChecks {
	private static final int MAX_REPORTED = 10;
	// With more worlds than this, box lookups are checked only in the worlds of zones near each box
	private static final int ALL_WORLDS_LIMIT = 8;

	private final ZoneCase mCase;
	private final ZoneTreeBase mTree;
	private final ZoneReference mReference;
	private final IdentityHashMap<Zone, Integer> mIndex = new IdentityHashMap<>();
	private final List<ZoneFragment> mFragments;
	private final List<String> mFailures = new ArrayList<>();
	private int mFailureCount = 0;

	/*
	 * The case's worlds must be in use (ZoneCase.useWorlds) for the lookups that take a world.
	 */
	ZoneChecks(ZoneCase zoneCase, ZoneCase.Built built) {
		mCase = zoneCase;
		mTree = built.mTree;
		mReference = new ZoneReference(zoneCase);
		for (int i = 0; i < zoneCase.mZones.size(); i++) {
			mIndex.put(zoneCase.mZones.get(i), i);
		}
		mFragments = new ArrayList<>(mTree.getZoneFragments(everything()));
		checkEqual(mTree.fragmentCount(), mFragments.size(), () -> "fragments found by a box around everything");
	}

	/*
	 * Fails the test with the first few mismatches, if there were any.
	 */
	void assertNoFailures() {
		if (mFailureCount > 0) {
			Assertions.fail(mCase.mLabel + ": " + mFailureCount + " mismatches, first ones:\n" + String.join("\n", mFailures));
		}
	}

	private void fail(String what) {
		mFailureCount++;
		if (mFailures.size() < MAX_REPORTED) {
			mFailures.add(what);
		}
	}

	private void check(boolean ok, Supplier<String> what) {
		if (!ok) {
			fail(what.get());
		}
	}

	private void checkEqual(@Nullable Object expected, @Nullable Object actual, Supplier<String> what) {
		check(Objects.equals(expected, actual), () -> what.get() + ": expected " + expected + ", got " + actual);
	}

	private @Nullable String id(@Nullable Zone zone) {
		if (zone == null) {
			return null;
		}
		Integer index = mIndex.get(zone);
		return index == null ? "foreign " + zone : "#" + index + " " + zone.getName();
	}

	private List<String> ids(List<Zone> zones) {
		List<String> result = new ArrayList<>();
		for (Zone zone : zones) {
			result.add(id(zone));
		}
		return result;
	}

	private Map<String, List<String>> listIds(Map<String, List<Zone>> zones) {
		Map<String, List<String>> result = new TreeMap<>();
		zones.forEach((namespace, list) -> result.put(namespace, ids(list)));
		return result;
	}

	private Map<String, String> zoneIds(Map<String, Zone> zones) {
		Map<String, String> result = new TreeMap<>();
		zones.forEach((namespace, zone) -> result.put(namespace, id(zone)));
		return result;
	}

	/*
	 * Lookups that don't depend on the world, at each point, and in every world at every worldStride-th point.
	 */
	ZoneChecks points(List<double[]> points, int worldStride) {
		for (int i = 0; i < points.size(); i++) {
			double[] p = points.get(i);
			Vector v = new Vector(p[0], p[1], p[2]);
			Map<String, List<Zone>> expected = mReference.parentsAndEclipsed(p[0], p[1], p[2]);
			@Nullable ZoneFragment fragment = mTree.getZoneFragment(v);
			if (expected.isEmpty()) {
				check(fragment == null, () -> "fragment at " + v + " where there is no zone: " + fragment);
			} else if (fragment == null) {
				fail("no fragment at " + v + ", expected " + listIds(expected));
			} else {
				check(fragment.within(v), () -> "fragment at " + v + " does not contain it: " + fragment);
				checkEqual(listIds(expected), listIds(fragment.getParentsAndEclipsed()), () -> "parents and eclipsed at " + v);
				checkEqual(listIds(ZoneReference.parents(expected)), listIds(fragment.getParents()), () -> "parents at " + v);
				for (ZoneNamespace namespace : mCase.mNamespaces) {
					String name = namespace.getName();
					checkEqual(ids(expected.getOrDefault(name, List.of())), ids(fragment.getParentAndEclipsed(name)),
						() -> "parents and eclipsed of " + name + " at " + v);
				}
			}
			if (i % worldStride == 0) {
				for (String worldName : mCase.mWorldNames) {
					inWorld(v, expected, fragment, worldName);
				}
			}
		}
		return this;
	}

	private void inWorld(Vector v, Map<String, List<Zone>> expected, @Nullable ZoneFragment fragment, String worldName) {
		World world = ZoneCase.world(worldName);
		Location loc = new Location(world, v.getX(), v.getY(), v.getZ());
		Map<String, List<Zone>> expectedInWorld = mReference.inWorld(expected, worldName);
		Map<String, String> zones = zoneIds(ZoneReference.firstOfEach(expectedInWorld));
		String where = v + " in " + worldName;

		checkEqual(zones, zoneIds(mTree.getZones(loc)), () -> "zones at " + where);
		checkEqual(zones, zoneIds(mTree.getZones(worldName, v)), () -> "zones by world name at " + where);
		if (fragment != null) {
			checkEqual(zones, zoneIds(fragment.getParents(world)), () -> "fragment parents at " + where);
			checkEqual(listIds(expectedInWorld), listIds(fragment.getParentsAndEclipsed(world)),
				() -> "fragment parents and eclipsed at " + where);
		}
		for (ZoneNamespace namespace : mCase.mNamespaces) {
			String name = namespace.getName();
			@Nullable String zone = zones.get(name);
			checkEqual(zone, id(mTree.getZone(loc, name)), () -> "zone of " + name + " at " + where);
			checkEqual(zone, id(namespace.fallbackGetZone(worldName, v)), () -> "fallback zone of " + name + " at " + where);
			if (fragment != null) {
				checkEqual(zone, id(fragment.getParent(world, name)), () -> "fragment parent of " + name + " at " + where);
				checkEqual(ids(expectedInWorld.getOrDefault(name, List.of())), ids(fragment.getParentAndEclipsed(world, name)),
					() -> "fragment parents and eclipsed of " + name + " at " + where);
			}
			List<Zone> inEffect = expectedInWorld.getOrDefault(name, List.of());
			Set<String> properties = new TreeSet<>(namespace.getLoadedProperties());
			properties.add("unknown");
			for (String property : properties) {
				boolean inZone = !inEffect.isEmpty();
				boolean has = inZone && inEffect.getFirst().getProperties().contains(property);
				checkEqual(has, mTree.hasProperty(loc, name, property), () -> name + " has " + property + " at " + where);
				checkEqual(inZone && !has, mTree.hasProperty(loc, name, "!" + property),
					() -> name + " has !" + property + " at " + where);
			}
		}
	}

	/*
	 * Fragments and zones that share volume with each box. Zone sets are checked in every world if there are few,
	 * else in the worlds of the zones near the box and in a world no zone is for.
	 */
	ZoneChecks boxes(List<BoundingBox> boxes) {
		for (BoundingBox bb : boxes) {
			List<Map<String, List<Zone>>> cells = mReference.cellsInBox(bb);
			for (String worldName : worldsFor(cells)) {
				World world = ZoneCase.world(worldName);
				for (boolean includeEclipsed : new boolean[] {false, true}) {
					checkEqual(keys(mReference.zonesInBox(cells, worldName, includeEclipsed)),
						keys(mTree.getZones(world, bb, includeEclipsed)),
						() -> "zones in " + bb + " in " + worldName + (includeEclipsed ? " with eclipsed" : ""));
				}
			}
			Set<ZoneFragment> expected = Collections.newSetFromMap(new IdentityHashMap<>());
			for (ZoneFragment fragment : mFragments) {
				if (fragment.boundingBox().overlaps(bb)) {
					expected.add(fragment);
				}
			}
			Set<ZoneFragment> actual = Collections.newSetFromMap(new IdentityHashMap<>());
			actual.addAll(mTree.getZoneFragments(bb));
			if (!expected.equals(actual)) {
				Set<ZoneFragment> missing = Collections.newSetFromMap(new IdentityHashMap<>());
				missing.addAll(expected);
				missing.removeAll(actual);
				Set<ZoneFragment> extra = Collections.newSetFromMap(new IdentityHashMap<>());
				extra.addAll(actual);
				extra.removeAll(expected);
				fail("fragments in " + bb + ": missing " + missing + ", extra " + extra);
			}
		}
		return this;
	}

	private List<String> worldsFor(List<Map<String, List<Zone>>> cells) {
		if (mCase.mWorldNames.size() <= ALL_WORLDS_LIMIT) {
			return mCase.mWorldNames;
		}
		Set<String> regexes = new TreeSet<>();
		for (Map<String, List<Zone>> cell : cells) {
			for (List<Zone> zones : cell.values()) {
				for (Zone zone : zones) {
					regexes.add(zone.getWorldRegex());
				}
			}
		}
		List<String> result = new ArrayList<>();
		for (String worldName : mCase.mWorldNames) {
			if (worldName.equals(ZoneCase.UNMATCHED_WORLD) || regexes.stream().anyMatch(r -> mReference.matches(worldName, r))) {
				result.add(worldName);
			}
		}
		return result;
	}

	/*
	 * The "Total eclipse" messages, word for word, for the zones the reference finds eclipsed. Other messages are ignored.
	 */
	ZoneChecks eclipses(List<String> messages) {
		List<String> actual = new ArrayList<>();
		for (String message : messages) {
			if (message.startsWith("Total eclipse of zone ")) {
				actual.add(message);
			}
		}
		Collections.sort(actual);
		checkEqual(mReference.totalEclipseMessages(), actual, () -> "total eclipses");
		return this;
	}

	/*
	 * No two fragments overlap and every fragment belongs to a zone. Quadratic, for small cases only.
	 */
	ZoneChecks fragmentsDisjoint() {
		List<BoundingBox> bounds = new ArrayList<>();
		for (ZoneFragment fragment : mFragments) {
			check(!fragment.getParentsAndEclipsed().isEmpty(), () -> "fragment without zones: " + fragment);
			bounds.add(fragment.boundingBox());
		}
		for (int i = 0; i < mFragments.size(); i++) {
			for (int j = i + 1; j < mFragments.size(); j++) {
				if (bounds.get(i).overlaps(bounds.get(j))) {
					fail("fragments overlap: " + mFragments.get(i) + " and " + mFragments.get(j));
				}
			}
		}
		return this;
	}

	/*
	 * Zones as Set<Zone> tells them apart: by Zone.equals.
	 */
	private static Set<String> keys(Set<Zone> zones) {
		Set<String> result = new TreeSet<>();
		for (Zone zone : zones) {
			result.add(zone.getNamespaceName() + ":" + zone.getName() + " " + zone.minCorner() + " " + zone.maxCorner());
		}
		return result;
	}

	private static BoundingBox everything() {
		double far = Double.MAX_VALUE;
		return new BoundingBox(-far, -far, -far, far, far, far);
	}

	/*
	 * Points around every zone's edges: just outside, on, and just inside each face, on each axis.
	 */
	static List<double[]> edgePoints(ZoneCase zoneCase) {
		List<double[]> result = new ArrayList<>();
		for (ZoneCase.Box box : zoneCase.mBoxes) {
			double[][] values = new double[3][];
			for (int axis = 0; axis < 3; axis++) {
				double lo = box.mMin[axis];
				double hi = box.mMax[axis];
				values[axis] = new double[] {lo - 0.5, lo, lo + 0.5, hi - 0.5, hi - 0.001, hi};
			}
			for (double x : values[0]) {
				for (double y : values[1]) {
					for (double z : values[2]) {
						result.add(new double[] {x, y, z});
					}
				}
			}
		}
		return result;
	}

	/*
	 * Points whose coordinates come from different zones' edges and insides, so they land on the edges of overlaps.
	 * Half of them are inside one zone.
	 */
	static List<double[]> randomPoints(ZoneCase zoneCase, long seed, int count) {
		Random random = new Random(seed);
		List<ZoneCase.Box> boxes = zoneCase.mBoxes;
		List<double[]> result = new ArrayList<>();
		for (int i = 0; i < count && !boxes.isEmpty(); i++) {
			double[] p = new double[3];
			boolean oneZone = random.nextBoolean();
			ZoneCase.Box inside = boxes.get(random.nextInt(boxes.size()));
			for (int axis = 0; axis < 3; axis++) {
				ZoneCase.Box box = oneZone ? inside : boxes.get(random.nextInt(boxes.size()));
				double lo = box.mMin[axis];
				double hi = box.mMax[axis];
				p[axis] = switch (oneZone ? 4 : random.nextInt(5)) {
					case 0 -> lo;
					case 1 -> lo - 0.5;
					case 2 -> hi;
					case 3 -> hi - 0.5;
					default -> lo + Math.floor(random.nextDouble() * (hi - lo)) + 0.5;
				};
			}
			result.add(p);
		}
		return result;
	}

	/*
	 * Boxes placed around zone edges: most from one to 32 blocks across on whole coordinates, some 0.1 to 2 blocks
	 * across on any coordinates, like an entity's.
	 */
	static List<BoundingBox> randomBoxes(ZoneCase zoneCase, long seed, int count) {
		Random random = new Random(seed);
		List<BoundingBox> result = new ArrayList<>();
		for (double[] p : randomPoints(zoneCase, seed, count)) {
			boolean fractional = random.nextInt(4) == 0;
			double[] size = new double[3];
			double[] min = new double[3];
			for (int axis = 0; axis < 3; axis++) {
				size[axis] = fractional ? 0.1 + random.nextDouble() * 2 : 1 + random.nextInt(32);
				min[axis] = fractional ? p[axis] - random.nextDouble() * size[axis] : Math.floor(p[axis]) - random.nextInt((int) size[axis]);
			}
			result.add(new BoundingBox(min[0], min[1], min[2], min[0] + size[0], min[1] + size[1], min[2] + size[2]));
		}
		return result;
	}

}
