package dev.aicraft.v1.client;

import dev.aicraft.v1.SessionFeed;
import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import java.lang.ref.WeakReference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

public final class ChatTaskPanel extends AbstractWidget {
    private static final int MAX_ROWS = 4;
    private static final int ROW_HEIGHT = 16;
    private static final int EVENT_HEIGHT = 10;
    private static final int BUTTON_HEIGHT = 13;
    private static WeakReference<ChatTaskPanel> activePanel = new WeakReference<>(null);

    private final Minecraft client;
    private final ChatScreen screen;
    private final TaskRow[] rows = new TaskRow[MAX_ROWS];
    private final Button previous;
    private final Button next;
    private final Button pin;
    private final Button expand;
    private final List<Button> buttons;
    private SessionFeed.Snapshot feed;
    private int page;
    private boolean expanded=dev.aicraft.v1.DisplaySettings.enabled("expanded");

    static void attach(Minecraft client, ChatScreen screen) {
        var panel = new ChatTaskPanel(client, screen);
        activePanel = new WeakReference<>(panel);
        ScreenEvents.afterExtract(screen).register((ignored, graphics, x, y, delta) -> {
            panel.extractRenderState(graphics, x, y, delta);
            for (var button : panel.buttons) button.extractRenderState(graphics, x, y, delta);
        });
    }

    public static boolean handleClick(ChatScreen screen, MouseButtonEvent event, boolean doubleClick) {
        var panel=activePanel.get();
        if (panel==null || panel.screen!=screen || event.button()!=0) return false;
        for (var button : panel.buttons) {
            if (button.mouseClicked(event,doubleClick)) return true;
        }
        return false;
    }

    private ChatTaskPanel(Minecraft client, ChatScreen screen) {
        super(0, 0, 0, 0, Component.literal("AICraft 任务"));
        this.client = client;
        this.screen = screen;
        active = false;
        previous = button("‹", "上一页任务", 15, () -> page--);
        next = button("›", "下一页任务", 15, () -> page++);
        pin = button("HUD", "开关聊天关闭后的悬浮窗（默认 F9）", 34, TraceHud::toggle);
        expand = button("展开", "显示更多计划和调用", 34, () -> expanded = !expanded);
        for (int i = 0; i < rows.length; i++) rows[i] = new TaskRow();
        var buttons = new java.util.ArrayList<>(List.of(previous, next, pin, expand));
        for (var row : rows) buttons.addAll(List.of(row.reply, row.promote, row.remove));
        this.buttons=List.copyOf(buttons);
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (feed == null || feed.revision() != SessionFeed.revision()) feed = SessionFeed.snapshot();
        int availableHeight = graphics.guiHeight() - 27;
        if (!feed.available() || client.player == null || availableHeight < 83 || graphics.guiWidth() < 154) {
            hideButtons();
            return;
        }
        int width = Math.min(244, Math.max(142, graphics.guiWidth() * 43 / 100));
        int right = graphics.guiWidth() - 7;
        int left = right - width;
        int top = 7;
        var tasks = feed.tasks();
        boolean hasCurrent = !tasks.isEmpty() && tasks.getFirst().current();
        int queueStart = hasCurrent ? 1 : 0;
        int waiting = tasks.size() - queueStart;
        var status=TraceHud.statusLines(feed);
        int statusCount=Math.min(status.size(),Math.max(0,(availableHeight-83)/EVENT_HEIGHT));
        int machineHeight=statusCount*EVENT_HEIGHT;
        int slotCount = Math.clamp((availableHeight - 51 - machineHeight) / ROW_HEIGHT, 2, MAX_ROWS);
        int pageSize = slotCount - queueStart;
        int pageCount = Math.max(1, (waiting + pageSize - 1) / pageSize);
        page = Math.clamp(page, 0, pageCount - 1);
        int start = queueStart + page * pageSize;
        int rowCount = queueStart + Math.min(pageSize, tasks.size() - start);
        int traceY = top + 21 + Math.max(1, rowCount) * ROW_HEIGHT;
        int eventSpace = Math.max(1, (availableHeight - (traceY - top) - 20 - machineHeight) / EVENT_HEIGHT);
        int eventCount = Math.min(expanded ? 7 : 2, Math.min(eventSpace, feed.events().size()));
        int bottom = traceY + 17 + Math.max(1, eventCount) * EVENT_HEIGHT + 3 + machineHeight;

        graphics.fill(left, top, right, bottom, 0xEF141C1B);
        graphics.fill(left, top, left + 2, bottom, 0xFF4FA58E);
        String title = "任务 " + tasks.size() + (pageCount > 1 ? " · " + (page + 1) + "/" + pageCount : "");
        TraceHud.line(graphics, client.font, title, left + 7, top + 6, width - 81, TraceHud.ACCENT);
        place(pin, right - 39, top + 3, true, true);
        String pinLabel = TraceHud.visible() ? "HUD ✓" : "HUD";
        if (!pin.getMessage().getString().equals(pinLabel)) pin.setMessage(Component.literal(pinLabel));
        place(previous, right - 74, top + 3, pageCount > 1, page > 0);
        place(next, right - 57, top + 3, pageCount > 1, page + 1 < pageCount);

        int rowTop = top + 20;
        if (rowCount == 0) TraceHud.line(graphics, client.font, "暂无任务", left + 7, rowTop + 3, width - 14, TraceHud.MUTED);
        for (int i = 0; i < rows.length; i++) {
            int index = hasCurrent && i == 0 ? 0 : start + i - queueStart;
            var task = i < rowCount ? tasks.get(index) : null;
            rows[i].layout(task, right, rowTop + i * ROW_HEIGHT);
            if (task != null) drawTask(graphics, task, left, right, rowTop + i * ROW_HEIGHT, mouseX, mouseY);
        }

        graphics.fill(left + 5, traceY, right - 5, traceY + 1, 0xFF344C46);
        TraceHud.line(graphics, client.font, "计划与调用", left + 7, traceY + 6, width - 52, TraceHud.ACCENT);
        place(expand, right - 39, traceY + 3, expanded || eventCount < Math.min(eventSpace, feed.events().size()), true);
        String expandLabel = expanded ? "收起" : "展开";
        if (!expand.getMessage().getString().equals(expandLabel)) expand.setMessage(Component.literal(expandLabel));
        List<SessionFeed.Event> events = feed.events();
        for (int i = 0; i < eventCount; i++) {
            var event = events.get(events.size() - eventCount + i);
            int y = traceY + 17 + i * EVENT_HEIGHT;
            drawText(graphics, event.text(), left + 7, y, width - 14, TraceHud.color(event), mouseX, mouseY);
        }
        if (eventCount == 0) TraceHud.line(graphics, client.font, "等待执行记录", left + 7, traceY + 17, width - 14, TraceHud.MUTED);
        for (int i=0;i<statusCount;i++) {
            var line=status.get(i);
            drawText(graphics,line.text(),left+7,bottom-3-machineHeight+i*EVENT_HEIGHT,width-14,line.color(),mouseX,mouseY);
        }
    }

