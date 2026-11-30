package com.github.cerealklla.myssions.quest;

import java.util.List;
import java.util.Optional;

import com.github.cerealklla.myssions.bridge.SewerBridge;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;

/**
 * Sewer quests -- explicit user request, 2026-11-30: "NPCs in a town where there is a sewer present
 * [should] be able to check if a dungeon got generated below the sewer and grant quests to do things
 * in the sewers." Decisions from the same conversation:
 * <ul>
 * <li>Offered only once the town's sewer "has a way down" (generated, with a Dungeon Entrance).</li>
 * <li>"Any NPC should be able to come up with a quest" -- registered in the wildcard pool ({@link
 *     IssuerQuestPools#ANY_ZONE_TYPE}), so every plot type in such a town can roll them.</li>
 * <li>Progress only counts in that town's own sewer and its floors ({@link SewerQuestTargets}).</li>
 * <li>Mobs a quest needs are topped up by the quest itself while the player is down there, and quest
 *     NPCs/items are personal -- see {@link SewerQuestTicker}.</li>
 * </ul>
 * Built here: cull, clear a floor, retrieve, find a named NPC. The lost-child rescue escort and
 * per-profession/LLM text are later stages of the same request.
 */
public final class SewerQuests {

    /** Milestone kinds, stored in {@code QuestMilestone#entranceMilestoneKind} (a free-form kind
     *  string) -- no new fields on the already-full milestone record. */
    public static final String KIND_KILL = "sewer_kill";
    public static final String KIND_CLEAR_FLOOR = "sewer_clear_floor";
    public static final String KIND_RETRIEVE = "sewer_retrieve";
    public static final String KIND_FIND = "sewer_find";

    public static final String SATCHEL_PROOF_ID = "sewer_lost_satchel";

    public static final Identifier CULL = id("sewer_cull");
    public static final Identifier CLEAR_FLOOR = id("sewer_clear_floor");
    public static final Identifier RETRIEVE = id("sewer_retrieve");
    public static final Identifier FIND = id("sewer_find");

    static final String FIND_NPC_NAME = "Grubb the Ratcatcher";

    private SewerQuests() {
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("myssions", path);
    }

    private static QuestMilestone kinded(String id, String text, int count, boolean talk, String kind, Optional<Identifier> killType) {
        return new QuestMilestone(id, text, false, count, killType, Optional.empty(), false, talk, false,
                0, false, false, false, false, Optional.of(kind));
    }

    public static boolean isSewerKind(QuestMilestone milestone) {
        return milestone.entranceMilestoneKind().map(k -> k.startsWith("sewer_")).orElse(false);
    }

    public static void registerAll() {
        ProofItemCatalog.register(SATCHEL_PROOF_ID, "Lost Satchel", "Soggy, but whatever's inside still clinks.");

        QuestRegistry.register(new QuestDefinition(CULL, "Trouble Below",
                "Things have been crawling up out of the sewers under {location}. Go down there and thin them out.",
                IssuerQuestPools.ANY_ZONE_TYPE,
                List.of(kinded("cull", "Kill creatures in the sewers below {location}", 10, false, KIND_KILL,
                        Optional.of(QuestMilestone.ANY_HOSTILE_ENTITY_TYPE))),
                List.of(QuestReward.gold(30)), QuestTimeLimit.NONE));

        QuestRegistry.register(new QuestDefinition(CLEAR_FLOOR, "Clear the Depths",
                "There's a way down beneath the sewers of {location}, and nobody's been brave enough to see what's there. Clear one of the floors below.",
                IssuerQuestPools.ANY_ZONE_TYPE,
                List.of(kinded("clear_floor", "Clear every creature from a floor below the sewers of {location}", 1, false, KIND_CLEAR_FLOOR,
                        Optional.empty())),
                List.of(QuestReward.gold(40)), QuestTimeLimit.NONE));

        QuestRegistry.register(new QuestDefinition(RETRIEVE, "Lost in the Dark",
                "A satchel went down a drain in {location} and ended up somewhere far below the sewers. Bring it back.",
                IssuerQuestPools.ANY_ZONE_TYPE,
                List.of(kinded("find_satchel", "Find the lost satchel on a floor below the sewers of {location}", 1, false, KIND_RETRIEVE,
                                Optional.empty()),
                        QuestMilestone.deliver("deliver_satchel", "Return the Lost Satchel", SATCHEL_PROOF_ID, 1)),
                List.of(QuestReward.gold(35)), QuestTimeLimit.NONE));

        QuestRegistry.register(new QuestDefinition(FIND, "Gone Below",
                FIND_NPC_NAME + " went into the sewers under {location} after something big and hasn't come back up. Find him.",
                IssuerQuestPools.ANY_ZONE_TYPE,
                List.of(kinded("find_npc", "Find " + FIND_NPC_NAME + " below the sewers of {location} and talk to him", 1, true, KIND_FIND,
                        Optional.empty())),
                List.of(QuestReward.gold(30)), QuestTimeLimit.NONE));

        List<Identifier> all = List.of(CULL, CLEAR_FLOOR, RETRIEVE, FIND);
        for (Identifier questId : all) {
            registerHooks(questId);
        }
        IssuerQuestPools.register(IssuerQuestPools.ANY_ZONE_TYPE, all);
    }

    private static void registerHooks(Identifier questId) {
        // Only when the issuing plot's own town has a sewer with a way down (user's pick).
        QuestEligibility.register(questId, (level, plotId) -> SewerBridge.isAvailable()
                && SewerBridge.sewerForPlot(level, plotId).map(SewerBridge.SewerTarget::hasWayDown).orElse(false));

        QuestAssignmentHooks.register(questId, (player, instanceId, assignedId, plotId) -> {
            if (!(player.level() instanceof ServerLevel level) || !SewerBridge.isAvailable()) {
                return;
            }
            // No issuing plot (the admin /myssions assign command): use the town the player is standing in.
            (plotId != null ? SewerBridge.sewerForPlot(level, plotId) : SewerBridge.sewerForPosition(level, player.blockPosition())).ifPresentOrElse(target -> {
                SewerQuestTargets.get(level.getServer()).create(instanceId, target.sewerGroupId());
                // Points the player at the town's sewer door nearest the issuer; {location} = the town.
                QuestEngine.setHint(player, instanceId, target.doorToUse().pos(), target.doorToUse().dimension().identifier().toString(),
                        Optional.of(target.townName()));
                player.sendSystemMessage(Component.literal("The way into the sewers of " + target.townName() + " is marked on your map."));
            }, () -> player.sendSystemMessage(Component.literal("Odd -- this town doesn't seem to have a sewer after all.")));
        });

        QuestEndHooks.register(questId, (player, instanceId, endedId, reason) -> SewerQuestTicker.cleanUp(player.level().getServer(), instanceId));
    }
}
