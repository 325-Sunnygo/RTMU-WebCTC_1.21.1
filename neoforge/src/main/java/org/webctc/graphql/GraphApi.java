package org.webctc.graphql;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;
import org.webctc.PlayerSessionManager;
import org.webctc.WebCTCSavedData;
import org.webctc.railgroup.RailGroupData;
import org.webctc.railgroup.RailGroupData.RailGroup;
import org.webctc.railgroup.RailGroupData.RailGroupFolder;
import org.webctc.tecon.TeConData;
import org.webctc.tecon.TeConRuntimeManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 本家の schema の Query と Mutation。サーバーのスレッドで呼ぶ。返す値は schema と同じ形の Map */
final class GraphApi {
    private static final Map<String, String> SHAPE_KINDS = Map.of("RailLine", "RAIL_LINE", "RailPolyLine", "RAIL_POLY_LINE",
        "RectBox", "RECT_BOX", "FreeText", "FREE_TEXT", "Signal", "SIGNAL", "TrainNumber", "TRAIN_NUMBER", "TeConLever", "LEVER",
        "Route", "ROUTE");
    private static final Map<String, String> OPERATION_KINDS = Map.of("Reserve", "RESERVE", "RedStone", "REDSTONE", "JavaScript", "JAVASCRIPT");

    private GraphApi() {
    }

    static Object query(String field, Map<String, Object> args, MinecraftServer server) {
        return switch (field) {
            case "subscriptionService" -> true;
            case "editRails" -> WorldStates.rails.values();
            case "editSignals" -> WorldStates.signals.values();
            case "railGroupDefinitions" -> RailGroupData.railGroupList.stream().map(Json::plain).toList();
            case "railGroupDefinition" -> {
                RailGroup group = RailGroupData.findRailGroup(Json.text(args.get("id")));
                yield group == null ? null : Json.plain(group);
            }
            case "railGroupFolders" -> RailGroupData.folderList.stream().map(Json::plain).toList();
            case "waypoints" -> waypoints(server).stream().map(GraphApi::waypoint).toList();
            case "teCons" -> TeConData.teConList.values().stream().map(GraphApi::teCon).toList();
            case "teCon" -> {
                JsonObject teCon = TeConData.teConList.get(Json.text(args.get("id")));
                yield teCon == null ? null : teCon(teCon);
            }
            default -> throw new IllegalArgumentException("Unknown field " + field);
        };
    }

