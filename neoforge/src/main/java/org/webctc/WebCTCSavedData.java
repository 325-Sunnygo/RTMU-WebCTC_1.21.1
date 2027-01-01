package org.webctc;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** ワールドに保存する物。どれも JSON の配列 */
public class WebCTCSavedData extends SavedData {
    private static final String DATA_NAME = "rtmu_webctc";
    /** 名前 → NBT の名前 */
    private static final Map<String, String> TAGS = Map.of("waypoints", "Waypoints", "railgroups", "Railgroups",
        "railgroupfolders", "RailgroupFolders", "tecons", "Tecons", "credentials", "Credentials", "rails", "Rails", "signals", "Signals");
    /** NBT の文字列は 65535 バイトまでなので、この文字数ごとに分けて書く */
    private static final int PIECE = 20000;

    private final Map<String, String> values = new HashMap<>();
    /** 保存する時に作る物 (大きいので、変わるたびには作らない) */
    private final Map<String, Supplier<String>> later = new HashMap<>();

    public static WebCTCSavedData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
            new SavedData.Factory<>(WebCTCSavedData::new, WebCTCSavedData::load, DataFixTypes.LEVEL),
            DATA_NAME
        );
    }

    private static WebCTCSavedData load(CompoundTag tag, HolderLookup.Provider registries) {
        WebCTCSavedData data = new WebCTCSavedData();
        TAGS.forEach((name, key) -> {
            String json;
            if (tag.contains(key, Tag.TAG_LIST)) {
                StringBuilder joined = new StringBuilder();
                tag.getList(key, Tag.TAG_STRING).forEach(piece -> joined.append(piece.getAsString()));
                json = joined.toString();
            } else {
                // 前の版は 1 つの文字列
                json = tag.getString(key);
            }
            data.values.put(name, safeArray(json));
        });
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        this.later.forEach((name, json) -> this.values.put(name, safeArray(json.get())));
        this.later.clear();
        TAGS.forEach((name, key) -> {
            String json = this.get(name);
            ListTag pieces = new ListTag();
            for (int i = 0; i < json.length(); i += PIECE) {
                pieces.add(StringTag.valueOf(json.substring(i, Math.min(json.length(), i + PIECE))));
            }
            tag.put(key, pieces);
        });
        return tag;
    }

    public String get(String name) {
        return this.values.getOrDefault(name, "[]");
    }

    public void set(String name, String json) {
        if (TAGS.containsKey(name)) {
            this.values.put(name, safeArray(json));
            this.setDirty();
        }
    }

    /** 次に保存する時に json を呼んで書く */
    public void setLater(String name, Supplier<String> json) {
        this.later.put(name, json);
        this.setDirty();
    }

    private static String safeArray(String json) {
        if (json == null || json.isBlank()) {
            return "[]";
        }
        String trimmed = json.trim();
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            return "[]";
        }
        return trimmed;
    }
}
