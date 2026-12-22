package dev.aicraft.v1.client;

import dev.aicraft.v1.*;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import java.util.*;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import static dev.aicraft.v1.client.UiOptions.*;

/** One formatter for both the standalone HUD and MiniHUD's final draw call. */
public final class TraceHud {
    private static SessionFeed.Snapshot feed;
    private static final Pattern PERIOD=Pattern.compile("(?:。+|(?<!\\.)\\.)$");
    private static final Map<String,String> ACTIONS=Map.ofEntries(
            Map.entry("world.descend","安全下降"),Map.entry("world.excavate","挖掘方块"),Map.entry("world.interact","交互方块"),Map.entry("world.act","操作方块"),
            Map.entry("world.use_item","使用物品"),Map.entry("world.fish","钓鱼"),
            Map.entry("world.traverse","穿越地形"),Map.entry("build.place_on","放置方块"),
            Map.entry("inventory.inspect","检查背包"),Map.entry("pack.organize","整理背包"),
            Map.entry("pack.service","补给"),Map.entry("combat.engage","战斗"),
            Map.entry("combat.attack","攻击"),Map.entry("combat.shoot","远程攻击"),
            Map.entry("body.wait","等待"),Map.entry("body.status","检查状态"),
            Map.entry("skills.run","执行技能"),Map.entry("recovery.descend","寻找安全落脚点"));
    static void draw(GuiGraphicsExtractor g,net.minecraft.client.DeltaTracker delta){
        if(MiniLink.drawing())return;
        float scale=(float)SCALE.getDoubleValue();
        var text=lines(scale,0);
        if(text.isEmpty())return;
        var font=Minecraft.getInstance().font;
        int w=(int)(g.guiWidth()/scale),h=(int)(g.guiHeight()/scale);
        int dx=Math.round(X.getIntegerValue()/scale),dy=Math.round(Y.getIntegerValue()/scale);
        int anchor=ALIGN.alignment().ordinal(),step=font.lineHeight+1;
        int y=switch(anchor/3){
            case 0 -> dy;
            case 1 -> (h-step*text.size())/2+dy;
            default -> h-dy-step*text.size();
        };
        g.pose().pushMatrix();
        try{
            g.pose().scale(scale,scale);
            for(var line:text){
                int length=font.width(line);
                int x=switch(anchor%3){
                    case 0 -> dx;
                    case 1 -> (w-length)/2+dx;
                    default -> w-dx-length;
                };
                if(BACK.getBooleanValue())g.fill(x-1,y-1,x+length+1,y+step-1,BG.getIntegerValue());
                g.text(font,line,x,y,TEXT.getIntegerValue(),SHADOW.getBooleanValue());
                y+=step;
            }
        }finally{g.pose().popMatrix();}
    }

