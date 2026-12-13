package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.function.*;
import net.fabricmc.api.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;

/** Owner's settings console. Edits stay client-side until submitted. Never transmit the model credential. */
@Environment(EnvType.CLIENT)
public final class ControlScreen extends Screen {
    private static final String[] SECTIONS={"home","tasks","model","skills","machines","inventory","checks","projects","routes","body","tools","display"};
    private static final String[] LABELS={"总览","任务","模型","本地技能","机器","库存","检查点","工程","路线地标","机器人","工具","显示"};
    private static final Item[] ICONS={Items.COMPASS,Items.WRITABLE_BOOK,Items.AMETHYST_SHARD,Items.KNOWLEDGE_BOOK,
            Items.PISTON,Items.BARREL,Items.COMPARATOR,Items.SCAFFOLDING,Items.MAP,Items.CHEST,Items.IRON_PICKAXE,Items.SPYGLASS};
    private static final int MINT=0xff83e3cb,INK=0xffeff6fa,SUB=0xffa3b9c7,EDGE=0xff314953,
            DARK=0xff102029,GOLD=0xffffcb7b,RED=0xffffa992;
    private static final Gson PRETTY=new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private record Line(int height, IntConsumer draw){}
    private record Text(int x,int y,String value,int color,int width){}
    private final List<Line> lines=new ArrayList<>();
    private final List<Text> labels=new ArrayList<>();
    private final Map<String,String> edits=new HashMap<>();
    private final Map<String,Integer> pages=new HashMap<>();
    private JsonObject data;
    private String section="home",page="",id="",titleText="",notice="",confirm="",search="",secret="";
    private String report="",returnPage="";
    private int x,y,w,h,side,cx,cw,space,pagesCount,at,revision,watch;
    private boolean busy,dirty;
    private Model.Config model;
    private Runnable accept;
    private Screen parent;
    private int stepIndex;
    private boolean editingStep;
    private String previousSearch="";
    private String acceptLabel;
    private ControlScreen(){super(Component.literal("AICraft · 管理中心"));}
    public static void open(){open("home");}
    static void open(String tab){open(tab,null);}
    static void open(String tab,Screen parent){
        var mc=Minecraft.getInstance();
        mc.execute(()->{
            if(!mc.hasSingleplayerServer()||mc.player==null||mc.getSingleplayerServer().isPublished())return;
            var ui=new ControlScreen();ui.section=tab;ui.parent=parent;
            mc.gui.setScreen(ui);ui.load();
        });
    }
    private String key(){return section+"/"+page+"/"+id;}
    private void load(){send("read",new JsonObject(),null);}
    private void send(String action,JsonObject args,Runnable after){
        if(busy)return;
        var mc=Minecraft.getInstance();var server=mc.getSingleplayerServer();
        if(server==null||mc.player==null){notice="请进入未公开的单人存档";return;}
        var uuid=mc.player.getUUID();String group=section;
        var payload=args.deepCopy();busy=true;
        server.execute(()->{
            try{
                var p=server.getPlayerList().getPlayer(uuid);
                if(p==null)throw new IllegalStateException("存档主人已离线");
                var api=AICraft.instance.localPartner(p).console();
                var result=api.act(p,action,payload);
                var snapshot=AICraft.instance.localPartner(p).console().snapshot(p,group);
                mc.execute(()->{
                    busy=false;
                    if(mc.gui.screen()!=this||!section.equals(group))return;
                    boolean preview=action.equals("stationPreview")||action.equals("describe")||action.equals("skillCheck");
                    if(!preview&&(!dirty||!action.equals("stop")))data=snapshot;
                    run(()->{
                        if(!action.equals("read")&&!preview){
                            notice=action.equals("run")?"作业已提交，回执见聊天或任务动态":"已更新";
                            if(!action.equals("stop"))dirty=false;
                        }
                        if(after!=null){String message=notice;after.run();notice=message;}
                        if(!result.isJsonNull())details(PRETTY.toJson(result));
                        rebuildWidgets();
                    });
                });
            }catch(Exception ex){mc.execute(()->{busy=false;fail(ex);});}
        });
    }
    private void fail(Exception e){
        notice="未完成 · "+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage());
        if(data!=null&&cw>0&&font.width(notice)>cw-4&&minecraft.gui.screen()==this&&!page.equals("report"))details(notice);
    }
    private void run(Runnable fn){
        try{fn.run();}catch(RuntimeException e){fail(e);}
    }
    private void ask(String what,Runnable action){
        if(confirm.equals(what)){confirm="";action.run();return;}
        confirm=what;notice="再点一次确认 · "+what;
    }
    private void leave(Runnable action){
        if(busy)return;
        if(dirty||editingStep)ask("放弃本页未保存的编辑",action);else action.run();
    }
    private void reset(){
        edits.clear();editingStep=false;secret="";model=null;dirty=false;confirm="";accept=null;
    }
    private void navigate(String group){
        leave(()->{
            if(group.equals("projects")){if(dirty||editingStep){reset();page="";id="";}ProjectScreen.open(this);return;}
            reset();section=group;page="";id="";search="";revision=0;notice="";data=null;
            rebuildWidgets();load();
        });
    }
    private void go(String target,String selected){
        reset();page=target;id=selected;notice="";revision=0;if(!target.isEmpty())pages.remove(key());rebuildWidgets();
    }
    private void closePanel(){minecraft.gui.setScreen(parent);}
    private void back(){
        if(busy)return;
        if(page.equals("report")){page=returnPage;notice="";rebuildWidgets();}
        else if(page.equals("chooseTool")){search=previousSearch;page="step";rebuildWidgets();}
        else if(page.equals("step")){
            if(editingStep)ask("放弃本步修改",this::stepList);else stepList();
        }
        else if(page.equals("stepList")){page="edit";rebuildWidgets();}
        else if((page.equals("zones")||page.equals("plans"))&&entryIndex>=0)leave(()->goEntry(-1));
        else if(section.equals("machines")&&!id.isEmpty()&&!page.equals("machine"))leave(()->go("machine",id));
        else if(!page.isEmpty())leave(()->go("",""));
        else if(parent!=null)leave(this::closePanel);
        else if(!section.equals("home"))navigate("home");
        else leave(this::closePanel);
    }
    @Override public void onClose(){back();}
    @Override public void removed(){secret="";super.removed();}
    @Override public boolean isPauseScreen(){return false;}
    @Override public void tick(){
        super.tick();
        if(++watch%40==0&&page.isEmpty()&&!busy&&!dirty&&Set.of("home","tasks","inventory").contains(section))load();
    }
    private final class Tile extends Button {
        final String label;final int style,icon;
        Tile(int a,int b,int width,int ht,String label,int style,int icon,Runnable click){
            super(a,b,width,ht,Component.literal(label),button->run(()->{if(!busy)click.run();}),DEFAULT_NARRATION);
            this.label=label;this.style=style;this.icon=icon;
            if(font.width(label)>width-(icon<0?10:29))setTooltip(Tooltip.create(Component.literal(label)));
        }
        @Override protected void extractContents(GuiGraphicsExtractor g,int mx,int my,float dt){
            int a=getX(),b=getY(),width=getWidth(),ht=getHeight();
            boolean over=isHoveredOrFocused();
            int color=style==2?RED:style==1?MINT:style==4?GOLD:INK;
            int bg=over?0xff355461:switch(style){
                case 1->0xff1d514c;case 2->0xff442c31;case 3->0xff182b35;case 4->0xff453c28;default->0xff233945;};
            g.fill(a,b,a+width,b+ht,bg);
            if(icon>=0&&style==1)g.fill(a,b,a+2,b+ht,MINT);
            if(icon<0)g.fill(a,b+ht-1,a+width,b+ht,over?MINT:EDGE);
            if(icon>=0)g.item(ICONS[icon].getDefaultInstance(),a+5,b+(ht-16)/2);
            int pad=icon>=0?25:5;
            String line=font.plainSubstrByWidth(label,width-pad-4);
            int start=icon>=0||style==3?a+pad:a+(width-font.width(line))/2;
            g.text(font,line,start,b+(ht-8)/2,color,false);
        }
    }
    private void button(int a,int b,int width,String label,int style,Runnable click){
        addRenderableWidget(new Tile(a,b,width,18,label,style,-1,click));
    }
    private record Action(String name,int style,Runnable run){}
    private Action action(String label,Runnable fn){return new Action(label,0,fn);}
    private Action primary(String label,Runnable fn){return new Action(label,1,fn);}
    private Action danger(String label,Runnable fn){return new Action(label,2,()->ask(label,fn));}
    private void row(Action... buttons){
        lines.add(new Line(21,top->{
            int unit=cw/buttons.length;
            for(int i=0;i<buttons.length;i++){
                var a=buttons[i];button(cx+i*unit,top,unit-3,a.name(),a.style(),a.run());
            }
        }));
    }
    private void link(String label,Runnable fn){row(new Action(label,3,fn));}
    private void line(String s,int color){
        lines.add(new Line(15,top->labels.add(new Text(cx+3,top+2,s,color,cw-7))));
    }
    private void hint(String text){
        for(var part:text.split("\\R")){
            String rest=part;
            while(!rest.isEmpty()){
                var slice=font.plainSubstrByWidth(rest,cw-10);
                if(slice.isEmpty())break;
                line(slice,SUB);rest=rest.substring(slice.length());
            }
        }
    }
    private void change(String k,String v){
        edits.put(k,v);
        if(page.equals("step"))editingStep=true;else dirty=true;
        confirm="";notice="";
    }
    private String val(String k){return edits.getOrDefault(k,"").strip();}
    private String value(JsonObject o,String k,String fallback){
        return o!=null&&o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():fallback;
    }
    private String str(String k){return value(data,k,"");}
    private boolean flag(String k){return data.has(k)&&data.get(k).getAsBoolean();}
    private JsonObject obj(String k){return data.getAsJsonObject(k);}
    private JsonObject args(Object... keys){
        var result=new JsonObject();
        for(int i=0;i<keys.length;i+=2)result.add((String)keys[i],AICraft.JSON.toJsonTree(keys[i+1]));
        return result;
    }
    private void field(String k,String label,String initial){
        edits.putIfAbsent(k,initial);
        lines.add(new Line(22,top->{
            int pad=Math.min(87,cw/3);
            labels.add(new Text(cx+2,top+5,label,SUB,pad-4));
            var edit=addRenderableWidget(new EditBox(font,cx+pad,top,cw-pad-4,17,Component.literal(label)));
            edit.setMaxLength(4096);edit.setValue(edits.get(k));edit.setResponder(v->change(k,v));
        }));
    }
    private void multi(String k,String title,String initial,int max){
        edits.putIfAbsent(k,initial);
        int size=Math.min(102,space-18);
        lines.add(new Line(size+17,top->{
            labels.add(new Text(cx+2,top+1,title,SUB,cw-5));
            var box=addRenderableWidget(MultiLineEditBox.builder().setX(cx).setY(top+13).setShowDecorations(false)
                    .build(font,cw-4,size,Component.literal(title)));
            box.setCharacterLimit(max);box.setValue(edits.get(k));box.setValueListener(v->change(k,v));
        }));
    }
    private void choose(String k,String name,String initial,String... options){
        edits.putIfAbsent(k,initial);
        row(action(name+"   ‹   "+val(k)+"   ›",()->{
            int index=Arrays.asList(options).indexOf(val(k));change(k,options[(index+1)%options.length]);rebuildWidgets();
        }));
    }
    private void submit(String name,Runnable fn){
        accept=fn;acceptLabel=name;
        row(primary(name,fn));
    }
    private void details(String text){
        report=text;returnPage=page;page="report";pages.remove(key());rebuildWidgets();
    }
    private void execute(String op,JsonObject a){send(op,a,()->go("",""));}
    private void tool(String name,JsonObject a){execute("run",args("id",name,"args",a));}
    private void quick(String op){send(op,args("id",id),null);}
    private void show(String op){send(op,args("id",id),null);}
    private String coords(JsonElement v){return v==null||v.isJsonNull()?"":v.toString().replaceAll("[,\\[\\]]"," ").strip();}
    private String dimension(){return str("dimension");}
    private String focus(){
        return minecraft.hitResult instanceof BlockHitResult h&&h.getType()==net.minecraft.world.phys.HitResult.Type.BLOCK
                ?h.getBlockPos().toShortString().replace(",",""):str("position");
    }
    private JsonArray pos(String key){
        String[] parts=val(key).split("[,， ]+");
        if(parts.length!=3)throw new IllegalArgumentException("请输入三个坐标 x y z");
        var a=new JsonArray();for(String n:parts)a.add(Integer.parseInt(n));return a;
    }
    private static String state(String key){
        return switch(key){
            case "active"->"进行中";case "urgent"->"紧急";case "suspended"->"挂起";
            case "complete"->"已完成";case "cancelled"->"已取消";case "starting"->"开机中";case "stopping"->"关机中";case "running"->"已开机";case "stopped"->"已停机";
            case "waiting_input"->"等待补充";case "queued"->"排队中";case "paused"->"已暂停";
            case "idle"->"空闲";case "unknown"->"未知";case "inactive"->"未触发";default->key;
        };
    }
    private void searchBar(){
        lines.add(new Line(22,top->{
            var filter=addRenderableWidget(new EditBox(font,cx,top,cw-63,17,Component.literal("搜索")));
            filter.setHint(Component.literal("名称或 ID"));filter.setMaxLength(128);filter.setValue(search);
            filter.setResponder(v->search=v.strip());
            button(cx+cw-59,top,55,"筛选",0,()->{pages.remove(key());rebuildWidgets();});
        }));
    }
    private boolean match(String text){return text.toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT));}
    private void frame(){
        lines.clear();labels.clear();accept=null;
        titleText=LABELS[Arrays.asList(SECTIONS).indexOf(section)];
        if(data==null){line(notice.isEmpty()?"正在读取本地存档…":"存档不可用，请刷新",MINT);return;}
        if(page.equals("report")){
            titleText+="  /  详情";
            hint(report);return;
        }
        switch(section){
            case "home"->home();
            case "tasks"->tasks();
            case "machines"->machines();
            case "inventory"->inventory();
            case "checks"->checks();
            case "model"->model();
            case "skills"->skills();
            case "body"->body();
            case "routes"->routes();
            case "display"->display();
            case "tools"->tools();
        }
    }
    @Override protected void init(){
        w=Math.min(width-14,590);h=Math.min(height-10,388);x=(width-w)/2;y=(height-h)/2;
        side=Math.clamp(w/5,77,108);cx=x+side+10;cw=w-side-15;space=h-85;
        for(int i=0;i<SECTIONS.length;i++){
            int n=i,step=Math.min(26,(h-29)/SECTIONS.length);
            addRenderableWidget(new Tile(x+4,y+25+i*step,side-7,step-1,LABELS[i],section.equals(SECTIONS[i])?1:3,i,()->navigate(SECTIONS[n])));
        }
        try{frame();}catch(RuntimeException e){notice=String.valueOf(e.getMessage());line("读取页面失败，请刷新或返回列表",RED);}
        int used=0,index=0;
        for(var entry:lines){if(used+entry.height()>space){index++;used=0;}used+=entry.height();}
        pagesCount=index+1;at=Math.clamp(pages.getOrDefault(key(),0),0,index);
        int offset=0;index=0;
        for(var entry:lines){
            if(offset+entry.height()>space){index++;offset=0;}
            if(index==at)entry.draw().accept(y+30+offset);
            offset+=entry.height();
        }
        button(cx+cw-45,y+5,41,"刷新",0,()->leave(()->{
            if(Set.of("step","stepList","chooseTool").contains(page))page="edit";
            if(page.equals("report")){page="";id="";}
            reset();notice="";load();
        }));
        button(cx+cw-90,y+5,41,page.isEmpty()?"关闭":"返回",0,()->{
            if(page.isEmpty())leave(this::closePanel);else back();
        });
        int lower=y+h-24;
        button(cx,lower,33,"‹",0,()->flip(-1));
        button(cx+87,lower,33,"›",0,()->flip(1));
        if(accept!=null)button(cx+125,lower,cw-129,acceptLabel,1,accept);
        else if(page.isEmpty())button(cx+125,lower,cw-129,"暂停作业",2,()->quick("stop"));
        else button(cx+125,lower,cw-129,"返回",0,this::back);
    }
    private void flip(int amount){
        pages.put(key(),Math.clamp(at+amount,0,pagesCount-1));rebuildWidgets();
    }
    @Override public boolean mouseScrolled(double mx,double my,double horizontal,double vertical){
        if(super.mouseScrolled(mx,my,horizontal,vertical))return true;
        if(vertical==0)return false;flip(vertical<0?1:-1);return true;
    }
    @Override public void extractBackground(GuiGraphicsExtractor g,int mouseX,int mouseY,float dt){
        g.fill(0,0,width,height,0x9f070e15);
        g.fill(x+3,y+3,x+w+3,y+h+3,0x87000000);
        g.fill(x,y,x+w,y+h,EDGE);g.fill(x+1,y+1,x+w-1,y+h-1,DARK);
        g.fill(x+1,y+1,x+side,y+h-1,0xff162933);
        g.fill(cx,y+25,x+w-8,y+26,EDGE);g.fill(cx,y+h-49,x+w-8,y+h-48,EDGE);
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float dt){
        super.extractRenderState(g,mx,my,dt);
        g.text(font,"AICRAFT",x+9,y+9,MINT,false);
        g.text(font,font.plainSubstrByWidth(titleText,cw-96),cx,y+10,INK,false);
        for(var t:labels)g.text(font,font.plainSubstrByWidth(t.value(),t.width()),t.x(),t.y(),t.color(),false);
        String msg=busy?"正在同步…":!notice.isEmpty()?notice:(dirty||editingStep)?"有未保存的更改":"单人存档  ·  "+dimensionSafe();
        g.text(font,font.plainSubstrByWidth(msg,cw-4),cx,y+h-41,notice.isEmpty()?SUB:GOLD,false);
        g.centeredText(font,Component.literal((at+1)+" / "+pagesCount),cx+60,y+h-19,SUB);
    }
    private String dimensionSafe(){return data==null?"读取中":dimension();}

    private void home(){
        titleText="管理中心  /  总览";
        var tasks=data.getAsJsonArray("tasks");
        line((flag("online")?"● 在线":"○ 离线")+"   ·   "+state(str("state"))+"   /   "+tasks.size()+" 项任务",MINT);
        if(!tasks.isEmpty())link(value(tasks.get(0).getAsJsonObject(),"instruction",""),()->navigate("tasks"));
        row(primary("任务队列",()->navigate("tasks")),action(flag("online")?"机器人":"召唤机器人",()->{
            if(flag("online"))navigate("body");else quick("spawn");
        }),action("工程打印",()->navigate("projects")));
        line("工程   "+(str("project").isBlank()?"暂无":str("project")+"  ·  "+str("projectState")),INK);
        link("模型   "+Model.label(),()->navigate("model"));
        row(action("技能 "+str("skillCount"),()->navigate("skills")),action("机器 "+obj("machineNames").size(),()->navigate("machines")),
            action("检查点 "+obj("checks").size(),()->navigate("checks")));
        row(action("工程偏好与仓储",()->ProjectScreen.preferences(this)));
        line("最近动态",MINT);
        var log=SessionFeed.snapshot().events();
        if(log.isEmpty())hint("选择任务页下达指令，或从工程页导入原理图。");
        for(int j=log.size()-1;j>=Math.max(0,log.size()-8);j--){
            String text=log.get(j).text();link(text,()->details(text));
        }
    }
    private void tasks(){
        if(page.equals("compose")){
            titleText+="  /  新任务";
            multi("text","交给机器人执行的目标","",4000);
            row(primary("加入队列",()->execute("queue",args("text",val("text")))),
                action("紧急插队",()->execute("urgent",args("text",val("text")))),
                danger("替换当前",()->execute("new",args("text",val("text")))));
            line("常用口令 · 点选填入，编辑后提交",MINT);
            for(String command:List.of("过来","跟着我","去我指的地方","原地等10秒","捡起附近的掉落物","给我16个火把",
                    "丢弃20个圆石","清理附近12格内的僵尸","查一下全物品的圆石库存和出口数量","从我指的箱子取一组圆石，然后回来交给我"))
                link(command,()->{change("text",command);rebuildWidgets();});
            hint("持续跟随可用聊天口令 @别跟了 或暂停按钮结束。复杂指令需要模型。");
            return;
        }
        if(page.equals("transfer")){
            hint(str("transfer"));
            field("amount","数量","");
            row(primary("更新数量",()->execute("amount",args("amount",Integer.parseInt(val("amount"))))));
            field("xyz","终点坐标",focus());field("dim","目标维度",dimension());
            row(primary("修改搬运终点",()->execute("destination",args("pos",pos("xyz"),"dimension",val("dim")))));
            return;
        }
        if(page.isEmpty()){
            line("当前  ·  "+state(str("state"))+"   "+str("work"),MINT);
            row(primary("新任务",()->go("compose","")),action("继续",()->quick("resume")),action("调整搬运",()->go("transfer","")));
        }
        for(var element:data.getAsJsonArray("tasks")){
            var t=element.getAsJsonObject();String k=value(t,"id",""),text=value(t,"instruction","");
            boolean current=k.equals(str("current"));
            String status=(current?"▶ ":"")+state(value(t,"state",""));
            if(page.isEmpty())link(status+"   "+text,()->go("task",k));
            else if(k.equals(id)){
                line(status+"  ·  "+id,MINT);hint(text);
                if(obj("questions").has(k)){line("机器人正在等你回复",GOLD);hint(value(obj("questions"),k,""));}
                row(primary("继续执行",()->execute("resume",args("id",id))),
                        current?action("暂停",()->execute("stop",args())):action("提升优先级",()->execute("promote",args("id",id))),
                        danger("移除",()->execute("removeTask",args("id",id))));
                multi("text","补充信息或回复机器人","",4000);
                row(primary("发送回复",()->execute("reply",args("id",id,"text",val("text")))));
            }
        }
        if(data.getAsJsonArray("tasks").isEmpty())hint("队列为空");
    }
    private void model(){
        if(model==null)model=Model.currentConfig();
        line("当前使用   "+Model.label(),MINT);
        row(action("服务商   ‹   "+(model.go()?"OpenCode Go":"DeepSeek")+"   ›",()->leave(()->{
            var next=Model.profile(!model.go());reset();model=next;dirty=true;notice="保存后切换服务商";rebuildWidgets();
        })));
        field("model","模型 ID",model.model());
        choose("thinking","思考模式",model.thinking(),"off","auto","on");
        choose("effort","推理强度",model.effort(),"low","high","max");
        choose("json","JSON 模式",String.valueOf(model.jsonMode()),"true","false");
        line(!Model.environmentKey(model).isBlank()?"使用环境变量，优先于密钥文件":
                java.nio.file.Files.isRegularFile(Model.keyFile(model))?"本地密钥已配置":"尚未配置密钥",GOLD);
        lines.add(new Line(22,top->{
            var input=addRenderableWidget(new EditBox(font,cx,top,cw-5,17,Component.literal("新密钥")){
                @Override protected net.minecraft.network.chat.MutableComponent createNarrationMessage(){return Component.literal("模型 API 密钥");}
            });
            input.setEditable(Model.environmentKey(model).isBlank());
            input.setMaxLength(256);input.setHint(Component.literal("更新 API 密钥，留空保留原值"));
            input.addFormatter((s,offset)->Component.literal("*".repeat(s.length())).getVisualOrderText());
            input.setValue(secret);input.setResponder(s->{secret=s;dirty=true;confirm="";});
        }));
        var legacy=Model.keyFile(model).resolveSibling("localbot.key");
        if(!model.go()&&Model.environmentKey(model).isBlank()&&!java.nio.file.Files.exists(Model.keyFile(model))&&java.nio.file.Files.isRegularFile(legacy)){
            row(action("沿用旧版密钥",()->{
                try{secret=java.nio.file.Files.readString(legacy).strip();dirty=true;notice="保存后沿用旧版密钥";rebuildWidgets();}
                catch(java.io.IOException e){fail(e);}
            }));
        }
        submit("保存并使用该配置",()->{
            try{
                Model.saveSettings(new Model.Config(model.go(),val("model"),val("thinking"),val("effort"),Boolean.parseBoolean(val("json"))),
                        val("model"),secret.strip());
                reset();notice="模型已保存";rebuildWidgets();
            }catch(java.io.IOException e){fail(e);}
        });
        hint("密钥仅保存在本机。服务商分别保存配置。已发出的模型请求不受影响。");
    }
    private JsonObject parsed(String k){return JsonParser.parseString(val(k)).getAsJsonObject();}
    private void skills(){
        var catalog=obj("catalog");
        if(page.isEmpty()){
            row(primary("新建",()->go("edit","")),action("教技能",()->go("teach","")),action("总结经验",()->quick("learn")),action("重载",()->quick("reload")));
            searchBar();
            for(var k:catalog.keySet()){
                var skill=catalog.getAsJsonObject(k);var versions=skill.getAsJsonArray("versions");
                int active=skill.get("active").getAsInt();
                var latest=versions.get(versions.size()-1).getAsJsonObject();String desc=value(latest,"description","");
                if(match(k+desc))link((active>0?"启用 v"+active:"未启用")+(active!=versions.size()?" · 候选 v"+versions.size():"")+"   "+k+"   "+desc,()->go("edit",k));
            }
            if(catalog.isEmpty())hint("当前存档没有技能。可新建指南、编写工具步骤或让机器人学习。");
            return;
        }
        if(Set.of("step","stepList","chooseTool").contains(page)){stepEditor();return;}
        if(page.equals("teach")){
            multi("text","描述要教的技能、适用条件与流程","",3900);
            row(primary("交给模型学习",()->execute("teach",args("text",val("text")))));return;
        }
        JsonObject entry=catalog.getAsJsonObject(id);
        if(entry==null&&!id.isEmpty()){hint("该技能已被移除，请返回列表");return;}
        var versions=entry==null?new JsonArray():entry.getAsJsonArray("versions");
        int count=versions.size();
        if(revision<1||revision>count)revision=count;
        var old=count==0?new JsonObject():versions.get(revision-1).getAsJsonObject();
        titleText+="  /  "+(id.isEmpty()?"新建技能":id);
        if(page.equals("run")){
            hint("执行 v"+revision+"   参数 "+old.get("params"));
            multi("inputs","参数值 · JSON","{}",8192);
            row(danger("执行此版本",()->tool("skills.run",args("id",id,"revision",revision,"inputs",parsed("inputs")))));return;
        }
        if(count==0)field("id","技能 ID","");
        else{
            int active=entry.get("active").getAsInt();
            line("v"+revision+" / "+count+"    "+(active==0?"未启用":"启用 v"+active)+"    来源 "+value(old,"source",""),MINT);
            row(action("上一版",()->version(revision-1,count)),action("下一版",()->version(revision+1,count)),
                    action("完整定义",()->details(PRETTY.toJson(old))));
            row(danger(active==revision?"停用":"启用此版",()->{
                if(dirty)throw new IllegalArgumentException("请先保存草稿，或刷新并放弃更改");
                execute("activate",args("id",id,"revision",active==revision?0:revision));
            }),
                action("运行此版",()->leave(()->{int r=revision;go("run",id);revision=r;rebuildWidgets();})));
        }
        field("description","技能说明",value(old,"description",""));
        row(primary("逐步编辑执行流程",()->{steps();stepList();}),action("检查参数与步骤",()->send("skillCheck",definition(),null)));
        multi("guide","操作指南与注意事项",value(old,"guide",""),5000);
        multi("params","参数类型 · JSON 对象",count==0?"{}":PRETTY.toJson(old.get("params")),4096);
        hint("支持 position、string、integer、boolean。无参数填 {}。");
        multi("steps","执行步骤 · JSON 数组，最多 12 步",count==0?"[]":PRETTY.toJson(old.get("steps")),131072);
        row(action("追加工具步骤",()->{
            var list=JsonParser.parseString(val("steps")).getAsJsonArray();
            list.add(args("tool","world.block","args",args("pos",args("$arg","target"))));
            change("steps",PRETTY.toJson(list));rebuildWidgets();
        }),action("工具索引",()->details(PRETTY.toJson(obj("tools")))));
        hint("示例步骤引用 target，需要声明 position 参数。纯指南保留空数组 []。保存后需手动启用。");
        submit("校验并另存候选版本",()->{
            var form=args("id",id.isEmpty()?val("id"):id,"base",revision,"latest",count,"definition",definition());
            form.add("original",old);
            execute("skillEdit",form);
        });
    }
    private JsonObject definition(){
        var def=new JsonObject();
        def.addProperty("description",val("description"));def.add("params",parsed("params"));def.add("steps",steps());
        if(!val("guide").isEmpty())def.addProperty("guide",val("guide"));
        return def;
    }
    private void version(int n,int count){
        if(n>=1&&n<=count)leave(()->{reset();revision=n;pages.remove(key());rebuildWidgets();});
    }

    private JsonArray steps(){return JsonParser.parseString(val("steps")).getAsJsonArray();}
    private void stepList(){
        editingStep=false;page="stepList";notice="";confirm="";rebuildWidgets();
    }
    private void editStep(int n){
        stepIndex=n;var list=steps();
        var step=n<list.size()?list.get(n).getAsJsonObject():new JsonObject();
        edits.put("stepTool",value(step,"tool",""));
        edits.put("stepArgs",step.has("args")?PRETTY.toJson(step.get("args")):"{}");
        edits.put("stepExpect",step.has("expect")?PRETTY.toJson(step.get("expect")):"");
        page="step";pages.remove(key());editingStep=false;confirm="";rebuildWidgets();
    }
    private void stepEditor(){
        titleText="本地技能  /  执行流程";
        var list=steps();
        if(page.equals("chooseTool")){
            searchBar();
            for(String k:obj("stepTools").keySet()){
                if(k.equals(TransferWork.TOOL))continue;
                String title=k+"   "+value(obj("stepTools"),k,"");
                if(match(title))link(title,()->{page="step";search=previousSearch;change("stepTool",k);rebuildWidgets();});
            }
        }else if(page.equals("stepList")){
            line("共 "+list.size()+" / 12 步    ·    返回技能页保存候选",MINT);
            row(primary("添加步骤",()->{
                if(list.size()>=12)throw new IllegalArgumentException("最多 12 步");
                editStep(list.size());
            }),action("返回技能草稿",this::back));
            for(int i=0;i<list.size();i++){
                int n=i;
                link((i+1)+"    "+value(list.get(i).getAsJsonObject(),"tool","")+"    "+list.get(i).getAsJsonObject().get("args"),()->editStep(n));
                row(action("上移",()->moveStep(n,-1)),action("下移",()->moveStep(n,1)),
                    danger("删除第 "+(n+1)+" 步",()->{list.remove(n);change("steps",PRETTY.toJson(list));stepList();}));
            }
        }else{
            line("第 "+(stepIndex+1)+" 步",MINT);
            field("stepTool","工具 ID","");
            row(action("选择工具",()->{
                page="chooseTool";pages.remove(key());previousSearch=search;search="";rebuildWidgets();
            }),action("参数说明",()->send("describe",args("id",val("stepTool")),null)));
            multi("stepArgs","工具参数 · JSON 对象","{}",65536);
            multi("stepExpect","结果校验 · 可留空，或填写 field 与 value","",32768);
            submit("应用到技能草稿",()->{
                String tool=val("stepTool");
                if(!obj("stepTools").has(tool)||tool.equals(TransferWork.TOOL))throw new IllegalArgumentException("请选择支持的工具");
                var step=args("tool",tool,"args",parsed("stepArgs"));
                if(!val("stepExpect").isEmpty())step.add("expect",parsed("stepExpect"));
                if(stepIndex==list.size())list.add(step);else list.set(stepIndex,step);
                dirty=true;change("steps",PRETTY.toJson(list));stepList();
            });
        }
    }
    private void moveStep(int n,int direction){
        var list=steps();int next=n+direction;
        if(next<0||next>=list.size())return;
        var other=list.get(next);list.set(next,list.get(n));list.set(n,other);
        change("steps",PRETTY.toJson(list));stepList();
    }
    private int entryIndex;
    private void selection(String from,String to){
        var box=LiveSelection.read(false).getFirst();
        change(from,Warehouse.xyz(box.a()));change(to,Warehouse.xyz(box.b()));
        if(!page.equals("station"))change("dimension",dimension());
        notice="已读取 "+box.name();rebuildWidgets();
    }
    private void inventory(){
        var inv=obj("inventory");
        var totals=inv.getAsJsonObject("totals");
        if(page.equals("stockDetail")){
            line(id,MINT);
            var matches=inv.getAsJsonObject("locations").getAsJsonArray(id);
            if(matches!=null)for(var loc:matches)hint(loc.getAsString());
            else hint("当前无记录");
            return;
        }
        row(primary("完整盘点",()->send("rescan",new JsonObject(),null)),action("刷新",this::load),action("管理机器区域",()->navigate("machines")));
        line("区块 "+inv.get("chunks")+"    待更新 "+inv.get("pending")+"    未读 "+inv.get("unread")+"    物品 "+totals.size(),MINT);
        searchBar();
        hint("散货 / 标准满盒 / 其他盒内件数 · 出口仅显示实时物理库存，未扣保留量。点击查看位置与快照来源。");
        for(var k:totals.keySet()){
            String label=AssemblyStation.stack(k).getHoverName().getString();
            if(!match(k+label))continue;
            var n=totals.getAsJsonArray(k);
            link(label+"   "+n.get(0)+" / "+n.get(1)+" / "+n.get(2)+"    出口 "+n.get(3)+" 散 "+n.get(4)+" 盒"+(n.get(5).getAsInt()>0?" · 含快照":""),()->go("stockDetail",k));
        }
        if(totals.isEmpty())hint("登记仓库或机器区域后，库存将自动更新。无需召唤机器人。");
    }
    private void pickPosition(String k,String name,String v,boolean player){
        field(k,name,v);
        row(action(player?"使用玩家站位":"使用准星位置",()->{change(k,player?str("position"):focus());rebuildWidgets();}));
    }
    private void machineExtra(JsonObject m,JsonObject form){
        if(page.equals("station")){
            var cfg=m.has("station")?AICraft.JSON.fromJson(m.get("station"),AssemblyStation.Config.class):new AssemblyStation.Config();
            line("九路输入 · 配方按行排列，空格留空",MINT);
            row(primary("读取投影子选区",()->selection("a","b")));
            field("a","输入角 A",cfg.a);field("b","输入角 B",cfg.b);
            choose("axis","排序轴",cfg.axis,"X","Y","Z");choose("direction","顺序",cfg.direction,"正序","逆序");
            for(int i=0;i<cfg.layout.size();i++)line("已保存 #"+(i+1)+"   "+cfg.layout.get(i),SUB);
            pickPosition("stand","合成站位",cfg.stand,true);pickPosition("table","工作台",cfg.table,false);
            field("slots","空槽 9–36",""+cfg.slots);
            choose("packing","装盒方式",cfg.packing,"机器人装盒","机器自动");
            pickPosition("packStand","装盒站位",cfg.packStand,true);pickPosition("box","换盒位置",cfg.box,false);
            field("timeout","换盒等待秒",""+cfg.timeout);
            hint("还需在区域配置中添加空盒供应和装盒输出。启动前先设置开关脚本。");
            submit("校验并保存",()->{
                var entry=new JsonObject();for(String k:List.of("a","b","axis","direction","stand","table","packing","packStand","box","slots","timeout"))entry.addProperty(k,val(k));
                form.add("entry",entry);saveMachine(form);
            });return;
        }
        if(page.equals("assemble")){
            field("recipe","配方 ID","minecraft:observer");field("amount","需求件数","1728");
            field("inputs","可选原料 ID","");
            hint("含替代配方时可按非空格顺序填物品 ID，以空格分隔。请先预览，确认所有原料、空盒和产物去向。");
            row(action("预览投料",()->send("stationPreview",assemblyArgs(),null)),
                    danger("投料并启动",()->tool("machine.assemble",assemblyArgs())));return;
        }
        boolean plan=page.equals("plans");
        var rows=m.has(page)?m.getAsJsonArray(page):new JsonArray();
        if(entryIndex<0){
            row(primary(plan?"＋ 添加生产方案":"＋ 添加区域",()->{int n=rows.size();goEntry(n);}));
            for(int i=0;i<rows.size();i++){
                int n=i;var e=rows.get(i).getAsJsonObject();
                link((i+1)+"   "+value(e,"name","")+"    "+value(e,plan?"product":"role","")+"   "+value(e,plan?"destination":"item",""),()->goEntry(n));
                if(!plan&&Set.of("投料","运行补充").contains(value(e,"role",""))){
                    final String name=value(e,"name","");
                    if(!value(e,"item","").isBlank()&&value(e,"role","").equals("运行补充")&&e.get("target").getAsInt()>0)
                        for(String item:value(e,"item","").split(" "))row(action("从背包补至目标 · "+item,()->tool("machine.feed",args("id",id,"zone",name,"item",item))));
                }
                if(plan)row(danger("启动此方案",()->tool("machine.run",args("id",id,"operation","start","plan",value(e,"name","")))));
            }
            return;
        }
        var o=entryIndex<rows.size()?rows.get(entryIndex).getAsJsonObject():new JsonObject();
        form.addProperty("index",entryIndex);
        field("name","名称",value(o,"name",""));
        if(plan){
            field("product","产物 ID",value(o,"product",""));
            choose("control","控制方式",value(o,"control",Warehouse.control(m)),Warehouse.MODES);
            var dest=new ArrayList<String>();dest.add("");for(var k:obj("machines").keySet())if(!k.equals(id))dest.add(k);
            choose("destination","输出机器 · 空为本机",value(o,"destination",""),dest.toArray(String[]::new));
            if(!val("destination").isBlank())hint(value(obj("machines").getAsJsonObject(val("destination")),"name",val("destination"))+" · 按物品自动匹配相应出口");
            multi("on","开机 · 留空继承公共流程",value(o,"on",""),12000);
            multi("run","开机后的操作 · 可使用已配置的 Carpet 假人",value(o,"run",""),12000);
            multi("off","关机 · 留空继承公共流程",value(o,"off",""),12000);
            multi("notes","本方案操作说明",value(o,"notes",""),2000);
            hint("每行一步，支持 lever on/off x y z、button x y z、wait 刻数、command /player 名称 操作。");
        }else{
            choose("role","用途",value(o,"role","取货"),Warehouse.ROLES);
            row(primary("读投影选框",()->selection("a","b")),action("准星单点",()->{change("a",focus());change("b",focus());change("dimension",dimension());rebuildWidgets();}));
            field("dimension","维度",value(o,"dimension",dimension()));
            field("a","角点 A",value(o,"a",focus()));field("b","角点 B",value(o,"b",focus()));
            field("item","物品 ID",value(o,"item",""));hint("可用空格分隔多项。仓库留空可自动识别所有物品，运行补充需指定消耗品。");
            choose("mode","包装",value(o,"mode","散货"),"散货","满盒");
            field("wait","等待秒数",value(o,"wait","180"));field("floor","预计底仓",value(o,"floor","0"));
            field("minimum","最低数量",value(o,"minimum","0"));field("target","补至数量",value(o,"target","0"));
            if(Set.of("手动散货","自动换盒").contains(val("role"))){
                line("已绑定 "+(o.has("mapping")?o.getAsJsonObject("mapping").size():0)+" 个容器",MINT);
                row(action("查看对应关系",()->details(PRETTY.toJson(o.get("mapping")))),danger("更新对应并保存",()->{form.addProperty("classify",true);saveEntry(form);}));
                hint("更新会清除空箱绑定。存在杂箱时不提交，日常取空保留原绑定。");
            }
            if(val("role").equals("存入")){
                field("priority","杂物优先级",value(o,"priority","0"));
                hint("0 不用于杂物；正数越小越优先。支持 全部、仅标准满盒、除标准满盒，或空格分隔以下类别。");
                hint(String.join("  ",BoxedItems.FORMS));
                field("accept","接受类型",value(o,"accept","全部"));
                choose("method","投递方式",value(o,"method","容器"),"容器","定向投递","末地物流");
                if(!val("method").equals("容器")){
                    pickPosition("stand","站位",value(o,"stand",""),true);pickPosition("look","投递目标",value(o,"look",""),false);
                }
            }
        }
        if(entryIndex<rows.size())row(danger("删除此项",()->{form.addProperty("remove",true);saveMachine(form);}));
        submit("保存",()->saveEntry(form));
    }
    private JsonObject assemblyArgs(){
        var obj=args("id",id,"recipe",val("recipe"),"amount",Integer.parseInt(val("amount")));
        if(!val("inputs").isEmpty())obj.add("inputs",AICraft.JSON.toJsonTree(val("inputs").split("[,，\\s]+")));
        return obj;
    }
    private void goEntry(int n){reset();entryIndex=n;pages.remove(key());rebuildWidgets();}
    private void saveEntry(JsonObject form){
        var entry=new JsonObject();edits.forEach(entry::addProperty);form.add("entry",entry);saveMachine(form);
    }
    private void machines(){
        var all=obj("machines");
        if(page.isEmpty()){
            row(primary("登记机器",()->go("profile","")),action("检查点管理",()->navigate("checks")));
            searchBar();
            for(var k:all.keySet()){
                var m=all.getAsJsonObject(k);String name=value(m,"name",k);
                if(match(k+name))link((m.has("alert")?"故障":state(value(m,"state","unknown")))+"    "+name+"  /  "+k,()->go("machine",k));
            }
            if(all.isEmpty())hint("登记名称、锚点和开关流程，机器人规划生产时会参考这里的档案。");
            return;
        }
        if(!id.isEmpty()&&!all.has(id)){hint("机器已被删除，请返回列表");return;}
        var m=id.isEmpty()?new JsonObject():all.getAsJsonObject(id);
        titleText+="  /  "+value(m,"name","新建");
        int rev=Integer.parseInt(value(m,"revision","0"));
        var form=args("id",id,"part",page,"revision",rev);
        switch(page){
            case "zones","plans","station","assemble"->machineExtra(m,form);
            case "machine"->{
                line(id+"    ·    "+state(value(m,"state",""))+"    ·    v"+rev,MINT);
                line(value(m,"dimension","")+"    "+coords(m.get("anchor")),SUB);
                line(value(m,"template","生产")+" · "+Warehouse.control(m)+" · "+value(m,"activePlan",""),MINT);
                row(primary("生产方案",()->{entryIndex=-1;go("plans",id);}),primary("区域与物流",()->{entryIndex=-1;go("zones",id);}));
                if(value(m,"template","").equals("复杂配方合成站")||m.has("station"))
                    row(action("合成站设置",()->go("station",id)),action("投料与生产",()->go("assemble",id)));
                row(action("基本配置",()->go("profile",id)),action("开机流程",()->go("on",id)),action("关机流程",()->go("off",id)));
                row(action("原料区",()->go("supplies",id)),action("产物区",()->go("products",id)),action("绑定检查点",()->go("bindings",id)));
                row(action("实时状态",()->show("show")),action("盘点库存",()->show("stock")));
                row(danger("启动机器",()->quick("start")),danger("关闭机器",()->quick("stopMachine")));
                if(m.has("alert")){
                    hint(PRETTY.toJson(m.get("alert")));
                    field("note","处理说明","");
                    row(danger("故障停机",()->alert("stop")),danger("忽略",()->alert("ignore")),danger("移交",()->alert("handoff")));
                }
                row(danger("删除机器档案",()->execute("removeMachine",args("id",id))));
            }
            case "profile"->{
                if(id.isEmpty())field("id","机器 ID","");
                field("name","名称",value(m,"name",""));
                field("dimension","所在维度",value(m,"dimension",dimension()));
                field("anchor","锚点坐标",id.isEmpty()?focus():m.has("anchorConfirmed")&&m.get("anchorConfirmed").getAsBoolean()?coords(m.get("anchor")):"");
                choose("template","机器模板",value(m,"template","生产"),Warehouse.TYPES);
                choose("control","公共控制方式",Warehouse.control(m),Warehouse.MODES);
                multi("notes","使用说明 · 按此存档实际设计填写",value(m,"notes",""),3000);
                field("warmup","预热刻数",value(m,"warmup","100"));
                field("normalTimeout","正常超时",value(m,"normalTimeout","0"));
                submit("保存机器档案",()->{
                    form.addProperty("id",id.isEmpty()?val("id"):id);
                    for(String key:List.of("name","dimension","anchor","warmup","normalTimeout","notes","control","template"))form.addProperty(key,val(key));
                    saveMachine(form);
                });
            }
            case "on","off"->{
                StringJoiner list=new StringJoiner("\n");
                m.getAsJsonArray(page).forEach(step->list.add(step.getAsString()));
                line(page.equals("on")?"开机流程":"关机流程",MINT);
                multi("steps","每行一步，按顺序执行",list.toString(),16000);
                row(action("追加拉杆",()->append("lever "+page+" "+focus())),action("追加按钮",()->append("button "+focus())),action("追加等待",()->append("wait 20")));
                hint("拉杆用 lever on 或 lever off 后接坐标。假人步骤用 command /player 名称 操作。最多 24 步。");
                submit("保存流程",()->{form.addProperty("steps",val("steps"));saveMachine(form);});
            }
            case "supplies","products"->{
                boolean configured=m.has(page)&&m.get(page).isJsonObject();
                var area=configured?m.getAsJsonObject(page):new JsonObject();
                line(page.equals("supplies")?"原料区 · 至少一种耗材":"产物区 · 可配置库存阈值",MINT);
                choose("mode","区域",configured?"已配置":m.has(page)?"无需区域":"待配置","已配置","无需区域","待配置");
                field("dimension","维度",value(area,"dimension",value(m,"dimension",dimension())));
                row(primary("读取投影选框",()->{selection("min","max");change("mode","已配置");rebuildWidgets();}));
                field("min","角点 A",configured?coords(area.get("min")):focus());
                field("max","角点 B",configured?coords(area.get("max")):focus());
                StringJoiner items=new StringJoiner("\n");
                if(area.has("items"))for(var raw:area.getAsJsonArray("items")){
                    var item=raw.getAsJsonObject();
                    String prefix=switch(value(item,"form","loose")){case "full_box"->"满盒";case "boxed"->"盒装";default->"";};
                    items.add(prefix+value(item,"item","")+" "+value(item,"min","0"));
                }
                multi("items","每行一项 · 物品名 最低数量",items.toString(),4096);
                hint("例如 圆石 64 或 满盒圆石 6。请把区域切换为已配置后保存。");
                submit("保存区域",()->{
                    form.addProperty("mode",switch(val("mode")){case "无需区域"->"none";case "待配置"->"unset";default->"configured";});
                    for(String key:List.of("dimension","min","max","items"))form.addProperty(key,val(key));
                    saveMachine(form);
                });
            }
            case "bindings"->{
                var bound=m.getAsJsonObject("checkpoints");
                var roles=List.of("未绑定","运行","正常","故障");
                var types=List.of("","running","normal","error");
                hint("点击切换用途，保存后对该机器生效。最多关联 16 个检查点。");
                var keys=new TreeSet<>(obj("rules").keySet());keys.addAll(bound.keySet());
                if(keys.isEmpty())row(action("先登记检查点",()->navigate("checks")));
                for(String k:keys)choose(k,k,roles.get(types.indexOf(value(bound,k,""))),roles.toArray(String[]::new));
                submit("保存关联",()->{
                    var bindings=new JsonObject();
                    for(String k:keys)if(!val(k).equals("未绑定"))bindings.addProperty(k,types.get(roles.indexOf(val(k))));
                    form.add("bindings",bindings);saveMachine(form);
                });
            }
        }
    }
    private void saveMachine(JsonObject form){
        send("machineEdit",form,()->go("machine",form.get("id").getAsString()));
    }
    private void alert(String action){execute("alert",args("id",id,"text",action+" "+val("note")));}
    private void append(String step){change("steps",val("steps").isBlank()?step:val("steps")+"\n"+step);rebuildWidgets();}
    private void checks(){
        var rules=obj("rules");var readings=obj("readings");
        if(page.isEmpty()){
            row(primary("新建检查点",()->go("edit","")),action("关联机器",()->navigate("machines")));
            searchBar();
            for(String k:rules.keySet()){
                var rule=rules.getAsJsonObject(k);String text=value(rule,"rule","");
                if(match(k+text))link((Boolean.parseBoolean(value(rule,"pinned","false"))?"★ ":"")+k+"   ·   "+
                        state(value(readings.getAsJsonObject(k),"state","unknown"))+"   "+text,()->go("edit",k));
            }
            if(rules.isEmpty())hint("通过方块状态、区域实体或状态变化判断机器是否正常。");
            return;
        }
        var rule=rules.getAsJsonObject(id);
        titleText+="  /  "+(id.isEmpty()?"新建":id);
        if(rule==null)field("id","检查点 ID","");
        else{
            row(action("查看采样",()->details(PRETTY.toJson(readings.get(id)))),
                    danger("删除检查点",()->execute("removeCheck",args("id",id))));
        }
        field("dimension","维度",value(rule,"dimension",dimension()));
        choose("pin","固定到 HUD",Boolean.parseBoolean(value(rule,"pinned","false"))?"是":"否","是","否");
        line("点击模板填入准星坐标",MINT);
        String p=focus(),block="block "+p+" ";
        row(action("触发",()->template(block+"once minecraft:lever[powered=true] 20 200")),
            action("持续",()->template(block+"remain minecraft:air 200 20 200")),
            action("变化",()->template(block+"change 200 20 400")),
            action("实体",()->template("area "+p+" "+p+" once entity @e[type=item] 20 200")));
        multi("rule","监测规则",value(rule,"rule",""),4096);
        hint("remain 和 change 先填观测窗口。最后两项为采样间隔与触发保持时间，单位均为游戏刻。change 可追加 from 方块状态 to 方块状态。");
        submit("校验并保存检查点",()->execute("checkEdit",args("id",id.isEmpty()?val("id"):id,"dimension",val("dimension"),
            "pinned",val("pin").equals("是"),"rule",val("rule"),"original",rule==null?"":rule.toString())));
    }
    private void template(String text){
        Runnable fill=()->{change("rule",text);notice="已填入模板，可继续修改";rebuildWidgets();};
        if(!val("rule").isEmpty())ask("替换现有规则",fill);else fill.run();
    }

    private void routes(){
        if(page.isEmpty()){
            row(primary("新建地标",()->go("mark","")),action("添加路线",()->go("link","")));
            searchBar();
            for(var raw:data.getAsJsonArray("locations")){
                var point=raw.getAsJsonObject();String k=value(point,"id","");
                if(match(point.toString()))link(value(point,"name",k)+"   /   "+k+"    "+coords(point.get("feet")),()->go("point",k));
            }
            return;
        }
        if(page.equals("mark")){
            field("id","地标 ID","");field("name","名称","");
            field("xyz","落脚坐标",str("position"));field("dim","维度",dimension());
            field("region","区域名","");field("entrance","入口坐标","");
            choose("replace","允许替换坐标","否","否","是");
            row(primary("核验并登记",()->{
                var a=args("id",val("id"),"name",val("name"),"pos",pos("xyz"),"dimension",val("dim"),"replace",val("replace").equals("是"));
                if(!val("region").isEmpty())a.addProperty("region",val("region"));
                if(!val("entrance").isEmpty())a.add("entrance",pos("entrance"));
                tool("route.mark",a);
            }));
        }else if(page.equals("link")){
            field("from","起点",id);field("to","终点","");
            choose("mode","通行方式","walk","walk","nether","end","gateway","gateway_pearl");
            field("ticks","预计刻数","");
            row(primary("登记单向连接",()->{
                var a=args("from",val("from"),"to",val("to"),"mode",val("mode"));
                if(!val("ticks").isBlank())a.addProperty("ticks",Integer.parseInt(val("ticks")));
                tool("route.link",a);
            }));
        }else{
            for(var raw:data.getAsJsonArray("locations"))if(value(raw.getAsJsonObject(),"id","").equals(id)){
                line(id,MINT);
                row(primary("前往",()->tool("route.go",args("to",id))),action("添加路线",()->go("link",id)),action("查看档案",()->details(PRETTY.toJson(raw))));
                field("alias","添加别名","");
                row(action("保存别名",()->tool("route.alias",args("to",id,"alias",val("alias")))));
                hint("已有别名 "+raw.getAsJsonObject().get("aliases"));
            }
        }
    }
    private void body(){
        if(page.equals("gear")){
            var o=obj("gear");
            titleText+="  /  随身物资";
            choose("enabled","自动补给 · 空闲及工程间隙",value(o,"enabled","false").equals("true")?"开":"关","开","关");
            choose("autoJunk","空闲处理杂物与名称规则",value(o,"autoJunk","false").equals("true")?"开":"关","开","关");
            multi("levels","每行 · 物品 ID 最低 警告 目标 [区域名]",value(o,"levels",""),8000);
            hint("低于警告时在 32 格内顺路补充，低于最低时主动前往。请在机器区域中设置机器人补给。");
            field("stack","空盒堆叠 1–64",value(o,"stack","1"));
            field("emptyLimit","清理槽位阈值",value(o,"emptyLimit","4"));
            hint("机器人专用，与 Carpet 独立。达到槽位阈值后存至剩余一半。");
            multi("protect","长期保留 · 物品 ID 以空格分隔",value(o,"protect",""),4000);
            multi("junk","允许整理 · 物品 ID 以空格分隔",value(o,"junk",""),4000);
            multi("names","自定义名称完全匹配 · 每行 名称=>存入区名 或 名称=>销毁",value(o,"names",""),4000);
            hint("销毁不可撤销，仅针对机器人普通背包。绑定装备、受保护物品、当前工程材料和有内容的潜影盒不销毁。");
            line("默认入库顺序",MINT);for(var path:data.getAsJsonArray("paths"))hint(path.getAsString());
            hint(str("coverage"));
            submit("保存补给规则",()->{
                var form=args("enabled",val("enabled").equals("开"),"autoJunk",val("autoJunk").equals("开"));
                for(String k:List.of("levels","names","stack","emptyLimit","protect","junk"))form.addProperty(k,val(k));
                Runnable commit=()->execute("gear",form);
                if(val("names").contains("销毁"))ask("确认启用精确名称销毁规则",commit);else commit.run();
            });return;
        }
        row(primary("随身物资与杂物",()->go("gear","")),action("执行补给",()->tool("pack.service",new JsonObject())),action("拆出一个空盒",()->tool("pack.unbundle",new JsonObject())));
        hint(str("service"));
        line(flag("online")?"机器人已在线":"机器人离线",MINT);
        row(primary("召唤",()->quick("spawn")),danger("收回",()->quick("dismiss")));
        if(flag("online"))row(action("角色与背包",()->details(PRETTY.toJson(data.get("body")))),action("扩容详情",()->details(PRETTY.toJson(data.get("storage")))));
        row(action("随身扩容   "+(flag("portable")?"已开启":"已关闭"),()->execute("portable",args("enabled",!flag("portable")))));
        field("slot","背包槽位","0");
        hint("填机器人背包的槽位编号 0 至 35。绑定前请核对扩容装备。");
        for(String type:List.of("shulker","ender")){
            String name=type.equals("shulker")?"潜影盒":"末影箱";
            row(action("绑定"+name,()->execute("bind",args("id",type,"slot",Integer.parseInt(val("slot"))))),
                danger("解绑"+name,()->execute("release",args("id",type))));
        }
    }
    private void tools(){
        if(page.isEmpty()){
            row(action("查询物品术语",()->go("terms","")));
            searchBar();
            for(String k:obj("tools").keySet()){
                String label=k+"   "+value(obj("tools"),k,"");
                if(match(label))link(label,()->go("tool",k));
            }
        }else if(page.equals("terms")){
            field("query","关键词","");
            row(primary("发送到聊天栏",()->execute("terms",args("text",val("query")))));
        }else{
            titleText+="  /  "+id;
            hint(value(obj("tools"),id,""));
            row(action("查看参数要求",()->show("describe")));
            multi("args","工具参数 · JSON 对象","{}",65536);
            row(danger("提交 "+id,()->tool(id,parsed("args"))));
        }
    }
    private void display(){
        line("本机显示偏好",MINT);
        option("hud","浮窗总开关 · F9");
        option("project","工程进度");
        option("activity","任务与机器状态");
        hint("右上角合并显示工程进度、任务和机器状态。F9 切换浮窗，按键可在游戏选项中修改。");
    }
    private void option(String key,String name){
        row(action(name+"    "+(DisplaySettings.enabled(key)?"开启":"关闭"),()->{
            DisplaySettings.toggle(key);rebuildWidgets();
        }));
    }
}
