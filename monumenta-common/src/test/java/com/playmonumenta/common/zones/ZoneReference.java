package com.playmonumenta.common.zones;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntUnaryOperator;
import java.util.regex.Pattern;
import org.bukkit.util.BoundingBox;
import org.jetbrains.annotations.Nullable;

/*
 * What zone lookups should return, worked out by brute force over a case's zones without using the zone tree.
 *
 * At a point, each namespace's zones containing it, in the namespace's order, are its "parents and eclipsed". Its
 * "parents" are the first of those for each distinct world regex string. Looking a point up in a world gives each
 * namespace's first zone containing it whose regex matches the world.
 */
final class ZoneReference {
	private final ZoneCase mCase;
	private final Map<String, Pattern> mPatterns = new HashMap<>();

	ZoneReference(ZoneCase zoneCase) {
		mCase = zoneCase;
		for (Zone zone : zoneCase.mZones) {
			mPatterns.computeIfAbsent(zone.getWorldRegex(), Pattern::compile);
		}
	}

	boolean matches(String worldName, String worldRegex) {
		return Objects.requireNonNull(mPatterns.get(worldRegex)).matcher(worldName).matches();
	}

	/*
	 * Each namespace that has a zone at the point, with all its zones there in priority order.
	 */
	Map<String, List<Zone>> parentsAndEclipsed(double x, double y, double z) {
		return parentsAndEclipsed(x, y, z, mCase.mZones.size(), i -> i);
	}

	/*
	 * The same, looking only at some of the zones, given in order by index.
	 */
	private Map<String, List<Zone>> parentsAndEclipsed(double x, double y, double z, int count, IntUnaryOperator index) {
		Map<String, List<Zone>> result = new TreeMap<>();
		for (int n = 0; n < count; n++) {
			int i = index.applyAsInt(n);
			if (mCase.mBoxes.get(i).contains(x, y, z)) {
				Zone zone = mCase.mZones.get(i);
				result.computeIfAbsent(zone.getNamespaceName(), k -> new ArrayList<>()).add(zone);
			}
		}
		return result;
	}

	static Map<String, List<Zone>> parents(Map<String, List<Zone>> parentsAndEclipsed) {
		Map<String, List<Zone>> result = new TreeMap<>();
		for (Map.Entry<String, List<Zone>> entry : parentsAndEclipsed.entrySet()) {
			Map<String, Zone> firstByRegex = new LinkedHashMap<>();
			for (Zone zone : entry.getValue()) {
				firstByRegex.putIfAbsent(zone.getWorldRegex(), zone);
			}
			result.put(entry.getKey(), new ArrayList<>(firstByRegex.values()));
		}
		return result;
	}

	Map<String, List<Zone>> inWorld(Map<String, List<Zone>> zones, String worldName) {
		Map<String, List<Zone>> result = new TreeMap<>();
		for (Map.Entry<String, List<Zone>> entry : zones.entrySet()) {
			List<Zone> matching = new ArrayList<>();
			for (Zone zone : entry.getValue()) {
				if (matches(worldName, zone.getWorldRegex())) {
					matching.add(zone);
				}
			}
			result.put(entry.getKey(), matching);
		}
		return result;
	}

	/*
	 * The zone in effect for each namespace, from the zones of a point that match a world.
	 */
	static Map<String, Zone> firstOfEach(Map<String, List<Zone>> zonesInWorld) {
		Map<String, Zone> result = new TreeMap<>();
		for (Map.Entry<String, List<Zone>> entry : zonesInWorld.entrySet()) {
			if (!entry.getValue().isEmpty()) {
				result.put(entry.getKey(), entry.getValue().getFirst());
			}
		}
		return result;
	}

	/*
	 * The zones at each distinct part of the box: it is cut along every zone edge inside it, so one point per cell
	 * stands for the whole cell.
	 */
	List<Map<String, List<Zone>>> cellsInBox(BoundingBox bb) {
		ZoneCase.Box box = new ZoneCase.Box(
			new double[] {bb.getMinX(), bb.getMinY(), bb.getMinZ()},
			new double[] {bb.getMaxX(), bb.getMaxY(), bb.getMaxZ()});
		List<Integer> nearby = new ArrayList<>();
		List<ZoneCase.Box> nearbyBoxes = new ArrayList<>();
		for (int i = 0; i < mCase.mBoxes.size(); i++) {
			if (mCase.mBoxes.get(i).overlaps(box)) {
				nearby.add(i);
				nearbyBoxes.add(mCase.mBoxes.get(i));
			}
		}
		List<Map<String, List<Zone>>> result = new ArrayList<>();
		for (double[] point : cellCenters(box, nearbyBoxes)) {
			result.add(parentsAndEclipsed(point[0], point[1], point[2], nearby.size(), nearby::get));
		}
		return result;
	}

