package com.playmonumenta.worlds.paper;

import de.tr7zw.nbtapi.NBTType;
import de.tr7zw.nbtapi.iface.ReadWriteNBT;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/*
 * Gives entities new UUIDs, so that a world copy can be loaded at the same time as its template.
 *
 * Entities can also be inside block entities and items, like a spawner or a spawn egg in a chest. But not every UUID in
 * there belongs to an entity: the ones in an item's AttributeModifiers have to stay as they are. That's why this only
 * looks in the places listed below. monumenta-automation has the same lists (_init_multipaths in entity.py,
 * block_entity.py and item.py), so change them there too.
 *
 * Entities without a UUID don't get one. That's normal in SpawnData and EntityTag, and Minecraft picks a UUID when it
 * spawns the entity.
 */
public final class EntityUuidRegenerator {
	private enum NodeType {
		ENTITY,
		BLOCK_ENTITY,
		ITEM
	}

	// "a.b" is the compound b inside a. "a[]" is each compound in the list a.
	private static final String[] ENTITY_TO_ENTITY = {
		"Passengers[]",
		"SpawnData", "SpawnData.entity",
		"SpawnPotentials[].Entity", "SpawnPotentials[].data.entity",
	};
	private static final String[] ENTITY_TO_ITEM = {
		"ArmorItems[]", "HandItems[]",
		"ArmorItem", "SaddleItem", "DecorItem",
		"Offers.Recipes[].buy", "Offers.Recipes[].buyB", "Offers.Recipes[].sell",
		"Item", "Items[]", "Inventory[]", "item", "FireworksItem",
	};
	private static final String[] BLOCK_ENTITY_TO_ENTITY = {
		// Since 1.20.5. Before that it was Bees[].EntityData, and Minecraft didn't save a UUID there.
		"bees[].entity_data",
		"SpawnData", "SpawnData.entity",
		"SpawnPotentials[].Entity", "SpawnPotentials[].data.entity",
	};
	private static final String[] BLOCK_ENTITY_TO_ITEM = {
		"Book", "item", "Items[]", "RecordItem",
	};
	private static final String[] ITEM_TO_ENTITY = {
		"tag.EntityTag",
	};
	private static final String[] ITEM_TO_BLOCK_ENTITY = {
		"tag.BlockEntityTag",
	};
	private static final String[] ITEM_TO_ITEM = {
		"tag.ChargedProjectiles[]", "tag.Items[]", "tag.Monumenta.PlayerModified.Items[]",
	};
	private static final String ENTITY_SCORES_KEY = "monumenta:entity_scores";

	/** Returns whether anything was changed */
	public static boolean regenerateEntity(ReadWriteNBT entity) {
		return regenerateByType(entity, NodeType.ENTITY);
	}

	/** Returns whether anything was changed */
	public static boolean regenerateBlockEntity(ReadWriteNBT blockEntity) {
		return regenerateByType(blockEntity, NodeType.BLOCK_ENTITY);
	}

	private static boolean regenerateByType(ReadWriteNBT nbt, NodeType type) {
		boolean changed = false;
		switch (type) {
			case ENTITY:
				changed |= replaceUuidIfPresent(nbt);
				changed |= clearWorldUuid(nbt);
				changed |= clearEntityScores(nbt);
				changed |= regenerateChildren(nbt, ENTITY_TO_ENTITY, NodeType.ENTITY);
				changed |= regenerateChildren(nbt, ENTITY_TO_ITEM, NodeType.ITEM);
				break;
			case BLOCK_ENTITY:
				// Block entities have no UUID of their own in 1.20.4. This is in case a later version adds one.
				changed |= replaceUuidIfPresent(nbt);
				changed |= clearWorldUuid(nbt);
				changed |= regenerateChildren(nbt, BLOCK_ENTITY_TO_ENTITY, NodeType.ENTITY);
				changed |= regenerateChildren(nbt, BLOCK_ENTITY_TO_ITEM, NodeType.ITEM);
				break;
			case ITEM:
				changed |= regenerateChildren(nbt, ITEM_TO_ENTITY, NodeType.ENTITY);
				changed |= regenerateChildren(nbt, ITEM_TO_BLOCK_ENTITY, NodeType.BLOCK_ENTITY);
				changed |= regenerateChildren(nbt, ITEM_TO_ITEM, NodeType.ITEM);
				break;
			default:
				break;
		}
		return changed;
	}

