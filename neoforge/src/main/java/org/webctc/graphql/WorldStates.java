package org.webctc.graphql;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.portofino.realtrainmodunofficial.blockentity.InstalledObjectBlockEntity;
import jp.ngt.rtm.entity.train.EntityTrainBase;
import jp.ngt.rtm.entity.train.util.Formation;
import jp.ngt.rtm.entity.train.util.FormationEntry;
import jp.ngt.rtm.entity.train.util.FormationManager;
import jp.ngt.rtm.entity.train.util.TrainState.TrainStateType;
import jp.ngt.rtm.rail.TileEntityLargeRailCore;
import jp.ngt.rtm.rail.TileEntityLargeRailSwitchCore;
import jp.ngt.rtm.rail.util.Point;
import jp.ngt.rtm.rail.util.RailMap;
import jp.ngt.rtm.rail.util.RailMapSwitch;
import jp.ngt.rtm.rail.util.RailPosition;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import org.webctc.WebCTCCore;
import org.webctc.railgroup.RailGroupData;
import org.webctc.tecon.TeConData;
import org.webctc.tecon.TeConRuntimeManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 世界の状態を集めて配る (本家 GameUpdateService と WorldStateStreams)。値は GraphQL の型と同じ形の Map */
public final class WorldStates {
    public record Pos(int x, int y, int z) {
        Map<String, Object> graph() {
            return Json.map("x", this.x, "y", this.y, "z", this.z);
        }
    }

    public static final StateStream<Pos, Map<String, Object>> rails = new StateStream<>();
    public static final StateStream<Pos, Map<String, Object>> signals = new StateStream<>();
    public static final StateStream<Long, Map<String, Object>> formations = new StateStream<>();
    public static final StateStream<String, Map<String, Object>> railGroups = new StateStream<>();
    public static final StateStream<String, Map<String, Object>> teConRuntime = new StateStream<>();

    private static int tickCount, formationTicks;

    private WorldStates() {
    }

    public static void initialize(MinecraftServer server) {
        rails.reset(collectRails(server));
        signals.reset(collectSignals(server));
        railGroups.reset(railGroupStates());
        formations.reset(collectFormations());
        teConRuntime.reset(teConRuntimeStates());
        Positions.reset();
    }

    public static void close() {
        for (StateStream<?, ?> stream : List.of(rails, signals, formations, railGroups, teConRuntime)) {
            stream.reset(Map.of());
        }
        Positions.reset();
    }

    /** サーバーの tick ごと。レールと信号は 1 秒、編成は 3 秒、レールグループとてこは毎 tick (本家) */
    public static void tick(MinecraftServer server) {
        try {
            if (++formationTicks >= 60) {
                formationTicks = 0;
                formations.publish(collectFormations());
            }
            if (++tickCount >= 20) {
                tickCount = 0;
                rails.publish(collectRails(server));
                signals.publish(collectSignals(server));
                Positions.expire();
            }
            teConRuntime.publish(teConRuntimeStates());
            railGroups.publish(railGroupStates());
        } catch (RuntimeException e) {
            WebCTCCore.LOGGER.warn("WebCTC could not read the world state", e);
        }
    }

    // ---- レール (本家 RailSnapshotCollector) ----

    private static Map<Pos, Map<String, Object>> collectRails(MinecraftServer server) {
        Map<Pos, Map<String, Object>> out = new LinkedHashMap<>();
        ServerLevel level = server.overworld();
        for (TileEntityLargeRailCore core : TileEntityLargeRailCore.getLoadedCores(level)) {
            RailMap[] maps = core.getAllRailMaps();
            if (maps == null) {
                continue;
            }
            List<Object> railMaps = new ArrayList<>();
            for (RailMap map : maps) {
                if (map == null || map.getStartRP() == null || map.getEndRP() == null) {
                    continue;
                }
                railMaps.add(Json.map(
                    "startRP", railPosition(map.getStartRP()),
                    "endRP", railPosition(map.getEndRP()),
                    "length", (double) map.getLength(),
                    "neighborPos", Json.map("startRP", neighbor(map.getStartRP()), "endRP", neighbor(map.getEndRP())),
                    "isNotActive", map instanceof RailMapSwitch branch ? (Object) !branch.isOpen() : null));
            }
            Pos pos = new Pos(core.getBlockPos().getX(), core.getBlockPos().getY(), core.getBlockPos().getZ());
            out.put(pos, Json.map("pos", pos.graph(), "isTrainOnRail", core.isTrainOnRail(), "railMaps", railMaps,
                "turning", turning(core, level)));
        }
        return out;
    }

