package com.github.cerealklla.myssions.bridge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.github.cerealklla.settlemynts.api.Settlemynts;
import com.github.cerealklla.tinywyrlds.api.TinyWyrlds;

import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;

/**
 * The one place sewer quests (2026-11-30, explicit user request: town NPCs "check if a dungeon got
 * generated below the sewer and grant quests to do things in the sewers") touch TinyWyrlds and
 * Settlemynts types -- every caller checks {@link #isAvailable()} first, same isolation convention
 * as this mod's other bridges. No TinyWyrlds/Settlemynts type leaks out of this class.
 *
 * <p>"A town's sewer" = the Tunnel door group whose doors sit inside that town's area: TinyWyrlds keeps
 * a registry of every sewer and its doors, and Settlemynts' {@code findSettlementCoreIdNear} gives the
 * town at any door -- the same id {@code findSettlementCoreIdForPlot} gives for the quest-board plot,
 * for player-founded towns and natural villages alike. Sewer-to-town is cached briefly (doors don't
 * move; this is asked for every plot at every board roll).
 */
public final class SewerBridge {

    private static final double DOOR_TOWN_MARGIN_BLOCKS = 8.0;
    private static final long TOWN_CACHE_TICKS = 20L * 60;

    private static final Map<UUID, Optional<UUID>> SEWER_TOWN_CACHE = new HashMap<>();
    private static long sewerTownCacheTime = Long.MIN_VALUE;

    private SewerBridge() {
    }

    public static boolean isAvailable() {
        return ModList.get().isLoaded("tinywyrlds") && ModList.get().isLoaded("settlemynts");
    }

    /** @param doorToUse the town's sewer door closest to the issuing plot (where the quest points the
     *  player); @param townName for the quest text's {@code {location}}. */
    public record SewerTarget(UUID sewerGroupId, GlobalPos doorToUse, String townName, boolean hasWayDown) {
    }

    /** Where in a sewer a position is. @param floorDepth 0 = the sewer itself, 1+ = floors below. */
    public record SewerSpot(UUID sewerGroupId, UUID instanceId, int floorDepth, List<BlockPos> spots, AABB bounds,
                            List<BlockPos> exitPortals) {
    }

    /** The sewer of the town that {@code plotId} belongs to, if that town has one. Prefers a sewer that
     *  already has a way down when a town has several. */
    public static Optional<SewerTarget> sewerForPlot(ServerLevel level, UUID plotId) {
        MinecraftServer server = level.getServer();
        Optional<UUID> town = Settlemynts.findSettlementCoreIdForPlot(level, plotId);
        Optional<Settlemynts.PlotLocation> plot = Settlemynts.findPlotLocation(level, plotId);
        if (town.isEmpty() || plot.isEmpty()) {
            return Optional.empty();
        }
        SewerTarget best = null;
        for (TinyWyrlds.SewerInfo sewer : TinyWyrlds.listSewers(server)) {
            if (!townOf(server, sewer).equals(town)) {
                continue;
            }
            GlobalPos nearest = nearestDoor(sewer.doors(), plot.get());
            boolean wayDown = TinyWyrlds.sewerHasWayDown(server, sewer.groupId());
            SewerTarget candidate = new SewerTarget(sewer.groupId(), nearest, plot.get().settlementName(), wayDown);
            if (best == null || (wayDown && !best.hasWayDown())) {
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    /** The sewer of the town at {@code pos} -- for a quest assigned with no issuing plot (the admin
     *  {@code /myssions assign} command), so it can be tested standing in a town. */
    public static Optional<SewerTarget> sewerForPosition(ServerLevel level, BlockPos pos) {
        MinecraftServer server = level.getServer();
        Optional<UUID> town = Settlemynts.findSettlementCoreIdNear(level, pos, 32.0);
        if (town.isEmpty()) {
            return Optional.empty();
        }
        SewerTarget best = null;
        for (TinyWyrlds.SewerInfo sewer : TinyWyrlds.listSewers(server)) {
            if (!townOf(server, sewer).equals(town)) {
                continue;
            }
            boolean wayDown = TinyWyrlds.sewerHasWayDown(server, sewer.groupId());
            SewerTarget candidate = new SewerTarget(sewer.groupId(), sewer.doors().get(0),
                    Settlemynts.getSettlementName(level, town.get()).orElse("this town"), wayDown);
            if (best == null || (wayDown && !best.hasWayDown())) {
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    /** The issuing plot's zone type id (its profession), e.g. {@code "blueprynts:farm"}. */
    public static Optional<String> zoneTypeForPlot(ServerLevel level, UUID plotId) {
        return Settlemynts.findPlotRecord(level, plotId).map(plot -> plot.zoneTypeId().toString());
    }

    /** The town name for a plot (board offers show it before any quest exists). */
    public static Optional<String> townNameForPlot(ServerLevel level, UUID plotId) {
        return Settlemynts.findPlotLocation(level, plotId).map(Settlemynts.PlotLocation::settlementName);
    }

    public static boolean hasWayDown(MinecraftServer server, UUID sewerGroupId) {
        return TinyWyrlds.sewerHasWayDown(server, sewerGroupId);
    }

    /** Which sewer (and which floor of it) {@code pos} is in -- empty outside any sewer. */
    public static Optional<SewerSpot> sewerAt(ServerLevel level, BlockPos pos) {
        return TinyWyrlds.sewerInstanceAt(level, pos).map(SewerBridge::toSpot);
    }

    public static List<SewerSpot> liveSewerInstances(MinecraftServer server, UUID sewerGroupId) {
        return TinyWyrlds.liveSewerInstances(server, sewerGroupId).stream().map(SewerBridge::toSpot).toList();
    }

    private static SewerSpot toSpot(TinyWyrlds.SewerInstanceInfo info) {
        BlockPos min = info.minCorner();
        BlockPos max = info.maxCornerExclusive();
        return new SewerSpot(info.sewerGroupId(), info.instanceId(), info.floorDepth(), info.spots(),
                new AABB(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ()), info.exitPortals());
    }

    private static synchronized Optional<UUID> townOf(MinecraftServer server, TinyWyrlds.SewerInfo sewer) {
        long now = server.overworld().getGameTime();
        if (now - sewerTownCacheTime > TOWN_CACHE_TICKS || now < sewerTownCacheTime) {
            SEWER_TOWN_CACHE.clear();
            sewerTownCacheTime = now;
        }
        return SEWER_TOWN_CACHE.computeIfAbsent(sewer.groupId(), id -> {
            for (GlobalPos door : sewer.doors()) {
                ServerLevel doorLevel = server.getLevel(door.dimension());
                if (doorLevel == null) {
                    continue;
                }
                Optional<UUID> town = Settlemynts.findSettlementCoreIdNear(doorLevel, door.pos(), DOOR_TOWN_MARGIN_BLOCKS);
                if (town.isPresent()) {
                    return town;
                }
            }
            return Optional.empty();
        });
    }

    private static GlobalPos nearestDoor(List<GlobalPos> doors, Settlemynts.PlotLocation plot) {
        GlobalPos best = doors.get(0);
        double bestDistance = Double.MAX_VALUE;
        for (GlobalPos door : doors) {
            if (!door.dimension().equals(plot.dimension())) {
                continue;
            }
            double distance = door.pos().distSqr(plot.pos());
            if (distance < bestDistance) {
                bestDistance = distance;
                best = door;
            }
        }
        return best;
    }
}
