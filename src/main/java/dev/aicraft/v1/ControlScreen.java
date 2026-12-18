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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;

/** Owner's settings console. Edits stay client-side until submitted. Never transmit the model credential. */
@Environment(EnvType.CLIENT)
public final class ControlScreen extends Screen {
    private static final String[] SECTIONS={"home","tasks","model","skills","machines","inventory","checks","projects","routes","body","tools","display"};
    private static final String[] LABELS={"总览","任务","模型","本地技能","机器","库存","检查点","工程","路线地标","机器人背包","工具","显示"};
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
    private ControlService.Pack pack;
    private int selectedSlot=-1;
    private ItemStack chosenStack=ItemStack.EMPTY;
    private String section="home",page="",id="",titleText="",notice="",confirm="",search="",secret="";
    private String report="",returnPage="";
    private int x,y,w,h,side,cx,cw,space,at,revision,watch;
    private boolean busy,dirty,content,drag;
    private int viewTop,viewBottom,scrollMax,fixed;
    private String dropdown="";
    private final Map<AbstractWidget,Integer> scrolling=new LinkedHashMap<>();
    private final List<Text> pinned=new ArrayList<>();
    private <T extends AbstractWidget> T widget(T w){
        if(!content)return addRenderableWidget(w);
        scrolling.put(w,w.getY());return addWidget(w);
    }
    private Model.Config model;
    private Runnable accept;
    private Screen parent;
    private int stepIndex;
    private boolean editingStep;
    private String previousSearch="";
    private String acceptLabel;
    private static ControlScreen recording;
    private String recordingKey="",flowKey="",flowReturn="",flowOld="";
    private int flowIndex;
    private boolean advanced;
    private Minecraft recordingClient;
    private net.minecraft.server.MinecraftServer recordingServer;

