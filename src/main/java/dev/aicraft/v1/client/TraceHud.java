package dev.aicraft.v1.client;

import dev.aicraft.v1.SessionFeed;
import dev.aicraft.v1.DisplaySettings;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

public final class TraceHud implements HudElement {
    static final int ACCENT = 0xFF93E4CC;
    static final int TEXT = 0xFFF1F1F1;
    static final int MUTED = 0xFFB4BEC9;

    private SessionFeed.Snapshot feed;

    static void toggle() { dev.aicraft.v1.DisplaySettings.toggle("hud"); }
    static boolean visible() { return dev.aicraft.v1.DisplaySettings.enabled("hud"); }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        var client = Minecraft.getInstance();
        if(!visible()||client.player==null||client.gui.screen()!=null||!client.hasSingleplayerServer())return;
        var project=dev.aicraft.v1.DisplaySettings.enabled("project")?dev.aicraft.v1.ProjectOverlay.frame():null;
        if(feed==null||feed.revision()!=SessionFeed.revision())feed=SessionFeed.snapshot();
        boolean activity=dev.aicraft.v1.DisplaySettings.enabled("activity")&&feed.available();
        var tasks=activity?feed.tasks():java.util.List.<SessionFeed.Task>of();
        var current=!tasks.isEmpty()&&tasks.getFirst().current()?tasks.getFirst():null;
        var status=activity&&DisplaySettings.enabled("machines")?statusLines(feed):java.util.List.<StatusLine>of();
        var latest=activity&&!feed.events().isEmpty()?feed.events().getLast():null;
        if(project==null&&tasks.isEmpty()&&status.isEmpty()&&latest==null)return;
        float scale=Math.clamp(DisplaySettings.number("scale",100),75,125)/100f;
        int width=(int)(graphics.guiWidth()/scale);
        int w=Math.clamp(width/3,158,235),x=DisplaySettings.enabled("right")?width-w-7:7,y=7;
        var waiting=tasks.stream().filter(t->t.state().equals("waiting_input")).toList();
        var q=tasks.stream().filter(t->!t.current()&&!t.state().equals("waiting_input")&&!t.state().equals("paused")).toList();
        int rows=DisplaySettings.enabled("expanded")?Math.min(q.size(),Math.clamp(DisplaySettings.number("rows",3),1,6)):0;
        String progress=current!=null&&DisplaySettings.enabled("operation")?SessionFeed.progress():"";
        graphics.pose().pushMatrix();graphics.pose().scale(scale,scale);
        int h=17+(project==null?0:project.total()>0?31:22)+(current==null?0:11)+status.size()*11;
        boolean event=latest!=null&&project==null&&status.isEmpty();
        if(event)h+=11;
        h+=(progress.isBlank()?0:11)+(waiting.isEmpty()?0:11);
        rows=Math.min(rows,Math.max(0,((int)(graphics.guiHeight()/scale)-h-15)/11));
        h+=rows*11;
        int accent=project!=null&&project.warning()?0xffffc779:ACCENT;
        graphics.fill(x,y,x+w,y+h,DisplaySettings.enabled("opaque")?0xe30d1c24:0x970d1c24);
        graphics.fill(x,y,x+w,y+14,0xee19323c);
        graphics.fill(x,y,x+2,y+h,accent);
        var look=dev.aicraft.v1.RobotLook.active();
        line(graphics,client.font,look==null||look.name().isBlank()?"AICraft":look.name(),x+7,y+3,43,accent);
        String task=(current==null?"":state(current.state()))+(q.isEmpty()?"":" · 排队 "+q.size());
        if(task.isEmpty())task=project==null?"动态":"工程";
        line(graphics,client.font,task,x+Math.max(50,w-6-client.font.width(task)),y+3,w-55,MUTED);
        y+=16;
        if(current!=null){line(graphics,client.font,"▶ "+current.instruction(),x+7,y,w-13,TEXT);y+=11;}
        if(!progress.isBlank()){line(graphics,client.font,progress,x+7,y,w-13,ACCENT);y+=11;}
        for(int i=0;i<rows;i++){
            var t=q.get(i);
            line(graphics,client.font,(i==0?"下一项  ":String.format("%02d  ",i+1))+t.instruction(),x+7,y,w-13,t.state().equals("urgent")?ACCENT:MUTED);y+=11;
        }
        if(!waiting.isEmpty()){line(graphics,client.font,"待回复 "+waiting.size()+"  "+waiting.getFirst().instruction(),x+7,y,w-13,0xffffca79);y+=11;}
        if(project!=null){
            String count=project.counter()+(project.rate()>0?"  "+project.rate()+" 格/s":"");
            int n=Math.min(w/2,client.font.width(count));
            line(graphics,client.font,project.title(),x+7,y,w-16-n,accent);
            line(graphics,client.font,count,x+w-6-n,y,n,TEXT);y+=11;
            line(graphics,client.font,project.line(),x+7,y,w-13,TEXT);y+=11;
            if(project.total()>0){
                int size=(int)Math.clamp((long)(w-13)*project.done()/project.total(),0,w-13);
                graphics.fill(x+7,y+1,x+w-6,y+4,0xff37535f);
                if(size>0)graphics.fill(x+7,y+1,x+7+size,y+4,accent);
                y+=9;
            }
        }

        if(event)line(graphics,client.font,latest.text(),x+7,y,w-13,color(latest));
        for(var row:status){line(graphics,client.font,row.text(),x+7,y,w-13,row.color());y+=11;}
        graphics.pose().popMatrix();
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