    /** editor: HTTP からの要求 (画面の編集)。WebSocket からは編集できない (本家) */
    static Object mutation(String field, Map<String, Object> args, PlayerSessionManager.PlayerData player, boolean editor,
                           MinecraftServer server) {
        if (player == null) {
            throw new IllegalStateException("Authentication required");
        }
        if (field.equals("startPositionSelection")) {
            return Positions.start(player.uuid(), Positions.Tool.valueOf(Json.text(args.get("tool"))), Json.text(args.get("target")));
        }
        if (!editor) {
            throw new IllegalStateException("Editor mutations require an HTTP request");
        }
        String id = Json.text(args.get("id"));
        Map<String, Object> input = Json.object(args.get("input"));
        switch (field) {
            case "createRailGroup": {
                RailGroup group = new RailGroup();
                RailGroupData.railGroupList.add(group);
                RailGroupData.markDirty();
                return Json.plain(group);
            }
            case "saveRailGroup": {
                RailGroup group = require(RailGroupData.findRailGroup(id), "Rail group not found");
                RailGroup updated = Json.bean(input, RailGroup.class);
                // 送られて来なければ前のまま
                if (!input.containsKey("folderUuid")) {
                    updated.folderUuid = group.folderUuid;
                }
                group.updateBy(updated);
                RailGroupData.markDirty();
                return Json.plain(group);
            }
            case "deleteRailGroup": {
                RailGroupData.railGroupList.remove(require(RailGroupData.findRailGroup(id), "Rail group not found"));
                RailGroupData.markDirty();
                return true;
            }
            case "createFolder": {
                RailGroupFolder folder = new RailGroupFolder();
                RailGroupData.folderList.add(folder);
                RailGroupData.markDirty();
                return Json.plain(folder);
            }
            case "saveFolder": {
                RailGroupFolder folder = require(RailGroupData.findFolder(id), "Folder not found");
                folder.name = Json.text(input.get("name"));
                if (input.containsKey("parentUuid")) {
                    folder.parentUuid = Json.text(input.get("parentUuid"));
                }
                RailGroupData.markDirty();
                return Json.plain(folder);
            }
            case "deleteFolder": {
                // 中の物は 1 つ上のフォルダへ移す
                RailGroupFolder folder = require(RailGroupData.findFolder(id), "Folder not found");
                RailGroupData.folderList.forEach(other -> {
                    if (folder.uuid.equals(other.parentUuid)) {
                        other.parentUuid = folder.parentUuid;
                    }
                });
                RailGroupData.railGroupList.forEach(group -> {
                    if (folder.uuid.equals(group.folderUuid)) {
                        group.folderUuid = folder.parentUuid;
                    }
                });
                RailGroupData.folderList.remove(folder);
                RailGroupData.markDirty();
                return true;
            }
            case "saveWaypoint": {
                JsonObject stored = new JsonObject();
                stored.addProperty("identifier", Json.text(input.get("identifyName")));
                stored.addProperty("displayName", Json.text(input.get("displayName")));
                stored.add("pos", Json.tree(input.get("pos")));
                stored.add("range", Json.tree(input.get("range")));
                List<JsonObject> all = waypoints(server);
                all.removeIf(waypoint -> id.equals(identifier(waypoint)));
                all.add(stored);
                storeWaypoints(server, all);
                return waypoint(stored);
            }
            case "deleteWaypoint": {
                List<JsonObject> all = waypoints(server);
                all.removeIf(waypoint -> id.equals(identifier(waypoint)));
                storeWaypoints(server, all);
                return true;
            }
            case "createTeCon": {
                JsonObject teCon = TeConData.create();
                TeConData.markDirty();
                return teCon(teCon);
            }
            case "saveTeCon": {
                JsonObject teCon = require(TeConData.teConList.get(id), "TeCon not found");
                teCon.addProperty("name", Json.text(input.get("name")));
                JsonArray parts = new JsonArray();
                Json.list(input.get("parts")).forEach(part -> parts.add(Json.tree(storedShape(Json.object(part)))));
                teCon.add("parts", parts);
                TeConData.markDirty();
                return true;
            }
            case "deleteTeCon": {
                require(TeConData.teConList.get(id), "TeCon not found");
                TeConData.delete(id);
                TeConData.markDirty();
                return true;
            }
            case "operateTeCon": {
                JsonObject teCon = require(TeConData.teConList.get(id), "TeCon not found");
                Map<String, Object> request = Json.object(args.get("request"));
                JsonObject result = JsonParser.parseString(TeConRuntimeManager.operate(teCon, Json.text(request.get("leverId")),
                    Json.text(request.get("side")), Json.text(request.get("routeId")), Json.text(request.get("actionType")))).getAsJsonObject();
                return Json.map("ok", result.get("ok").getAsBoolean(), "message", result.get("message").getAsString(),
                    "leverStates", Json.plain(result.getAsJsonObject("runtimeState").get("leverStates")));
            }
            default:
                throw new IllegalArgumentException("Unknown field " + field);
        }
    }

    private static <T> T require(T value, String message) {
        if (value == null) {
            throw new IllegalStateException(message);
        }
        return value;
    }

    // ---- ウェイポイント。保存は {identifier, displayName, pos, range} ----

