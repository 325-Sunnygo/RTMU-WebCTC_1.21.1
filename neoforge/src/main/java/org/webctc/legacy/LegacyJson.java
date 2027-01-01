package org.webctc.legacy;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import jp.ngt.rtm.entity.train.EntityBogie;
import jp.ngt.rtm.entity.train.EntityTrainBase;
import jp.ngt.rtm.entity.train.util.Formation;
import jp.ngt.rtm.entity.train.util.FormationEntry;
import jp.ngt.rtm.entity.vehicle.EntityVehicleBase;
import jp.ngt.rtm.modelpack.cfg.VehicleBaseConfig;
import jp.ngt.rtm.rail.TileEntityLargeRailCore;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.webctc.graphql.Json;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 本家の旧 API の JSON。本家と同じく、既定値のままの項目は出さず、種類のある物には type (本家のクラス名) を付ける。
 * 保存している形 (type: RailLine など) との行き来もここ
 */
final class LegacyJson {
    private static final String RAIL = "org.webctc.common.types.rail.", SHAPE = "org.webctc.common.types.tecon.shape.",
        OPERATION = "org.webctc.common.types.tecon.operation.", RANGE = "org.webctc.common.types.waypoint.range.";
    private static final Set<String> SHAPES = Set.of("RailLine", "RailPolyLine", "RectBox", "FreeText", "Signal", "TrainNumber", "TeConLever", "Route"),
        SIDES = Set.of("DisabledLeverSide", "DirectLeverSide", "SelectLeverSide"),
        OPERATIONS = Set.of("ReserveOperation", "RedStoneOperation", "JavaScriptOperation"), RANGES = Set.of("CircleRange", "RectangleRange");
    private static final Map<String, Object> ORIGIN_2D = Json.map("x", 0L, "y", 0L), ORIGIN = Json.map("x", 0L, "y", 0L, "z", 0L);
    // 本家と同じく、公開されていない物は中をのぞいて読む
    private static final Field FLOORS = floors();
    private static final Method STATES = states();

    private LegacyJson() {
    }

