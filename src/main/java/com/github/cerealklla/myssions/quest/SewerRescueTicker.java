package com.github.cerealklla.myssions.quest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.github.cerealklla.myssions.bridge.SewerBridge;
import com.github.cerealklla.myssions.registration.ModAttachments;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * The sewer rescue quest's lost child -- explicit user spec, 2026-11-30: "rescue some NPC kid who got
 * lost (escort style, where the NPC won't move if you are too far away, and will path back to the
 * nearest entrances out)."
 * <ul>
 * <li>Appears on a floor below the quest's sewer (personal -- only its owner sees it), the first time
 *     the owner reaches one; respawned if its floor was cleaned up.</li>
 * <li>While the owner is within {@link #FOLLOW_RANGE} blocks it walks toward the nearest exit portal
 *     on its floor; otherwise it stands still.</li>
 * <li>When the owner goes through a door/portal while the child was close (within the last {@link
 *     #FOLLOW_GRACE_TICKS}), the child comes along -- floors are separate places, so this is how it
 *     changes floor. Reaching the surface with the owner completes the quest.</li>
 * <li>Can't be hurt -- a sewer full of zombies would otherwise make the quest a coin toss.</li>
 * </ul>
 * Runs every half second for every player, not only those in Wyrld Space -- the last step (arriving on
 * the surface) happens outside it.
 */
public final class SewerRescueTicker {

    private static final int INTERVAL_TICKS = 10;
    private static final double FOLLOW_RANGE = 8.0;
    private static final long FOLLOW_GRACE_TICKS = 60;
    private static final double WALK_SPEED = 0.55;
    private static final double MIN_SPAWN_DISTANCE = 12.0;
    private static final ResourceKey<Level> WYRLD_SPACE =
            ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("tinywyrlds", "wyrld_space"));

    /** quest instanceId -> last game time the child was within FOLLOW_RANGE of its owner (in memory). */
    private final Map<UUID, Long> lastNearOwner = new HashMap<>();

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        if (server.getTickCount() % INTERVAL_TICKS != 0 || !SewerBridge.isAvailable()) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            for (QuestInstance instance : List.copyOf(player.getData(ModAttachments.QUEST_DATA).quests().values())) {
                if (instance.status() == QuestStatus.IN_PROGRESS && hasOpenRescueMilestone(instance)) {
                    tickRescue(server, player, instance);
                }
            }
        }
    }

    private static boolean hasOpenRescueMilestone(QuestInstance instance) {
        return QuestRegistry.get(instance.definitionId()).map(definition -> definition.milestones().stream()
                .anyMatch(m -> m.entranceMilestoneKind().map(SewerQuests.KIND_RESCUE::equals).orElse(false)
                        && !instance.isMilestoneComplete(m))).orElse(false);
    }

    private void tickRescue(MinecraftServer server, ServerPlayer player, QuestInstance instance) {
        SewerQuestTargets targets = SewerQuestTargets.get(server);
        Optional<SewerQuestTargets.Target> maybeTarget = targets.get(instance.instanceId());
        if (maybeTarget.isEmpty() || !(player.level() instanceof ServerLevel playerLevel)) {
            return;
        }
        SewerQuestTargets.Target target = maybeTarget.get();
        Optional<SewerBridge.SewerSpot> playerSpot = SewerBridge.sewerAt(playerLevel, player.blockPosition())
                .filter(spot -> spot.sewerGroupId().equals(target.sewerGroupId()));
        QuestNpcEntity child = findChild(server, player, target).orElse(null);

        if (child == null) {
            boolean floorStillThere = target.personalFloorId().isPresent()
                    && SewerBridge.liveSewerInstances(server, target.sewerGroupId()).stream()
                    .anyMatch(spot -> spot.instanceId().equals(target.personalFloorId().get()));
            // Not loaded right now but its floor still exists: it's waiting where it was left.
            if (floorStillThere && playerSpot.map(s -> !s.instanceId().equals(target.personalFloorId().get())).orElse(true)) {
                return;
            }
            if (playerSpot.isPresent() && playerSpot.get().floorDepth() >= 1) {
                spawnChild(playerLevel, player, playerSpot.get(), instance, targets);
            }
            return;
        }

        long now = server.overworld().getGameTime();
        boolean sameLevel = child.level() == player.level();
        Optional<SewerBridge.SewerSpot> childSpot = child.level() instanceof ServerLevel childLevel
                ? SewerBridge.sewerAt(childLevel, child.blockPosition()) : Optional.empty();
        boolean samePlace = sameLevel && childSpot.map(SewerBridge.SewerSpot::instanceId)
                .equals(playerSpot.map(SewerBridge.SewerSpot::instanceId));
        if (samePlace && child.distanceTo(player) <= FOLLOW_RANGE) {
            lastNearOwner.put(instance.instanceId(), now);
        }

        if (!samePlace) {
            // The owner went through a door/portal. The child follows only if it was close just now.
            if (now - lastNearOwner.getOrDefault(instance.instanceId(), Long.MIN_VALUE / 2) <= FOLLOW_GRACE_TICKS) {
                Entity moved = child.teleport(new TeleportTransition(playerLevel, player.position(), Vec3.ZERO,
                        child.getYRot(), child.getXRot(), TeleportTransition.DO_NOTHING));
                if (moved != null) {
                    lastNearOwner.put(instance.instanceId(), now);
                    targets.setPersonalEntity(instance.instanceId(), moved.getUUID());
                    targets.setPersonalFloor(instance.instanceId(), playerSpot.map(SewerBridge.SewerSpot::instanceId).orElse(null));
                    if (!playerLevel.dimension().equals(WYRLD_SPACE)) {
                        completeRescue(player, instance, moved);
                    }
                }
            }
            return;
        }

        keepChildLike(child);
        if (child.distanceTo(player) > FOLLOW_RANGE) {
            child.getNavigation().stop();
            return;
        }
        nearestExit(child, childSpot.map(SewerBridge.SewerSpot::exitPortals).orElse(List.of()))
                .ifPresentOrElse(exit -> child.getNavigation().moveTo(exit.getX() + 0.5, exit.getY(), exit.getZ() + 0.5, WALK_SPEED),
                        () -> child.getNavigation().moveTo(player, WALK_SPEED));
    }

    private void spawnChild(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, QuestInstance instance,
                            SewerQuestTargets targets) {
        if (spot.spots().isEmpty()) {
            return;
        }
        BlockPos pos = spot.spots().stream()
                .filter(p -> player.distanceToSqr(p.getX() + 0.5, p.getY(), p.getZ() + 0.5) >= MIN_SPAWN_DISTANCE * MIN_SPAWN_DISTANCE)
                .findAny().orElse(spot.spots().get(level.getRandom().nextInt(spot.spots().size())));
        QuestNpcEntity child = QuestNpcSpawner.spawn(level, pos, player.getUUID(), instance.instanceId(), false, SewerQuests.RESCUE_CHILD_NAME);
        if (child == null) {
            return;
        }
        child.setInvulnerable(true);
        var followRange = child.getAttribute(Attributes.FOLLOW_RANGE);
        if (followRange != null) {
            followRange.setBaseValue(64.0);
        }
        keepChildLike(child);
        targets.setPersonalEntity(instance.instanceId(), child.getUUID());
        targets.setPersonalFloor(instance.instanceId(), spot.instanceId());
        QuestEngine.moveHint(player, instance.instanceId(), pos, WYRLD_SPACE.identifier().toString());
    }

    /** Stays a child (villagers grow up over time) and can't be hurt. */
    private static void keepChildLike(QuestNpcEntity child) {
        if (!child.isBaby()) {
            child.setBaby(true);
        }
        child.setAge(-24000);
        child.setInvulnerable(true);
    }

    private void completeRescue(ServerPlayer player, QuestInstance instance, Entity child) {
        QuestEngine.reportMilestoneProgress(player, instance.instanceId(), "rescue_child", 1);
        player.sendSystemMessage(Component.literal(SewerQuests.RESCUE_CHILD_NAME + " blinks in the daylight, waves, and runs off home."));
        child.discard();
        lastNearOwner.remove(instance.instanceId());
    }

    private static Optional<QuestNpcEntity> findChild(MinecraftServer server, ServerPlayer player, SewerQuestTargets.Target target) {
        if (target.personalEntityId().isEmpty()) {
            return Optional.empty();
        }
        UUID id = target.personalEntityId().get();
        for (ServerLevel level : List.of(player.level() instanceof ServerLevel own ? own : server.overworld(), server.getLevel(WYRLD_SPACE))) {
            if (level != null && level.getEntity(id) instanceof QuestNpcEntity child && child.isAlive()) {
                return Optional.of(child);
            }
        }
        return Optional.empty();
    }

    private static Optional<BlockPos> nearestExit(Entity child, List<BlockPos> exits) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (BlockPos exit : exits) {
            double distance = child.distanceToSqr(exit.getX() + 0.5, exit.getY(), exit.getZ() + 0.5);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = exit;
            }
        }
        return Optional.ofNullable(best);
    }
}