    private void record(String k){record(k,false);}
    private void record(String k,boolean sample){
        boolean path=val("$precision").equals("精确＋路径")&&!k.equals("$station");
        boolean precise=path||val("$precision").equals("精确");
        var mc=minecraft;var server=mc.getSingleplayerServer();var uuid=mc.player.getUUID();
        String dim=page.equals("zones")?val("dimension"):value(obj("machines").getAsJsonObject(id),"dimension",dimension());
        busy=true;
        server.execute(()->{
            try{
                MachineRecording.start(server.getPlayerList().getPlayer(uuid),dim,sample,precise);
                MachineRecording.mode(path,k.equals("$station"));
                mc.execute(()->{
                    busy=false;
                    if(mc.gui.screen()!=this||server!=mc.getSingleplayerServer()){server.execute(MachineRecording::clear);return;}
                    recording=this;recordingKey=k;recordingClient=mc;recordingServer=server;
                    mc.gui.setScreen(null);
                });
            }catch(Exception ex){mc.execute(()->{busy=false;fail(ex);});}
        });
    }
    public static void checkRecording(Minecraft mc){
        if(recording!=null&&(mc.getSingleplayerServer()!=recording.recordingServer||mc.player==null))recording=null;
    }
    private void stopRecording(){
        var mc=recordingClient;var server=recordingServer;
        recording=null;recordingServer=null;recordingClient=null;
        if(mc.getSingleplayerServer()!=server||mc.player==null)return;
        var uuid=mc.player.getUUID();
        server.execute(()->{
            MachineRecording.Result captured=null;String error="";
            try{captured=MachineRecording.finish(server.getPlayerList().getPlayer(uuid));}
            catch(Exception ex){error=ex.getMessage();}
            String result=captured==null?"":captured.steps(),msg=error;
            var inlet=captured==null?null:captured.inlet();
            var station=captured==null?Map.<String,String>of():captured.station();
            mc.execute(()->{
                if(mc.getSingleplayerServer()!=server||mc.player==null)return;
                if(!station.isEmpty()){
                    station.forEach(this::change);
                    notice="已识别九路顺序与工作台，请复核装盒方式后保存";
                }else if(inlet!=null){
                    change("method",inlet.method());change("entityType",inlet.entityType());
                    change("a",inlet.pos());change("b",inlet.pos());change("stand",inlet.stand());change("look",inlet.look());
                    change("after",result);change("button","");
                    notice="入口已识别 · "+inlet.method()+" "+inlet.pos()+" · 检查接收类型后保存";
                }else if(!result.isBlank()){
                    change(recordingKey,result);
                    notice="已录制 "+result.lines().count()+" 步 · 点击步骤编辑，保存后生效";
                }else notice=msg.isBlank()?"没有录到操作，原流程已保留":msg;
                mc.gui.setScreen(this);
            });
        });
    }
    private List<String> flowLines(String k){
        return new ArrayList<>(val(k).lines().map(String::strip).filter(v->!v.isEmpty()).toList());
    }
    private String stepTitle(String raw){
        var a=MachineRuntime.step(raw);
        return switch(a.kind()){
            case "walk" -> "经过  "+Warehouse.xyz(a.pos());
            case "wait" -> "等待  "+seconds(a.waitTicks())+" 秒";
            case "command" -> a.command();
            case "toggle" -> "切换拉杆  "+Warehouse.xyz(a.pos());
            case "entity" -> "实体交互  "+a.raw().split(" ")[1]+"  "+Warehouse.xyz(a.pos());
            case "lever" -> "拉杆 · "+(a.powered()?"通电  ":"断电  ")+Warehouse.xyz(a.pos());
            case "button" -> "按下按钮  "+Warehouse.xyz(a.pos());
            case "left","right" -> (a.kind().equals("left")?"左击  ":"右击  ")+a.raw().substring(a.raw().indexOf(' ')+1);
            default -> raw;
        };
    }
    private static String seconds(int ticks){
        return java.math.BigDecimal.valueOf(ticks).divide(java.math.BigDecimal.valueOf(20)).stripTrailingZeros().toPlainString();
    }
    private void editFlow(String k,int index,String raw){
        flowReturn=page;flowKey=k;flowIndex=index;flowOld=raw;
        edits.remove("$edit");edits.remove("$lever");
        page="flow";pages.remove(key());rebuildWidgets();
    }
    private void closeFlow(){
        edits.remove("$edit");edits.remove("$lever");page=flowReturn;rebuildWidgets();
    }
    private void flowEditor(){
        var steps=flowLines(flowKey);
        boolean existing=flowIndex<steps.size();
        line("步骤 "+(flowIndex+1)+"  /  "+(existing?"编辑":"新增"),MINT);
        boolean pause=flowOld.startsWith("wait ");
        boolean cmd=flowOld.startsWith("command ");
        boolean lever=flowOld.startsWith("lever ")||flowOld.startsWith("pose ")&&flowOld.contains(" | lever ");
        if(lever){
            var old=MachineRuntime.step(flowOld);
            choose("$lever","拉杆操作",old.kind().equals("toggle")?"切换":old.powered()?"开启":"关闭","开启","关闭","切换");
        }
        if(pause){
            field("$edit","等待（秒）",seconds(MachineRuntime.step(flowOld).waitTicks()));
            hint("支持小数，最小间隔 0.05 秒。");
        }else{
            field("$edit",cmd?"假人命令":"操作",cmd?flowOld.substring(8):flowOld);
            hint("支持完整 /player 命令、button x y z、lever on/off x y z 和 wait 刻数。");
        }
        if(existing){
            row(action("上移",()->{if(flowIndex>0){Collections.swap(steps,flowIndex,flowIndex-1);change(flowKey,String.join("\n",steps));closeFlow();}}),
                action("下移",()->{if(flowIndex+1<steps.size()){Collections.swap(steps,flowIndex,flowIndex+1);change(flowKey,String.join("\n",steps));closeFlow();}}),
                action("复制",()->{if(steps.size()>=24)throw new IllegalArgumentException("每个流程最多 24 步");steps.add(flowIndex,flowOld);change(flowKey,String.join("\n",steps));closeFlow();}),
                action("删除",()->{steps.remove(flowIndex);change(flowKey,String.join("\n",steps));closeFlow();}));
        }
        submit("应用到流程",()->{
            String raw=val("$edit");
            if(lever){
                var parsed=MachineRuntime.step(raw);
                if(!parsed.raw().startsWith("lever "))throw new IllegalArgumentException("请保留拉杆目标");
                raw=parsed.prefix()+"lever "+switch(val("$lever")){case "开启"->"on ";case "关闭"->"off ";default->"toggle ";}+Warehouse.xyz(parsed.pos());
            }
            if(pause){
                int ticks;
                try{ticks=new java.math.BigDecimal(raw).multiply(java.math.BigDecimal.valueOf(20)).intValueExact();}
                catch(ArithmeticException|NumberFormatException ex){throw new IllegalArgumentException("请输入 0.05 秒的整数倍");}
                raw="wait "+ticks;
            }
            String line=MachineRuntime.step(raw).text();
            if(existing)steps.set(flowIndex,line);else steps.add(line);
            MachineRuntime.script(String.join("\n",steps));
            change(flowKey,String.join("\n",steps));closeFlow();
        });
    }
    private Line precisionLine;
    private void flow(String k,String title,String initial){
        if(lines.stream().noneMatch(v->v==precisionLine)){
            choose("$precision","录制精度","标准","标准","精确","精确＋路径");
            precisionLine=lines.getLast();
        }
        edits.putIfAbsent(k,initial);
        var rows=flowLines(k);
        line(title+"    "+rows.size()+" 步",MINT);
        for(int i=0;i<rows.size();i++){
            int n=i;String raw=rows.get(i);
            link("  "+(n+1)+"     "+stepTitle(raw),()->editFlow(k,n,raw));
        }
        row(primary(rows.isEmpty()?"● 录制":"● 重新录制",()->record(k)),
            action("＋ 等待",()->editFlow(k,rows.size(),"wait 20")),
            action("＋ 操作",()->editFlow(k,rows.size(),"")));
    }
    private void options(String title){
        row(action((advanced?"收起  ":"展开  ")+title+(advanced?"  ▲":"  ▼"),()->{advanced=!advanced;rebuildWidgets();}));
    }
    private void optionalField(String k,String label,String value){
        if(advanced)field(k,label,value);else edits.putIfAbsent(k,value);
    }
    private ControlScreen(){super(Component.literal("AICraft · 管理中心"));}
    public static void open(){if(recording!=null)recording.stopRecording();else open("home");}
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
        var expected=chosenStack.copy();
        server.execute(()->{
            try{
                var p=server.getPlayerList().getPlayer(uuid);
                if(p==null)throw new IllegalStateException("存档主人已离线");
                var api=AICraft.instance.localPartner(p).console();
                if(action.equals("bind"))api.checkSlot(payload.get("slot").getAsInt(),expected);
                var result=api.act(p,action,payload);
                var view=group.equals("body")?api.pack():null;
                var snapshot=AICraft.instance.localPartner(p).console().snapshot(p,group);
                mc.execute(()->{
                    busy=false;
                    if(mc.gui.screen()!=this||!section.equals(group))return;
                    boolean preview=action.equals("platformPreview")||action.equals("stationPreview")||action.equals("describe")||action.equals("skillCheck");
                    if(!preview&&(!dirty||!action.equals("stop"))){
                        data=snapshot;pack=view;
                        if(pack==null||selectedSlot<0||!ItemStack.matches(chosenStack,pack.main().get(selectedSlot))){
                            selectedSlot=-1;chosenStack=ItemStack.EMPTY;
                        }
                    }
                    run(()->{
                        if(!action.equals("read")&&!preview){
                            notice=action.equals("run")?"作业已提交，回执见聊天或任务动态":"已更新";
                            if(!action.equals("stop"))dirty=false;
                        }
                        if(after!=null){String message=notice;after.run();notice=message;}
                        if(!result.isJsonNull())details(readable(result,0));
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
        advanced=false;dropdown="";edits.clear();editingStep=false;secret="";model=null;dirty=false;confirm="";accept=null;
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
        else if(page.equals("flow"))closeFlow();
        else if(page.equals("chooseTool")){search=previousSearch;page="step";rebuildWidgets();}
        else if(page.equals("step")){
            if(editingStep)ask("放弃本步修改",this::stepList);else stepList();
        }
        else if(page.equals("stepList")){page="edit";rebuildWidgets();}
        else if((page.equals("zones")||page.equals("plans")||page.equals("platforms"))&&entryIndex>=0)leave(()->goEntry(-1));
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
        if(++watch%40==0&&dropdown.isEmpty()&&!(getFocused() instanceof EditBox)&&!busy&&!dirty&&((page.isEmpty()&&Set.of("home","tasks","inventory","body").contains(section))||(section.equals("body")&&page.equals("pocket"))))load();
    }
    private final class Tile extends Button {
        final String label;final int style,icon;Item item;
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
            if(item!=null)g.item(item.getDefaultInstance(),a+5,b+(ht-16)/2);
            int pad=icon>=0||item!=null?25:5;
            String line=font.plainSubstrByWidth(label,width-pad-4);
            int start=icon>=0||style==3?a+pad:a+(width-font.width(line))/2;
            g.text(font,line,start,b+(ht-8)/2,color,false);
        }
    }
    private void button(int a,int b,int width,String label,int style,Runnable click){
        widget(new Tile(a,b,width,18,label,style,-1,click));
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
            var edit=widget(new EditBox(font,cx+pad,top,cw-pad-4,17,Component.literal(label)));
            edit.setMaxLength(4096);edit.setValue(edits.get(k));edit.setResponder(v->change(k,v));
        }));
    }
    private void multi(String k,String title,String initial,int max){
        edits.putIfAbsent(k,initial);
        int size=Math.min(102,space-18);
        lines.add(new Line(size+17,top->{
            labels.add(new Text(cx+2,top+1,title,SUB,cw-5));
            var box=widget(MultiLineEditBox.builder().setX(cx).setY(top+13).setShowDecorations(false)
                    .build(font,cw-4,size,Component.literal(title)));
            box.setCharacterLimit(max);box.setValue(edits.get(k));box.setValueListener(v->change(k,v));
        }));
    }
    private void choose(String k,String name,String initial,String... options){
        edits.putIfAbsent(k,initial);
        row(action(name+"     "+optionText(k,val(k))+"   "+(dropdown.equals(k)?"▲":"▼"),()->{
            dropdown=dropdown.equals(k)?"":k;rebuildWidgets();
        }));
        if(dropdown.equals(k))for(var v:options)row(new Action((v.equals(val(k))?"✓  ":"    ")+optionText(k,v),v.equals(val(k))?1:3,()->{
            if(k.equals("role")&&page.equals("zones")){
                if(!v.equals("存入")&&Set.of("定向投递","末地物流").contains(val("method")))edits.remove("method");
                var rows=obj("machines").getAsJsonObject(id).getAsJsonArray("zones");
                if(rows==null||entryIndex>=rows.size())edits.remove("name");
            }
            if(k.equals("category")&&!v.equals("存储")&&val("control").equals("自动运行"))edits.put("control","独立启停");
            change(k,v);dropdown="";rebuildWidgets();
        }));
    }
    private String optionText(String k,String v){
        if (k.equals("destination")||k.equals("originChoice"))return v.isBlank()?"默认":value(obj("machines").getAsJsonObject(v),"name",v);
        return v;
    }
    private void submit(String name,Runnable fn){
        accept=fn;acceptLabel=name;
        row(primary(name,fn));
    }
    private String readable(JsonElement e,int level){
        if(e==null||e.isJsonNull())return "无";
        if(e.isJsonPrimitive())return e.getAsJsonPrimitive().isBoolean()?(e.getAsBoolean()?"是":"否"):e.getAsString();
        String pad="  ".repeat(Math.min(6,level));
        var lines=new StringJoiner("\n");
        if(e.isJsonArray()){
            var list=e.getAsJsonArray();
            if(list.size()==0)return "无";
            if(list.asList().stream().allMatch(JsonElement::isJsonPrimitive)){
                var parts=new StringJoiner("  ");
                for(var v:list)parts.add(readable(v,level+1));
                return parts.toString();
            }
            for(var v:list)lines.add(pad+"• "+readable(v,level+1).stripLeading());
        }else{
            for(var entry:e.getAsJsonObject().entrySet()){
                String label=switch(entry.getKey()){
                    case "item"->"物品";case "count","amount"->"数量";case "pos","position"->"坐标";
                    case "name"->"名称";case "dimension"->"维度";case "state"->"状态";case "description"->"说明";
                    case "required"->"必填";case "optional"->"选填";case "slot"->"槽位";case "reason"->"原因";
                    case "steps"->"步骤";case "properties"->"属性";case "inventory"->"库存";default->entry.getKey();
                };
                String value=readable(entry.getValue(),level+1);
                lines.add(pad+label+(value.contains("\n")?"\n":"    ")+value);
            }
        }
        return lines.length()==0?"无":lines.toString();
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
        if(minecraft.hitResult instanceof net.minecraft.world.phys.EntityHitResult e)return Warehouse.xyz(e.getEntity().blockPosition());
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
            var filter=widget(new EditBox(font,cx,top,cw-63,17,Component.literal("搜索")));
            filter.setHint(Component.literal("名称或 ID"));filter.setMaxLength(128);filter.setValue(search);
            filter.setResponder(v->search=v.strip());
            button(cx+cw-59,top,55,"筛选",0,()->{pages.remove(key());rebuildWidgets();});
        }));
    }
    private boolean match(String text){return text.toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT));}
    private void frame(){
        lines.clear();labels.clear();pinned.clear();scrolling.clear();fixed=0;accept=null;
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
        side=Math.clamp(w/5,77,108);cx=x+side+10;cw=w-side-21;space=h-85;
        for(int i=0;i<SECTIONS.length;i++){
            int n=i,step=Math.min(26,(h-29)/SECTIONS.length);
            addRenderableWidget(new Tile(x+4,y+25+i*step,side-7,step-1,LABELS[i],section.equals(SECTIONS[i])?1:3,i,()->navigate(SECTIONS[n])));
        }
        try{frame();}catch(RuntimeException e){notice=String.valueOf(e.getMessage());line("读取页面失败，请刷新或返回列表",RED);}
        viewTop=y+30;viewBottom=viewTop+space;
        for(int i=0;i<fixed;i++){
            var entry=lines.get(i);entry.draw().accept(viewTop);viewTop+=entry.height();
        }
        pinned.addAll(labels);labels.clear();
        int offset=0;content=true;
        for(int i=fixed;i<lines.size();i++){
            var entry=lines.get(i);entry.draw().accept(viewTop+offset);offset+=entry.height();
        }
        content=false;
        scrollMax=Math.max(0,offset-(viewBottom-viewTop));
        scrollTo(pages.getOrDefault(key(),0));
        button(cx+cw-45,y+5,41,"刷新",0,()->leave(()->{
            if(page.equals("flow"))page=flowReturn;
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
    private void scrollTo(int n){
        at=Math.clamp(n,0,scrollMax);pages.put(key(),at);
        scrolling.forEach((widget,origin)->{
            int top=origin-at;
            widget.setY(top);widget.visible=top<viewBottom&&top+widget.getHeight()>viewTop;
        });
    }
    private void flip(int amount){scrollTo(at+amount*Math.max(20,viewBottom-viewTop-20));}
    private int thumb(){int size=viewBottom-viewTop;return Math.max(12,size*size/Math.max(1,size+scrollMax));}
    private void dragTo(double my){scrollTo((int)((my-viewTop-thumb()/2.0)*scrollMax/Math.max(1,viewBottom-viewTop-thumb())));}
    @Override public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent e,boolean dbl){
        if(e.button()==0&&scrollMax>0&&e.x()>=cx+cw-2&&e.x()<cx+cw+6&&e.y()>=viewTop&&e.y()<viewBottom){
            drag=true;dragTo(e.y());return true;
        }
        if(e.y()>=viewTop&&e.y()<viewBottom)return super.mouseClicked(e,dbl);
        var active=scrolling.keySet().stream().filter(w->w.visible).toList();
        active.forEach(w->w.visible=false);
        try{return super.mouseClicked(e,dbl);}finally{active.forEach(w->w.visible=true);}
    }
    @Override public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent e,double dx,double dy){
        if(drag){dragTo(e.y());return true;}return super.mouseDragged(e,dx,dy);
    }
    @Override public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent e){
        drag=false;return super.mouseReleased(e);
    }
    @Override public boolean mouseScrolled(double mx,double my,double horizontal,double vertical){
        if(mx<cx||my<viewTop||my>=viewBottom||mx>cx+cw+6)return false;
        if(super.mouseScrolled(mx,my,horizontal,vertical))return true;
        if(vertical==0||scrollMax==0)return false;
        scrollTo(at-(int)Math.copySign(Math.max(1,Math.abs(vertical)*24),vertical));return true;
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
        for(var t:pinned)g.text(font,font.plainSubstrByWidth(t.value(),t.width()),t.x(),t.y(),t.color(),false);
        g.enableScissor(cx-1,viewTop,cx+cw,viewBottom);
        for(var widget:scrolling.keySet())if(widget.visible)widget.extractRenderState(g,mx,my>=viewTop&&my<viewBottom?my:-10000,dt);
        for(var t:labels)if(t.y()-at>=viewTop-10&&t.y()-at<viewBottom)
            g.text(font,font.plainSubstrByWidth(t.value(),t.width()),t.x(),t.y()-at,t.color(),false);
        g.disableScissor();
        if(scrollMax>0){
            int top=viewTop+(viewBottom-viewTop-thumb())*at/scrollMax;
            g.fill(cx+cw,viewTop,cx+cw+4,viewBottom,EDGE);
            g.fill(cx+cw,top,cx+cw+4,top+thumb(),MINT);
        }
        String msg=busy?"正在同步…":!notice.isEmpty()?notice:(dirty||editingStep)?"有未保存的更改":"单人存档  ·  "+dimensionSafe();
        g.text(font,font.plainSubstrByWidth(msg,cw-4),cx,y+h-41,notice.isEmpty()?SUB:GOLD,false);
        g.centeredText(font,Component.literal((scrollMax==0?"全部":(100*at/scrollMax)+"%")),cx+60,y+h-19,SUB);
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
        row(action("查看机器人背包",()->navigate("body")),action("工程偏好与仓储",()->ProjectScreen.preferences(this)));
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
                    "取200个圆石","取一盒半圆石","丢弃20个圆石","清理附近12格内的僵尸","查一下全物品的圆石库存和出口数量","从我指的箱子取一组圆石，然后回来交给我"))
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
            var queue=new ArrayList<JsonObject>();var waiting=new ArrayList<JsonObject>();JsonObject current=null;
            for(var el:data.getAsJsonArray("tasks")){
                var t=el.getAsJsonObject();
                if(str("current").equals(value(t,"id","")))current=t;
                else if(Set.of("paused","waiting_input").contains(value(t,"state","")))waiting.add(t);
                else queue.add(t);
            }
            if(current!=null){
                var k=value(current,"id","");String status=value(current,"state","");
                boolean paused=status.equals("paused"),reply=status.equals("waiting_input");
                row(new Action((reply?"待回复":paused?"已暂停":"▶ 正在执行")+"    "+value(current,"instruction",""),paused||reply?4:1,()->go("task",k)));
                String progress=reply?value(obj("questions"),k,"等待回复"):str("progress");
                line(progress.isBlank()?state(status):progress,paused||reply?GOLD:MINT);
                if(data.has("cooldownSeconds"))line("连续决策失败，约 "+str("cooldownSeconds")+" 秒后重新规划",GOLD);
                if(!str("currentStage").isBlank())line("当前阶段    "+str("currentStage"),MINT);
                if(!str("pendingTool").isBlank())hint("当前操作    "+SHORTCUTS.getOrDefault(str("pendingTool"),str("pendingLabel")));
                if(data.has("taskMetrics")){
                    var stats=obj("taskMetrics");
                    hint("本地阶段 · 完成 "+value(stats,"goalsMet","0")+" · 受阻 "+value(stats,"goalsBlocked","0")+" · 已接收 "+value(stats,"goalsAccepted","0")+" · 获取子步骤 "+value(stats,"localSteps","0"));
                    hint("实际变化 "+value(stats,"effects","0")+" · 新观察 "+value(stats,"observations","0")+" · 等待 "+value(stats,"waits","0"));
                    hint("模型 "+value(stats,"requests","0")+" 次 · 等待 "+value(stats,"waitMs","0")+" ms · 操作 "+value(stats,"operations","0")+" · 异常 "+value(stats,"exceptions","0")+" · 待执行 "+str("nextOperations"));
                }
                if(data.has("remaining"))for(var e:obj("remaining").entrySet()){
                    var stack=AssemblyStation.stack(e.getKey());
                    hint("尚需 "+(stack.isEmpty()?e.getKey():stack.getHoverName().getString())+" × "+e.getValue().getAsInt());
                }
                row(primary("＋ 新任务",()->go("compose","")),reply?action("回复",()->go("task",k)):
                    paused?action("继续",()->send("resume",args("id",k),null)):action("暂停",()->quick("stop")),
                    action("详情",()->go("task",k)),deleteTask(k,true));
            }else{
                line("当前空闲   ·   "+queue.size()+" 项排队",MINT);
                row(primary("＋ 新任务",()->go("compose","")),action("继续队列",()->quick("resume")));
            }
            if(space>112)fixed=lines.size();
            if(!waiting.isEmpty()){
                line("需要你处理    "+waiting.size(),GOLD);
                for(var t:waiting)taskRow(t,0);
            }
            line("执行队列    "+queue.size()+"    ·    按执行顺序",MINT);
            for(int i=0;i<queue.size();i++)taskRow(queue.get(i),i+1);
            if(queue.isEmpty())hint("没有排队任务");
            if(!str("transfer").isBlank())row(action("调整搬运数量或终点",()->go("transfer","")));
            var recent=data.getAsJsonArray("recent");
            if(!recent.isEmpty()){
                row(action("最近完成  ·  "+recent.size()+"   ▼",()->{dropdown=dropdown.equals("recent")?"":"recent";rebuildWidgets();}));
                if(dropdown.equals("recent"))for(var t:recent)line("✓   "+t.getAsString(),SUB);
            }
            return;
        }
        for(var element:data.getAsJsonArray("tasks")){
            var t=element.getAsJsonObject();String k=value(t,"id",""),text=value(t,"instruction","");
            boolean current=k.equals(str("current"));
            String status=(current?"▶ ":"")+state(value(t,"state",""));
            if(k.equals(id)){
                line(status+"  ·  "+id,MINT);hint(text);
                if(obj("questions").has(k)){line("机器人正在等你回复",GOLD);hint(value(obj("questions"),k,""));}
                row(primary("继续执行",()->execute("resume",args("id",id))),
                        current?action("暂停",()->execute("stop",args())):action("提升优先级",()->execute("promote",args("id",id))),
                        deleteTask(k,current));
                multi("text","补充信息或回复机器人","",4000);
                row(primary("发送回复",()->execute("reply",args("id",id,"text",val("text")))));
            }
        }
        if(data.getAsJsonArray("tasks").isEmpty())hint("此任务已结束");
    }
    private Action deleteTask(String k,boolean current){
        return new Action("删除",2,()->{
            if(confirm.equals("delete/"+k)){confirm="";execute("removeTask",args("id",k));return;}
            confirm="delete/"+k;
            notice="再次点击同一行删除"+(current&&!str("transfer").isBlank()?" · 在途货物留在背包":"");
        });
    }
    private void taskRow(JsonObject t,int n){
        String k=value(t,"id",""),status=value(t,"state",""),title=value(t,"instruction","");
        lines.add(new Line(22,top->{
            int a=Math.min(46,cw/5),b=Math.min(36,cw/6);
            String prefix=n==0?state(status):String.format("%02d",n)+(status.equals("queued")?"":" "+state(status));
            button(cx,top,cw-a-b-8,prefix+"   "+title,n==0?4:3,()->go("task",k));
            button(cx+cw-a-b-6,top,a,n>0?"插队":status.equals("paused")?"继续":"回复",0,()->{
                if(n>0)send("promote",args("id",k),null);
                else if(status.equals("paused"))send("resume",args("id",k),null);else go("task",k);
            });
            button(cx+cw-b-4,top,b,"删除",2,deleteTask(k,false).run());
        }));
    }
    private void model(){
        if(model==null)model=Model.currentConfig();
        line("当前使用   "+Model.label(),MINT);
        if(data.get("usage") instanceof JsonObject totals){
            for(String k:List.of("snapshot","delta")){
                if(totals.has(k+"Input"))hint((k.equals("snapshot")?"初始及压缩快照":"追加轮次")+" · "+value(totals,k+"s","0")+" 次 · 命中 "
                        +String.format(java.util.Locale.ROOT,"%.1f%%",100.0*totals.get(k+"Hits").getAsLong()/totals.get(k+"Input").getAsLong()));
            }
            hint("本任务规划 · 输入 "+value(totals,"inputTokens","未知")+" · 输出 "+value(totals,"outputTokens","未知")+" Token");
            long measured=totals.has("cacheMeasuredInput")?totals.get("cacheMeasuredInput").getAsLong():0;
            hint(measured>0?"已上报缓存的输入命中率 "+String.format(java.util.Locale.ROOT,"%.1f%%",100.0*totals.get("cacheMeasuredHits").getAsLong()/measured)
                    +" · 近期上下文 "+(flag("cacheWarm")?"扩展":"常规"):"服务商暂未返回缓存用量");
        }
        row(action("服务商   ‹   "+(model.go()?"OpenCode Go":"DeepSeek")+"   ›",()->leave(()->{
            var next=Model.profile(!model.go());reset();model=next;dirty=true;notice="保存后切换服务商";rebuildWidgets();
        })));
        field("model","模型 ID",model.model());
        field("contextTokens","会话上限 · Token",String.valueOf(model.contextTokens()));
        hint("内置模型默认 131072，其他模型默认 32768。按实际窗口设置，已有配置保留。");
        choose("thinking","思考模式",model.thinking(),"off","auto","on");
        choose("effort","推理强度",model.effort(),"low","high","max");
        choose("json","JSON 模式",String.valueOf(model.jsonMode()),"true","false");
        hint("要求接口返回 JSON 对象，方便读取任务和参数。接口不支持时关闭。");
        line(!Model.environmentKey(model).isBlank()?"使用环境变量，优先于密钥文件":
                java.nio.file.Files.isRegularFile(Model.keyFile(model))?"本地密钥已配置":"尚未配置密钥",GOLD);
        lines.add(new Line(22,top->{
            var input=widget(new EditBox(font,cx,top,cw-5,17,Component.literal("新密钥")){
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
                Model.saveSettings(new Model.Config(model.go(),val("model"),val("thinking"),val("effort"),Boolean.parseBoolean(val("json")),Integer.parseInt(val("contextTokens").strip())),
                        val("model"),secret.strip());
                reset();notice="模型已保存";rebuildWidgets();
            }catch(NumberFormatException e){fail(new IllegalArgumentException("上下文上限请输入整数"));}
            catch(java.io.IOException|IllegalArgumentException e){fail(e);}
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
            var params=old.getAsJsonObject("params");
            line("执行 v"+revision+"   ·   "+(params.size()==0?"无需参数":params.size()+" 项参数"),MINT);
            for(String key:params.keySet()){
                String k="input_"+key;
                switch(params.get(key).getAsString()){
                    case "position" -> pickPosition(k,key+"   ·   坐标","",false);
                    case "boolean" -> choose(k,key,"否","否","是");
                    case "integer" -> field(k,key+"   ·   整数","");
                    default -> field(k,key,"");
                }
            }
            row(danger("执行此版本",()->{
                JsonObject inputs=new JsonObject();
                for(String key:params.keySet()){
                    String k="input_"+key;
                    switch(params.get(key).getAsString()){
                        case "position" -> inputs.add(key,pos(k));
                        case "boolean" -> inputs.addProperty(key,val(k).equals("是"));
                        case "integer" -> inputs.addProperty(key,Integer.parseInt(val(k)));
                        default -> inputs.addProperty(key,val(k));
                    }
                }
                tool("skills.run",args("id",id,"revision",revision,"inputs",inputs));
            }));return;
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
        edits.putIfAbsent("params",count==0?"{}":PRETTY.toJson(old.get("params")));
        edits.putIfAbsent("steps",count==0?"[]":PRETTY.toJson(old.get("steps")));
        options("高级编辑 · 参数定义与步骤源码");
        if(advanced){
            multi("params","参数类型 · JSON 对象",count==0?"{}":PRETTY.toJson(old.get("params")),4096);
            hint("支持 position、string、integer、boolean。无参数填 {}。");
            multi("steps","执行步骤 · JSON 数组，最多 12 步",count==0?"[]":PRETTY.toJson(old.get("steps")),131072);
            row(action("追加工具步骤",()->{
                var list=JsonParser.parseString(val("steps")).getAsJsonArray();
                list.add(args("tool","world.block","args",args("pos",args("$arg","target"))));
                change("steps",PRETTY.toJson(list));rebuildWidgets();
            }),action("工具索引",()->details(readable(obj("tools"),0))));
            hint("示例步骤引用 target，需要声明 position 参数。纯指南保留空数组 []。保存后需手动启用。");
        }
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
                link((i+1)+"    "+value(list.get(i).getAsJsonObject(),"tool","")+"    "+value(obj("stepTools"),value(list.get(i).getAsJsonObject(),"tool",""),""),()->editStep(n));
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
            var stack=AssemblyStation.stack(id);int size=stack.getMaxStackSize();
            line(stack.getHoverName().getString()+"   ·   "+id,MINT);
            field("qty","取货数量","1");
            if(size==16||size==64)choose("unit","按单位","个","个","组","盒");
            row(primary("取到我这里",()->{
                int qty=Integer.parseInt(val("qty").strip());
                String unit=size==16||size==64?val("unit"):"个";
                if(qty<=0||(long)qty*(unit.equals("盒")?27*size:unit.equals("组")?size:1)>100000)
                    throw new IllegalArgumentException("单次取货为 1 至 100000 件");
                execute("queue",args("text","取"+qty+unit+id+"给我"));
            }));
            hint("从登记出口取货，存储优先。只读库存计入盘点，不能直接取用。");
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
        row(action(player?"使用玩家站位":"使用准星位置",()->{change(k,player?str("position"):pointed());rebuildWidgets();}));
    }
    private String pointed(){
        if(minecraft.hitResult instanceof net.minecraft.world.phys.EntityHitResult)return focus();
        if(minecraft.hitResult instanceof BlockHitResult h&&h.getType()==net.minecraft.world.phys.HitResult.Type.BLOCK)return focus();
        throw new IllegalArgumentException("请先瞄准方块或实体容器");
    }
    private void newZone(String role){
        reset();entryIndex=obj("machines").getAsJsonObject(id).has("zones")?obj("machines").getAsJsonObject(id).getAsJsonArray("zones").size():0;
        page="zones";edits.put("role",role);pages.remove(key());rebuildWidgets();
    }
    private void sources(){
        var owners=new ArrayList<String>();
        for(String k:val("sources").split(","))if(!k.isBlank())owners.add(k);
        line("补货来源 · 从上到下依次取用",MINT);
        if(owners.isEmpty())hint("自动查找已登记出口。添加后只按所列货源取货，允许多处凑齐。");
        for(int i=0;i<owners.size();i++){
            int n=i;String k=owners.get(i);
            row(action((i+1)+"  "+optionText("originChoice",k)+"  ↑",()->{
                if(n>0)Collections.swap(owners,n,n-1);change("sources",String.join(",",owners));rebuildWidgets();
            }),action("移除来源",()->{owners.remove(n);change("sources",String.join(",",owners));rebuildWidgets();}));
        }
        row(action("＋ 添加来源   ▼",()->{dropdown=dropdown.equals("sources")?"":"sources";rebuildWidgets();}));
        if(dropdown.equals("sources"))for(var k:obj("machines").keySet())if(!k.equals(id)&&!owners.contains(k))
            link(optionText("originChoice",k),()->{owners.add(k);change("sources",String.join(",",owners));dropdown="";rebuildWidgets();});
    }
    private void itemField(String initial){itemField("item",initial);}
    private void itemField(String key,String initial){
        field(key,"匹配物品",initial);
        row(action("匹配名称或 ID  ▼",()->{dropdown=dropdown.equals(key)?"":key;rebuildWidgets();}));
        if (!dropdown.equals(key))return;
        var term=BoxedItems.term(val(key));int found=0;
        for(var it:net.minecraft.core.registries.BuiltInRegistries.ITEM){
            if(it==Items.AIR)continue;
            var stack=it.getDefaultInstance();String label=stack.getHoverName().getString();
            String code=net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(it).toString();
            if(!label.contains(term.name())&&!code.contains(term.name()))continue;
            if(++found>24){hint("结果超过 24 项，请输入更完整的名称后再次匹配。");break;}
            lines.add(new Line(21,top->{
                var tile=new Tile(cx,top,cw-4,18,term.prefix()+label+"   "+code,3,-1,()->{
                    change(key,key.equals("item")?term.prefix()+code:code);if(key.equals("item")&&term.form().equals(BoxedItems.FULL))change("mode","满盒");
                    dropdown="";rebuildWidgets();
                });
                tile.item=it;widget(tile);
            }));
        }
        if(found==0)hint("未匹配当前游戏语言的物品，可直接填写物品 ID。");
    }
    private void platforms(JsonObject m,JsonObject form){
        var list=m.has("platforms")?m.getAsJsonArray("platforms"):new JsonArray();
        if(entryIndex<0){
            row(primary("＋ 添加操作平台",()->goEntry(list.size())),action("框选保护范围",()->newZone("保护范围")));
            hint("站在安全平台上登记脚部坐标。本地沿可往返的相邻地面搜索，最多跨一格高度差。保护范围可单独框选多处。");
            for(int i=0;i<list.size();i++){
                int n=i;var c=list.get(i).getAsJsonObject();
                link(value(c,"name","平台")+"    "+value(c,"seed","")+"    "+c.getAsJsonArray("feet").size()+" 个站位",()->goEntry(n));
            }
            return;
        }
        form.addProperty("index",entryIndex);
        var c=entryIndex<list.size()?list.get(entryIndex).getAsJsonObject():new JsonObject();
        field("name","平台名称",value(c,"name","操作平台 "+(entryIndex+1)));
        pickPosition("seed","脚部坐标",value(c,"seed",str("position")),true);
        field("radius","搜索半径",value(c,"radius","6"));
        hint("半径 1–32 格。请在机器所在维度操作，避免涵盖无关道路。可用多个起点覆盖不同楼层。");
        row(action("预览识别结果",()->send("platformPreview",args("id",id,"seed",val("seed"),"radius",val("radius")),null)));
        if(entryIndex<list.size())row(danger("删除此平台",()->{form.addProperty("remove",true);saveMachine(form);}));
        submit("重新识别并保存",()->saveEntry(form));
    }
    private void machineExtra(JsonObject m,JsonObject form){
        if(page.equals("station")){
            var cfg=m.has("station")?AICraft.JSON.fromJson(m.get("station"),AssemblyStation.Config.class):new AssemblyStation.Config();
            line("九路输入 · 配方按行排列，空格留空",MINT);
            row(primary("录制九路示范",()->record("$station")));
            hint("按配方顺序给九路各放等量满盒，再打开工作台和可选装盒位，F8 返回复核。");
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
                        for(String item:value(e,"item","").split(" "))row(action("补至目标 · "+item,()->tool("machine.feed",args("id",id,"zone",name,"item",item))));
                }
                if(plan)row(danger("启动此方案",()->tool("machine.run",args("id",id,"operation","start","plan",value(e,"name","")))));
            }
            return;
        }
        var o=entryIndex<rows.size()?rows.get(entryIndex).getAsJsonObject():new JsonObject();
        form.addProperty("index",entryIndex);
        if(plan)field("name","名称",value(o,"name",""));
        if(plan){
            choose("outcome","完成条件",value(o,"outcome","运行"),"运行","背包数量","经验等级","饱食度","装备耐久");
            field("product",val("outcome").equals("装备耐久")?"装备 ID · 可留空":"产物 ID",value(o,"product",""));
            if(!val("outcome").equals("运行")){
                if(val("outcome").equals("装备耐久"))
                    choose("slot","核验槽位",value(o,"slot","chest"),"head","chest","legs","feet","mainhand","offhand");
                field("threshold",val("outcome").equals("装备耐久")?"剩余耐久 %":"目标值",value(o,"threshold",val("outcome").equals("装备耐久")?"95":"1"));
                field("waitSeconds","等待上限（秒）",value(o,"waitSeconds","300"));
                hint("机器人现场启动后持续核对实际结果，达标或超时均保留机器运行状态。");
            }
            choose("control","控制方式",value(o,"control",Warehouse.control(m)),Warehouse.MODES);
            var dest=new ArrayList<String>();dest.add("");for(var k:obj("machines").keySet())if(!k.equals(id))dest.add(k);
            choose("destination","输出机器 · 空为本机",value(o,"destination",""),dest.toArray(String[]::new));
            if(!val("destination").isBlank())hint(value(obj("machines").getAsJsonObject(val("destination")),"name",val("destination"))+" · 按物品自动匹配相应出口");
            hint("录制时会实际操作机器，按 F8 结束。开关流程留空时继承公共流程。");
            flow("on","开机",value(o,"on",""));
            flow("run","开机后操作",value(o,"run",""));
            flow("off","关机",value(o,"off",""));
            multi("notes","本方案操作说明",value(o,"notes",""),2000);
        }else{
            choose("role","用途",value(o,"role","取货"),Warehouse.ROLES);
            row(primary("读投影选框",()->selection("a","b")),action("准星单点",()->{change("a",pointed());change("b",pointed());change("dimension",dimension());if(minecraft.hitResult instanceof net.minecraft.world.phys.EntityHitResult e){change("method","实体容器");change("entityType",net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getEntity().getType()).toString());}rebuildWidgets();}));
            String role=val("role");
            options("名称、坐标与高级选项");
            int suffix=entryIndex+1;
            var names=new HashSet<String>();
            for(var e:rows)names.add(value(e.getAsJsonObject(),"name",""));
            while(names.contains(role+" "+suffix))suffix++;
            optionalField("name","区域名称",value(o,"name",role+" "+suffix));
            optionalField("dimension","维度",value(o,"dimension",dimension()));
            optionalField("a","角点 A",value(o,"a",""));optionalField("b","角点 B",value(o,"b",""));
            if(!advanced)line(val("a").isBlank()?"请选择容器或读取投影选框":val("a")+(val("a").equals(val("b"))?"":" → "+val("b")),val("a").isBlank()?GOLD:MINT);
            if(role.equals("保护范围"))hint("范围内禁止破坏、搭建与访问未授权容器。请覆盖整台机器，取货、补充与存入位置需另行登记。");
            else if(advanced||Set.of("运行补充","投料").contains(role)||!value(o,"item","").isBlank()||!val("item").isBlank()){
                itemField(value(o,"item",""));
                hint("可输入骨块、满盒骨块或物品 ID。普通存储区留空即可自动统计。");
            }
            if(Set.of("运行补充","投料","取货","成品","机器人补给","只读库存").contains(role))
                choose("mode","计量单位",value(o,"mode","散货"),"散货","满盒");
            if(Set.of("满盒取货","自动换盒","存入","手动散货").contains(role))optionalField("wait","补货等待秒",value(o,"wait","180"));
            if(role.equals("只读库存"))optionalField("floor","预计底仓",value(o,"floor","0"));
            if(role.equals("运行补充")){
                hint("每个补充项目单独登记位置。开机前低于下限时补至目标，满盒按盒计，散货按件计。");
                field("minimum","低于时补充",value(o,"minimum","1"));field("target","补至数量",value(o,"target","1"));
            }
            if(Set.of("运行补充","投料").contains(role)){edits.putIfAbsent("sources",value(o,"sources",""));sources();}
            if(Set.of("手动散货","自动换盒").contains(val("role"))){
                if(entryIndex>=rows.size())hint("保存时自动合并双箱并匹配物品。空箱不绑定，杂箱会提示位置。");
                else{
                line("已绑定 "+(o.has("mapping")?o.getAsJsonObject("mapping").size():0)+" 个容器",MINT);
                row(action("查看对应关系",()->details(readable(o.get("mapping"),0))),action("更新对应并保存",()->{form.addProperty("classify",true);saveEntry(form);}));
                hint("更新会清除空箱绑定。存在杂箱时不提交，日常取空保留原绑定。");
                }
            }
            if(val("role").equals("存入")){
                row(primary("用快捷栏第 9 格演示存入",()->record("after",true)));
                hint("将样例移入一个容器或对准入口投出，再演示后续操作，按 F8 结束。样例会实际转移。");
                optionalField("priority","杂物优先级",value(o,"priority","0"));
                if(advanced)hint("0 不用于杂物；正数越小越优先。支持 全部、仅标准满盒、除标准满盒，或空格分隔以下类别。");
                if(advanced){
                    hint(String.join("  ",BoxedItems.FORMS));
                    field("accept","接受类型",value(o,"accept","全部"));
                }else choose("accept","接受类型",value(o,"accept","全部"),"全部","仅标准满盒","除标准满盒");
                choose("method","投递方式",value(o,"method","容器"),"容器","实体容器","定向投递","末地物流");
                if(val("method").equals("实体容器")){
                    field("entityType","实体类型",value(o,"entityType","minecraft:chest_minecart"));
                    hint("框选停靠范围。仅在匹配到唯一实体时存入，支持更换矿车。");
                }
                String oldButton=value(o,"button","");
                String after=value(o,"after","");
                if(after.isBlank()&&!oldButton.isBlank())after="button "+oldButton;
                hint("需要触发时，空手演示存入后的操作，按 F8 结束。无需触发可留空。");
                flow("after","存入后操作",after);
                if(!Set.of("容器","实体容器").contains(val("method"))){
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
        var entry=new JsonObject();edits.forEach((k,v)->{if(!k.startsWith("$"))entry.addProperty(k,v);});
        if(page.equals("zones")){
            if(val("a").isBlank()||val("b").isBlank())throw new IllegalArgumentException("请先读取投影选框或选择准星单点");
            if(val("role").equals("保护范围"))entry.keySet().retainAll(Set.of("name","role","dimension","a","b"));
            else if(!val("role").equals("存入")){entry.remove("button");entry.remove("after");entry.remove("priority");entry.remove("accept");}
            if(!Set.of("运行补充","投料").contains(val("role")))entry.remove("sources");
            if(!val("role").equals("存入")&&!val("method").equals("实体容器"))entry.remove("method");
            if(Set.of("手动散货","自动换盒").contains(val("role")))entry.addProperty("mode","散货");
            if(val("role").equals("满盒取货"))entry.addProperty("mode","满盒");
        }
        form.add("entry",entry);saveMachine(form);
    }
    private int zoneIndex(JsonObject m,String name){
        var list=m.getAsJsonArray("zones");
        for(int i=0;i<list.size();i++)if(name.equals(value(list.get(i).getAsJsonObject(),"name","")))return i;
        throw new IllegalArgumentException("区域已不存在");
    }
    private void machines(){
        var all=obj("machines");
        if(page.isEmpty()){
            row(primary("登记机器",()->go("profile","")),action("检查点管理",()->navigate("checks")));
            searchBar();
            for(var k:all.keySet()){
                var m=all.getAsJsonObject(k);String name=value(m,"name",k);
                if(match(k+name))link((m.has("alert")?"故障":state(value(m,"state","unknown")))+"    "+name+"  ·  "+value(m,"template","生产"),()->go("machine",k));
            }
            if(all.isEmpty())hint("站在操作平台上登记机器，再添加需要的功能。");
            return;
        }
        if(!id.isEmpty()&&!all.has(id)){hint("机器已被删除，请返回列表");return;}
        var m=id.isEmpty()?new JsonObject():all.getAsJsonObject(id);
        titleText+="  /  "+value(m,"name","新建");
        int rev=Integer.parseInt(value(m,"revision","0"));
        var form=args("id",id,"part",page,"revision",rev);
        switch(page){
            case "flow"->flowEditor();
            case "zones","plans","station","assemble"->machineExtra(m,form);
            case "platforms"->platforms(m,form);
            case "switch"->{
                line("登记实际开关位置",MINT);
                pickPosition("pos","开关坐标","",false);
                choose("polarity","拉杆启动状态","通电","通电","断电");
                hint("拉杆自动生成开机、关机两步。按钮登记为一键启动。保存仅登记，不操作开关。已有自定义流程会被替换。");
                row(danger("保存并替换开关流程",()->{form.addProperty("pos",val("pos"));form.addProperty("inverse",val("polarity").equals("断电"));saveMachine(form);}));
            }
            case "machine"->{
                boolean storage=Warehouse.storage(m);
                boolean hall=value(m,"template","").equals("村民交易所");
                boolean controls=!hall&&(!storage||!m.getAsJsonArray("on").isEmpty()||m.has("plans"));
                if(hall){
                    line("已登记 "+(m.has("traders")?m.getAsJsonArray("traders").size():0)+" 名村民",MINT);
                    hint("从操作平台向外识别，需视线可达。重新扫描会替换本交易所的名单。");
                    row(primary("扫描并登记平台附近村民",()->{form.addProperty("part","traders");saveMachine(form);}),
                        action("查看已知报价",()->tool("trade.list",args("id",id))));
                }
                String mode=Warehouse.control(m);
                line(value(m,"template","生产")+"   ·   "+state(value(m,"state",""))+"   ·   "+(MachineRuntime.remote(m)?"远程已开启":"仅现场操作"),MINT);
                if(value(m,"feetCount","0").equals("0"))link("尚未识别站位 · 站在平台上补充",()->{entryIndex=-1;go("platforms",id);});
                if(m.has("alert")||value(m,"state","").equals("unknown")){
                    line(m.has("alert")?"待核实 · "+value(m.getAsJsonObject("alert"),"reason",""):"机器状态待核实",GOLD);
                    row(action("查看状态",()->show("show")),danger("确认已停机并清除",()->send("alert",args("id",id,"text","reset"),null)));
                }
                if(controls){
                    int on=m.getAsJsonArray("on").size(),off=m.getAsJsonArray("off").size();
                    row(primary(on==0?"录制开机操作":"开机流程 · "+on+" 步",()->go("on",id)),
                        action(off==0?"录制关机操作":"关机流程 · "+off+" 步",()->go("off",id)));
                    if(on>0&&!m.has("station")&&!mode.equals("自动运行")){
                        row(action("现场启动",()->tool("machine.run",args("id",id,"operation","start"))),
                            action("现场停机",()->tool("machine.run",args("id",id,"operation","stop"))));
                    }
                }
                if(value(m,"template","").equals("复杂配方合成站")||m.has("station"))
                    row(action("合成站设置",()->go("station",id)),action("投料与生产",()->go("assemble",id)));
                line("区域与物流  ·  "+(m.has("zones")?m.getAsJsonArray("zones").size():0)+" 项",MINT);
                if(storage)row(primary("＋ 取货区",()->newZone("取货")),action("＋ 存入入口",()->newZone("存入")),action("盘点库存",()->show("stock")));
                else row(primary("＋ 产物区",()->newZone("成品")),action("＋ 运行补充",()->newZone("运行补充")),action("盘点库存",()->show("stock")));
                for(var z:Warehouse.zones(m)){
                    int n=zoneIndex(m,z.name);
                    String desc=z.name+(z.name.startsWith(z.role)?"":"  ·  "+z.role);
                    if(Set.of("手动散货","自动换盒").contains(z.role))desc+="   已绑定 "+z.mapping.size()+" 个容器";
                    else desc+="   "+z.a+(z.a.equals(z.b)?"":" → "+z.b);
                    if(z.role.equals("运行补充"))desc+="   "+z.item+"  "+z.minimum+" → "+z.target+" "+z.mode;
                    link(desc,()->{entryIndex=n;go("zones",id);});
                }
                row(action("＋ 添加功能  ▼",()->{dropdown=dropdown.equals("extra")?"":"extra";rebuildWidgets();}),action("基本配置",()->go("profile",id)));
                if(dropdown.equals("extra")){
                    row(action("开关登记",()->go("switch",id)),action("生产方案",()->{entryIndex=-1;go("plans",id);}),action("检查点",()->go("bindings",id)));
                    for(String role:Warehouse.ROLES)link("＋ "+role,()->newZone(role));
                    if(!controls)row(action("开机流程",()->go("on",id)),action("关机流程",()->go("off",id)));
                }
                if(m.has("plans")&&!m.getAsJsonArray("plans").isEmpty())link("生产方案 · "+m.getAsJsonArray("plans").size()+" 项",()->{entryIndex=-1;go("plans",id);});
                options("更多管理");
                if(advanced){
                    line("已识别 "+value(m,"feetCount","0")+" 个站位",SUB);
                    row(action("操作平台",()->{entryIndex=-1;go("platforms",id);}),action("保护范围",()->newZone("保护范围")),action("实时状态",()->show("show")));
                    row(action("管理全部区域",()->{entryIndex=-1;go("zones",id);}),action("检查点",()->go("bindings",id)));
                    if(m.has("supplies")||m.has("products"))row(action("旧版补充区",()->go("supplies",id)),action("旧版产物区",()->go("products",id)));
                    if(MachineRuntime.remote(m))row(danger("远程启动",()->quick("start")),danger("远程停机",()->quick("stopMachine")));
                    if(m.has("alert")){
                        field("note","处理说明","");
                        row(danger("忽略",()->alert("ignore")),danger("移交",()->alert("handoff")));
                    }
                }
                row(new Action("删除机器档案",2,()->execute("removeMachine",args("id",id))));
            }
            case "profile"->{
                if(id.isEmpty())edits.putIfAbsent("id","m"+UUID.randomUUID().toString().replace("-",""));
                field("name","名称",value(m,"name",""));
                if(id.isEmpty())hint("站在操作平台上保存即可自动识别维度和站位。");
                String prior=value(m,"template","生产");
                String group=value(m,"category",Warehouse.storage(m)?"存储":Set.of("加工","复杂配方合成站","大型熔炉组","自动合成机").contains(prior)?"加工":"生产");
                choose("category","机器类别",group,"生产","加工","存储","辅助");
                String[] samples=switch(val("category")){
                    case "辅助"->new String[]{"辅助","自定义"};
                    case "加工"->new String[]{"加工","村民交易所","大型熔炉组","复杂配方合成站","自动合成机","自定义"};
                    case "存储"->new String[]{"存储","全物品","多物品存储","大宗存储","普通仓库","自定义"};
                    default->new String[]{"生产","刷石机","树场","刷怪塔","刷铁机","自定义"};
                };
                if(!List.of(samples).contains(edits.getOrDefault("template",prior)))edits.put("template",samples[0]);
                if(val("category").equals("加工"))choose("template","加工类型",prior,samples);
                options("高级设置");
                if(!val("category").equals("加工")&&advanced)choose("template","机器模板",prior,samples);
                edits.putIfAbsent("template",prior);
                optionalField("dimension","所在维度",value(m,"dimension",dimension()));
                optionalField("anchor","锚点坐标",id.isEmpty()?str("position"):m.has("anchorConfirmed")&&m.get("anchorConfirmed").getAsBoolean()?coords(m.get("anchor")):"");
                edits.putIfAbsent("control",Warehouse.control(m));
                if(val("category").equals("存储")&&(!m.has("on")||m.getAsJsonArray("on").isEmpty()))edits.put("control","自动运行");
                else if(advanced)choose("control","控制方式",Warehouse.control(m),Warehouse.MODES);
                edits.putIfAbsent("remote",value(m,"remote","关闭"));
                edits.putIfAbsent("notes",value(m,"notes",""));
                if(advanced){
                    choose("remote","允许远程操作",value(m,"remote","关闭"),"关闭","允许");
                    multi("notes","使用说明",value(m,"notes",""),3000);
                }
                optionalField("warmup","预热刻数",value(m,"warmup","100"));
                optionalField("normalTimeout","正常超时",value(m,"normalTimeout","0"));
                submit("保存机器档案",()->{
                    form.addProperty("id",id.isEmpty()?val("id"):id);
                    for(String key:List.of("name","dimension","anchor","warmup","normalTimeout","notes","control","template","category","remote"))form.addProperty(key,val(key));
                    saveMachine(form);
                });
            }
            case "on","off"->{
                StringJoiner list=new StringJoiner("\n");
                m.getAsJsonArray(page).forEach(step->list.add(step.getAsString()));
                hint("录制时会实际操作机器。请空手演示或输入完整 /player 命令，按 F8 结束。点击任一步可编辑。");
                flow("steps",page.equals("on")?"开机流程":"关机流程",list.toString());
                if(page.equals("on")&&m.getAsJsonArray("off").isEmpty())hint("单个拉杆自动生成反向关机，单个按钮默认一键启动。");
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
            row(action("查看采样",()->details(readable(readings.get(id),0))),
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
                row(primary("前往",()->tool("route.go",args("to",id))),action("添加路线",()->go("link",id)),action("查看档案",()->details(readable(raw,0))));
                field("alias","添加别名","");
                row(action("保存别名",()->tool("route.alias",args("to",id,"alias",val("alias")))));
                hint("已有别名 "+raw.getAsJsonObject().get("aliases"));
            }
        }
    }
    private void saveLook(String png){
        var a=args("name",val("nickname"),"slim",val("arms").equals("细手臂"));
        if(png!=null)a.addProperty("png",png);
        execute("appearance",a);
    }
    @Override public void onFilesDrop(List<java.nio.file.Path> files){
        if(!section.equals("body")||!page.equals("appearance")||busy||files.size()!=1)return;
        try{saveLook(RobotLook.importFile(files.getFirst()));}
        catch(RuntimeException e){notice=e.getMessage();}
    }
    private void body(){
        if(page.equals("appearance")){
            field("nickname","显示名称 · 留空恢复默认",str("nickname"));
            choose("arms","皮肤模型",flag("slim")?"细手臂":"标准","标准","细手臂");
            hint((flag("skin")?"已使用本地皮肤。":"当前使用默认皮肤。")+"拖入一个 64×64 PNG 立即保存，或粘贴文件路径。只存入当前世界。");
            field("pngFile","本地 PNG 路径 · 可选","");
            row(primary("保存外观",()->{
                String file=val("pngFile").strip().replace("\"","");
                try{saveLook(file.isEmpty()?null:RobotLook.importFile(java.nio.file.Path.of(file)));}
                catch(RuntimeException bad){notice=bad.getMessage();}
            }),action("恢复默认皮肤",()->saveLook("")));
            return;
        }
        if(page.equals("gear")){
            var o=obj("gear");
            titleText+="  /  随身物资";
            choose("enabled","自动补给 · 空闲及工程间隙",value(o,"enabled","false").equals("true")?"开":"关","开","关");
            choose("autoJunk","空闲处理杂物与名称规则",value(o,"autoJunk","false").equals("true")?"开":"关","开","关");
            choose("autonomous","完全自主 · 不向玩家提问",value(o,"autonomous","false").equals("true")?"开":"关","开","关");
            choose("emeralds","允许交易消耗绿宝石",value(o,"emeralds","true").equals("true")?"开":"关","开","关");
            field("emeraldReserve","随身绿宝石保留数",value(o,"emeraldReserve","0"));
            String[] grades={"任意","一级","二级","三级"};
            choose("rocketGrade","烟花补给等级",grades[Integer.parseInt(value(o,"rocketGrade","0"))],grades);
            hint("飞行使用无爆炸效果的 1–3 级烟花。自动进食从背包选择普通食物，可在补给卡片中更换食物。");
            supplyCards(value(o,"levels",""));
            hint("低于警告时在 32 格内顺路补充，低于最低时主动前往。请在机器区域中设置机器人补给。");
            field("stack","空盒堆叠 1–64",value(o,"stack","1"));
            field("emptyLimit","清理槽位阈值",value(o,"emptyLimit","4"));
            hint("机器人专用，与 Carpet 独立。达到槽位阈值后存至剩余一半。");
            for(String k:List.of("protect","junk","names"))edits.putIfAbsent(k,value(o,k,""));
            options("高级整理 · 保留、杂物和名称规则");
            if(advanced){
                multi("protect","长期保留 · 物品 ID 以空格分隔",value(o,"protect",""),4000);
                multi("junk","允许整理 · 物品 ID 以空格分隔",value(o,"junk",""),4000);
                multi("names","自定义名称完全匹配 · 每行 名称=>存入区名 或 名称=>销毁",value(o,"names",""),4000);
                hint("销毁不可撤销，仅针对机器人普通背包。绑定装备、受保护物品、当前工程材料和有内容的潜影盒不销毁。");
            }
            line("默认入库顺序",MINT);for(var path:data.getAsJsonArray("paths"))hint(path.getAsString());
            hint(str("coverage"));
            submit("保存补给规则",()->{
                var form=args("enabled",val("enabled").equals("开"),"autoJunk",val("autoJunk").equals("开"));
                form.addProperty("autonomous",val("autonomous").equals("开"));
                form.addProperty("emeralds",val("emeralds").equals("开"));
                form.addProperty("rocketGrade",List.of(grades).indexOf(val("rocketGrade")));
                form.addProperty("emeraldReserve",Integer.parseInt(val("emeraldReserve")));
                form.addProperty("levels",supplyText());
                for(String k:List.of("names","stack","emptyLimit","protect","junk"))form.addProperty(k,val(k));
                Runnable commit=()->execute("gear",form);
                if(val("names").contains("销毁"))ask("确认启用精确名称销毁规则",commit);else commit.run();
            });return;
        }
        if(page.equals("pocket")){
            titleText+="  /  随身扩容";
            if(pack==null){line("机器人已离线",SUB);return;}
            row(action(flag("portable")?"自动扩容已开启 · 点击关闭":"自动扩容已关闭 · 点击开启",
                    ()->send("portable",args("enabled",!flag("portable")),null)));
            for(String type:List.of("shulker","ender")){
                String name=type.equals("shulker")?"潜影盒":"末影箱";
                var state=obj("storage").getAsJsonObject(type);
                String mode=value(state,"state","");
                var slots=type.equals("shulker")?pack.box():pack.ender();
                line(name+"    "+switch(mode){
                    case "ready"->"可用 "+value(state,"availableSlots","0")+" / 27 格";
                    case "conflict"->"存在重复绑定标记";
                    case "missing"->"已绑定的物品不在背包";
                    default->"未绑定 · 在背包点选物品";
                },slots.isEmpty()?SUB:MINT);
                if(!slots.isEmpty())grid(slots,0,27,false);
                if(mode.equals("ready"))row(danger("解除"+name+"绑定",()->send("release",args("id",type),null)));
            }
            return;
        }
        if(pack!=null){
            line("生命 "+Math.ceil(pack.health()*10)/10+"    饱食 "+pack.food()+"/20    空槽 "+
                    pack.main().stream().filter(ItemStack::isEmpty).count()+"/36    "+pack.position(),MINT);
            grid(pack.equipment(),0,5,false);
            grid(pack.main(),9,27,true);
            grid(pack.main(),0,9,true);
            if(selectedSlot>=0){
                var st=pack.main().get(selectedSlot);
                String kind=pack.cargo().contains(selectedSlot)?"任务占用":PortableStorage.reserved(st)?"已绑定":selectedSlot==pack.selected()?"当前手持":"";
                line((selectedSlot<9?"快捷栏 "+(selectedSlot+1):"背包 "+(selectedSlot-8))+"    "+st.getHoverName().getString()+" ×"+st.getCount()
                        +(st.isDamageableItem()?"    耐久 "+(st.getMaxDamage()-st.getDamageValue())+"/"+st.getMaxDamage():"")+"   "+kind,GOLD);
                if(st.getCount()==1&&!pack.cargo().contains(selectedSlot)&&!PortableStorage.reserved(st)
                        &&(BoxedItems.shulker(st)||st.is(Items.ENDER_CHEST))){
                    String type=st.is(Items.ENDER_CHEST)?"ender":"shulker";
                    if("unbound".equals(value(obj("storage").getAsJsonObject(type),"state","")))
                        row(primary("将选中物品绑定为随身扩容",()->send("bind",args("id",type,"slot",selectedSlot),null)));
                }
            }else line("悬停查看物品  ·  点选查看详情或绑定扩容  ·  金色为任务占用",SUB);
            row(primary("随身扩容",()->go("pocket","")),action("立即刷新",this::load));
        }else row(primary("召唤机器人",()->quick("spawn")));
        row(primary("补给与杂物",()->go("gear","")),action("执行补给",()->tool("pack.service",new JsonObject())),action("拆出空盒",()->tool("pack.unbundle",new JsonObject())));
        row(action("名称与皮肤   ·   "+(str("nickname").isBlank()?"默认":str("nickname")),()->go("appearance","")));
        hint(str("service"));
        if(pack!=null)row(danger("收回机器人",()->quick("dismiss")));
    }
    private void grid(List<ItemStack> slots,int start,int count,boolean main){
        int size=Math.clamp((cw-5)/9,18,27);
        String[] worn={"头","胸","腿","脚","副"};
        int columns=Math.min(9,Math.max(1,(cw-4)/size));
        lines.add(new Line(((count+columns-1)/columns)*size+4,top->{
            for(int i=0;i<count;i++){
                int slot=start+i;
                var stack=slots.get(slot);
                boolean gear=slots==pack.equipment();
                String empty=gear?worn[slot]:main&&slot<9?""+(slot+1):"";
                int border=main&&pack.cargo().contains(slot)?GOLD:main&&selectedSlot==slot?MINT:main&&pack.selected()==slot?INK:EDGE;
                var cell=new Button(cx+i%columns*size,top+i/columns*size,size-1,size-1,
                        stack.isEmpty()?Component.literal(empty):stack.getHoverName(),button->{
                    if(busy||!main)return;
                    selectedSlot=stack.isEmpty()||selectedSlot==slot?-1:slot;
                    chosenStack=selectedSlot<0?ItemStack.EMPTY:stack.copy();
                    notice="";rebuildWidgets();
                },supplier->supplier.get()){
                    @Override protected void extractContents(GuiGraphicsExtractor g,int mx,int my,float dt){
                        int x=getX(),y=getY(),n=getWidth(),pad=(n-16)/2;
                        g.fill(x,y,x+n,y+n,isHoveredOrFocused()?MINT:border);
                        g.fill(x+1,y+1,x+n-1,y+n-1,isHoveredOrFocused()?0xff365464:gear?0xff203f46:0xff192f3a);
                        if(stack.isEmpty())g.centeredText(font,Component.literal(empty),x+n/2,y+(n-8)/2,SUB);
                        else{
                            g.item(stack,x+pad,y+pad);g.itemDecorations(font,stack,x+pad,y+pad);
                            if(mx>=x&&mx<x+n&&my>=y&&my<y+n)g.setTooltipForNextFrame(font,stack,mx,my);
                        }
                    }
                };
                widget(cell);
            }
        }));
    }
    private static final List<String> SUPPLY_KEYS=List.of("item","min","warn","target","zone");
    private void supplyCards(String initial){
        if(!edits.containsKey("$rows")){
            int n=0;
            for(String line:initial.lines().toList()){
                if(line.isBlank())continue;
                String[] a=line.strip().split("\\s+",5);
                for(int i=0;i<a.length;i++)edits.put("s"+n+SUPPLY_KEYS.get(i),a[i]);
                n++;
            }
            edits.put("$rows",String.valueOf(n));
        }
        int count=Integer.parseInt(val("$rows"));
        line("随身补给    ·    最低 / 警告 / 补至",MINT);
        for(int n=0;n<count;n++){
            String k="s"+n;
            if(!val(k+"removed").isEmpty())continue;
            String code=val(k+"item");
            var identifier=net.minecraft.resources.Identifier.tryParse(code);
            var it=identifier==null?Items.AIR:net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(identifier).orElse(Items.AIR);
            String name=it==Items.AIR?(code.isBlank()?"新物品":code):it.getDefaultInstance().getHoverName().getString();
            boolean open=k.equals(val("$open"));
            String text=name+"    "+val(k+"min")+" / "+val(k+"warn")+" / "+val(k+"target")+"   "+(open?"▲":"▼");
            lines.add(new Line(21,top->{
                var tile=new Tile(cx,top,cw-4,18,text,open?1:3,-1,()->{
                    edits.put("$open",open?"":k);dropdown="";rebuildWidgets();
                });
                tile.item=it;widget(tile);
            }));
            if(!open)continue;
            itemField(k+"item",code);
            field(k+"min","最低数量","1");
            field(k+"warn","警告数量","2");
            field(k+"target","补至数量","3");
            field(k+"zone","指定补给区域名 · 可留空","");
            row(danger("移除此项",()->{change(k+"removed","yes");dropdown="";rebuildWidgets();}));
        }
        row(action("＋ 添加补给物品",()->{
            change("$rows",String.valueOf(count+1));edits.put("$open","s"+count);
            dropdown="";rebuildWidgets();
        }));
    }
    private String supplyText(){
        var result=new StringBuilder();
        for(int n=0;n<Integer.parseInt(val("$rows"));n++){
            String k="s"+n;
            if(!val(k+"removed").isEmpty())continue;
            if(val(k+"item").isBlank())throw new IllegalArgumentException("请先选择补给物品");
            for(String suffix:SUPPLY_KEYS){
                String v=val(k+suffix);
                if(!suffix.equals("zone")&&(v.isBlank()||v.matches(".*\\s+.*")))throw new IllegalArgumentException("请检查补给物品和数量");
                if(!v.isEmpty())result.append(v).append(' ');
            }
            result.append('\n');
        }
        return result.toString().strip();
    }
    private static final Map<String,String> SHORTCUTS=Map.ofEntries(
            Map.entry("resource.gather","采集资源"),
            Map.entry("world.goto","移动到目标"),
            Map.entry("world.block","检查方块"),
            Map.entry("world.excavate","阶梯掘进"),
            Map.entry("inventory.inspect","检查容器"),
            Map.entry("body.status","查看身体状态"),
            Map.entry("body.wait","原地等待"),
            Map.entry("pack.give","交付给玩家"),
            Map.entry("pack.drop","丢出物品"),
            Map.entry("world.fish","自动钓鱼"),
            Map.entry("pack.organize","整理背包"),
            Map.entry("world.interact","对目标使用物品"),
            Map.entry("world.use_item","使用手中物品"),
            Map.entry("world.await","等待现场条件"),
            Map.entry("items.obtain","获取物品"));
    private void quickTool(){
        String label=SHORTCUTS.get(id);
        switch(id){
            case "resource.gather","pack.give","pack.drop" -> {
                itemField("supplyItem","");
                field("quantity",id.equals("resource.gather")?"采集数 1–256":"数量","1");
            }
            case "items.obtain" -> {
                itemField("supplyItem","");
                field("quantity","背包目标总数 1–256","1");
                choose("method","允许使用的来源","库存和合成","仅库存","库存和合成","再采集和烧制");
                hint("先检查已有物品和登记库存。已有数量会抵扣目标。");
            }
            case "world.fish" -> {
                field("quantity","成功收获次数 1–16","1");
                pickPosition("pos","水域中心 · 留空在机器人附近找岸","",false);
                hint("需要鱼竿和空槽。只统计收线后实际进入背包的渔获。");
            }
            case "pack.organize" -> {
                field("quantity","希望腾出的空槽总数 1–27","6");
                hint("合并同类物品，尝试把冗余工具和杂物放入已启用的随身扩容。不会丢弃物品。");
            }
            case "world.interact" -> {
                itemField("supplyItem","");
                pickPosition("pos","方块坐标 · 倒液体时填目标空格","",false);
                row(action("改用准星指向的生物",()->{
                    if(!(minecraft.hitResult instanceof net.minecraft.world.phys.EntityHitResult e)
                            ||!(e.getEntity() instanceof net.minecraft.world.entity.Mob))
                        throw new IllegalArgumentException("请先瞄准生物");
                    change("pos","");change("mobId",e.getEntity().getUUID().toString());
                    change("mobLabel",e.getEntity().getName().getString());rebuildWidgets();
                }));
                if(val("pos").isBlank()&&!val("mobId").isBlank())hint("已选生物 · "+val("mobLabel")+"，填写方块坐标可切回方块。");
            }
            case "world.use_item" -> {
                itemField("supplyItem","");
                pickPosition("pos","瞄准位置 · 留空保持朝向","",false);
                field("hold","持续使用刻数 · 留空自动结束","");
            }
            case "world.await" -> {
                choose("condition","等待条件","获得物品","获得物品","饱食度","空槽数");
                if("获得物品".equals(val("condition")))itemField("supplyItem","");
                field("quantity","至少达到","1");
                field("seconds","最多等待秒数 1–600","30");
            }
            case "body.wait" -> field("seconds","等待秒数","5");
            case "body.status" -> {}
            default -> {
                pickPosition("pos",id.equals("inventory.inspect")?"留空查背包":"目标坐标","",false);
                if(id.equals("world.goto"))choose("walkMode","到达方式","靠近","靠近","精确站位","站到上方","可交互");
                if(id.equals("world.excavate")){
                    field("radius","水平偏差","16");field("maxDig","最多采挖","384");
                }
            }
        }
        row(danger(label,()->{
            var request=new JsonObject();
            switch(id){
                case "resource.gather","pack.give","pack.drop" -> {
                    request.addProperty("item",val("supplyItem"));
                    request.addProperty(id.equals("resource.gather")?"target":"amount",Integer.parseInt(val("quantity")));
                }
                case "items.obtain" -> {
                    request.add("targets",args(val("supplyItem"),Integer.parseInt(val("quantity"))));
                    request.addProperty("craft",!"仅库存".equals(val("method")));
                    boolean gather="再采集和烧制".equals(val("method"));
                    request.addProperty("gather",gather);request.addProperty("process",gather);
                }
                case "world.fish" -> {
                    if(!val("pos").isBlank())request.add("pos",pos("pos"));
                    request.addProperty("count",Integer.parseInt(val("quantity")));
                }
                case "pack.organize" -> request.addProperty("freeSlots",Integer.parseInt(val("quantity")));
                case "world.interact" -> {
                    request.addProperty("item",val("supplyItem"));
                    if(val("pos").isBlank()&&!val("mobId").isBlank())request.addProperty("entity",val("mobId"));
                    else request.add("pos",pos("pos"));
                }
                case "world.use_item" -> {
                    request.addProperty("item",val("supplyItem"));
                    if(!val("pos").isBlank())request.add("look",pos("pos"));
                    if(!val("hold").isBlank())request.addProperty("holdTicks",Integer.parseInt(val("hold")));
                }
                case "world.await" -> {
                    int n=Integer.parseInt(val("quantity"));
                    var until=new JsonObject();
                    switch(val("condition")){
                        case "饱食度" -> until.addProperty("food",n);
                        case "空槽数" -> until.addProperty("freeSlots",n);
                        default -> until.add("items",args(val("supplyItem"),n));
                    }
                    request.add("until",until);
                    request.addProperty("waitTicks",Math.multiplyExact(20,Integer.parseInt(val("seconds"))));
                }
                case "body.wait" -> request.addProperty("seconds",Integer.parseInt(val("seconds")));
                case "body.status" -> {}
                default -> {
                    if(!id.equals("inventory.inspect")||!val("pos").isBlank())request.add("pos",pos("pos"));
                    if(id.equals("world.goto"))request.addProperty("mode",switch(val("walkMode")){
                        case "精确站位"->"feet";case "站到上方"->"top";case "可交互"->"touch";default->"near";
                    });
                    if(id.equals("world.excavate")){
                        request.addProperty("radius",Integer.parseInt(val("radius")));
                        request.addProperty("maxDig",Integer.parseInt(val("maxDig")));
                    }
                }
            }
            if(Set.of("pack.drop","world.excavate","world.interact","world.use_item","items.obtain").contains(id))ask("确认"+label,()->tool(id,request));
            else tool(id,request);
        }));
    }
    private void tools(){
        if(page.isEmpty()){
            row(action("查询物品术语",()->go("terms","")));
            searchBar();
            for(String k:obj("tools").keySet()){
                String label=SHORTCUTS.getOrDefault(k,k)+"   "+value(obj("tools"),k,"");
                if(match(label+" "+k))link(label,()->go("tool",k));
            }
        }else if(page.equals("terms")){
            field("query","关键词","");
            row(primary("发送到聊天栏",()->execute("terms",args("text",val("query")))));
        }else{
            titleText+="  /  "+SHORTCUTS.getOrDefault(id,id);
            if(SHORTCUTS.containsKey(id)){
                quickTool();
                options("高级参数与说明");
                if(!advanced)return;
            }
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
        option("expanded","展开排队任务");
        option("operation","当前操作和进度");
        option("machines","机器与检查点");
        option("right","浮窗靠右 · 关闭后靠左");
        option("opaque","深色背景");
        for(String k:List.of("rows","scale")){
            int v=DisplaySettings.number(k,k.equals("rows")?3:100);
            row(action((k.equals("rows")?"排队展示数量   "+v:"浮窗缩放   "+v+"%")+"   ▼",()->{
                DisplaySettings.numberSet(k,k.equals("rows")?v%6+1:v>=125?75:v+25);rebuildWidgets();
            }));
        }
        hint("右上角合并显示工程进度、任务和机器状态。F9 切换浮窗，按键可在游戏选项中修改。");
    }
    private void option(String key,String name){
        row(action(name+"    "+(DisplaySettings.enabled(key)?"开启":"关闭"),()->{
            DisplaySettings.toggle(key);rebuildWidgets();
        }));
    }
}