    private static Map<String, Object> railPosition(RailPosition rp) {
        return Json.map("blockX", rp.blockX, "blockY", rp.blockY, "blockZ", rp.blockZ, "switchType", (int) rp.switchType,
            "direction", (int) rp.direction, "height", (int) rp.height, "posX", rp.posX, "posY", rp.posY, "posZ", rp.posZ);
    }

    /** レールの端の、その先のブロック */
    private static Map<String, Object> neighbor(RailPosition rp) {
        float[] revision = RailPosition.REVISION[rp.direction & 7];
        return Json.map("x", Mth.floor(rp.posX + revision[0]), "y", rp.blockY, "z", Mth.floor(rp.posZ + revision[1]));
    }

    /** 分岐が動いている途中か */
    private static boolean turning(TileEntityLargeRailCore core, ServerLevel level) {
        if (!(core instanceof TileEntityLargeRailSwitchCore branch) || branch.getSwitch() == null) {
            return false;
        }
        for (Point point : branch.getSwitch().getPoints()) {
            boolean powered = point.rpRoot.checkRSInput(level);
            if (!(point.getMovement() == 0.0F && !powered || point.getMovement() == 1.0F && powered)) {
                return true;
            }
        }
        return false;
    }

    // ---- 信号機 (本家 SignalStateReader) ----

    private static Map<Pos, Map<String, Object>> collectSignals(MinecraftServer server) {
        Map<Pos, Map<String, Object>> out = new LinkedHashMap<>();
        for (InstalledObjectBlockEntity signal : InstalledObjectBlockEntity.getLoadedObjects(server.overworld())) {
            if (!signal.isSignal()) {
                continue;
            }
            Pos pos = new Pos(signal.getBlockPos().getX(), signal.getBlockPos().getY(), signal.getBlockPos().getZ());
            out.put(pos, Json.map("pos", pos.graph(),
                "rotation", (double) ((signal.getSignalBodyYaw() % 360.0F + 360.0F) % 360.0F),
                "signalLevel", Math.max(0, signal.getSignal()),
                "blockDirection", Math.floorMod(Math.round(signal.getYaw() / 90.0F), 4),
                "modelName", signal.getModelName()));
        }
        return out;
    }

    // ---- 編成 (本家 FormationStateSource) ----

    private static Map<Long, Map<String, Object>> collectFormations() {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        for (Formation formation : FormationManager.getInstance(false).getFormations().values()) {
            if (formation == null) {
                continue;
            }
            EntityTrainBase car = controlCar(formation);
            var rider = car == null ? null : car.getFirstPassenger();
            Map<String, Object> controlCar = car == null ? null : Json.map(
                "pos", Json.map("x", car.getX(), "y", car.getY(), "z", car.getZ()),
                "name", car.getResourceState().getName(),
                "driver", rider == null ? "" : rider.getName().getString(),
                "doorOpen", car.getTrainStateData(TrainStateType.State_Door.id) != 0);
            out.put(formation.id, Json.map("id", formation.id,
                "carCount", formation.entries == null ? 0 : formation.entries.length,
                "driver", rider instanceof Player player ? player.getGameProfile().getName() : "",
                "speed", car == null ? 0.0D : (double) car.getSpeed(),
                "controlCar", controlCar));
        }
        return out;
    }

    private static EntityTrainBase controlCar(Formation formation) {
        if (formation.entries != null) {
            for (FormationEntry entry : formation.entries) {
                if (entry != null && entry.train != null && entry.train.isControlCar()) {
                    return entry.train;
                }
            }
        }
        return null;
    }

    // ---- レールグループとてこ ----

    private static Map<String, Map<String, Object>> railGroupStates() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (RailGroupData.RailGroup group : RailGroupData.railGroupList) {
            boolean trainOnRail = RailGroupData.isTrainOnRail(group);
            out.put(group.uuid, Json.map("uuid", group.uuid, "locked", RailGroupData.isLocked(group.uuid),
                "reserved", RailGroupData.isReserved(group.uuid), "trainOnRail", trainOnRail,
                "trainName", trainOnRail ? RailGroupData.getTrainName(group) : null));
        }
        return out;
    }

    private static Map<String, Map<String, Object>> teConRuntimeStates() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (JsonObject teCon : TeConData.teConList.values()) {
            out.put(teCon.get("uuid").getAsString(), runtime(teCon));
        }
        return out;
    }

    /** {leverStates: [{leverId, activeSide, routeId, actionName, cancelable}]} */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> runtime(JsonObject teCon) {
        JsonElement state = JsonParser.parseString(TeConRuntimeManager.runtimeStateJson(teCon));
        return (Map<String, Object>) Json.plain(state);
    }
}
