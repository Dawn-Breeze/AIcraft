package dev.aicraft.v1.client;

import dev.aicraft.v1.SessionFeed;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.ChatScreen;

final class TraceHud implements HudElement {
    static final int ACCENT = 0xFF93E4CC;
    static final int TEXT = 0xFFF1F1F1;
    static final int MUTED = 0xFFB4BEC9;

    private static boolean visible = true;
    private SessionFeed.Snapshot feed;

    static void toggle() { visible = !visible; }
    static boolean visible() { return visible; }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        var client = Minecraft.getInstance();
        if (!visible || client.player == null || client.gui.screen() instanceof ChatScreen) return;
        if (feed == null || feed.revision() != SessionFeed.revision()) feed = SessionFeed.snapshot();
        if (!feed.available() || feed.tasks().isEmpty() && feed.events().isEmpty() && feed.machines().isEmpty() && feed.checkpoints().isEmpty()) return;

        var tasks = feed.tasks();
        var current = !tasks.isEmpty() && tasks.getFirst().current() ? tasks.getFirst() : null;
        int waiting = tasks.size() - (current == null ? 0 : 1);
        var latest = feed.events().isEmpty() ? null : feed.events().getLast();
        int width = Math.min(198, Math.max(110, graphics.guiWidth() / 3));
        int x = graphics.guiWidth() - width - 6;
        int y = 6;
        var status = statusLines(feed);
        int height = 14 + (current == null ? 0 : 10) + (status.isEmpty() && latest!=null ? 10 : status.size()*10);
        graphics.fill(x, y, x + width, y + height, 0xBB101716);
        graphics.fill(x, y, x + 2, y + height, 0xFF4FA58E);
        line(graphics, client.font, "AICraft · " + (current == null ? "空闲" : state(current.state())) + " · 等候 " + waiting,
                x + 6, y + 3, width - 11, ACCENT);
        y += 13;
        if (current != null) {
            line(graphics, client.font, current.instruction(), x + 6, y, width - 11, TEXT);
            y += 10;
        }
        if (status.isEmpty() && latest!=null) line(graphics, client.font, latest.text(), x + 6, y, width - 11, color(latest));
        for (var row : status) {
            line(graphics,client.font,row.text(),x+6,y,width-11,row.color());
            y+=10;
        }
    }

    record StatusLine(String text,int color) {}

    static java.util.List<StatusLine> statusLines(SessionFeed.Snapshot feed) {
        var items=new java.util.ArrayList<StatusLine>(3);
        var faults=feed.machines().stream().filter(SessionFeed.Machine::fault).map(SessionFeed.Machine::name).toList();
        if (!faults.isEmpty()) items.add(new StatusLine(label("故障",faults),0xFFFFA0A0));
        var running=feed.machines().stream().filter(machine -> !machine.fault())
                .map(machine -> machine.name()+" "+switch (machine.state()) {
                    case "starting" -> "开机中";
                    case "stopping" -> "停机中";
                    case "observed_running" -> machine.verified() ? "正常" : "检测到运行";
                    case "running" -> machine.verified() ? "正常" : "已开机";
                    default -> "待核验";
                }).toList();
        if (!running.isEmpty()) items.add(new StatusLine(label("机器",running),ACCENT));
        var pins=feed.checkpoints().stream().map(check -> check.id()+" "+switch(check.state()) {
            case "active" -> "触发";
            case "inactive" -> "未触发";
            default -> "待观测";
        }).toList();
        if (!pins.isEmpty()) items.add(new StatusLine(label("检查点",pins),MUTED));
        return items;
    }

    private static String label(String title,java.util.List<String> rows) {
        var names=rows.stream().limit(8).collect(java.util.stream.Collectors.joining(" · "));
        return title+" "+rows.size()+" · "+names+(rows.size()>8 ? " …" : "");
    }

    static String state(String state) {
        return switch (state) {
            case "active" -> "进行中";
            case "paused" -> "已暂停";
            case "urgent" -> "优先";
            case "suspended" -> "待续接";
            case "cancelling" -> "删除中";
            case "waiting_input" -> "等补充";
            default -> "排队";
        };
    }

    static int color(SessionFeed.Event event) {
        return switch (event.kind()) {
            case "tool/call" -> 0xFF9DD4FF;
            case "tool/result" -> event.text().startsWith("✗") ? 0xFFFFA0A0 : 0xFFADDEB2;
            case "model/plan" -> 0xFFD9C4FF;
            case "model/rejected", "job/interrupted" -> 0xFFFFB08A;
            case "goal/cancelled", "answer" -> ACCENT;
            default -> MUTED;
        };
    }

    static void line(GuiGraphicsExtractor graphics, Font font, String text, int x, int y, int width, int color) {
        if (width <= 0) return;
        if (font.width(text) > width) {
            text = font.plainSubstrByWidth(text, Math.max(0, width - font.width("…"))) + "…";
        }
        graphics.text(font, text, x, y, color, true);
    }
}
