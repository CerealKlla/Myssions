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
    private static final double TALK_RANGE = 6.0;
    private static final double AT_EXIT_RANGE = 2.5;
    private static final long WAITING_REMINDER_TICKS = 20L * 60 * 2;
    private static final String CHILD_PROMPT = "You are Pip, a small child from the town above who chased a cat into the sewers and wandered "
            + "far too deep. You are scared, a bit tearful, and very relieved to see a grown-up. You do not know the way out. "
            + "Once the player offers to help, say you will follow them but they must not go too fast. Speak simply, like a child.";
    private static final ResourceKey<Level> WYRLD_SPACE =
            ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("tinywyrlds", "wyrld_space"));

    /** quest instanceId -> last game time the child was within FOLLOW_RANGE of its owner (in memory). */
    private final Map<UUID, Long> lastNearOwner = new HashMap<>();
    /** Children bound as conversational this server run -- also covers ones spawned before binding existed. */
    private final java.util.Set<UUID> boundChildren = new java.util.HashSet<>();
    /** quest instanceId -> last game time the child said it's waiting at the exit (in memory). */
    private final Map<UUID, Long> lastWaitingReminder = new HashMap<>();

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

        if (boundChildren.add(child.getUUID()) && com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isLoaded()) {
            com.github.cerealklla.myssions.bridge.AudybleConversationBridge.bindConversational(child, SewerQuests.RESCUE_CHILD_NAME, CHILD_PROMPT);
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

        if (!target.escortStarted()) {
            // Stays put until its owner first talks to it -- right-click (onInteract) or local chat/voice nearby.
            if (samePlace && child.distanceTo(player) <= TALK_RANGE && inConversation(player)) {
                startEscort(targets, instance, player, child);
            } else {
                keepChildLike(child);
                child.getNavigation().stop();
                return;
            }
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
        Optional<BlockPos> exit = nearestExit(child, childSpot.map(SewerBridge.SewerSpot::exitPortals).orElse(List.of()));
        if (exit.isPresent() && child.distanceToSqr(exit.get().getX() + 0.5, exit.get().getY(), exit.get().getZ() + 0.5)
                <= AT_EXIT_RANGE * AT_EXIT_RANGE) {
            // At the way out, waiting for the owner to go through first (user, 2026-11-30: "it should tell
            // you it's waiting for you to go first every few minutes or something") -- once on arrival,
            // then every WAITING_REMINDER_TICKS while still waiting there.
            child.getNavigation().stop();
            long lastReminder = lastWaitingReminder.getOrDefault(instance.instanceId(), Long.MIN_VALUE / 2);
            if (now - lastReminder >= WAITING_REMINDER_TICKS) {
                lastWaitingReminder.put(instance.instanceId(), now);
                say(player, child, "This is the way up! You go first -- I'll be right behind you.");
            }
            return;
        }
        lastWaitingReminder.remove(instance.instanceId()); // walking again -- remind straight away next arrival.
        exit.ifPresentOrElse(way -> child.getNavigation().moveTo(way.getX() + 0.5, way.getY(), way.getZ() + 0.5, WALK_SPEED),
                () -> child.getNavigation().moveTo(player, WALK_SPEED));
    }

    /** Pip's lines: spoken through Audyble when it's loaded, otherwise a plain chat line. */
    private static void say(ServerPlayer player, QuestNpcEntity child, String line) {
        if (com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isLoaded()) {
            com.github.cerealklla.myssions.bridge.AudybleConversationBridge.speak(player, child, line);
        } else {
            player.sendSystemMessage(Component.literal(SewerQuests.RESCUE_CHILD_NAME + ": \"" + line + "\""));
        }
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
        if (com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isLoaded()) {
            com.github.cerealklla.myssions.bridge.AudybleConversationBridge.bindConversational(child, SewerQuests.RESCUE_CHILD_NAME, CHILD_PROMPT);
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

    private static boolean inConversation(ServerPlayer player) {
        return com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isLoaded()
                && com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isInConversation(player.getUUID());
    }

    private void startEscort(SewerQuestTargets targets, QuestInstance instance, ServerPlayer player, QuestNpcEntity child) {
        targets.markEscortStarted(instance.instanceId());
        lastNearOwner.put(instance.instanceId(), player.level().getServer().overworld().getGameTime());
        String line = "You came for me! I'll follow you -- just don't go too fast.";
        if (com.github.cerealklla.myssions.bridge.AudybleConversationBridge.isLoaded() && !inConversation(player)) {
            com.github.cerealklla.myssions.bridge.AudybleConversationBridge.speak(player, child, line);
        } else if (!inConversation(player)) {
            player.sendSystemMessage(Component.literal(SewerQuests.RESCUE_CHILD_NAME + ": \"" + line + "\""));
        }
    }

    /** Right-clicking the child (its owner only) starts the escort -- user, 2026-11-30: "you should have to
     *  interact with the kid before it'll start moving". Takes priority over the generic quest-NPC talk. */
    @SubscribeEvent(priority = net.neoforged.bus.api.EventPriority.HIGH)
    public void onInteract(net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.EntityInteract event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !(event.getTarget() instanceof QuestNpcEntity child)
                || child.linkedInstanceId().isEmpty()) {
            return;
        }
        UUID questId = child.linkedInstanceId().get();
        SewerQuestTargets targets = SewerQuestTargets.get(player.level().getServer());
        Optional<SewerQuestTargets.Target> target = targets.get(questId)
                .filter(t -> t.personalEntityId().map(child.getUUID()::equals).orElse(false));
        Optional<QuestInstance> instance = QuestEngine.getInstance(player, questId)
                .filter(i -> i.status() == QuestStatus.IN_PROGRESS && hasOpenRescueMilestone(i));
        if (target.isEmpty() || instance.isEmpty()) {
            return;
        }
        event.setCanceled(true);
        event.setCancellationResult(net.minecraft.world.InteractionResult.SUCCESS);
        if (!target.get().escortStarted()) {
            startEscort(targets, instance.get(), player, child);
        }
    }
}
