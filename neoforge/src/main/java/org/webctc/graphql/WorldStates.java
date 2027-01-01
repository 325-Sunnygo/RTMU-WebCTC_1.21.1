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
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import org.webctc.WebCTCCore;
import org.webctc.WebCTCSavedData;
import org.webctc.legacy.LegacyApi;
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
        public Map<String, Object> graph() {
            return Json.map("x", this.x, "y", this.y, "z", this.z);
        }
    }

    public static final StateStream<Pos, Map<String, Object>> rails = new StateStream<>();
    public static final StateStream<Pos, Map<String, Object>> signals = new StateStream<>();
    public static final StateStream<Long, Map<String, Object>> formations = new StateStream<>();
    public static final StateStream<String, Map<String, Object>> railGroups = new StateStream<>();
    public static final StateStream<String, Map<String, Object>> teConRuntime = new StateStream<>();

    /** 今まで見たレールと信号機。読み込まれていないチャンクの分も残す (本家 RtmCaches)。入れ替えるだけで、中は書き換えない */
    private static volatile Map<Pos, Map<String, Object>> railCache = Map.of(), signalCache = Map.of();
    private static int tickCount, formationTicks;

    private WorldStates() {
    }

    public static void initialize(MinecraftServer server) {
        WebCTCSavedData data = WebCTCSavedData.get(server.overworld());
        railCache = stored(data.get("rails"));
        signalCache = stored(data.get("signals"));
        rails.reset(railCache);
        signals.reset(signalCache);
        railGroups.reset(railGroupStates());
        formations.reset(collectFormations());
        teConRuntime.reset(teConRuntimeStates());
        Positions.reset();
    }

    /** 保存してあった物。位置は値の pos */
    private static Map<Pos, Map<String, Object>> stored(String json) {
        Map<Pos, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object item : Json.list(ints(Json.plain(JsonParser.parseString(json))))) {
            Map<String, Object> value = Json.object(item), pos = value == null ? null : Json.object(value.get("pos"));
            if (pos != null) {
                out.put(new Pos(Json.number(pos.get("x"), 0), Json.number(pos.get("y"), 0), Json.number(pos.get("z"), 0)), value);
            }
        }
        return out;
    }

    /** 整数を int にする。今の世界から集めた物と比べて、同じなら同じと分かるように */
    @SuppressWarnings("unchecked")
    private static Object ints(Object value) {
        if (value instanceof Map<?, ?> map) {
            ((Map<String, Object>) map).replaceAll((name, item) -> ints(item));
        } else if (value instanceof List<?> list) {
            ((List<Object>) list).replaceAll(WorldStates::ints);
        } else if (value instanceof Long number) {
            return number.intValue();
        }
        return value;
    }

    public static void close() {
        for (StateStream<?, ?> stream : List.of(rails, signals, formations, railGroups, teConRuntime)) {
            stream.reset(Map.of());
        }
        railCache = signalCache = Map.of();
        Positions.reset();
        LegacyApi.reset();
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
                refreshRails(server.overworld());
                refreshSignals(server.overworld());
                Positions.expire();
            }
            teConRuntime.publish(teConRuntimeStates());
            Map<String, Map<String, Object>> groups = railGroupStates();
            railGroups.publish(groups);
            LegacyApi.tick(groups);
        } catch (RuntimeException e) {
            WebCTCCore.LOGGER.warn("WebCTC could not read the world state", e);
        }
    }

    public static Map<Pos, Map<String, Object>> cachedRails() {
        return railCache;
    }

    public static Map<Pos, Map<String, Object>> cachedSignals() {
        return signalCache;
    }

    /** チャンクが読み込まれていない所の分は前のまま残す */
    private static Map<Pos, Map<String, Object>> unloaded(Map<Pos, Map<String, Object>> previous, ServerLevel level) {
        Map<Pos, Map<String, Object>> out = new LinkedHashMap<>();
        previous.forEach((pos, value) -> {
            if (!level.hasChunk(pos.x() >> 4, pos.z() >> 4)) {
                out.put(pos, value);
            }
        });
        return out;
    }

    private static void refreshRails(ServerLevel level) {
        Map<Pos, Map<String, Object>> previous = railCache, current = unloaded(previous, level);
        for (TileEntityLargeRailCore core : TileEntityLargeRailCore.getLoadedCores(level)) {
            Map<String, Object> state = rail(core, level);
            if (state != null) {
                current.put(new Pos(core.getBlockPos().getX(), core.getBlockPos().getY(), core.getBlockPos().getZ()), state);
            }
        }
        List<Map<String, Object>> changed = new ArrayList<>();
        current.forEach((pos, state) -> {
            if (!state.equals(previous.get(pos))) {
                changed.add(state);
            }
        });
        rails.publish(current);
        LegacyApi.rails(changed);
        if (!changed.isEmpty() || !current.keySet().containsAll(previous.keySet())) {
            railCache = current;
            WebCTCSavedData.get(level).setLater("rails", () -> Json.write(new ArrayList<>(current.values())));
        }
    }

    private static void refreshSignals(ServerLevel level) {
        Map<Pos, Map<String, Object>> previous = signalCache, current = unloaded(previous, level);
        for (InstalledObjectBlockEntity signal : InstalledObjectBlockEntity.getLoadedObjects(level)) {
            if (!signal.isSignal()) {
                continue;
            }
            Pos pos = new Pos(signal.getBlockPos().getX(), signal.getBlockPos().getY(), signal.getBlockPos().getZ());
            current.put(pos, Json.map("pos", pos.graph(),
                "rotation", (double) ((signal.getSignalBodyYaw() % 360.0F + 360.0F) % 360.0F),
                "signalLevel", Math.max(0, signal.getSignal()),
                "blockDirection", Math.floorMod(Math.round(signal.getYaw() / 90.0F), 4),
                "modelName", signal.getModelName()));
        }
        signals.publish(current);
        if (!current.equals(previous)) {
            signalCache = current;
            WebCTCSavedData.get(level).setLater("signals", () -> Json.write(new ArrayList<>(current.values())));
        }
    }

    // ---- レール (本家 RailSnapshotCollector) ----

    /** その位置のレール (中心) の今の状態。レールでなければ null */
    public static Map<String, Object> rail(ServerLevel level, Pos pos) {
        return level.getBlockEntity(new BlockPos(pos.x(), pos.y(), pos.z())) instanceof TileEntityLargeRailCore core ? rail(core, level) : null;
    }

    private static Map<String, Object> rail(TileEntityLargeRailCore core, ServerLevel level) {
        RailMap[] maps = core.getAllRailMaps();
        if (maps == null) {
            return null;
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
        return Json.map("pos", pos.graph(), "isTrainOnRail", core.isTrainOnRail(), "railMaps", railMaps, "turning", turning(core, level));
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
