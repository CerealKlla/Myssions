package com.github.cerealklla.myssions.quest;

import java.util.ArrayList;
import java.util.List;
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
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Drives sewer quests (see {@link SewerQuests}) while a player is down there -- the user's own
 * questions, 2026-11-30: dungeons only spawn their mobs once, on generation, so "how do you propose
 * ensuring that the mobs/quantity mentioned in the quest are present when the player goes in? what if
 * another player is currently in there?" Agreed answer, implemented here:
 * <ul>
 * <li><b>Top-ups</b>: while the player is on a floor below their quest's sewer with a kill/clear
 *     milestone open, the quest keeps enough hostiles alive on that floor for what they still need,
 *     spawning the shortfall at the floor's own enemy marker spots (away from the player). The top
 *     sewer itself stays mob-free (the user's own "HasMobs = false" for sewers) -- kills there still
 *     count, but nothing is spawned there.</li>
 * <li><b>Other players</b>: kill credit uses Lyfe's shared 15 s assist credit, so grouping up just
 *     works; mobs someone else kills are replaced on the next check.</li>
 * <li><b>Personal</b>: the find-quest NPC is owner-only ({@code QuestNpcEntity}), and the retrieve
 *     quest's satchel chest only gives its item to the quest's owner.</li>
 * </ul>
 */
public final class SewerQuestTicker {

    private static final int INTERVAL_TICKS = 20;
    private static final int MAX_SPAWNS_PER_CHECK = 3;
    private static final int CLEAR_FLOOR_SEED_MOBS = 4;
    private static final double MIN_SPAWN_DISTANCE = 10.0;
    private static final double MIN_PERSONAL_DISTANCE = 12.0;
    private static final List<EntityType<?>> SEWER_MOBS = List.of(EntityType.ZOMBIE, EntityType.SKELETON, EntityType.CAVE_SPIDER);
    private static final ResourceKey<Level> WYRLD_SPACE =
            ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("tinywyrlds", "wyrld_space"));

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        if (server.getTickCount() % INTERVAL_TICKS != 0 || !SewerBridge.isAvailable()) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() instanceof ServerLevel level && level.dimension().equals(WYRLD_SPACE)) {
                tickPlayer(level, player);
            }
        }
    }

    private void tickPlayer(ServerLevel level, ServerPlayer player) {
        Optional<SewerBridge.SewerSpot> here = SewerBridge.sewerAt(level, player.blockPosition());
        if (here.isEmpty()) {
            return;
        }
        SewerBridge.SewerSpot spot = here.get();
        SewerQuestTargets targets = SewerQuestTargets.get(level.getServer());
        for (QuestInstance instance : List.copyOf(player.getData(ModAttachments.QUEST_DATA).quests().values())) {
            if (instance.status() != QuestStatus.IN_PROGRESS) {
                continue;
            }
            Optional<SewerQuestTargets.Target> target = targets.get(instance.instanceId());
            if (target.isEmpty() || !target.get().sewerGroupId().equals(spot.sewerGroupId()) || spot.floorDepth() < 1) {
                continue;
            }
            QuestRegistry.get(instance.definitionId()).ifPresent(definition -> {
                for (QuestMilestone milestone : definition.milestones()) {
                    if (!SewerQuests.isSewerKind(milestone) || instance.isMilestoneComplete(milestone)) {
                        continue;
                    }
                    switch (milestone.entranceMilestoneKind().get()) {
                        case SewerQuests.KIND_KILL -> topUp(level, player, spot,
                                milestone.requiredCount() - instance.milestoneProgress().getOrDefault(milestone.id(), 0));
                        case SewerQuests.KIND_CLEAR_FLOOR -> tickClearFloor(level, player, spot, instance, milestone, target.get(), targets);
                        case SewerQuests.KIND_RETRIEVE -> ensureSatchel(level, player, spot, instance, target.get(), targets);
                        case SewerQuests.KIND_FIND -> ensurePersonalNpc(level, player, spot, instance, target.get(), targets);
                        default -> {
                        }
                    }
                }
            });
        }
    }

    private static int aliveHostiles(ServerLevel level, SewerBridge.SewerSpot spot) {
        return level.getEntitiesOfClass(Mob.class, spot.bounds(), mob -> mob.isAlive() && mob instanceof Enemy).size();
    }

    /** Keeps at least {@code stillNeeded} hostiles alive on this floor, a few at a time. */
    private void topUp(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, int stillNeeded) {
        int shortfall = Math.min(MAX_SPAWNS_PER_CHECK, stillNeeded - aliveHostiles(level, spot));
        for (int i = 0; i < shortfall; i++) {
            spawnSewerMob(level, player, spot);
        }
    }

    private void tickClearFloor(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, QuestInstance instance,
                                QuestMilestone milestone, SewerQuestTargets.Target target, SewerQuestTargets targets) {
        int alive = aliveHostiles(level, spot);
        if (alive > 0) {
            targets.markObservedFloor(instance.instanceId(), spot.instanceId());
            return;
        }
        if (target.observedFloors().contains(spot.instanceId())) {
            QuestEngine.reportMilestoneProgress(player, instance.instanceId(), milestone.id(), 1);
            player.sendSystemMessage(Component.literal("This floor is clear."));
            return;
        }
        // An already-empty floor (cleared earlier by someone else) never counts without a fight.
        for (int i = 0; i < CLEAR_FLOOR_SEED_MOBS; i++) {
            spawnSewerMob(level, player, spot);
        }
        targets.markObservedFloor(instance.instanceId(), spot.instanceId());
    }

    private void ensureSatchel(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, QuestInstance instance,
                               SewerQuestTargets.Target target, SewerQuestTargets targets) {
        boolean placedOnLiveFloor = target.chestFloorId().isPresent() && target.chestPos().isPresent()
                && level.getBlockState(target.chestPos().get()).is(Blocks.CHEST)
                && SewerBridge.sewerAt(level, target.chestPos().get()).map(s -> s.instanceId().equals(target.chestFloorId().get())).orElse(false);
        if (placedOnLiveFloor) {
            return;
        }
        pickSpot(level, player, spot, MIN_PERSONAL_DISTANCE).ifPresent(pos -> {
            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3);
            targets.setChest(instance.instanceId(), spot.instanceId(), pos);
            QuestEngine.moveHint(player, instance.instanceId(), pos, WYRLD_SPACE.identifier().toString());
        });
    }

    private void ensurePersonalNpc(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, QuestInstance instance,
                                   SewerQuestTargets.Target target, SewerQuestTargets targets) {
        if (target.personalEntityId().map(id -> level.getEntity(id) != null && level.getEntity(id).isAlive()).orElse(false)) {
            return;
        }
        pickSpot(level, player, spot, MIN_PERSONAL_DISTANCE).ifPresent(pos -> {
            QuestNpcEntity npc = QuestNpcSpawner.spawn(level, pos, player.getUUID(), instance.instanceId(), false, SewerQuests.FIND_NPC_NAME);
            if (npc != null) {
                targets.setPersonalEntity(instance.instanceId(), npc.getUUID());
                QuestEngine.moveHint(player, instance.instanceId(), pos, WYRLD_SPACE.identifier().toString());
            }
        });
    }

    private void spawnSewerMob(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot) {
        pickSpot(level, player, spot, MIN_SPAWN_DISTANCE).ifPresent(pos -> {
            EntityType<?> type = SEWER_MOBS.get(level.getRandom().nextInt(SEWER_MOBS.size()));
            Entity entity = type.create(level, EntitySpawnReason.MOB_SUMMONED);
            if (entity != null) {
                entity.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, level.getRandom().nextFloat() * 360.0F, 0.0F);
                level.addFreshEntity(entity);
            }
        });
    }

    /** A random spot from the floor's own marker spots at least {@code minDistance} from the player
     *  (any spot if none is that far). */
    private static Optional<BlockPos> pickSpot(ServerLevel level, ServerPlayer player, SewerBridge.SewerSpot spot, double minDistance) {
        if (spot.spots().isEmpty()) {
            return Optional.empty();
        }
        List<BlockPos> far = new ArrayList<>();
        for (BlockPos pos : spot.spots()) {
            if (player.distanceToSqr(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5) >= minDistance * minDistance) {
                far.add(pos);
            }
        }
        List<BlockPos> from = far.isEmpty() ? spot.spots() : far;
        return Optional.of(from.get(level.getRandom().nextInt(from.size())));
    }

    /** The retrieve quest's satchel chest: its owner gets the satchel; anyone else finds it empty. */
    @SubscribeEvent
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer player) || !(player.level() instanceof ServerLevel level)
                || !level.dimension().equals(WYRLD_SPACE) || !SewerBridge.isAvailable()
                || !level.getBlockState(event.getPos()).is(Blocks.CHEST)) {
            return;
        }
        Optional<SewerBridge.SewerSpot> spot = SewerBridge.sewerAt(level, event.getPos());
        if (spot.isEmpty()) {
            return;
        }
        SewerQuestTargets targets = SewerQuestTargets.get(level.getServer());
        Optional<UUID> questInstanceId = targets.findByChest(spot.get().instanceId(), event.getPos());
        if (questInstanceId.isEmpty()) {
            return;
        }
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);
        Optional<QuestInstance> owned = QuestEngine.getInstance(player, questInstanceId.get())
                .filter(instance -> instance.status() == QuestStatus.IN_PROGRESS);
        if (owned.isEmpty()) {
            player.sendSystemMessage(Component.literal("Just damp rags."));
            return;
        }
        ItemStack satchel = ProofItemCatalog.create(SewerQuests.SATCHEL_PROOF_ID);
        if (!player.getInventory().add(satchel)) {
            player.drop(satchel, false);
        }
        QuestEngine.reportMilestoneProgress(player, questInstanceId.get(), "find_satchel", 1);
        level.setBlock(event.getPos(), Blocks.AIR.defaultBlockState(), 3);
        player.sendSystemMessage(Component.literal("You found the Lost Satchel."));
    }

    /** Quest ended (completed, failed, abandoned): remove its personal NPC and any unopened satchel chest. */
    static void cleanUp(MinecraftServer server, UUID instanceId) {
        SewerQuestTargets targets = SewerQuestTargets.get(server);
        ServerLevel wyrldSpace = server.getLevel(WYRLD_SPACE);
        targets.get(instanceId).ifPresent(target -> {
            if (wyrldSpace != null) {
                target.personalEntityId().map(wyrldSpace::getEntity).filter(Entity::isAlive).ifPresent(Entity::discard);
                target.chestPos().filter(pos -> wyrldSpace.getBlockState(pos).is(Blocks.CHEST))
                        .ifPresent(pos -> wyrldSpace.setBlock(pos, Blocks.AIR.defaultBlockState(), 3));
            }
        });
        targets.remove(instanceId);
    }
}
