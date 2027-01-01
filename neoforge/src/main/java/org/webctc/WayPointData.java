package org.webctc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.List;

/** ウェイポイントの保存。{identifier, displayName, pos, range} の配列。サーバーのスレッドで */
public final class WayPointData {
    private WayPointData() {
    }

    public static List<JsonObject> all(MinecraftServer server) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonElement element : JsonParser.parseString(WebCTCSavedData.get(server.overworld()).get("waypoints")).getAsJsonArray()) {
            if (element.isJsonObject()) {
                out.add(element.getAsJsonObject());
            }
        }
        return out;
    }

    public static String identifier(JsonObject wayPoint) {
        return wayPoint.has("identifier") ? wayPoint.get("identifier").getAsString() : "";
    }

    /** id の物があれば置き換える */
    public static void put(MinecraftServer server, String id, JsonObject wayPoint) {
        List<JsonObject> all = all(server);
        all.removeIf(other -> id.equals(identifier(other)));
        all.add(wayPoint);
        store(server, all);
    }

    /** 無ければ false */
    public static boolean remove(MinecraftServer server, String id) {
        List<JsonObject> all = all(server);
        boolean removed = all.removeIf(other -> id.equals(identifier(other)));
        if (removed) {
            store(server, all);
        }
        return removed;
    }

    private static void store(MinecraftServer server, List<JsonObject> wayPoints) {
        JsonArray array = new JsonArray();
        wayPoints.forEach(array::add);
        WebCTCSavedData.get(server.overworld()).set("waypoints", array.toString());
    }
}
