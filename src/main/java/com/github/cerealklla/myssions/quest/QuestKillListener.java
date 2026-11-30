package com.github.cerealklla.myssions.quest;

import java.util.Set;
import java.util.UUID;

import com.github.cerealklla.myssions.bridge.LyfeAssistBridge;
import com.github.cerealklla.myssions.registration.ModAttachments;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;

/**
 * Tracks kill-type milestones (design doc item 7) -- on a {@link LivingDeathEvent} killed by a
 * player, checks every one of that player's in-progress quests for a {@link
 * QuestMilestone#killTargetEntityType()} matching the dead entity's type. Each qualifying kill
 * both reports milestone progress AND grants one unit of that milestone's own {@link
 * QuestMilestone#proofId()} item (via {@link ProofItemCatalog}), up to the milestone's {@code
 * requiredCount} -- so by the time the kill count is done, the player already holds exactly enough
 * proof to turn in, no separate drop-chance roll needed.
 *
 * <p><b>Geo-fenced to the quest's own real location, 2026-10-11</b> (explicit user correction: "if I
 * kill zombies somewhere else [it] will not count toward the quest Milestones ... that is how it
 * SHOULD behave") -- a kill only counts if the instance has a real {@link
 * QuestInstance#hintPos()}/{@link QuestInstance#hintDimensionId()} (set by {@code
 * NpcQuests#registerRegionHook}/{@code #findOldHarlen} for the quests that actually have one) and
 * the dead entity is within {@link #GEOFENCE_RADIUS_BLOCKS} of it in the same dimension. A quest
 * with no hint at all (the genuinely vague, distant wilderness/road quests -- {@code
 * timberWolves}/{@code webChokedGrove}/both Mayor quests, see {@code NpcQuests}' own doc) has no
 * real location to fence against, so those are deliberately left as "kill anywhere" -- unchanged,
 * not an oversight.
 *
 * <p><b>Region-tag fast path, 2026-10-12</b> -- a region-kill quest (one with a real {@link
 * QuestInstance#knowledgePlaceId()}, i.e. an off-site quest whose target is a real Cartographyr
 * Region/Settlement) now checks {@code MobRegionTagListener}'s own spawn-time tag first: if the
 * dead entity was tagged with the same place id, it counts regardless of its *current* distance
 * from the quest's hint point. This is both cheaper (a persistent-data read instead of a distance
 * calculation) and more correct than the old pure-distance check -- a mob that wanders or chases the
 * player outside the hint radius after spawning still correctly counts as "from" that region, which
 * the distance check alone could never express. An untagged dead entity (spawned before this
 * feature existed, or Cartographyr not loaded, or the spawn point wasn't inside any real
 * Region/Settlement) falls back to the original distance check unchanged.
 *
 * <p><b>Night-only milestones, 2026-10-11</b> -- a kill against a {@link QuestMilestone#nightOnly()}
 * milestone only counts while {@code level.isDarkOutside()} (same call {@code QuestNpcEntity}'s own
 * day/night gating already uses), so a quest that claims "this only happens at night" actually
 * enforces it instead of being flavor text a player can ignore. Silent no-op during the day, same
 * shape as the geofence check above -- no current quest sets this flag yet.
 *
 * <p><b>Multi-player assist credit, 2026-10-16</b> (explicit user spec, General section: "every
 * player who has an assist marker on that mob will be given equal credit toward killing it...
 * primarily meant to affect quest requirement progress") -- a kill now credits every player Lyfe's
 * {@code combat.AssistTracker} says dealt real damage to the mob in the last 15 seconds (see {@code
 * bridge.LyfeAssistBridge}), not just whoever landed the killing blow. Falls back to the single
 * killer (the old behavior) if Lyfe isn't loaded, since the assist-marker system lives entirely
 * there.
 */
public final class QuestKillListener {

    // Flagged tunable, same "placeholder, revisit by feel" convention every other distance/radius
    // constant in this mod uses -- generous enough to cover a plot's own grounds and immediate
    // surroundings ("near the fields"), not a pixel-precise point.
    private static final double GEOFENCE_RADIUS_BLOCKS = 64.0;

