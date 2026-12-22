package dev.aicraft.v1.client;

import com.google.gson.JsonObject;
import dev.aicraft.v1.*;
import java.util.*;

/** Client preferences only. Keep world settings and credentials in their own editors. */
final class UiOptions {
    private static JsonObject root=new JsonObject(),saved;
    static final int GENERAL=0, LINES=3, RENDER=4, COLORS=5, KEYS=6, ADVANCED=7;
    static final String[] TABS={"通用","伙伴","模型","信息行","渲染器","颜色","热键","高级"};
    private static final Map<Integer,List<UiOption>> pages=new LinkedHashMap<>();
    static final List<UiOption> keys=new ArrayList<>();
    static final Map<String,UiOption> fields=new LinkedHashMap<>(),order=new LinkedHashMap<>();

    private static UiOption add(int page,UiOption option,String label,String hint){
        option.label=label;
        option.hint=hint;
        pages.computeIfAbsent(page,k->new ArrayList<>()).add(option);
        if(option.bindable)keys.add(option);
        return option;
    }
    private static UiOption toggle(int page,String id,String label,boolean initial,String hint){
        return add(page,UiOption.toggle(id,initial),label,hint);
    }
    private static UiOption number(int page,String id,String label,int initial,int min,int max,String hint){
        return add(page,UiOption.number(id,initial,min,max),label,hint);
    }
    static final UiOption HUD=toggle(GENERAL,"hud","信息显示",true,"仅影响 AICraft 的信息行");
    static final UiOption LINK=add(GENERAL,UiOption.flag("joinMiniHud",true),"合并到 MiniHUD",
            "使用 MiniHUD 的位置、字号、背景和对齐方式。关掉后恢复独立样式");
    static final UiOption WIDTH=number(GENERAL,"width","宽度百分比",28,10,100,"占游戏窗口的宽度，按字体实际宽度折行");
    static final UiOption LIMIT=number(GENERAL,"limit","信息行上限",4,1,36,"仅限制 AICraft，按展开后的行数计算");
    static final UiOption WRAP=number(GENERAL,"wrap","单项最多行数",2,1,8,"续行与正文对齐。设为 1 时直接省略");
    static final UiOption IDLE=add(GENERAL,UiOption.flag("idle",false),"空闲显示伙伴","任务结束后保留伙伴状态");
    static final UiOption ALIGN=add(GENERAL,UiOption.alignment("alignment"),"对齐位置","独立显示时使用");
    static final UiOption X=number(GENERAL,"offsetX","水平偏移",2,0,4096,"与锚点的水平距离");
    static final UiOption Y=number(GENERAL,"offsetY","垂直偏移",2,0,4096,"与锚点的垂直距离");
    static final UiOption SCALE=add(GENERAL,UiOption.decimal("scale",1,.5,3),"字体缩放","独立显示时使用");
    static final UiOption BACK=add(GENERAL,UiOption.flag("background",true),"文字背景","每行按实际文字宽度绘制");
    static final UiOption SHADOW=add(GENERAL,UiOption.flag("shadow",false),"文字阴影","独立显示时使用");
    static final UiOption WORLD=toggle(RENDER,"world","世界渲染总开关",true,"只读显示伙伴实际的导航数据，独立于信息显示");
    static final UiOption PATH=toggle(RENDER,"path","剩余路径",true,"红线从伙伴脚下沿当前路径延伸");
    static final UiOption TARGET=toggle(RENDER,"target","目标方块",true,"当前交互目标的线框，不推测未确定的方块");
    static final UiOption END=toggle(RENDER,"end","路径末端",false,"本段路径最后一个站位");
    static final UiOption NODES=toggle(RENDER,"nodes","路径节点",false,"在各节点上方绘制短刻度");
    static final UiOption OBSTACLE=toggle(RENDER,"obstacle","路径受阻位置",false,"仅显示执行器报告的失败位置");
    static final UiOption ACTOR=toggle(RENDER,"actor","伙伴模型轮廓",true,"跟随模型逐帧插值，使用原版发光描边，可穿过遮挡");
    static final UiOption ENTITY=toggle(RENDER,"entity","交互实体轮廓",false,"为当前寻路的目标实体添加可穿过遮挡的模型描边");
    static final UiOption XRAY=add(RENDER,UiOption.flag("xray",true),"线框透视","路径和方块线框可穿过遮挡，实体轮廓单独控制");
    static final UiOption STROKE=number(RENDER,"stroke","线宽",3,1,8,"路径与线框的绘制宽度");
    static final UiOption RANGE=number(RENDER,"range","显示距离",96,8,256,"以玩家为中心，单位为格");
    static final UiOption TEXT=add(COLORS,UiOption.color("text","#FFE0E0E0"),"文字","独立显示文字颜色");
    static final UiOption BG=add(COLORS,UiOption.color("back","#70000000"),"文字背景","包含透明度");
    static final UiOption RED=add(COLORS,UiOption.color("route","#E8FF3838"),"路径颜色","包含透明度");
    static final UiOption BOX=add(COLORS,UiOption.color("box","#E8FF3838"),"目标颜色","目标、轮廓和调试标记，原版模型描边只使用 RGB");
    static final UiOption TASKS=add(KEYS,UiOption.key("tasks"),"任务队列","打开当前存档的任务页");
    static final UiOption PACK=add(KEYS,UiOption.key("pack"),"伙伴背包","查看伙伴背包");
    static final UiOption NEW=add(KEYS,UiOption.key("compose"),"快速下达任务","打开新任务编辑器");
    static final UiOption PAUSE=add(KEYS,UiOption.key("pause"),"暂停或恢复任务","仅作用于当前活动或已暂停的任务");
    static final UiOption QUEUE=number(ADVANCED,"rows","排队显示数量",2,1,6,"需要开启排队任务信息行");
    static {
        field("status","伙伴状态",true);
        field("action","当前行动",true);
        field("plan","当前计划",true);
        field("goal","原始目标",false);
        field("stage","项目阶段",false);
        field("tool","工具名称",false);
        field("health","生命与饥饿",false);
        field("position","伙伴坐标",false);
        field("distance","伙伴距离",false);
        field("queue","排队任务",false);
        field("project","工程进度",false);
        field("machines","机器状态",false);
        field("pins","固定检查点",false);
        field("event","最近动态",false);
        field("usage","模型请求与用量",false);
        field("cache","缓存命中率",false);
    }
    private static void field(String id,String name,boolean show){
        fields.put(id,toggle(LINES,id,name,show,"有数据时显示，顺序可在高级页调整"));
        order.put(id,number(ADVANCED,id+"Order","顺序 · "+name,order.size()*10,0,999,"数字越小越靠前，相同数字沿用默认顺序"));
    }
    static List<UiOption> page(int page){return pages.getOrDefault(page,List.of());}