	/*
	 * Zones in the world that share volume with the box: all of them, or only those in effect somewhere in it.
	 */
	Set<Zone> zonesInBox(List<Map<String, List<Zone>>> cells, String worldName, boolean includeEclipsed) {
		Set<Zone> result = new LinkedHashSet<>();
		for (Map<String, List<Zone>> cell : cells) {
			for (List<Zone> zones : inWorld(cell, worldName).values()) {
				if (includeEclipsed) {
					result.addAll(zones);
				} else if (!zones.isEmpty()) {
					result.add(zones.getFirst());
				}
			}
		}
		return result;
	}

	/*
	 * A "Total eclipse" message for each zone that is in effect nowhere because earlier zones of its namespace with the
	 * same world regex cover all of it, naming the zones in effect over it instead; sorted.
	 *
	 * Zones that are equal by Zone.equals (namespace, name and box) count as one, as in the build: they are reported
	 * once, with the zones eclipsing any of them, and not at all if any of them is in effect somewhere.
	 */
	List<String> totalEclipseMessages() {
		Map<Zone, Set<String>> eclipsed = new LinkedHashMap<>();
		Set<Zone> inEffect = new HashSet<>();
		for (int i = 0; i < mCase.mZones.size(); i++) {
			Zone zone = mCase.mZones.get(i);
			@Nullable Set<String> eclipsing = eclipsingZones(i);
			if (eclipsing == null) {
				inEffect.add(zone);
			} else {
				eclipsed.computeIfAbsent(zone, k -> new TreeSet<>()).addAll(eclipsing);
			}
		}
		List<String> result = new ArrayList<>();
		eclipsed.forEach((zone, eclipsing) -> {
			if (!inEffect.contains(zone)) {
				result.add("Total eclipse of zone " + zone.getName() + " by " + joinNames(new ArrayList<>(eclipsing)));
			}
		});
		Collections.sort(result);
		return result;
	}

	// "A", "A and B", "A, B, and C"
	private static String joinNames(List<String> names) {
		if (names.size() <= 2) {
			return String.join(" and ", names);
		}
		return String.join(", ", names.subList(0, names.size() - 1)) + ", and " + names.getLast();
	}

	/*
	 * The names of the zones in effect over all of zone i instead of it, or null if it is in effect somewhere.
	 */
	private @Nullable Set<String> eclipsingZones(int i) {
		Zone zone = mCase.mZones.get(i);
		ZoneCase.Box box = mCase.mBoxes.get(i);
		List<Integer> earlier = new ArrayList<>();
		List<ZoneCase.Box> earlierBoxes = new ArrayList<>();
		for (int j = 0; j < i; j++) {
			Zone other = mCase.mZones.get(j);
			if (other.getNamespaceName().equals(zone.getNamespaceName())
				&& other.getWorldRegex().equals(zone.getWorldRegex())
				&& mCase.mBoxes.get(j).overlaps(box)) {
				earlier.add(j);
				earlierBoxes.add(mCase.mBoxes.get(j));
			}
		}
		if (earlier.isEmpty()) {
			return null;
		}
		Set<String> eclipsing = new TreeSet<>();
		for (double[] point : cellCenters(box, earlierBoxes)) {
			@Nullable Zone active = null;
			for (int j : earlier) {
				if (mCase.mBoxes.get(j).contains(point[0], point[1], point[2])) {
					active = mCase.mZones.get(j);
					break;
				}
			}
			if (active == null) {
				return null;
			}
			eclipsing.add(active.getName());
		}
		return eclipsing;
	}

	/*
	 * The middle of each cell that box is cut into by the edges of the other boxes.
	 */
	private static List<double[]> cellCenters(ZoneCase.Box box, List<ZoneCase.Box> others) {
		List<List<Double>> cuts = new ArrayList<>();
		for (int axis = 0; axis < 3; axis++) {
			TreeSet<Double> axisCuts = new TreeSet<>();
			axisCuts.add(box.mMin[axis]);
			axisCuts.add(box.mMax[axis]);
			for (ZoneCase.Box other : others) {
				for (double edge : new double[] {other.mMin[axis], other.mMax[axis]}) {
					if (box.mMin[axis] < edge && edge < box.mMax[axis]) {
						axisCuts.add(edge);
					}
				}
			}
			List<Double> centers = new ArrayList<>();
			@Nullable Double previous = null;
			for (Double cut : axisCuts) {
				if (previous != null) {
					centers.add((previous + cut) / 2);
				}
				previous = cut;
			}
			cuts.add(centers);
		}
		List<double[]> result = new ArrayList<>();
		for (double x : cuts.get(0)) {
			for (double y : cuts.get(1)) {
				for (double z : cuts.get(2)) {
					result.add(new double[] {x, y, z});
				}
			}
		}
		return result;
	}
}