    @SubscribeEvent
    public void onDeath(LivingDeathEvent event) {
        LivingEntity deadMob = event.getEntity();
        if (!(deadMob.level() instanceof ServerLevel level)) {
            return;
        }
        Set<UUID> creditedIds;
        if (LyfeAssistBridge.isLoaded()) {
            // General "assist marker" system (explicit user spec, 2026-10-16) -- every player who
            // dealt real damage to this mob in the last 15 seconds gets equal credit, not just
            // whoever landed the killing blow. Falls back to the single killer below when Lyfe isn't
            // loaded at all, since the assist-marker system lives entirely there.
            creditedIds = LyfeAssistBridge.getAssistCredit(deadMob);
        } else if (event.getSource().getEntity() instanceof ServerPlayer killer) {
            creditedIds = Set.of(killer.getUUID());
        } else {
            return;
        }
        if (creditedIds.isEmpty()) {
            return;
        }
        Identifier deadType = BuiltInRegistries.ENTITY_TYPE.getKey(deadMob.getType());
        boolean deadIsHostile = deadMob instanceof net.minecraft.world.entity.monster.Enemy;
        BlockPos deadPos = deadMob.blockPosition();
        String deadDimensionId = level.dimension().identifier().toString();
        Long deadTaggedPlaceId = deadMob.getPersistentData().getLong(MobRegionTagListener.TAG_KEY).orElse(null);
        for (UUID playerId : creditedIds) {
            ServerPlayer player = level.getServer().getPlayerList().getPlayer(playerId);
            if (player != null) {
                creditKillToPlayer(level, player, deadType, deadIsHostile, deadPos, deadDimensionId, deadTaggedPlaceId);
            }
        }
    }

    private void creditKillToPlayer(ServerLevel level, ServerPlayer player, Identifier deadType, boolean deadIsHostile, BlockPos deadPos, String deadDimensionId, Long deadTaggedPlaceId) {
        var data = player.getData(ModAttachments.QUEST_DATA);
        // TEMPORARY diagnostic logging, 2026-11-06 -- tracing a real "killed zombies after respawning
        // but got no credit" report. Confirms, with hard evidence, whether this method even sees the
        // in-progress quest instance at all post-respawn (vs. a client-side display-only desync).
        com.github.cerealklla.myssions.MyssionsMod.LOGGER.info(
                "[KillCreditDebug] player={} deadType={} deadIsHostile={} inProgressInstances={}",
                player.getName().getString(), deadType, deadIsHostile,
                data.quests().values().stream().filter(i -> i.status() == QuestStatus.IN_PROGRESS)
                        .map(i -> i.definitionId() + ":" + i.instanceId() + ":" + i.milestoneProgress()).toList());
        for (QuestInstance instance : data.quests().values()) {
            if (instance.status() != QuestStatus.IN_PROGRESS) {
                continue;
            }
            boolean inQuestArea = isWithinQuestArea(instance, deadDimensionId, deadPos, deadTaggedPlaceId);
            // Sewer quests (2026-11-30) count only inside the issuing town's own sewer and its floors --
            // their map hint is the sewer door in the overworld, so the usual geofence doesn't apply.
            boolean inQuestSewer = isInQuestSewer(level, instance, deadPos);
            QuestRegistry.get(instance.definitionId()).ifPresent(definition -> {
                for (QuestMilestone milestone : definition.milestones()) {
                    if (milestone.killTargetEntityType().isEmpty()) {
                        continue;
                    }
                    if (SewerQuests.isSewerKind(milestone) ? !inQuestSewer : !inQuestArea) {
                        continue;
                    }
                    Identifier wanted = milestone.killTargetEntityType().get();
                    boolean matches = wanted.equals(deadType)
                            || (wanted.equals(QuestMilestone.ANY_HOSTILE_ENTITY_TYPE) && deadIsHostile);
                    if (!matches) {
                        continue;
                    }
                    if (milestone.nightOnly() && !player.level().isDarkOutside()) {
                        // Temporary diagnostic (2026-10-12, real report: "not getting credit for
                        // killing them in the area at night") -- remove once the real cause is
                        // confirmed live.
                        com.github.cerealklla.myssions.MyssionsMod.LOGGER.info(
                                "[NightKillDebug] player={} killed {} at {} -- milestone={} nightOnly=true but isDarkOutside()=false",
                                player.getName().getString(), deadType, deadPos, milestone.id());
                        continue;
                    }
                    int current = instance.milestoneProgress().getOrDefault(milestone.id(), 0);
                    if (current >= milestone.requiredCount()) {
                        com.github.cerealklla.myssions.MyssionsMod.LOGGER.info(
                                "[KillCreditDebug] milestone={} already at cap {}/{} -- skipping",
                                milestone.id(), current, milestone.requiredCount());
                        continue; // Already fully progressed -- no further proof to grant.
                    }
                    com.github.cerealklla.myssions.MyssionsMod.LOGGER.info(
                            "[KillCreditDebug] milestone={} progressing {} -> {}", milestone.id(), current, current + 1);
                    QuestEngine.reportMilestoneProgress(player, instance.instanceId(), milestone.id(), 1);
                    milestone.proofId().ifPresent(proofId -> {
                        ItemStack proof = ProofItemCatalog.create(proofId);
                        if (!player.getInventory().add(proof)) {
                            player.drop(proof, false);
                        }
                    });
                }
            });
        }
    }

