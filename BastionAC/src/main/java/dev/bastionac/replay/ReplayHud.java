package dev.bastionac.replay;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.boss.BossBar;
import net.minecraft.entity.boss.ServerBossBar;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.*;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.Text;

import java.util.Locale;

import static dev.bastionac.replay.ReplayController.clock;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Client-only inventory overlay. Never put a control item into a real inventory. */
final class ReplayHud {
    private final ServerPlayerEntity viewer;
    private final ReplaySequence timeline;
    private final ServerBossBar bar = new ServerBossBar(Text.empty(), BossBar.Color.BLUE, BossBar.Style.PROGRESS);
    private boolean added;
    private final ItemStack[] controls = {
            item(Items.ARROW, "§b⏮ -5с"), item(Items.FEATHER, "§9⏪ Замедлить"),
            item(Items.CLOCK, "§a⏯ Пауза / Плей"), item(Items.SUGAR, "§b⏩ Ускорить"),
            item(Items.SPECTRAL_ARROW, "§e⏭ Следующий флаг"),
            item(Items.PRISMARINE_SHARD, "§d👁 Камера: 1-е лицо / Свободная"),
            item(Items.PAPER, "§6📍 Флаги дела"), ItemStack.EMPTY, item(Items.BARRIER, "§c❌ Выход из повтора")
    };

    ReplayHud(ServerPlayerEntity viewer, ReplaySequence timeline) {
        this.viewer = viewer;
        this.timeline = timeline;
    }

    private static ItemStack item(Item item, String name) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(name).styled(s -> s.withItalic(false)));
        return stack;
    }

    void hotbar() {
        for (int i = 0; i < controls.length; i++) viewer.networkHandler.sendPacket(new SetPlayerInventoryS2CPacket(i, controls[i]));
        viewer.networkHandler.sendPacket(new SetPlayerInventoryS2CPacket(PlayerInventory.OFF_HAND_SLOT, ItemStack.EMPTY));
    }

    void update(ReplayController control, ReplayTimeline.Frame f, boolean loading) {
        String t = clock(f.t() - timeline.startMs());
        bar.setName(Text.literal("§b3D-повтор §f" + timeline.at(f.t()).name() + "  §7" + t + " / " + clock(control.duration())
                + "  §e×" + control.speed() + (loading ? "  §7Загрузка…" : control.paused() ? "  §6Пауза" : "  §a▶")
                + (control.pov() ? "  §d1-е лицо" : "  §bСвободная")));
        bar.setPercent(control.duration() == 0 ? 1 : (float) (f.t() - timeline.startMs()) / control.duration());
        if (added) {
            viewer.networkHandler.sendPacket(BossBarS2CPacket.updateName(bar));
            viewer.networkHandler.sendPacket(BossBarS2CPacket.updateProgress(bar));
        } else {
            viewer.networkHandler.sendPacket(BossBarS2CPacket.add(bar));
            added = true;
        }
        int keys = f.input();
        String wasd = key(keys, IN_FORWARD, "W") + key(keys, IN_LEFT, "A") + key(keys, IN_BACK, "S")
                + key(keys, IN_RIGHT, "D") + ((keys & IN_JUMP) == 0 ? "" : " §a↑") + (f.crouching() ? " §a⇧" : "");
        String state = (f.ground() ? "§aземля" : "§bвоздух") + (f.vehicle() ? " §dтранспорт" : "")
                + (f.gliding() ? " §bэлитры" : f.swimming() ? " §bплывёт" : "");
        String flag = (f.flag() == null ? "" : " §8| §e⚑ " + f.flag().check()) + (f.corrections().isEmpty() ? "" : " §c↩ коррекция");
        viewer.networkHandler.sendPacket(new OverlayMessageS2CPacket(Text.literal("§ft=+" + t + " §8| §f" + f.ping()
                + " мс §8| " + state + " §8| " + wasd + flag)));
    }

    void flags(int page) {
        var flags = timeline.flags();
        if (flags.isEmpty()) {
            viewer.sendMessage(Text.literal("§7[Повтор] В этом отрезке нет флагов"), false);
            return;
        }
        int pages = (flags.size() + 7) / 8;
        page = Math.clamp(page, 1, pages);
        var title = Text.literal("§6📍 Флаги дела §7" + page + "/" + pages);
        if (page > 1) title.append(button(" §b[←]", "flags " + (page - 1)));
        if (page < pages) title.append(button(" §b[→]", "flags " + (page + 1)));
        viewer.sendMessage(title, false);
        for (int i = (page - 1) * 8; i < Math.min(flags.size(), page * 8); i++) {
            var flag = flags.get(i);
            long offset = flag.t() - timeline.startMs();
            String text = String.format(Locale.ROOT, "§e[▶ +%s] §f%s §7VL %.1f", clock(offset), flag.check(), flag.vl());
            viewer.sendMessage(button(text, "jump " + offset).styled(s -> s.withHoverEvent(
                    new HoverEvent.ShowText(Text.literal(flag.details())))), false);
        }
    }

    private static net.minecraft.text.MutableText button(String text, String command) {
        return Text.literal(text).styled(s -> s.withClickEvent(new ClickEvent.RunCommand("/bac replay " + command)));
    }

    private static String key(int input, int bit, String label) { return ((input & bit) != 0 ? "§a" : "§8") + label; }

    void close() {
        if (added && viewer.networkHandler != null && viewer.networkHandler.isConnectionOpen()) {
            viewer.networkHandler.sendPacket(BossBarS2CPacket.remove(bar.getUuid()));
            viewer.networkHandler.sendPacket(new OverlayMessageS2CPacket(Text.empty()));
        }
    }
}
