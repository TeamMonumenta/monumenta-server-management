package com.playmonumenta.common.zones;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.playmonumenta.common.utils.WorldRegexMatcher;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.World;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

/*
 * A zone configuration for tests: the namespaces in the order the build is given them, and each zone's box as written,
 * kept apart from the Zone objects so that the reference never relies on the code under test.
 */
final class ZoneCase {
	// A world in every case that only ".*" zones match
	static final String UNMATCHED_WORLD = "unmatched";

	/*
	 * A zone's box: min inclusive, max exclusive, as /fill coordinates become.
	 */
	static final class Box {
		final double[] mMin;
		final double[] mMax;

		Box(double[] min, double[] max) {
			mMin = min;
			mMax = max;
		}

		boolean contains(double x, double y, double z) {
			return mMin[0] <= x && x < mMax[0] && mMin[1] <= y && y < mMax[1] && mMin[2] <= z && z < mMax[2];
		}

		boolean overlaps(Box other) {
			for (int axis = 0; axis < 3; axis++) {
				if (mMin[axis] >= other.mMax[axis] || other.mMin[axis] >= mMax[axis]) {
					return false;
				}
			}
			return true;
		}
	}

	final String mLabel;
	final List<ZoneNamespace> mNamespaces;
	// All zones, namespace by namespace, each namespace's in priority order; mBoxes is parallel to it
	final List<Zone> mZones = new ArrayList<>();
	final List<Box> mBoxes = new ArrayList<>();
	final List<String> mWorldNames;

	private ZoneCase(String label, List<ZoneNamespace> namespaces, IdentityHashMap<Zone, Box> boxes, List<String> worldNames) {
		mLabel = label;
		mNamespaces = namespaces;
		for (ZoneNamespace namespace : namespaces) {
			for (Zone zone : namespace.getZones()) {
				mZones.add(zone);
				mBoxes.add(Objects.requireNonNull(boxes.get(zone)));
			}
		}
		mWorldNames = worldNames;
	}

	/*
	 * The same zones with the namespaces in another order.
	 */
	ZoneCase withNamespaceOrder(String label, List<ZoneNamespace> namespaces) {
		IdentityHashMap<Zone, Box> boxes = new IdentityHashMap<>();
		for (int i = 0; i < mZones.size(); i++) {
			boxes.put(mZones.get(i), mBoxes.get(i));
		}
		return new ZoneCase(label, namespaces, boxes, mWorldNames);
	}

	Set<String> worldRegexes() {
		Set<String> result = new TreeSet<>();
		for (Zone zone : mZones) {
			result.add(zone.getWorldRegex());
		}
		return result;
	}

	/*
	 * Makes Zone.matchesWorld answer for this case's worlds, as ZoneManager would on a server with them loaded.
	 */
	void useWorlds() {
		List<World> worlds = new ArrayList<>();
		for (String name : mWorldNames) {
			worlds.add(world(name));
		}
		ZoneManager.mTestWorldRegexMatcher = new WorldRegexMatcher(worldRegexes(), worlds);
	}

	/*
	 * Runs the build. Total eclipse messages are collected as plain text.
	 */
	Built build() throws Exception {
		List<String> messages = new ArrayList<>();
		Audience audience = new Audience() {
			@Override
			public void sendMessage(@NotNull Component message) {
				messages.add(PlainTextComponentSerializer.plainText().serialize(message));
			}
		};
		ZoneTreeBase tree = new ZoneTreeFactory(audience, mNamespaces).build();
		return new Built(tree, messages);
	}

	static final class Built {
		final ZoneTreeBase mTree;
		final List<String> mMessages;

		Built(ZoneTreeBase tree, List<String> messages) {
			mTree = tree;
			mMessages = messages;
		}
	}

	// Location holds its world weakly, so the worlds are kept here
	private static final Map<String, World> WORLDS = new ConcurrentHashMap<>();