    static void load(){
        try{
            root=DisplaySettings.read(false);
            saved=root.deepCopy();
            if(root.size()==0){
                var old=DisplaySettings.read(true);
                HUD.read(old.get("hud"));
                if(old.has("scale"))SCALE.parse(Double.toString(old.get("scale").getAsDouble()/100));
                if(old.has("right")&&old.get("right").getAsBoolean())ALIGN.parse("top_right");
                QUEUE.read(old.get("rows"));
                Map.of("machines","machines","project","project","expanded","queue","operation","action")
                        .forEach((id,dest)->fields.get(dest).read(old.get(id)));
                return;
            }
            var options=root.getAsJsonObject("options");
            if(options==null)return;
            for(var list:pages.values())for(var option:list){
                try{option.read(options.get(option.id));}
                catch(RuntimeException invalid){AICraftClient.LOG.warn("无效界面选项 {}",option.id);}
            }
        }catch(RuntimeException bad){AICraftClient.LOG.warn("无法读取界面设置",bad);}
    }
    static void save(){
        try{
            var options=root.has("options")&&root.get("options").isJsonObject()?root.getAsJsonObject("options"):new JsonObject();
            for(var list:pages.values())for(var option:list)options.add(option.id,option.write(options.get(option.id)));
            root.add("options",options);
            if(!root.equals(saved)){
                DisplaySettings.save(root);
                saved=root.deepCopy();
            }
        }catch(RuntimeException bad){AICraftClient.LOG.warn("无法保存界面设置",bad);}
    }
}