    private static List<JsonObject> waypoints(MinecraftServer server) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonElement element : JsonParser.parseString(WebCTCSavedData.get(server.overworld()).get("waypoints")).getAsJsonArray()) {
            if (element.isJsonObject()) {
                out.add(element.getAsJsonObject());
            }
        }
        return out;
    }

    private static void storeWaypoints(MinecraftServer server, List<JsonObject> waypoints) {
        JsonArray array = new JsonArray();
        waypoints.forEach(array::add);
        WebCTCSavedData.get(server.overworld()).set("waypoints", array.toString());
    }

    private static String identifier(JsonObject waypoint) {
        return waypoint.has("identifier") ? waypoint.get("identifier").getAsString() : "";
    }

    private static Map<String, Object> waypoint(JsonObject stored) {
        Object pos = Json.plain(stored.get("pos"));
        Map<String, Object> range = Json.object(Json.plain(stored.get("range")));
        if (range == null) {
            // 範囲を決めていなければ半径 100 の円 (本家)
            range = Json.map("kind", "CIRCLE", "center", pos, "radius", 100.0D, "start", null, "end", null);
        }
        return Json.map("identifyName", identifier(stored),
            "displayName", stored.has("displayName") ? stored.get("displayName").getAsString() : "", "pos", pos, "range", range);
    }

    // ---- てこ盤。保存は本家の古い JSON の形 (type: RailLine など) ----

    private static Map<String, Object> teCon(JsonObject stored) {
        List<Object> parts = new ArrayList<>();
        if (stored.has("parts")) {
            for (JsonElement part : stored.getAsJsonArray("parts")) {
                Map<String, Object> shape = graphShape(Json.object(Json.plain(part)));
                if (shape != null) {
                    parts.add(shape);
                }
            }
        }
        return Json.map("uuid", stored.get("uuid").getAsString(), "name", stored.get("name").getAsString(), "parts", parts);
    }

    private static Map<String, Object> graphShape(Map<String, Object> part) {
        String kind = part == null ? null : SHAPE_KINDS.get(Json.text(part.get("type")));
        if (kind == null) {
            return null;
        }
        Object pos = part.get("pos") != null ? part.get("pos") : Json.map("x", 0L, "y", 0L);
        boolean lever = kind.equals("LEVER");
        return Json.map("kind", kind, "pos", pos, "zIndex", Json.number(part.get("zIndex"), 0),
            "start", part.get("start"), "end", part.get("end"), "points", part.get("points"),
            "railGroupIds", part.get("railGroupList"), "text", part.get("text"), "size", part.get("size"),
            "color", part.get("color"), "anchor", part.get("anchor"), "signalPos", part.get("signalPos"),
            "rotation", part.get("rotation"), "id", part.get("id"), "name", part.get("name"),
            "left", lever ? graphSide(Json.object(part.get("left"))) : null,
            "right", lever ? graphSide(Json.object(part.get("right"))) : null);
    }

    private static Map<String, Object> graphSide(Map<String, Object> side) {
        String kind = side == null ? "disabled" : Json.text(side.get("kind"));
        List<Object> actions = new ArrayList<>();
        if ("direct".equals(kind) && side.get("action") != null) {
            actions.add(graphAction(Json.object(side.get("action"))));
        } else if ("select".equals(kind)) {
            Json.list(side.get("actions")).forEach(action -> actions.add(graphAction(Json.object(action))));
        }
        return Json.map("kind", "direct".equals(kind) ? "DIRECT" : "select".equals(kind) ? "SELECT" : "DISABLED", "actions", actions);
    }

    private static Map<String, Object> graphAction(Map<String, Object> action) {
        List<Object> operations = new ArrayList<>();
        for (Object item : Json.list(action.get("operations"))) {
            Map<String, Object> operation = Json.object(item);
            String kind = OPERATION_KINDS.get(Json.text(operation.get("type")));
            if (kind == null) {
                continue;
            }
            Map<String, Object> chain = Json.object(operation.get("chain"));
            operations.add(Json.map("kind", kind,
                "chain", chain == null ? null : Json.map("railGroupIds", Json.list(chain.get("chain")), "key", chain.getOrDefault("key", "")),
                "key", operation.get("key"), "reservedRedStonePosSet", operation.get("reservedRedStonePosSet"),
                "lockedRedStonePosSet", operation.get("lockedRedStonePosSet"), "redStonePosSet", operation.get("redStonePosSet"),
                "script", operation.get("script")));
        }
        return Json.map("routeId", action.get("routeId"), "name", action.getOrDefault("name", "Action"),
            "requireNoTrainToCancel", Boolean.TRUE.equals(action.get("requireNoTrainToCancel")), "operations", operations);
    }

    private static Map<String, Object> storedShape(Map<String, Object> shape) {
        String kind = Json.text(shape.get("kind"));
        String type = SHAPE_KINDS.entrySet().stream().filter(entry -> entry.getValue().equals(kind)).map(Map.Entry::getKey)
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Unsupported TeCon shape"));
        Map<String, Object> out = Json.map("type", type, "pos", shape.get("pos"), "zIndex", Json.number(shape.get("zIndex"), 0));
        switch (kind) {
            case "RAIL_LINE" -> copy(shape, out, "start", "end");
            case "RAIL_POLY_LINE" -> copy(shape, out, "points");
            case "RECT_BOX" -> copy(shape, out, "start", "end");
            case "FREE_TEXT" -> copy(shape, out, "text", "size", "color", "anchor");
            case "SIGNAL" -> copy(shape, out, "signalPos", "rotation");
            case "TRAIN_NUMBER" -> copy(shape, out, "start", "end", "size", "anchor");
            case "LEVER" -> {
                copy(shape, out, "id", "name", "rotation");
                out.put("left", storedSide(Json.object(shape.get("left"))));
                out.put("right", storedSide(Json.object(shape.get("right"))));
            }
            default -> copy(shape, out, "id", "name");
        }
        if (kind.equals("RAIL_LINE") || kind.equals("RAIL_POLY_LINE") || kind.equals("TRAIN_NUMBER")) {
            out.put("railGroupList", Json.list(shape.get("railGroupIds")));
        }
        return out;
    }

    private static void copy(Map<String, Object> from, Map<String, Object> to, String... names) {
        for (String name : names) {
            to.put(name, from.get(name));
        }
    }

    private static Map<String, Object> storedSide(Map<String, Object> side) {
        String kind = side == null ? "DISABLED" : Json.text(side.get("kind"));
        List<Object> actions = new ArrayList<>();
        if (side != null) {
            Json.list(side.get("actions")).forEach(action -> actions.add(storedAction(Json.object(action))));
        }
        if (kind.equals("DIRECT")) {
            return Json.map("kind", "direct", "action", actions.isEmpty() ? storedAction(Json.map()) : actions.get(0));
        }
        return kind.equals("SELECT") ? Json.map("kind", "select", "actions", actions) : Json.map("kind", "disabled");
    }

    private static Map<String, Object> storedAction(Map<String, Object> action) {
        List<Object> operations = new ArrayList<>();
        for (Object item : Json.list(action.get("operations"))) {
            Map<String, Object> operation = Json.object(item);
            switch (Json.text(operation.get("kind"))) {
                case "RESERVE" -> {
                    Map<String, Object> chain = Json.object(operation.get("chain"));
                    operations.add(Json.map("type", "Reserve",
                        "chain", Json.map("chain", chain == null ? List.of() : Json.list(chain.get("railGroupIds")),
                            "key", chain == null ? "" : chain.getOrDefault("key", "")),
                        "key", operation.get("key") == null ? "" : operation.get("key"),
                        "reservedRedStonePosSet", Json.list(operation.get("reservedRedStonePosSet")),
                        "lockedRedStonePosSet", Json.list(operation.get("lockedRedStonePosSet"))));
                }
                case "REDSTONE" -> operations.add(Json.map("type", "RedStone", "redStonePosSet", Json.list(operation.get("redStonePosSet"))));
                default -> operations.add(Json.map("type", "JavaScript", "script", operation.get("script") == null ? "true" : operation.get("script")));
            }
        }
        return Json.map("routeId", action.get("routeId"), "name", action.getOrDefault("name", "Action"),
            "requireNoTrainToCancel", Boolean.TRUE.equals(action.get("requireNoTrainToCancel")), "operations", operations);
    }

    /** 文字列の鍵 (UUID) が正しい形か */
    static String uuid(Object value) {
        return UUID.fromString(String.valueOf(value)).toString();
    }
}