    private static Field floors() {
        try {
            Field field = EntityVehicleBase.class.getDeclaredField("vehicleFloors");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static Method states() {
        try {
            Method method = EntityTrainBase.class.getDeclaredMethod("getByteArray");
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** value が既定値と同じなら入れない */
    private static void put(Map<String, Object> out, String name, Object value, Object standard) {
        if (!same(value, standard)) {
            out.put(name, value);
        }
    }

    private static boolean same(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return x.doubleValue() == y.doubleValue();
        }
        if (a instanceof Map<?, ?> x && b instanceof Map<?, ?> y) {
            return x.size() == y.size() && x.keySet().stream().allMatch(key -> y.containsKey(key) && same(x.get(key), y.get(key)));
        }
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int i = 0; i < x.size(); i++) {
                if (!same(x.get(i), y.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(a, b);
    }

    // ---- 列車と編成 (本家 LegacyTrainSnapshot / LegacyFormationSnapshot) ----

    static Map<String, Object> train(EntityTrainBase train) {
        List<Object> states = new ArrayList<>(), passengers = new ArrayList<>();
        try {
            for (byte state : (byte[]) STATES.invoke(train)) {
                states.add((int) state);
            }
            for (Object floor : (List<?>) FLOORS.get(train)) {
                Entity rider = floor instanceof Entity seat ? seat.getFirstPassenger() : null;
                passengers.add(rider == null ? null : rider.getName().getString());
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        var dataMap = train.getResourceState().getDataMap();
        List<Object> buttons = new ArrayList<>();
        if (train.getModelSet() != null && train.getModelSet().getConfig() instanceof VehicleBaseConfig config && config.customButtons != null) {
            for (int i = 0; i < config.customButtons.length; i++) {
                int value = dataMap.getInt("Button" + i);
                String[] texts = config.customButtons[i];
                buttons.add(Json.map("value", value, "text", texts != null && texts.length > value && value >= 0 ? texts[value] : null));
            }
        }
        Map<String, Object> entries = new LinkedHashMap<>();
        dataMap.getEntries().forEach((key, value) -> entries.put(key, String.valueOf(value)));
        Entity rider = train.getFirstPassenger();
        return Json.map("formation", train.getFormation() == null ? null : train.getFormation().id, "id", train.getId(),
            "speed", train.getSpeed(), "notch", train.getNotch(), "modelName", train.getModelName(), "isControlCar", train.isControlCar(),
            "signal", train.getSignal(), "driver", rider == null ? "" : rider.getName().getString(), "passengers", passengers,
            "pos", Json.map("x", train.getX(), "y", train.getY(), "z", train.getZ()), "trainStateData", states,
            "name", train.getResourceState().getName(), "customButton", buttons, "dataMap", entries);
    }

    static Map<String, Object> formation(Formation formation) {
        List<Object> entities = new ArrayList<>();
        EntityTrainBase controlCar = null;
        if (formation.entries != null) {
            for (FormationEntry entry : formation.entries) {
                if (entry == null) {
                    continue;
                }
                entities.add(Json.map("train", entry.train == null ? 0 : entry.train.getId(), "entryId", (int) entry.entryId, "dir", (int) entry.dir));
                if (controlCar == null && entry.train != null && entry.train.isControlCar()) {
                    controlCar = entry.train;
                }
            }
        }
        // 先頭側の台車が乗っているレール
        Map<String, Object> rail = null;
        EntityBogie bogie = controlCar == null ? null : controlCar.getBogie(0);
        if (bogie == null || !bogie.isFront()) {
            bogie = controlCar == null ? null : controlCar.getBogie(1);
        }
        TileEntityLargeRailCore core = bogie == null ? null : bogie.getCurrentRailObj();
        if (core != null) {
            rail = Json.map("x", core.getBlockPos().getX(), "y", core.getBlockPos().getY(), "z", core.getBlockPos().getZ());
        }
        Entity rider = controlCar == null ? null : controlCar.getFirstPassenger();
        return Json.map("id", formation.id, "entities", entities, "controlCar", controlCar == null ? null : train(controlCar),
            "driver", rider instanceof Player player ? player.getGameProfile().getName() : "", "direction", (int) formation.getDirection(),
            "speed", controlCar == null ? 0.0F : controlCar.getSpeed(), "currentRailMap", rail);
    }

    // ---- レールと信号機。GraphQL 用に集めた形から作る ----

    static Map<String, Object> signal(Map<String, Object> state) {
        return Json.map("pos", state.get("pos"), "rotation", ((Number) state.get("rotation")).floatValue(), "signalLevel", state.get("signalLevel"),
            "blockDirection", state.get("blockDirection"), "modelName", state.get("modelName"));
    }

    static Map<String, Object> rail(Map<String, Object> state) {
        Map<String, Object> out = Json.map("pos", state.get("pos"));
        put(out, "isTrainOnRail", state.get("isTrainOnRail"), false);
        List<Object> maps = new ArrayList<>();
        for (Object item : Json.list(state.get("railMaps"))) {
            Map<String, Object> map = Json.object(item);
            boolean branch = map.get("isNotActive") != null;
            Map<String, Object> data = Json.map("type", RAIL + (branch ? "RailMapSwitchData" : "RailMapData"), "startRP", map.get("startRP"),
                "endRP", map.get("endRP"), "length", map.get("length"), "neighborPos", map.get("neighborPos"));
            if (branch) {
                data.put("isNotActive", map.get("isNotActive"));
            }
            maps.add(data);
        }
        out.put("railMaps", maps);
        put(out, "turning", state.get("turning"), false);
        return out;
    }

    // ---- レールグループ ----

    static Map<String, Object> railGroup(Map<String, Object> group) {
        Map<String, Object> out = Json.map("uuid", group.get("uuid"));
        put(out, "name", group.get("name"), "Default Name");
        put(out, "railPosList", group.get("railPosList"), List.of());
        List<Object> keyed = new ArrayList<>();
        for (Object item : Json.list(group.get("rsPosList"))) {
            Map<String, Object> pos = Json.object(item);
            Map<String, Object> entry = Json.map("x", pos.get("x"), "y", pos.get("y"), "z", pos.get("z"));
            put(entry, "key", pos.get("key"), "");
            keyed.add(entry);
        }
        put(out, "rsPosList", keyed, List.of());
        put(out, "nextRailGroupList", group.get("nextRailGroupList"), List.of());
        put(out, "displayPosList", group.get("displayPosList"), List.of());
        List<Object> settings = new ArrayList<>();
        for (Object item : Json.list(group.get("switchSettings"))) {
            Map<String, Object> setting = Json.object(item), entry = new LinkedHashMap<>();
            put(entry, "name", setting.get("name"), "Default Name");
            put(entry, "switchRsPos", setting.get("switchRsPos"), List.of());
            List<Object> map = new ArrayList<>();
            for (Object pair : Json.list(setting.get("settingMap"))) {
                Map<String, Object> one = new LinkedHashMap<>();
                put(one, "key", Json.object(pair).get("key"), "");
                put(one, "value", Json.object(pair).get("value"), false);
                map.add(one);
            }
            put(entry, "settingMap", map, List.of());
            settings.add(entry);
        }
        put(out, "switchSettings", settings, List.of());
        put(out, "signalLevel", group.get("signalLevel"), 0);
        put(out, "folderUuid", group.get("folderUuid"), null);
        return out;
    }

    static Map<String, Object> folder(Map<String, Object> folder) {
        Map<String, Object> out = Json.map("uuid", folder.get("uuid"));
        put(out, "name", folder.get("name"), "New Folder");
        put(out, "parentUuid", folder.get("parentUuid"), null);
        return out;
    }

    // ---- てこ盤 ----

    /** {leverStates: [...]} */
    static Map<String, Object> runtime(Map<String, Object> state) {
        List<Object> levers = new ArrayList<>();
        for (Object item : Json.list(state.get("leverStates"))) {
            Map<String, Object> lever = Json.object(item), entry = Json.map("leverId", lever.get("leverId"));
            put(entry, "activeSide", lever.get("activeSide"), null);
            put(entry, "routeId", lever.get("routeId"), null);
            put(entry, "actionName", lever.get("actionName"), "");
            put(entry, "cancelable", lever.get("cancelable"), false);
            levers.add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "leverStates", levers, List.of());
        return out;
    }

    /** 保存している形 → 本家の形 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> teCon(JsonObject stored) {
        Map<String, Object> teCon = (Map<String, Object>) Json.plain((JsonElement) stored), out = Json.map("uuid", teCon.get("uuid"));
        put(out, "name", teCon.get("name"), "Default Name");
        List<Object> parts = new ArrayList<>();
        for (Object item : Json.list(teCon.get("parts"))) {
            parts.add(shape(Json.object(item)));
        }
        put(out, "parts", parts, List.of());
        return out;
    }

    private static Map<String, Object> shape(Map<String, Object> part) {
        String type = Json.text(part.get("type"));
        Map<String, Object> out = Json.map("type", SHAPE + type);
        if (type.equals("Route")) {
            out.put("pos", part.getOrDefault("pos", ORIGIN_2D));
        } else {
            put(out, "pos", part.getOrDefault("pos", ORIGIN_2D), ORIGIN_2D);
        }
        switch (type) {
            case "RailLine", "RectBox", "TrainNumber" -> {
                put(out, "start", part.getOrDefault("start", ORIGIN_2D), ORIGIN_2D);
                out.put("end", part.get("end"));
            }
            case "RailPolyLine" -> out.put("points", part.get("points"));
            case "FreeText" -> {
                put(out, "text", part.get("text"), "FreeText");
                put(out, "size", part.get("size"), 12);
                put(out, "color", part.get("color"), "white");
                put(out, "anchor", part.get("anchor"), "start");
            }
            case "Signal" -> {
                put(out, "signalPos", part.getOrDefault("signalPos", ORIGIN), ORIGIN);
                put(out, "rotation", part.get("rotation"), null);
            }
            case "TeConLever" -> {
                put(out, "id", part.get("id"), "");
                put(out, "name", part.get("name"), "");
                put(out, "rotation", part.get("rotation"), 0);
                Map<String, Object> disabled = side(null);
                put(out, "left", side(Json.object(part.get("left"))), disabled);
                put(out, "right", side(Json.object(part.get("right"))), disabled);
            }
            default -> {
                put(out, "id", part.get("id"), "");
                put(out, "name", part.get("name"), "");
            }
        }
        if (type.equals("RailLine") || type.equals("RailPolyLine") || type.equals("TrainNumber")) {
            put(out, "railGroupList", part.getOrDefault("railGroupList", List.of()), List.of());
        }
        if (type.equals("TrainNumber")) {
            put(out, "size", part.get("size"), 24);
            put(out, "anchor", part.get("anchor"), "middle");
        }
        put(out, "zIndex", part.getOrDefault("zIndex", 0L), 0);
        return out;
    }

    private static Map<String, Object> side(Map<String, Object> side) {
        String kind = side == null ? "disabled" : Json.text(side.get("kind"));
        if ("direct".equals(kind)) {
            Map<String, Object> out = Json.map("type", SHAPE + "DirectLeverSide");
            put(out, "action", action(Json.object(side.get("action"))), Map.of());
            return out;
        }
        if ("select".equals(kind)) {
            Map<String, Object> out = Json.map("type", SHAPE + "SelectLeverSide");
            List<Object> actions = new ArrayList<>();
            Json.list(side.get("actions")).forEach(action -> actions.add(action(Json.object(action))));
            put(out, "actions", actions, List.of());
            return out;
        }
        return Json.map("type", SHAPE + "DisabledLeverSide");
    }

    private static Map<String, Object> action(Map<String, Object> action) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (action == null) {
            return out;
        }
        put(out, "routeId", action.get("routeId"), null);
        put(out, "name", action.get("name"), "Action");
        put(out, "requireNoTrainToCancel", action.get("requireNoTrainToCancel"), false);
        List<Object> operations = new ArrayList<>();
        for (Object item : Json.list(action.get("operations"))) {
            Map<String, Object> operation = Json.object(item);
            String type = Json.text(operation.get("type"));
            Map<String, Object> entry = Json.map("type", OPERATION + type + "Operation");
            if ("Reserve".equals(type)) {
                Map<String, Object> chain = Json.object(operation.get("chain")), chainOut = new LinkedHashMap<>();
                if (chain != null) {
                    put(chainOut, "chain", chain.getOrDefault("chain", List.of()), List.of());
                    put(chainOut, "key", chain.get("key"), "");
                }
                put(entry, "chain", chainOut, Map.of());
                put(entry, "key", operation.get("key"), "");
                put(entry, "reservedRedStonePosSet", operation.getOrDefault("reservedRedStonePosSet", List.of()), List.of());
                put(entry, "lockedRedStonePosSet", operation.getOrDefault("lockedRedStonePosSet", List.of()), List.of());
            } else if ("RedStone".equals(type)) {
                put(entry, "redStonePosSet", operation.getOrDefault("redStonePosSet", List.of()), List.of());
            } else {
                put(entry, "script", operation.get("script"), "true");
            }
            operations.add(entry);
        }
        put(out, "operations", operations, List.of());
        return out;
    }

    /** 本家の形で届いた部品 → 保存している形。無い項目は本家の既定値 */
    static List<Object> storedParts(Object parts) {
        List<Object> out = new ArrayList<>();
        for (Object item : Json.list(parts)) {
            Map<String, Object> part = Json.object(item);
            String type = simple(part.get("type"), SHAPE, SHAPES);
            Map<String, Object> stored = Json.map("type", type, "pos", part.getOrDefault("pos", ORIGIN_2D), "zIndex", part.getOrDefault("zIndex", 0L));
            switch (type) {
                case "RailLine", "RectBox" -> {
                    stored.put("start", part.getOrDefault("start", ORIGIN_2D));
                    stored.put("end", part.get("end"));
                }
                case "RailPolyLine" -> stored.put("points", part.get("points"));
                case "FreeText" -> {
                    stored.put("text", part.getOrDefault("text", "FreeText"));
                    stored.put("size", part.getOrDefault("size", 12L));
                    stored.put("color", part.getOrDefault("color", "white"));
                    stored.put("anchor", part.getOrDefault("anchor", "start"));
                }
                case "Signal" -> {
                    stored.put("signalPos", part.getOrDefault("signalPos", ORIGIN));
                    stored.put("rotation", part.get("rotation"));
                }
                case "TrainNumber" -> {
                    stored.put("start", part.getOrDefault("start", ORIGIN_2D));
                    stored.put("end", part.get("end"));
                    stored.put("size", part.getOrDefault("size", 24L));
                    stored.put("anchor", part.getOrDefault("anchor", "middle"));
                }
                case "TeConLever" -> {
                    stored.put("id", part.getOrDefault("id", ""));
                    stored.put("name", part.getOrDefault("name", ""));
                    stored.put("rotation", part.getOrDefault("rotation", 0L));
                    stored.put("left", storedSide(Json.object(part.get("left"))));
                    stored.put("right", storedSide(Json.object(part.get("right"))));
                }
                default -> {
                    stored.put("id", part.getOrDefault("id", ""));
                    stored.put("name", part.getOrDefault("name", ""));
                }
            }
            if (type.equals("RailLine") || type.equals("RailPolyLine") || type.equals("TrainNumber")) {
                stored.put("railGroupList", part.getOrDefault("railGroupList", List.of()));
            }
            out.add(stored);
        }
        return out;
    }

    /** 本家のクラス名 → 後ろの名前。prefix の下の known に無い名前なら例外 */
    private static String simple(Object type, String prefix, Set<String> known) {
        String name = String.valueOf(type), simple = name.substring(name.lastIndexOf('.') + 1);
        if (!known.contains(simple) || !name.equals(prefix + simple)) {
            throw new IllegalArgumentException("Unknown type " + name);
        }
        return simple;
    }

    private static Map<String, Object> storedSide(Map<String, Object> side) {
        String type = side == null ? "DisabledLeverSide" : simple(side.get("type"), SHAPE, SIDES);
        if (type.equals("DirectLeverSide")) {
            return Json.map("kind", "direct", "action", storedAction(Json.object(side.get("action"))));
        }
        if (type.equals("SelectLeverSide")) {
            List<Object> actions = new ArrayList<>();
            Json.list(side.get("actions")).forEach(action -> actions.add(storedAction(Json.object(action))));
            return Json.map("kind", "select", "actions", actions);
        }
        return Json.map("kind", "disabled");
    }

    private static Map<String, Object> storedAction(Map<String, Object> action) {
        Map<String, Object> from = action == null ? Map.of() : action;
        List<Object> operations = new ArrayList<>();
        for (Object item : Json.list(from.get("operations"))) {
            Map<String, Object> operation = Json.object(item);
            String type = simple(operation.get("type"), OPERATION, OPERATIONS).replace("Operation", "");
            if (type.equals("Reserve")) {
                Map<String, Object> chain = Json.object(operation.get("chain"));
                operations.add(Json.map("type", "Reserve",
                    "chain", Json.map("chain", chain == null ? List.of() : chain.getOrDefault("chain", List.of()), "key", chain == null ? "" : chain.getOrDefault("key", "")),
                    "key", operation.getOrDefault("key", ""), "reservedRedStonePosSet", operation.getOrDefault("reservedRedStonePosSet", List.of()),
                    "lockedRedStonePosSet", operation.getOrDefault("lockedRedStonePosSet", List.of())));
            } else if (type.equals("RedStone")) {
                operations.add(Json.map("type", "RedStone", "redStonePosSet", operation.getOrDefault("redStonePosSet", List.of())));
            } else {
                operations.add(Json.map("type", "JavaScript", "script", operation.getOrDefault("script", "true")));
            }
        }
        return Json.map("routeId", from.get("routeId"), "name", from.getOrDefault("name", "Action"),
            "requireNoTrainToCancel", Boolean.TRUE.equals(from.get("requireNoTrainToCancel")), "operations", operations);
    }

    // ---- ウェイポイント。保存は {identifier, displayName, pos, range{kind,...}} ----

    static Map<String, Object> wayPoint(Map<String, Object> stored) {
        Map<String, Object> out = Json.map("identifyName", stored.getOrDefault("identifier", ""));
        put(out, "displayName", stored.getOrDefault("displayName", ""), "");
        Object pos = stored.getOrDefault("pos", ORIGIN);
        put(out, "pos", pos, ORIGIN);
        Map<String, Object> range = Json.object(stored.get("range"));
        if (range != null && "RECTANGLE".equals(range.get("kind"))) {
            out.put("range", Json.map("type", RANGE + "RectangleRange", "start", range.get("start"), "end", range.get("end")));
        } else if (range != null && !(same(range.get("center"), pos) && same(range.get("radius"), 100.0D))) {
            out.put("range", Json.map("type", RANGE + "CircleRange", "center", range.get("center"), "radius", range.get("radius")));
        }
        return out;
    }

    /** 本家の形で届いた物 → 保存している形 */
    static Map<String, Object> storedWayPoint(Map<String, Object> body) {
        Object pos = body.getOrDefault("pos", ORIGIN);
        Map<String, Object> range = Json.object(body.get("range")), stored;
        if (range == null) {
            stored = Json.map("kind", "CIRCLE", "center", pos, "radius", 100.0D, "start", null, "end", null);
        } else if (simple(range.get("type"), RANGE, RANGES).equals("RectangleRange")) {
            stored = Json.map("kind", "RECTANGLE", "center", null, "radius", null, "start", range.get("start"), "end", range.get("end"));
        } else {
            stored = Json.map("kind", "CIRCLE", "center", range.get("center"), "radius", range.get("radius"), "start", null, "end", null);
        }
        return Json.map("identifier", String.valueOf(body.get("identifyName")), "displayName", body.getOrDefault("displayName", ""), "pos", pos, "range", stored);
    }
}
