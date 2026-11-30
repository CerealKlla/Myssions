package com.github.cerealklla.myssions.quest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import com.github.cerealklla.myssions.MyssionsMod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Per-quest-instance state for sewer quests (2026-11-30) -- a side table keyed by instanceId, same
 * reason as {@code EntranceQuestLink}/{@code BuyItemTargets}: {@code QuestInstance} is already at the
 * 16-field codec limit.
 *
 * <ul>
 * <li>{@code sewerGroupId} -- the issuing town's sewer; progress only counts inside it or its floors.</li>
 * <li>{@code personalEntityId} -- the quest's own NPC (find quest) while it exists.</li>
 * <li>{@code chestFloorId}/{@code chestPos} -- where the retrieve quest's satchel chest was placed.</li>
 * <li>{@code observedFloors} -- floors where the clear quest has seen (or seeded) hostiles, so an
 *     already-empty floor never counts as "cleared" without a fight.</li>
 * <li>{@code personalFloorId} -- the floor the find/rescue NPC was last on, so a swept floor (NPC gone
 *     with it) gets a fresh NPC rather than waiting forever.</li>
 * </ul>
 */
public final class SewerQuestTargets extends SavedData {

    public static final SavedDataType<SewerQuestTargets> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath(MyssionsMod.MODID, "sewer_quest_targets"),
            SewerQuestTargets::new,
            codec());

    public record Target(UUID sewerGroupId, Optional<UUID> personalEntityId, Optional<UUID> chestFloorId,
                         Optional<BlockPos> chestPos, List<UUID> observedFloors, Optional<UUID> personalFloorId,
                         boolean escortStarted) {
        static final Codec<Target> CODEC = RecordCodecBuilder.create(i -> i.group(
                UUIDUtil.CODEC.fieldOf("sewer_group_id").forGetter(Target::sewerGroupId),
                UUIDUtil.CODEC.optionalFieldOf("personal_entity_id").forGetter(Target::personalEntityId),
                UUIDUtil.CODEC.optionalFieldOf("chest_floor_id").forGetter(Target::chestFloorId),
                BlockPos.CODEC.optionalFieldOf("chest_pos").forGetter(Target::chestPos),
                UUIDUtil.CODEC.listOf().optionalFieldOf("observed_floors", List.of()).forGetter(Target::observedFloors),
                UUIDUtil.CODEC.optionalFieldOf("personal_floor_id").forGetter(Target::personalFloorId),
                Codec.BOOL.optionalFieldOf("escort_started", false).forGetter(Target::escortStarted)
        ).apply(i, Target::new));

        public Target {
            observedFloors = List.copyOf(observedFloors);
        }

        Target withPersonalEntity(UUID entityId) {
            return new Target(sewerGroupId, Optional.ofNullable(entityId), chestFloorId, chestPos, observedFloors, personalFloorId, escortStarted);
        }

        Target withChest(UUID floorId, BlockPos pos) {
            return new Target(sewerGroupId, personalEntityId, Optional.ofNullable(floorId), Optional.ofNullable(pos), observedFloors, personalFloorId, escortStarted);
        }

        Target withPersonalFloor(UUID floorId) {
            return new Target(sewerGroupId, personalEntityId, chestFloorId, chestPos, observedFloors, Optional.ofNullable(floorId), escortStarted);
        }

        Target withEscortStarted() {
            return new Target(sewerGroupId, personalEntityId, chestFloorId, chestPos, observedFloors, personalFloorId, true);
        }

        Target withObservedFloor(UUID floorId) {
            if (observedFloors.contains(floorId)) {
                return this;
            }
            List<UUID> next = new ArrayList<>(observedFloors);
            next.add(floorId);
            return new Target(sewerGroupId, personalEntityId, chestFloorId, chestPos, next, personalFloorId, escortStarted);
        }
    }

    private record Entry(UUID instanceId, Target target) {
        static final Codec<Entry> CODEC = RecordCodecBuilder.create(i -> i.group(
                UUIDUtil.CODEC.fieldOf("instance_id").forGetter(Entry::instanceId),
                Target.CODEC.fieldOf("target").forGetter(Entry::target)
        ).apply(i, Entry::new));
    }

    private final Map<UUID, Target> targets;

    SewerQuestTargets() {
        this(new HashMap<>());
    }

    private SewerQuestTargets(Map<UUID, Target> targets) {
        this.targets = targets;
    }

    private static Codec<SewerQuestTargets> codec() {
        return Codec.list(Entry.CODEC).xmap(
                entries -> {
                    Map<UUID, Target> map = new HashMap<>();
                    entries.forEach(e -> map.put(e.instanceId(), e.target()));
                    return new SewerQuestTargets(map);
                },
                data -> data.targets.entrySet().stream().map(e -> new Entry(e.getKey(), e.getValue())).toList());
    }

    public static SewerQuestTargets get(MinecraftServer server) {
        return server.getDataStorage().computeIfAbsent(TYPE);
    }

    public Optional<Target> get(UUID instanceId) {
        return Optional.ofNullable(targets.get(instanceId));
    }

    public void create(UUID instanceId, UUID sewerGroupId) {
        targets.put(instanceId, new Target(sewerGroupId, Optional.empty(), Optional.empty(), Optional.empty(), List.of(), Optional.empty(), false));
        setDirty();
    }

    public void setPersonalEntity(UUID instanceId, UUID entityId) {
        update(instanceId, t -> t.withPersonalEntity(entityId));
    }

    public void setChest(UUID instanceId, UUID floorId, BlockPos pos) {
        update(instanceId, t -> t.withChest(floorId, pos));
    }

    /** Which floor the quest's personal NPC (find/rescue) was last seen on -- empty once it's on the surface. */
    public void setPersonalFloor(UUID instanceId, UUID floorId) {
        update(instanceId, t -> t.withPersonalFloor(floorId));
    }

    /** The rescue child stays put until its owner first talks to it (user, 2026-11-30: "you should have to
     *  interact with the kid before it'll start moving"). */
    public void markEscortStarted(UUID instanceId) {
        update(instanceId, Target::withEscortStarted);
    }

    public void markObservedFloor(UUID instanceId, UUID floorId) {
        update(instanceId, t -> t.withObservedFloor(floorId));
    }

    /** The quest instance whose satchel chest sits at {@code pos} on {@code floorId}, if any. */
    public Optional<UUID> findByChest(UUID floorId, BlockPos pos) {
        for (Map.Entry<UUID, Target> entry : targets.entrySet()) {
            Target t = entry.getValue();
            if (t.chestFloorId().map(floorId::equals).orElse(false) && t.chestPos().map(pos::equals).orElse(false)) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    public void remove(UUID instanceId) {
        if (targets.remove(instanceId) != null) {
            setDirty();
        }
    }

    private void update(UUID instanceId, java.util.function.UnaryOperator<Target> change) {
        Target existing = targets.get(instanceId);
        if (existing == null) {
            return;
        }
        Target next = change.apply(existing);
        if (!next.equals(existing)) {
            targets.put(instanceId, next);
            setDirty();
        }
    }
}
