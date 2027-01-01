package org.webctc.graphql;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON と、Map・List・数・文字列の行き来 */
public final class Json {
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private Json() {
    }

    /** 名前, 値, 名前, 値 … の順。値は null でもよい */
    public static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    /** 整数は Long、小数は Double にする */
    public static Object plain(JsonElement json) {
        if (json == null || json.isJsonNull()) {
            return null;
        }
        if (json instanceof JsonObject object) {
            Map<String, Object> out = new LinkedHashMap<>();
            object.entrySet().forEach(entry -> out.put(entry.getKey(), plain(entry.getValue())));
            return out;
        }
        if (json instanceof JsonArray array) {
            List<Object> out = new ArrayList<>(array.size());
            array.forEach(item -> out.add(plain(item)));
            return out;
        }
        JsonPrimitive value = json.getAsJsonPrimitive();
        if (value.isBoolean()) {
            return value.getAsBoolean();
        }
        if (value.isNumber()) {
            String text = value.getAsString();
            return text.matches("-?\\d+") ? (Object) Long.parseLong(text) : (Object) value.getAsDouble();
        }
        return value.getAsString();
    }

    public static Object plain(Object bean) {
        return plain(GSON.toJsonTree(bean));
    }

    public static JsonElement tree(Object value) {
        return GSON.toJsonTree(value);
    }

    public static <T> T bean(Object value, Class<T> type) {
        return GSON.fromJson(GSON.toJsonTree(value), type);
    }

    public static String write(Object value) {
        return GSON.toJson(value);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object value) {
        return value instanceof List<?> list ? (List<Object>) list : List.of();
    }

    public static int number(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    public static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