    private static boolean isInQuestSewer(ServerLevel level, QuestInstance instance, BlockPos deadPos) {
        if (!com.github.cerealklla.myssions.bridge.SewerBridge.isAvailable()) {
            return false;
        }
        return SewerQuestTargets.get(level.getServer()).get(instance.instanceId())
                .flatMap(target -> com.github.cerealklla.myssions.bridge.SewerBridge.sewerAt(level, deadPos)
                        .filter(spot -> spot.sewerGroupId().equals(target.sewerGroupId())))
                .isPresent();
    }

    private static boolean isWithinQuestArea(QuestInstance instance, String deadDimensionId, BlockPos deadPos, Long deadTaggedPlaceId) {
        // Real report, 2026-10-12: a kill made right at the quest's own real target didn't count.
        // Root cause -- the tag match used to be the *only* check whenever both ids were present,
        // returning false outright on any mismatch instead of falling back to the distance check
        // below. A mismatch is a real, expected case, not just a hypothetical: the mob's tag comes
        // from a fresh, live point-in-polygon lookup at its own spawn position
        // (CartographyrRegionBridge#findRegionOrSettlementPlaceIdAt), which can resolve to a
        // *different* overlapping Region/Settlement than the one pickWeightedNearby originally chose
        // for this quest -- e.g. a Settlement entity and its surrounding natural Region both contain
        // the exact same point, and whichever happens to be first in that lookup's iteration order
        // wins, independent of which one the quest actually named. Same reasoning extends to the
        // player simply standing a few blocks off the true center (the waypoint is a vague circle,
        // never an exact pin) and fighting mobs that wandered slightly -- a tag mismatch there is
        // normal, not disqualifying. The tag is now only ever a fast-path short-circuit for a
        // confirmed match; anything else still gets the real distance check a plain "kill near here"
        // quest always relied on.
        if (instance.knowledgePlaceId().isPresent() && deadTaggedPlaceId != null
                && deadTaggedPlaceId.longValue() == instance.knowledgePlaceId().get()) {
            return true;
        }
        if (instance.hintPos().isEmpty() || instance.hintDimensionId().isEmpty()) {
            return true; // No real location set for this quest -- "kill anywhere" is the deliberate behavior.
        }
        if (!instance.hintDimensionId().get().equals(deadDimensionId)) {
            return false;
        }
        return instance.hintPos().get().distSqr(deadPos) <= GEOFENCE_RADIUS_BLOCKS * GEOFENCE_RADIUS_BLOCKS;
    }
}