	private static boolean regenerateChildren(ReadWriteNBT nbt, String[] paths, NodeType childType) {
		boolean changed = false;
		for (String path : paths) {
			for (ReadWriteNBT child : findCompounds(nbt, path)) {
				changed |= regenerateByType(child, childType);
			}
		}
		return changed;
	}

	// Skips anything that is missing or has the wrong type
	private static List<ReadWriteNBT> findCompounds(ReadWriteNBT root, String path) {
		List<ReadWriteNBT> current = new ArrayList<>();
		current.add(root);
		for (String segment : path.split("\\.")) {
			boolean list = segment.endsWith("[]");
			String key = list ? segment.substring(0, segment.length() - 2) : segment;
			List<ReadWriteNBT> next = new ArrayList<>();
			for (ReadWriteNBT nbt : current) {
				if (!nbt.hasTag(key)) {
					continue;
				}
				if (list) {
					if (nbt.getType(key) != NBTType.NBTTagList || nbt.getListType(key) != NBTType.NBTTagCompound) {
						continue;
					}
					for (ReadWriteNBT child : nbt.getCompoundList(key)) {
						next.add(child);
					}
				} else if (nbt.getType(key) == NBTType.NBTTagCompound) {
					ReadWriteNBT child = nbt.getCompound(key);
					if (child != null) {
						next.add(child);
					}
				}
			}
			current = next;
			if (current.isEmpty()) {
				break;
			}
		}
		return current;
	}

	private static boolean replaceUuidIfPresent(ReadWriteNBT entity) {
		if (!entity.hasTag("UUID") && !entity.hasTag("UUIDMost") && !entity.hasTag("UUIDLeast")) {
			return false;
		}
		entity.removeKey("UUIDMost");
		entity.removeKey("UUIDLeast");
		entity.setIntArray("UUID", uuidToIntArray(UUID.randomUUID()));
		return true;
	}

	// The UUID of the new world isn't known yet. Bukkit writes these again when it saves the entity.
	private static boolean clearWorldUuid(ReadWriteNBT nbt) {
		boolean changed = false;
		if (nbt.hasTag("WorldUUIDMost")) {
			nbt.removeKey("WorldUUIDMost");
			changed = true;
		}
		if (nbt.hasTag("WorldUUIDLeast")) {
			nbt.removeKey("WorldUUIDLeast");
			changed = true;
		}
		return changed;
	}

	// Entities in a new instance shouldn't start with scores from the template.
	// Other plugins store data in BukkitValues too, so only remove the scores.
	private static boolean clearEntityScores(ReadWriteNBT entity) {
		if (!entity.hasTag("BukkitValues") || entity.getType("BukkitValues") != NBTType.NBTTagCompound) {
			return false;
		}
		ReadWriteNBT bukkitValues = entity.getCompound("BukkitValues");
		if (bukkitValues == null || !bukkitValues.hasTag(ENTITY_SCORES_KEY)) {
			return false;
		}
		bukkitValues.removeKey(ENTITY_SCORES_KEY);
		if (bukkitValues.getKeys().isEmpty()) {
			entity.removeKey("BukkitValues");
		}
		return true;
	}

	// Same as Minecraft's UUIDUtil.uuidToIntArray()
	private static int[] uuidToIntArray(UUID uuid) {
		long msb = uuid.getMostSignificantBits();
		long lsb = uuid.getLeastSignificantBits();
		return new int[] {
			(int) (msb >> 32),
			(int) msb,
			(int) (lsb >> 32),
			(int) lsb,
		};
	}
}