    static List<String> lines(double scale,int preceding){
        var mc=Minecraft.getInstance();
        if(!HUD.getBooleanValue()||mc.player==null||mc.gui.screen()!=null||mc.gui.hud.isHidden()
                ||!mc.hasSingleplayerServer()||mc.getSingleplayerServer().isPublished()||scale<=0)return List.of();
        if(feed==null||feed.revision()!=SessionFeed.revision())feed=SessionFeed.snapshot();
        var tasks=feed.tasks();
        var current=!tasks.isEmpty()&&tasks.getFirst().current()?tasks.getFirst():null;
        var actor=GuideFeed.actor();
        var info=SessionFeed.detail();
        var look=RobotLook.active();
        var window=mc.getWindow();
        int width=(int)(window.getGuiScaledWidth()/scale*WIDTH.getIntegerValue()/100);
        width=Math.min(width,(int)((window.getGuiScaledWidth()-MiniLink.value(X).getIntegerValue()-4)/scale));
        int available=window.getGuiScaledHeight()-MiniLink.value(Y).getIntegerValue()-4;
        int rows=Math.min(LIMIT.getIntegerValue(),(int)(available/scale/(mc.font.lineHeight+1))-preceding);
        if(rows<1||width<12)return List.of();
        var layout=new Layout(mc.font,width,rows);
        var enabled=new ArrayList<String>();
        fields.forEach((id,option)->{if(option.getBooleanValue())enabled.add(id);});
        enabled.sort(Comparator.comparingInt(id->order.get(id).getIntegerValue()));
        for(String id:enabled){
            if(layout.full())break;
            switch(id){
                case "status"->{
                    if(current==null&&tasks.isEmpty()&&(!IDLE.getBooleanValue()||actor==null))continue;
                    String name=look==null||look.name().isBlank()?"伙伴":look.name();
                    int count=tasks.size()-(current==null?0:1);
                    layout.add(name,current==null?(count>0?"待调度":"空闲"):state(current.state())+(count>0?" · 排队 "+count:""));
                }
                case "action"->{
                    String raw=SessionFeed.progress();
                    if(current!=null&&info!=null&&!raw.equals(info.stage())){
                        String tool=info.tool();
                        if(ACTIONS.containsKey(tool)&&raw.startsWith(tool))raw=ACTIONS.get(tool)+raw.substring(tool.length());
                        layout.add("行动",raw);
                    }
                }
                case "plan"->{
                    String note=SessionFeed.plan();
                    if(note.isBlank()&&info!=null&&!fields.get("stage").getBooleanValue())note=info.stage();
                    layout.add("计划",note);
                }
                case "goal"->{if(current!=null)layout.add("目标",current.instruction());}
                case "stage"->{if(info!=null)layout.add("阶段",info.stage());}
                case "tool"->{if(info!=null)layout.add("工具",info.tool());}
                case "health"->{if(actor!=null)layout.add("",actor.vitals());}
                case "position"->{if(actor!=null)layout.add("坐标",actor.position().toShortString()+" · "+actor.dimension());}
                case "distance"->{
                    if(actor!=null&&mc.level!=null&&mc.level.dimension().identifier().toString().equals(actor.dimension()))
                        layout.add("距离",String.format(Locale.ROOT,"%.1f m",actor.feet().distanceTo(mc.player.position())));
                }
                case "queue"->tasks.stream().filter(t->!t.current()).limit(QUEUE.getIntegerValue())
                        .forEach(t->layout.add(state(t.state()),t.instruction()));
                case "project"->{
                    var p=ProjectOverlay.frame();
                    if(p!=null)layout.add(p.title(),p.counter()+(p.rate()>0?" · "+p.rate()+" 格/s":"")+"  "+p.line());
                }
                case "machines"->{
                    for(var m:feed.machines())layout.add(m.name(),m.fault()?"故障":switch(m.state()){
                        case "starting"->"开机中";case "stopping"->"停机中";
                        case "observed_running","running"->m.verified()?"正常":"运行待核验";default->"待核验";});
                }
                case "pins"->{
                    for(var pin:feed.checkpoints())layout.add(pin.id(),switch(pin.state()){
                        case "active"->"触发";case "inactive"->"未触发";default->"待观测";});
                }
                case "event"->{if(!feed.events().isEmpty())layout.add("动态",feed.events().getLast().text());}
                case "usage"->{if(info!=null&&info.requests()>0)layout.add("请求",info.requests()+" · 输入 "+info.input()+" · 输出 "+info.output());}
                case "cache"->{if(info!=null&&info.measured()>0)layout.add("缓存命中",String.format(Locale.ROOT,"%.1f%%",100d*info.hits()/info.measured()));}
            }
        }
        return layout.out;
    }

    /** Use the same text rows for both renderers. Align the prefix to whole space widths. */
    private static final class Layout {
        final Font font;
        final int width,limit;
        final List<String> out=new ArrayList<>();
        Layout(Font font,int width,int limit){this.font=font;this.width=width;this.limit=limit;}
        boolean full(){return out.size()>=limit;}
        void add(String label,String raw){
            if(full()||raw==null||raw.isBlank())return;
            String rest=PERIOD.matcher(raw.strip()).replaceFirst("").replace('\n',' ').replace('\r',' ');
            String prefix=label.isEmpty()?"":label+": ";
            if(font.width(prefix)>width/2)prefix=font.plainSubstrByWidth(label,Math.max(0,width/2-font.width("…: ")))+"…: ";
            int space=Math.max(1,font.width(" "));
            String indent=" ".repeat(Math.round((float)font.width(prefix)/space));
            int count=Math.min(WRAP.getIntegerValue(),limit-out.size());
            for(int i=0;i<count&&!rest.isBlank();i++){
                String lead=i==0?prefix:indent;
                int room=width-font.width(lead);
                if(font.width(rest)<=room){out.add(lead+rest);break;}
                if(i==count-1){
                    out.add(lead+font.plainSubstrByWidth(rest,Math.max(0,room-font.width("…"))).stripTrailing()+"…");
                    break;
                }
                int cut=font.plainSubstrByWidth(rest,room).length();
                if(cut<=0)break;
                if(cut<rest.length()&&cut>1&&"，。、；：！？）》】,.:;!?".indexOf(rest.charAt(cut))>=0)
                    cut=rest.offsetByCodePoints(cut,-1);
                else if(cut<rest.length()&&asciiWord(rest.charAt(cut))){
                    int start=cut;
                    while(start>0&&asciiWord(rest.charAt(start-1)))start--;
                    if(start>0)cut=start;
                }
                out.add(lead+rest.substring(0,cut).stripTrailing());
                rest=rest.substring(cut).stripLeading();
            }
        }
        private static boolean asciiWord(char c){return c<128&&(Character.isLetterOrDigit(c)||c=='_'||c=='.');}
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

}