    private void drawTask(GuiGraphicsExtractor graphics, SessionFeed.Task task, int left, int right, int y, int mouseX, int mouseY) {
        if (task.current()) graphics.fill(left + 4, y, right - 4, y + ROW_HEIGHT - 1, 0xFF274139);
        String state = TraceHud.state(task.state());
        if (task.current()) state = "当前 · " + state;
        TraceHud.line(graphics, client.font, state, left + 7, y + 4, 65, task.current() ? TraceHud.ACCENT : TraceHud.MUTED);
        int instructionX = left + (task.current() ? 72 : 41);
        drawText(graphics, task.instruction(), instructionX, y + 4, right - instructionX - (task.current() ? 46 : 66),
                TraceHud.TEXT, mouseX, mouseY);
    }

    private void drawText(GuiGraphicsExtractor graphics, String text, int x, int y, int width, int color, int mouseX, int mouseY) {
        TraceHud.line(graphics, client.font, text, x, y, width, color);
        if (mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + EVENT_HEIGHT && client.font.width(text) > width) {
            var tooltip = client.font.split(Component.literal(text), Math.min(250, graphics.guiWidth() - 16));
            graphics.setTooltipForNextFrame(client.font, tooltip, mouseX, mouseY);
        }
    }

    private void hideButtons() {
        previous.visible = next.visible = pin.visible = expand.visible = false;
        for (var row : rows) row.layout(null, 0, 0);
    }

    private static Button button(String label, String tooltip, int width, Runnable onPress) {
        var button = Button.builder(Component.literal(label), ignored -> onPress.run())
                .bounds(0, 0, width, BUTTON_HEIGHT).tooltip(Tooltip.create(Component.literal(tooltip))).build();
        button.visible = false;
        return button;
    }

    private static void place(Button button, int x, int y, boolean visible, boolean active) {
        button.setX(x);
        button.setY(y);
        button.visible = visible;
        button.active = active;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput narration) {}

    private final class TaskRow {
        private SessionFeed.Task task;
        private final Button reply = button("+", "补充这条任务", 17, this::reply);
        private final Button promote = button("↑", "提高优先级", 17, () -> send("promote"));
        private final Button remove = button("×", "删除任务；当前动作结算后停止", 17, () -> send("remove"));

        private void layout(SessionFeed.Task task, int right, int y) {
            this.task = task;
            boolean queued = task != null && !task.current();
            place(reply, right - (queued ? 60 : 41), y + 1, task != null,
                    task != null && !task.state().equals("cancelling"));
            place(promote, right - 41, y + 1, queued, queued);
            place(remove, right - 22, y + 1, task != null, task != null && !task.state().equals("cancelling"));
        }

        private void reply() {
            if (task == null) return;
            for (var child : screen.children()) {
                if (child instanceof EditBox input) {
                    String draft = input.getValue();
                    String prefix = "/aicraft tasks reply ";
                    if (draft.startsWith(prefix)) {
                        int split = draft.indexOf(' ', prefix.length());
                        draft = split < 0 ? "" : draft.substring(split + 1);
                    }
                    input.setValue(prefix + task.id() + " " + draft);
                    input.moveCursorToEnd(false);
                    screen.setFocused(input);
                    break;
                }
            }
        }

        private void send(String action) {
            var connection = client.getConnection();
            if (task != null && connection != null) connection.sendCommand("aicraft tasks " + action + " " + task.id());
        }
    }
}
