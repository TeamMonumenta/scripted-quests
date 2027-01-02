package com.playmonumenta.scriptedquests.quests;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.playmonumenta.scriptedquests.Plugin;
import com.playmonumenta.scriptedquests.quests.components.QuestComponent;
import com.playmonumenta.scriptedquests.quests.components.QuestComponentList;
import com.playmonumenta.scriptedquests.quests.components.QuestPrerequisites;
import com.playmonumenta.scriptedquests.utils.MessagingUtils;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;
import java.util.regex.Pattern;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/*
 * A QuestNpc object holds all the quest components belonging to an NPC with a specific name
 * Only one QuestNpc object exists for each NPC with quest interactions
 * If multiple files/quests exist that use the same NPC, their QuestComponent's are
 * combined into a single QuestNpc
 */
public class QuestNpc {
	private static final Pattern RE_NOT_IN_NPC_NAME = Pattern.compile("[^a-zA-Z0-9-]");
	private static final List<String> VALID_KEYS = List.of(
		"npc",
		"display_name",
		"file_prerequisites",
		"quest_components",
		"right_click_components",
		"entity_type",
		"visibility_prerequisites"
	);

	private final QuestComponentList mComponents = new QuestComponentList();
	private final QuestComponentList mRightClickComponents = new QuestComponentList();
	private final String mNpcName;
	private final String mDisplayName;
	private final @Nullable QuestPrerequisites mFilePrerequisites;
	private final EntityType mEntityType;
	private @Nullable QuestPrerequisites mVisibilityPrerequisites;

	public QuestNpc(JsonObject object) throws Exception {
		// Read the NPC's name first
		JsonElement npc = object.get("npc");
		if (npc == null) {
			throw new Exception("'npc' entry is required");
		}
		if (npc.getAsString() == null || squashNpcName(npc.getAsString()).isEmpty()) {
			throw new Exception("Failed to parse 'npc' name");
		}
		mNpcName = squashNpcName(npc.getAsString());

		// Read the npc's display name
		JsonElement displayName = object.get("display_name");
		if (displayName == null || displayName.getAsString() == null) {
			mDisplayName = npc.getAsString();
		} else {
			mDisplayName = displayName.getAsString();
		}

		JsonElement prerequisites = object.get("file_prerequisites");
		if (prerequisites != null) {
			mFilePrerequisites = new QuestPrerequisites(prerequisites);
		} else {
			mFilePrerequisites = null;
		}

		// Read the npc's entity_type
		// Default to villager
		JsonElement entityType = object.get("entity_type");
		if (entityType == null) {
			mEntityType = EntityType.VILLAGER;
		} else {
			mEntityType = EntityType.valueOf(entityType.getAsString());
		}

		JsonElement visibilityPrerequisites = object.get("visibility_prerequisites");
		if (visibilityPrerequisites != null) {
			mVisibilityPrerequisites = new QuestPrerequisites(visibilityPrerequisites);
		}

		Set<Entry<String, JsonElement>> entries = object.entrySet();
		for (Entry<String, JsonElement> ent : entries) {
			String key = ent.getKey();

			if (!VALID_KEYS.contains(key)) {
				throw new Exception("Unknown quest key: " + key);
			}

			// Note that 'npc' case was handled already - it had to be done first
			if (key.equals("quest_components")) {
				JsonArray array = object.getAsJsonArray(key);
				if (array == null) {
					throw new Exception("Failed to parse 'quest_components'");
				}

				for (JsonElement entry : array) {
					mComponents.add(new QuestComponent(mNpcName, mDisplayName, mEntityType, entry));
				}
			}

			if (key.equals("right_click_components")) {
				JsonArray array = object.getAsJsonArray(key);
				if (array == null) {
					throw new Exception("Failed to parse 'right_click_components'");
				}

				for (JsonElement entry : array) {
					mRightClickComponents.add(new QuestComponent(mNpcName, mDisplayName, mEntityType, entry));
				}
			}
		}
	}

	/*
	 * NOTE: This is always the squashed/stripped version of the name!
	 */
	public String getNpcName() {
		return mNpcName;
	}

	public String getDisplayName() {
		return mDisplayName;
	}

	public List<QuestComponent> getComponents() {
		return mComponents.getComponents();
	}

	public List<QuestComponent> getRightClickComponents() {
		return mRightClickComponents.getComponents();
	}

	public EntityType getEntityType() {
		return mEntityType;
	}

	// Returns true if any quest components were attempted with this NPC
	// False otherwise
	public boolean interactEvent(QuestContext context, String npcName, EntityType entityType) {
		if (mEntityType.equals(entityType) && mNpcName.equals(npcName) && areFilePrerequisitesMet(context) && isVisibleToPlayer(context)) {
			// TODO this way of implementing the client protocol breaks any actions that aren't plain dialogue.
			// The actions should instead run through as normal, with any dialogue/clickable action sending a packet (or appending to a packet) instead of sending a chat message.
			// if (ClientChatProtocol.shouldSend(context.getPlayer())) {
			//     ClientChatProtocol.sendPacket(mComponents.getComponents(), context);
			// } else {
			if (context.wasPunched()) {
				mComponents.run(context);
			} else {
				mRightClickComponents.run(context);
			}
			// }
			return true;
		}
		return false;
	}

	public static String squashNpcName(String name) {
		return RE_NOT_IN_NPC_NAME.matcher(MessagingUtils.plainFromLegacy(name)).replaceAll("");
	}

	public boolean areFilePrerequisitesMet(QuestContext context) {
		return mFilePrerequisites == null || mFilePrerequisites.prerequisiteMet(context);
	}

	public boolean hasVisibilityPrerequisites() {
		return mVisibilityPrerequisites != null;
	}

	public boolean isVisibleToPlayer(Player player, Entity npcEntity) {
		return isVisibleToPlayer(new QuestContext(Plugin.getInstance(), player, npcEntity, false, mVisibilityPrerequisites, player.getInventory().getItemInMainHand()));
	}

	public boolean isVisibleToPlayer(QuestContext context) {
		return mVisibilityPrerequisites == null || mVisibilityPrerequisites.prerequisiteMet(context);
	}

}