	/*
	 * A World that only has a name, which is all zone code asks of one.
	 */
	static World world(String name) {
		return WORLDS.computeIfAbsent(name, ZoneCase::newWorld);
	}

	private static World newWorld(String name) {
		return (World) Proxy.newProxyInstance(ZoneCase.class.getClassLoader(), new Class<?>[] {World.class},
			(proxy, method, args) -> switch (method.getName()) {
				case "getName", "toString" -> name;
				case "hashCode" -> name.hashCode();
				case "equals" -> proxy == args[0];
				default -> throw new UnsupportedOperationException("World." + method.getName() + " in a zone test");
			});
	}

	/*
	 * Builds a case by hand: ns() starts a namespace, zone() adds to it in priority order.
	 */
	static final class Builder {
		private final String mLabel;
		private final List<ZoneNamespace> mNamespaces = new ArrayList<>();
		private final IdentityHashMap<Zone, Box> mBoxes = new IdentityHashMap<>();
		private final List<String> mWorldNames = new ArrayList<>();

		Builder(String label) {
			mLabel = label;
		}

		Builder worlds(String... names) {
			mWorldNames.addAll(List.of(names));
			return this;
		}

		Builder ns(String name) {
			mNamespaces.add(new ZoneNamespace(name));
			return this;
		}

		/*
		 * Coordinates like /fill: both corners inclusive, in any order. Whole numbers only: the build misses overlaps
		 * thinner than a block, which real zones never have.
		 */
		Builder zone(String name, String worldRegex, double x1, double y1, double z1, double x2, double y2, double z2,
		             String... properties) {
			ZoneNamespace namespace = mNamespaces.getLast();
			Vector pos1 = new Vector(x1, y1, z1);
			Vector pos2 = new Vector(x2, y2, z2);
			Zone zone = new Zone(namespace, worldRegex, pos1, pos2, name, new HashSet<>(List.of(properties)));
			namespace.addZone(zone);
			mBoxes.put(zone, new Box(
				new double[] {Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2)},
				new double[] {Math.max(x1, x2) + 1, Math.max(y1, y2) + 1, Math.max(z1, z2) + 1}));
			return this;
		}

		ZoneCase build() {
			return new ZoneCase(mLabel, mNamespaces, mBoxes, mWorldNames);
		}
	}

	/*
	 * Loads a dataset from src/test/resources/zones: its worlds, and a list of namespaces, each a list of zones with a
	 * name, a world regex and a box [x1, y1, z1, x2, y2, z2] like /fill. The world UNMATCHED_WORLD is added.
	 */
	static ZoneCase load(String name) throws IOException {
		String text;
		try (InputStream in = ZoneCase.class.getResourceAsStream("/zones/" + name + ".json")) {
			text = new String(Objects.requireNonNull(in, "no dataset " + name).readAllBytes(), StandardCharsets.UTF_8);
		}
		JsonObject dataset = JsonParser.parseString(text).getAsJsonObject();
		Builder builder = new Builder(name);
		for (JsonElement world : dataset.getAsJsonArray("worlds")) {
			builder.worlds(world.getAsString());
		}
		builder.worlds(UNMATCHED_WORLD);
		for (JsonElement namespaceElement : dataset.getAsJsonArray("namespaces")) {
			JsonObject namespace = namespaceElement.getAsJsonObject();
			builder.ns(namespace.get("name").getAsString());
			for (JsonElement zoneElement : namespace.getAsJsonArray("zones")) {
				JsonObject zone = zoneElement.getAsJsonObject();
				JsonArray b = zone.getAsJsonArray("box");
				builder.zone(zone.get("name").getAsString(), zone.get("world").getAsString(),
					b.get(0).getAsDouble(), b.get(1).getAsDouble(), b.get(2).getAsDouble(),
					b.get(3).getAsDouble(), b.get(4).getAsDouble(), b.get(5).getAsDouble());
			}
		}
		return builder.build();
	}
}
