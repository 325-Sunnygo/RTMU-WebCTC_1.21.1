package org.webctc.graphql;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.webctc.legacy.LegacyApi;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * ゲームの中でクリックした位置を画面へ送る (本家 PositionSelections と PositionSelectionTool)。
 * 画面が選択を始めると、その人に棒 (ブロック用) かブレイズロッド (信号機用) を渡す
 */
public final class Positions {
    public enum Tool {
        BLOCK(Items.STICK, "BlockPosSetter"), SIGNAL(Items.BLAZE_ROD, "SignalPosSetter");

        final Item item;
        final String itemName;

        Tool(Item item, String itemName) {
            this.item = item;
            this.itemName = itemName;
        }

        /** 手に持っている物がどの道具か。違えば null */
        public static Tool of(ItemStack stack) {
            if (stack == null || !Boolean.TRUE.equals(stack.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE))) {
                return null;
            }
            for (Tool tool : values()) {
                if (stack.is(tool.item) && stack.getHoverName().getString().equals(tool.itemName)) {
                    return tool;
                }
            }
            return null;
        }

        ItemStack stack() {
            ItemStack stack = new ItemStack(this.item);
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
            stack.set(DataComponents.CUSTOM_NAME, Component.literal(this.itemName));
            return stack;
        }
    }

    /** 1 回の選択。クリックした位置 → 回数 */
    public static final class Selection {
        public final StateStream<WorldStates.Pos, Long> stream = new StateStream<>();
        private final Map<WorldStates.Pos, Long> clicks = new HashMap<>();
        private int connections;
        private long disconnectedAt;
    }

    private record PlayerTool(UUID player, Tool tool) {
    }

    private record Key(PlayerTool playerTool, String selectionId) {
    }

    /** 画面が切れてから選択を覚えておく時間 [ns] */
    private static final long RECONNECT_WINDOW = 5L * 60 * 1_000_000_000L;
    private static final String LOGO = ChatFormatting.BOLD + "[" + ChatFormatting.AQUA + "WebCTC" + ChatFormatting.WHITE + "]" + ChatFormatting.RESET;

    private static final Map<Key, Selection> selections = new HashMap<>();
    private static final Map<PlayerTool, String> clickTarget = new HashMap<>();
    private static MinecraftServer server;

    private Positions() {
    }

    public static void setServer(MinecraftServer current) {
        server = current;
    }

    /** 選択を始める。その人がゲームにいなければ false。サーバーのスレッドで */
    public static synchronized boolean start(UUID player, Tool tool, String id) {
        return startSelection(new Key(new PlayerTool(player, tool), id)) != null;
    }

    /** 画面がつながった。始めていなければ null */
    public static synchronized Selection open(UUID player, Tool tool, String id, boolean resuming) {
        expire();
        PlayerTool playerTool = new PlayerTool(player, tool);
        Key key = new Key(playerTool, id);
        Selection selection = selections.get(key);
        if (selection == null) {
            if (!resuming) {
                return null;
            }
            selection = new Selection();
            selections.put(key, selection);
        }
        clickTarget.putIfAbsent(playerTool, id);
        selection.connections++;
        return selection;
    }

    private static Selection startSelection(Key key) {
        expire();
        Selection existing = selections.get(key);
        if (existing != null) {
            return existing;
        }
        if (!prepare(key.playerTool.player, key.playerTool.tool, true)) {
            return null;
        }
        Selection selection = new Selection();
        selection.disconnectedAt = System.nanoTime();
        selections.put(key, selection);
        clickTarget.put(key.playerTool, key.selectionId);
        return selection;
    }

    public static synchronized void close(Selection selection) {
        if (--selection.connections == 0) {
            selection.disconnectedAt = System.nanoTime();
        }
    }

    /** クリックを配る。画面がつながっていれば true */
    public static synchronized boolean publish(UUID player, Tool tool, WorldStates.Pos position) {
        expire();
        PlayerTool playerTool = new PlayerTool(player, tool);
        String id = clickTarget.get(playerTool);
        if (id == null) {
            return false;
        }
        Selection selection = selections.get(new Key(playerTool, id));
        selection.clicks.merge(position, 1L, Long::sum);
        selection.stream.publish(new HashMap<>(selection.clicks));
        return selection.connections > 0;
    }

    public static synchronized void expire() {
        long now = System.nanoTime();
        selections.entrySet().removeIf(entry -> {
            Selection selection = entry.getValue();
            boolean expired = selection.connections == 0 && now - selection.disconnectedAt >= RECONNECT_WINDOW;
            if (expired) {
                clickTarget.remove(entry.getKey().playerTool, entry.getKey().selectionId);
            }
            return expired;
        });
    }

    public static synchronized void reset() {
        selections.values().forEach(selection -> selection.stream.reset(Map.of()));
        selections.clear();
        clickTarget.clear();
    }

    /** 道具を渡して、使い方を知らせる。reuse: もう持っていれば渡さない (旧 API は毎回渡す)。その人がいなければ false */
    public static boolean prepare(UUID id, Tool tool, boolean reuse) {
        ServerPlayer player = server == null ? null : server.getPlayerList().getPlayer(id);
        if (player == null) {
            return false;
        }
        ItemStack wanted = tool.stack();
        var items = player.getInventory().items;
        if (!(reuse ? items.stream().anyMatch(stack -> ItemStack.isSameItemSameComponents(stack, wanted))
            : items.stream().allMatch(stack -> ItemStack.isSameItemSameComponents(stack, wanted)))) {
            player.getInventory().add(wanted);
        }
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.PLAYER_LEVELUP, SoundSource.PLAYERS, 1.0F, 1.0F);
        player.sendSystemMessage(Component.literal(LOGO + " " + ChatFormatting.WHITE + "Click block with " + ChatFormatting.GOLD
            + tool.itemName + " " + ChatFormatting.WHITE + "to send pos to the web client."));
        return true;
    }

    /** ゲームの中で道具を使ってブロックをクリックした。画面へ届いた時だけ本人に知らせる */
    public static void clicked(ServerPlayer player, Tool tool, WorldStates.Pos position) {
        Runnable notify = () -> {
            player.sendSystemMessage(Component.literal(LOGO + " " + ChatFormatting.WHITE
                + "PosInt(x=" + position.x() + ", y=" + position.y() + ", z=" + position.z() + ") was sent to web client."));
            player.level().playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ARROW_SHOOT, SoundSource.PLAYERS,
                0.5F, 0.4F / (player.getRandom().nextFloat() * 0.4F + 0.8F));
        };
        boolean sent = publish(player.getUUID(), tool, position);
        if (!LegacyApi.position(player.getUUID(), tool, position, () -> player.getServer().execute(notify)) && sent) {
            notify.run();
        }
    }
}
