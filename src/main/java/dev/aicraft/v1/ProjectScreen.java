package dev.aicraft.v1;

import com.google.gson.*;
import java.util.*;
import java.util.function.*;
import net.fabricmc.api.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.*;
import net.minecraft.world.phys.*;
import static dev.aicraft.v1.ProjectDesk.*;

/** The active order drives the screen. All writes are validated by the integrated server. */
@Environment(EnvType.CLIENT)
public final class ProjectScreen extends Screen {
    static final int BG=0xff0e1d26,CARD=0xff192e39,ALT=0xff152933,EDGE=0xff314955,WHITE=0xffeef7fb,
            SUB=0xffa1b8c3,MINT=0xff89e7ca,AMBER=0xffffca79,RED=0xffffa991;
    private record Label(int x,int y,int width,String text,int color){}
    private final List<Label> labels=new ArrayList<>();
    private final Screen parent;
    private View view;
    private ProjectOrder order=new ProjectOrder();
    private Settings config=new Settings();
    private List<LivePlacements.Row> placements=List.of();
    private final Map<String,Integer> manual=new LinkedHashMap<>();
    private final List<Item> items=new ArrayList<>();
    private String pane,selected="",search="",note="",amount="",error="",ask="",key="",previous="flow",stock="stock",reserve="0",batch="0",wait="120";
    private int x,y,w,h,l,r,a,b,cw,page,pages,ticks,filter,sort,scroll;
    private boolean sending,edited;
    private String scopeBack="prefs",corners="",radius="";
    private BlockPos focus;
    private ProjectScreen(Screen parent,String pane){
        super(Component.literal("AICraft · 工程中心"));this.parent=parent;this.pane=pane;
    }
    public static void open(){open(null);}
    static void open(Screen parent){open(parent,"auto");}
    static void preferences(Screen parent){open(parent,"prefs");}
    private static void open(Screen parent,String start){
        var mc=Minecraft.getInstance();
        mc.execute(()->{
            if(mc.player==null||mc.getSingleplayerServer()==null||mc.getSingleplayerServer().isPublished())return;
            var ui=new ProjectScreen(parent,start);
            if(mc.hitResult instanceof BlockHitResult hit&&hit.getType()==HitResult.Type.BLOCK)ui.focus=hit.getBlockPos().immutable();
            mc.gui.setScreen(ui);ui.send("refresh","",start);
        });
    }
    @Override public boolean isPauseScreen(){return false;}
    @Override public void onClose(){back();}
    @Override public void tick(){
        super.tick();
        if(++ticks%12==0&&view!=null&&view.busy()&&!view.stage().equals("approval")&&!sending&&(pane.equals("flow")||pane.equals("home")))send("refresh","",pane);
    }
    private void back(){
        if(sending)return;
        switch(pane){
            case "auto","home"->minecraft.gui.setScreen(parent);
            case "prefs"->{if(parent instanceof ControlScreen&&view!=null&&view.hash().isEmpty())minecraft.gui.setScreen(parent);else show("home");}
            case "starts","detail","notes","destination","log","build","progress"->show("flow");
            case "scope"->show(scopeBack);
            case "ports","defaults"->show("prefs");
            case "item"->show(previous);
            case "flow"->{if(edited)send("edit",editData("memo","",note),"home");else show("home");}
            default->show("home");
        }
    }
    private void show(String next){
        if(pane.equals("flow")&&!next.equals("flow"))scroll=page;
        pane=next;error="";ask="";page=next.equals("flow")?scroll:0;
        if(next.equals("choose"))listPlacements();
        if(next.equals("manual")||next.equals("defaults"))search="";
        rebuildWidgets();
    }
    private void listPlacements(){
        placements=List.of();selected="";
        try{
            placements=LivePlacements.list(view.dimension());
            if(!placements.isEmpty()){error="";selected=placements.getFirst().id();}
            else error="请先在 Litematica 中放置并启用投影";
        }catch(ClassNotFoundException e){error="选择投影需要安装 Litematica 与 MaLiLib";}
        catch(ReflectiveOperationException|RuntimeException|LinkageError e){error="无法读取投影 · "+e.getClass().getSimpleName();}
    }
    private void select(boolean build){
        try{
            var row=placements.stream().filter(p->p.id().equals(selected)).findFirst().orElseThrow(()->new IllegalArgumentException("请先选择投影"));
            var snapshot=LivePlacements.capture(row);
            submit("select","", "flow",snapshot,build);
        }catch(ReflectiveOperationException|LinkageError e){error="无法创建投影快照 · "+e.getClass().getSimpleName();}
    }
    private void send(String op,String value,String next){submit(op,value,next,null,false);}
    private void submit(String op,String value,String next,LivePlacements.Capture capture,boolean build){
        if(sending)return;
        var mc=Minecraft.getInstance();var server=mc.getSingleplayerServer();
        if(server==null||mc.player==null)return;
        var uuid=mc.player.getUUID();String expected=view==null?"":view.hash();sending=true;
        server.execute(()->{
            try{
                var player=server.getPlayerList().getPlayer(uuid);
                if(player==null)throw new IllegalStateException("角色离线");
                var partner=AICraft.instance.localPartner(player);var desk=partner.engineering;
                if(!op.equals("refresh")&&!expected.equals(desk.hash))throw new IllegalArgumentException("工程已切换，请重新打开");
                if(capture!=null)desk.select(capture,player,build);
                else desk.act(partner,player,op,value);
                var result=desk.view(player);
                mc.execute(()->{
                    sending=false;if(mc.gui.screen()!=this)return;
                    boolean changed=view==null||!result.hash().equals(view.hash())||op.equals("reset")||op.equals("select")||op.equals("history")||op.equals("manual");
                    boolean stage=view==null||!view.stage().equals(result.stage());
                    view=result;order=AICraft.JSON.fromJson(result.order(),ProjectOrder.class);
                    config=AICraft.JSON.fromJson(result.options(),Settings.class);
                    if(changed){search="";filter=sort=scroll=page=0;edited=false;}
                    if(op.equals("prepare")||op.equals("edit")&&value.contains("\"memo\""))edited=false;
                    if(!edited)note=order.memo;
                    error="";ask="";
                    String target=next.equals("auto")?(view.stage().equals("home")?"home":"flow"):next;
                    if(target.equals("flow")&&view.stage().equals("home"))target="home";
                    if(!pane.equals(target)){show(target);}
                    else{if(stage)page=scroll=0;rebuildWidgets();}
                });
            }catch(Exception e){mc.execute(()->{sending=false;error=String.valueOf(e.getMessage());});}
        });
    }
    private String editData(String op,String key,String value){
        var data=new JsonObject();data.addProperty("op",op);data.addProperty("key",key);data.addProperty("value",value);
        if(op.equals("destination")&&value.equals("focus")){
            if(focus==null)throw new IllegalArgumentException("请对准工地箱后重新打开工程");
            data.addProperty("dimension",view.dimension());data.add("pos",AICraft.JSON.toJsonTree(WorldAccess.coords(focus)));
        }
        return data.toString();
    }
    private void edit(String op,String key,String value,String target){send("edit",editData(op,key,value),target);}
    private void confirm(String message,Runnable fn){
        if(ask.equals(message)){ask="";fn.run();}else{ask=message;error=message+" · 再点一次确认";}
    }
    private void run(Runnable fn){
        if(sending)return;
        try{fn.run();}catch(RuntimeException e){error=e instanceof NumberFormatException?"请输入有效整数":String.valueOf(e.getMessage());}
    }
    private final class Tile extends Button {
        final String label;final int style;final ItemStack icon;
        Tile(int x,int y,int width,String text,int style,ItemStack icon,Runnable fn){
            super(x,y,width,18,Component.literal(text),button->run(fn),DEFAULT_NARRATION);
            this.label=text;this.style=style;this.icon=icon;
            if(font.width(text)>width-(icon==null?8:28))setTooltip(Tooltip.create(Component.literal(text)));
        }
        @Override protected void extractContents(GuiGraphicsExtractor g,int mx,int my,float dt){
            int x=getX(),t=getY(),width=getWidth();
            int ink=switch(style){case 1,5->MINT;case 2->RED;case 4->AMBER;case 6->SUB;default->WHITE;};
            int bg=switch(style){case 1,5->0xff22554f;case 2->0xff492e35;case 4->0xff443929;case 3,6->ALT;default->CARD;};
            boolean over=isHoveredOrFocused();
            g.fill(x,t,x+width,t+18,over?0xff365562:bg);
            if(style==5)g.fill(x,t,x+2,t+18,MINT);
            if(style<3)g.fill(x,t+17,x+width,t+18,over?MINT:EDGE);
            int pad=icon==null?4:24;
            if(icon!=null)g.item(icon,x+4,t+1);
            String line=font.plainSubstrByWidth(label,Math.max(1,width-pad-4));
            int dx=style==3||style==5||icon!=null?pad:(width-font.width(line))/2;
            g.text(font,line,x+dx,t+5,ink,false);
        }
    }
    private void btn(int x,int y,int width,String text,int style,Runnable fn){
        addRenderableWidget(new Tile(x,y,width,text,style,null,fn));
    }
    private void item(int top,int width,String id,String label,Runnable fn){
        var stack=BuiltInRegistries.ITEM.getValue(Identifier.parse(id)).getDefaultInstance();
        addRenderableWidget(new Tile(l,top,width,label,3,stack,fn));
    }
    private void text(int x,int y,int width,String s,int c){labels.add(new Label(x,y,Math.max(1,width),s,c));}
    private void row(int top,String[] values,int hot,IntConsumer fn){
        for(int i=0;i<values.length;i++){
            int n=i,start=cw*i/values.length,end=cw*(i+1)/values.length;
            btn(l+start,top,end-start-2,values[i],i==hot?1:0,()->fn.accept(n));
        }
    }
    private void field(int x,int y,int width,String hint,String value,Consumer<String> update){
        var box=addRenderableWidget(new EditBox(font,x,y,width,17,Component.literal(hint)));
        box.setMaxLength(2000);box.setHint(Component.literal(hint));box.setValue(value);
        box.setResponder(s->{ask="";error="";update.accept(s);});
    }
    private void page(int amount){page=Math.clamp(page+amount,0,pages-1);rebuildWidgets();}
    private void list(int start,int bottom,int count,BiConsumer<Integer,Integer> draw){
        int size=Math.max(1,(bottom-start)/20);
        pages=Math.max(1,count-size+1);page=Math.clamp(page,0,pages-1);
        for(int i=0;i<size&&page+i<count;i++)draw.accept(page+i,start+20*i);
    }
    private void main(String label,Runnable fn){btn(r-Math.min(135,cw/3),b,Math.min(135,cw/3),label,1,fn);}
    private void secondary(String label,Runnable fn){
        int width=Math.min(108,cw/3-8);
        btn(r-Math.min(135,cw/3)-width-4,b,width,label,0,fn);
    }
    private void banner(String s){text(l,a+4,cw,s,MINT);}
    private void status(String s){text(l,b-15,cw,s,SUB);}
    private void info(List<String> rows,int top,int bottom){
        var lines=new ArrayList<String>();
        for(String line:rows)for(String segment:line.split("\\R")){
            while(!segment.isEmpty()){
                var part=font.plainSubstrByWidth(segment,cw-8);
                if(part.isEmpty())break;
                lines.add(part);segment=segment.substring(part.length());
            }
        }
        list(top,bottom,lines.size(),(i,t)->text(l+3,t+4,cw-5,lines.get(i),i%2==0?WHITE:SUB));
    }
    private String title(){
        return switch(pane){
            case "choose"->"选择投影";case "manual"->"独立备货";case "prefs"->"工程偏好";
            case "scope"->"取货范围";case "ports"->"仓储与工地";case "defaults"->"物料默认值";case "history"->"历史工程";
            case "starts"->"本次开机授权";case "detail"->"物料详情";case "notes"->"备货备注";case "destination"->"交付位置";
            case "item"->"设置物品";case "build"->"确认施工";case "log"->"执行详情";
            case "flow"->view==null?"工程中心":view.name();default->"工程中心";
        };
    }
    @Override protected void init(){
        labels.clear();pages=1;
        w=Math.min(642,width-12);h=Math.min(409,height-10);x=(width-w)/2;y=(height-h)/2;
        l=x+9;r=x+w-9;cw=r-l;a=y+33;b=y+h-25;
        btn(r-44,y+6,44,"返回",0,this::back);
        if(view==null){banner("读取存档…");return;}
        if(pane.equals("flow")||pane.equals("home"))btn(r-93,y+6,45,"偏好",0,()->{
            if(view.busy()){error="暂停后可修改偏好";return;}
            if(edited)send("edit",editData("memo","",note),"prefs");else show("prefs");
        });
        switch(pane){
            case "choose"->choose();
            case "flow"->flow();
            case "starts"->{
                banner("关闭授权后仍可取用已有库存。");
                var keys=new ArrayList<>(view.starts().keySet());
                list(a+22,b-22,keys.size(),(i,t)->{
                    var id=keys.get(i);boolean enabled=view.starts().get(id);
                    btn(l,t,cw,(enabled?"允许启动    ":"禁止启动    ")+id,enabled?5:3,()->send("toggleStart",id,"starts"));
                });
                main("返回确认",this::back);
            }
            case "detail"->detail();
            case "scope"->scope();
            case "notes"->notes();
            case "destination"->destination();
            case "manual","defaults","item"->catalog();
            case "prefs","ports"->prefs();
            case "log"->{info(view.details(),a,b-20);main("返回工程",this::back);}
            case "build"->build();
            case "history"->history();
            default->home();
        }
        if(pages>1){
            btn(l,b,24,"‹",0,()->page(-1));btn(l+66,b,24,"›",0,()->page(1));
            text(l+26,b+5,40,(page+1)+" / "+pages,SUB);
        }
    }
    @Override public boolean mouseScrolled(double mx,double my,double hor,double amount){
        if(super.mouseScrolled(mx,my,hor,amount))return true;
        if(amount==0||pages==1||mx<l||mx>r||my<a||my>b)return false;page(amount<0?1:-1);return true;
    }
    @Override public void extractBackground(GuiGraphicsExtractor g,int mx,int my,float dt){
        g.fill(0,0,width,height,0xa0070e15);
        g.fill(x+3,y+3,x+w+3,y+h+3,0x99000000);
        g.fill(x,y,x+w,y+h,EDGE);g.fill(x+1,y+1,x+w-1,y+h-1,BG);
        g.fill(x+1,y+1,x+w-1,y+29,CARD);g.fill(x,y,x+2,y+29,MINT);
        g.fill(l,b-21,r,b-20,EDGE);
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float dt){
        super.extractRenderState(g,mx,my,dt);
        g.text(font,"AICRAFT",l,y+11,MINT,false);
        g.text(font,font.plainSubstrByWidth(title(),cw-151),l+51,y+11,WHITE,false);
        for(var line:labels)if(line.y()!=b-15||error.isEmpty())
            g.text(font,font.plainSubstrByWidth(line.text(),line.width()),line.x(),line.y(),line.color(),false);
        if(!error.isEmpty())g.text(font,font.plainSubstrByWidth(error,cw),l,b-15,AMBER,false);
    }

    private void home(){
        row(a,new String[]{"选择投影","独立备货","历史工程"},0,i->{
            if(view.busy()){error="当前工程正在运行";return;}
            show(new String[]{"choose","manual","history"}[i]);
        });
        if(view.hash().isEmpty()&&!view.busy()){
            text(l,a+37,cw,"从 Litematica 开始",MINT);
            info(List.of("在游戏中放好投影，调整方向并启用需要的子区域。","选择投影后核对清单，确认即可备货。","没有投影时也可以直接新建物料单。"),a+51,b-22);
        }else{
            text(l,a+34,cw,"当前工程    /    "+view.blocks()+" 格    ·    "+view.inventories()+" 个容器",MINT);
            btn(l,a+51,cw,view.name()+"    "+view.location(),5,()->show("flow"));
            text(l,a+80,cw,view.status(),WHITE);
            main("打开工程",()->show("flow"));
            if(!view.busy())secondary("新批次",()->confirm("清空本批记录",()->send("reset","","flow")));
        }
        status(view.hash().isEmpty()?view.status():"交付位置    "+view.destination());
    }
    private void choose(){
        text(l,a+4,cw-55,"已启用的投影    ·    "+view.dimension(),MINT);
        btn(r-52,a,52,"刷新",0,()->{listPlacements();page=0;rebuildWidgets();});
        list(a+23,b-22,placements.size(),(i,t)->{
            var row=placements.get(i);
            btn(l,t,cw,row.title(),selected.equals(row.id())?5:3,()->{selected=row.id();rebuildWidgets();});
        });
        status("◆ Litematica 当前选中    ·    使用已放置的方向及子区域");
        secondary("仅备货",()->select(false));main("备货并建造",()->select(true));
    }
    private void history(){
        banner("最近工程    ·    历史快照可备货，施工前需重新选择实时投影");
        list(a+23,b-22,view.history().size(),(i,t)->{
            var h=view.history().get(i);
            btn(l,t,cw,h.title()+"    "+h.position()+"   "+h.dimension()+"   "+h.last(),3,()->send("history",h.id(),"flow"));
        });
        if(view.history().isEmpty())status("还没有保存的工程");
    }
    private void flow(){
        switch(view.stage()){
            case "loading","survey","planning"->{
                banner(view.status());info(List.of("完成后会自动更新。可以关闭窗口，在右上角查看进度。"),a+26,b-22);
                if(view.stage().equals("planning"))main("取消规划",()->send("pause","","flow"));
            }
            case "materials"->materials();
            case "approval"->{
                banner("需要确认    ·    "+view.status());
                info(view.machines(),a+19,b-46);
                int half=view.starts().isEmpty()?cw:cw/2-2;
                btn(l,b-44,half,"返回清单修改备注或材料",0,()->send("draft","","flow"));
                if(!view.starts().isEmpty())btn(l+cw/2,b-44,cw/2,"选择允许启动的机器",4,()->show("starts"));
                if(view.providedConflict()){
                    main("改为我提供",()->edit("provided","","","flow"));
                    status("应用后返回清单核对，不会立即取货。");return;
                }
                status(view.busy()?"现货已保留。仅用库存会结束备货并列出缺口。":"仅用库存将放弃模型提出的临时取货方案");
                if(view.canApprove())main("确认计划并执行",()->send("confirm","","flow"));
                secondary("仅用库存",()->{
                    Runnable fn=()->send("stockOnly","","flow");
                    if(note.isBlank()||view.busy())fn.run();else confirm("本次仅执行清单和来源选项，忽略备注",fn);
                });
            }
            default->progress();
        }
    }
    private String mode(Material m){
        if(m.custom())return "自定义";
        return switch(m.rule()){case "hold"->"待确认";case "none"->"不备货";case "normal"->"冗余";default->"精准";};
    }
    private boolean match(String s){return s.toLowerCase(Locale.ROOT).contains(search.strip().toLowerCase(Locale.ROOT));}
    private void materials(){
        int third=Math.min(cw/4,108),box=cw-third*3-9;
        field(l,a,box,"搜索物品",search,s->search=s);
        btn(l+box+3,a,third,"筛选",0,()->{page=0;rebuildWidgets();});
        btn(r-third*2-3,a,third,new String[]{"全部","建筑材料","填充物","待确认","不备货"}[filter]+"  ›",filter>0?1:0,()->{
            filter=(filter+1)%5;page=0;rebuildWidgets();
        });
        btn(r-third,a,third,new String[]{"默认排序","按需求","按名称","按备货"}[sort]+"  ›",0,()->{sort=(sort+1)%4;page=0;rebuildWidgets();});
        int unit=Math.min(95,cw/5),modeWidth=Math.min(100,cw/4),name=cw-unit*2-modeWidth;
        int start=a+22;
        text(l+3,start,name,"物品   /   详情",SUB);
        text(l+name+5,start,unit,"净需",SUB);text(l+name+unit+5,start,unit,"备货量",MINT);
        text(r-modeWidth+6,start,modeWidth,"方式",SUB);
        var rows=new ArrayList<Material>();
        int held=0;
        for(var m:view.table()){
            if(m.rule().equals("hold")&&m.needed()>0)held++;
            if(!match(m.label()+" "+m.item()))continue;
            if(switch(filter){case 1->m.needed()<=m.fill();case 2->m.fill()==0;case 3->!m.rule().equals("hold");case 4->!m.rule().equals("none");default->false;})continue;
            rows.add(m);
        }
        if(sort==1)rows.sort(Comparator.comparingInt(Material::needed).reversed());
        if(sort==2)rows.sort(Comparator.comparing(Material::label));
        if(sort==3)rows.sort(Comparator.comparingInt(Material::target).reversed());
        list(start+12,b-69,rows.size(),(i,t)->{
            var m=rows.get(i);
            item(t,name-2,m.item(),m.label()+(m.fill()>0?" · 填 "+m.fill():""),()->detail(m));
            text(l+name+5,t+5,unit-6,""+m.needed(),WHITE);
            btn(l+name+unit,t,unit-2,""+m.target(),1,()->detail(m));
            btn(r-modeWidth,t,modeWidth,mode(m)+" ›",m.rule().equals("hold")?4:m.rule().equals("none")?6:0,()->{
                if(m.special()||m.rule().equals("hold")){detail(m);return;}
                edit("mode",m.key(),switch(m.rule()){case "normal"->"exact";case "none"->"normal";default->"none";},"flow");
            });
        });
        row(b-65,new String[]{"全部冗余","全部精准","全不备货","交付 / 施工"},-1,i->{
            if(i==3){show("destination");return;}
            confirm("应用到整单普通材料，保留待确认和特殊项",()->edit("mode","",new String[]{"normal","exact","none"}[i],"flow"));
        });
        int tw=Math.min(105,cw/4);
        field(l,b-43,cw-tw-4,"备注，例如优先从全物品取货",note,s->{note=s;edited=true;});
        btn(r-tw,b-44,tw,"备注与来源",0,()->show("notes"));
        status(rows.size()+" 种   ·   待确认 "+held+"   ·   交付 "+view.destination()+"    "+view.status());
        if(view.blocks()>0)secondary(order.construct?order.automatic?"备齐自动建造 ›":"备货并建造 ›":"仅备货 ›",()->edit("construct","","","flow"));
        int pending=held;
        main("确认备货",()->{
            if(pending>0){search="";page=0;filter=3;error="请点开待确认材料，选择备货方式";rebuildWidgets();return;}
            var data=new JsonObject();data.addProperty("memo",note);
            send("prepare",data.toString(),"flow");
        });
    }
    private void detail(Material m){
        key=m.key();amount=""+m.target();send("inspect",key,"detail");
    }
    private void detail(){
        var m=view.table().stream().filter(row->row.key().equals(key)).findFirst().orElse(null);
        if(m==null)return;
        item(a,cw,m.item(),m.label()+"   ·   需 "+m.needed()+"   ·   备 "+m.target()+"   ·   填充 "+m.fill(),()->send("inspect",key,"detail"));
        row(a+21,new String[]{"向上冗余","精准","不备货"},m.rule().equals("normal")?0:m.rule().equals("none")?2:m.rule().equals("hold")?-1:1,
            i->edit("mode",key,new String[]{"normal","exact","none"}[i],"flow"));
        field(l,a+43,cw/2-2,"数量",amount,v->amount=v);
        btn(l+cw/2,a+42,cw/2,"指定备货数量",1,()->edit("amount",key,amount,"flow"));
        row(a+63,new String[]{"自动放置","人工放置","忽略"},List.of("auto","manual","ignore").indexOf(m.build()),
            i->edit("build",key,new String[]{"auto","manual","ignore"}[i],"detail"));
        int top=a+85;
        if(m.special()){
            btn(l,top,cw,order.released.contains(key)?"撤回特殊取货授权":"特殊物品 · 允许取货并保留母方块",4,
                ()->confirm("调整本工程的特殊物品授权",()->edit("release",key,"","detail")));
            top+=21;
        }
        var lines=new ArrayList<String>();
        lines.add("堆叠 "+m.stack()+"   ·   "+m.item()+"   ·   余量 "+Math.max(0,m.target()-m.needed()));
        if(view.details().size()>1)lines.addAll(view.details().subList(1,view.details().size()));
        info(lines,top,b-20);
        status("不备货仍可用玩家提供的物品施工。忽略会同时跳过备货。");
        main("返回清单",this::back);
    }
    private void notes(){
        row(a,new String[]{"自主规划","仅用库存","仅仓库"},List.of("auto","stock","warehouse").indexOf(order.source),
            i->edit("source","",new String[]{"auto","stock","warehouse"}[i],"notes"));
        text(l,a+26,cw,"本次要求    ·    可填写取货优先级、保留量或允许启动的机器",SUB);
        var edit=addRenderableWidget(MultiLineEditBox.builder().setX(l).setY(a+41).setShowDecorations(false)
                .build(font,cw,b-a-69,Component.literal("备货备注")));
        edit.setCharacterLimit(2000);edit.setValue(note);edit.setValueListener(s->{note=s;edited=true;});
        status(order.source.equals("warehouse")?"仅仓库 · 登记货源仍受禁用区和允许区限制":"存档取货范围 · "+config.scope.label());
        secondary("取货范围",this::openScope);
        main("保存备注",()->send("edit",editData("memo","",note),"flow"));
    }
    private void destination(){
        banner("交付至    "+view.destination());
        btn(l,a+22,cw,"使用已登记的工地箱",0,()->edit("destination","","default","flow"));
        btn(l,a+44,cw,"准星所指箱子    "+(focus==null?"请先对准容器":focus.toShortString()),0,()->edit("destination","","focus","flow"));
        btn(l,a+66,cw,"暂存在机器人背包",0,()->edit("destination","","pack","flow"));
        if(view.blocks()>0)btn(l,a+88,cw,"普通建筑备齐后自动施工     "+(order.automatic?"开启":"关闭"),order.automatic?1:0,()->edit("automatic","","","destination"));
        status("含敏感组件或容器填充的工程仍需手动确认施工。");
    }

    private void progress(){
        boolean active=view.busy(),supply=view.stage().equals("supply");
        String name=switch(view.stage()){
            case "ready"->"备货完成";case "short"->"备货有缺口";case "done"->"已完成";case "review"->"待复核";
            case "supply"->"正在备货";case "build"->"正在施工";case "verify"->"现场核对";default->"已暂停";};
        banner(name+"    "+(active&&view.total()>0?(100L*view.done()/view.total())+"%  "+view.done()+" / "+view.total()+"    ":"")+view.status());
        int u=Math.min(100,cw/5);
        text(l,a+22,cw-3*u,"物料",SUB);text(r-3*u,a+22,u,"目标",SUB);
        text(r-2*u,a+22,u,"已备",MINT);text(r-u,a+22,u,"状态",SUB);
        var rows=new ArrayList<>(view.table());
        if(!active&&view.stage().equals("short"))
            rows.sort(Comparator.comparingInt(m->m.target()>m.shipped()?0:1));
        list(a+35,b-45,rows.size(),(i,t)->{
            var m=rows.get(i);
            item(t,cw-u*3-3,m.item(),m.label(),()->{
                if(!active)send("inspect",m.key(),"log");
            });
            text(r-3*u,t+5,u,""+m.target(),WHITE);
            text(r-2*u,t+5,u,""+m.shipped(),MINT);
            String state=m.target()==0?m.needed()==0?"已满足":m.build().equals("ignore")?"忽略":"玩家提供":
                m.shipped()>=m.target()?"已备齐":supply?"准备中":m.issue().contains("交付箱")?"交付受阻":"缺 "+(m.target()-m.shipped());
            text(r-u,t+5,u,state,m.shipped()>=m.target()?SUB:AMBER);
        });
        status(view.stage().equals("short")?"缺料已置顶 · 点物料查看原因和货源":"交付    "+view.destination()+"    ·    "+view.blocks()+" 格    "+view.location());
        if(active){
            btn(l,b-44,cw,"暂停并补充要求",0,()->send("pause","","notes"));
            main("暂停工程",()->send("pause","","flow"));
        }else{
            row(b-44,new String[]{"修改清单","执行详情","新批次","完成归档"},-1,i->{
                if(i==0)send("draft","","flow");
                else if(i==1)send("refresh","","log");
                else if(i==2)confirm("清空当前批次记录",()->send("reset","","flow"));
                else send("finish","","home");
            });
            if(view.blocks()>0){
                secondary("现场复核",()->send("schematic.verify","","flow"));
                main(view.valid()?"确认施工":"重新选择投影",()->show(view.valid()?"build":"choose"));
            }else main("返回中心",()->show("home"));
        }
    }
    private void build(){
        banner(view.location()+"  ·  "+view.blocks()+" 格");
        btn(l,a+22,cw,"按原槽位装填 "+view.inventories()+" 个容器    "+(order.fill?"开启":"关闭"),order.fill?4:0,
                ()->send("editBuild",editData("fill","",""),"build"));
        btn(l,a+43,cw,"侦测器、红石块等敏感组件    "+(order.sensitive?"允许放置":"人工放置"),order.sensitive?4:0,
                ()->send("editBuild",editData("sensitive","",""),"build"));
        info(List.of("逐层精准放置，每刻最多一次。已存在的异物留给玩家处理。","装填或放置敏感组件前请隔离输入、输出与启动信号。",
            "开工前请备好玩家提供的材料。施工补货沿用已批准的货源与加工方案。"),a+67,b-20);
        status(view.status());
        main("开始建造",()->send("build","","flow"));
    }
    private void historyItem(String id){
        key=id;previous=pane;amount=""+manual.getOrDefault(id,1);
        reserve=""+config.reserve.getOrDefault(id,0);batch=""+config.replenish.getOrDefault(id,0);
        scroll=page;show("item");
    }
    private void catalog(){
        if(pane.equals("item")){
            var stack=BuiltInRegistries.ITEM.getValue(Identifier.parse(key)).getDefaultInstance();
            item(a,cw,key,stack.getHoverName().getString()+"   "+key,this::back);
            if(previous.equals("manual")){
                text(l,a+30,76,"所需数量",SUB);
                field(l+80,a+26,cw-80,"数量",amount,s->amount=s);
                main("添加至清单",()->{
                    int n=Integer.parseInt(amount);
                    if(n<=0||n>100000000)throw new IllegalArgumentException("请输入 1 到 1 亿的数量");
                    manual.put(key,n);show("manual");
                });
                secondary("移除",()->{manual.remove(key);show("manual");});
            }else{
                text(l,a+30,86,"货源最低保留",SUB);field(l+91,a+25,cw-91,"件数",reserve,s->reserve=s);
                text(l,a+52,86,"生产批量",SUB);field(l+91,a+47,cw-91,"件数",batch,s->batch=s);
                text(l,a+76,cw,"选择默认方式并保存",MINT);
                row(a+93,new String[]{"冗余","精准","待确认","忽略"},List.of("normal","exact","hold","skip").indexOf(config.rules.getOrDefault(key,"")),
                        i->send("rule",key+" "+new String[]{"normal","exact","hold","skip"}[i]+" "+Integer.parseInt(reserve)+" "+Integer.parseInt(batch),"defaults"));
            }
            return;
        }
        if(items.isEmpty())for(var item:BuiltInRegistries.ITEM)if(item!=Items.AIR)items.add(item);
        field(l,a,cw-60,"输入物品名或 ID",search,s->search=s);
        btn(r-56,a,56,"搜索",0,()->{page=0;rebuildWidgets();});
        boolean list=pane.equals("manual");
        var found=new ArrayList<Item>();
        for(var item:items){
            String id=BuiltInRegistries.ITEM.getKey(item).toString();
            if(!match(id+" "+item.getDefaultInstance().getHoverName().getString()))continue;
            if(list&&manual.containsKey(id))found.addFirst(item);else found.add(item);
        }
        list(a+23,b-22,found.size(),(i,t)->{
            var item=found.get(i);String id=BuiltInRegistries.ITEM.getKey(item).toString();
            String suffix=list&&manual.containsKey(id)?"    × "+manual.get(id):"    "+id;
            item(t,cw,id,item.getDefaultInstance().getHoverName().getString()+suffix,()->historyItem(id));
        });
        status(list?"已选 "+manual.size()+" 种    ·    点击物品填写数量":"按物品设置保留数量、生产批量及默认策略");
        if(list)main("核对清单",()->send("manual",AICraft.JSON.toJson(manual),"flow"));
    }
    private void openScope(){
        scopeBack=pane;radius=""+config.scope.radius;
        corners=focus==null?"":focus.toShortString().replace(",","")+" ";
        show("scope");
    }
    private void importAreas(String action){
        var list=LiveSelection.read(true);
        String lines=String.join("\n",list.stream().map(box->action+" "+box.coordinates()).toList());
        confirm("添加 "+list.size()+" 个选框",()->send("scope",lines,"scope"));
    }
    private void importPorts(){
        var boxes=new JsonArray();
        for(var box:LiveSelection.read(true))boxes.add(AICraft.JSON.toJsonTree(Map.of("a",Warehouse.xyz(box.a()),"b",Warehouse.xyz(box.b()))));
        String data=AICraft.JSON.toJson(Map.of("type",stock,"boxes",boxes,"wait",Integer.parseInt(wait),"keep",Integer.parseInt(reserve)));
        confirm("批量登记选区内的容器",()->send("portsBox",data,"ports"));
    }
    private void scope(){
        var rules=config.scope;
        row(a,new String[]{"附近及已知货源","仅登记点","仅允许区"},SupplyScope.MODES.indexOf(rules.mode),
                i->send("scope","mode "+SupplyScope.MODES.get(i),"scope"));
        text(l,a+27,cw-145,"附近搜索半径 · 1 至 64 格",SUB);
        field(r-140,a+23,65,"格",radius,s->radius=s);
        btn(r-71,a+22,71,"保存半径",0,()->send("scope","radius "+radius,"scope"));
        text(l,a+48,cw,"当前维度 "+view.dimension()+" · 输入两个角点，含边界",SUB);
        field(l,a+62,cw-104,"x1 y1 z1 x2 y2 z2",corners,s->corners=s);
        btn(r-100,a+61,48,"允许",1,()->send("scope","allow "+corners,"scope"));
        btn(r-50,a+61,50,"禁用",2,()->send("scope","deny "+corners,"scope"));
        row(a+83,new String[]{"投影选区加为允许区","投影选区加为禁用区"},-1,i->importAreas(i==0?"allow":"deny"));
        list(a+105,b-22,rules.areas.size(),(i,t)->{
            text(l,t+5,cw-50,rules.areas.get(i).label(),WHITE);
            btn(r-46,t,46,"移除",2,()->confirm("移除此区域",()->send("scope","remove "+i,"scope")));
        });
        status(rules.mode.equals("areas")&&rules.areas.stream().noneMatch(z->!z.deny())?
                "尚无允许区，所有外部货源均已禁用":"存档生效 · 禁用区优先 · 工地交付箱单独设置");
    }
    private void prefs(){
        if(pane.equals("ports")){
            var types=List.of("stock","bulk","loose","site","furnace");
            row(a,new String[]{"仓库","满盒","散货","工地","熔炉"},types.indexOf(stock),i->{
                stock=types.get(i);wait=stock.equals("bulk")?"1400":"120";rebuildWidgets();
            });
            int unit=cw/4;
            text(l,a+28,unit,"等候刻数",SUB);field(l+unit,a+23,unit-5,"刻",wait,v->wait=v);
            text(l+unit*2,a+28,unit,"保留数量",SUB);field(l+unit*3,a+23,unit-2,"数量",reserve,s->reserve=s);
            btn(l,a+45,cw/2-2,"登记准星位置    "+(focus==null?"请对准容器":focus.toShortString()),1,()->{
                if(focus==null)throw new IllegalArgumentException("请对准容器重新打开");
                send("port",stock+" "+focus.toShortString().replace(",","")+" "+Integer.parseInt(wait)+" "+Integer.parseInt(reserve),"ports");
            });
            btn(l+cw/2,a+45,cw/2,"批量登记投影选区",0,this::importPorts);
            list(a+68,b-22,view.ports().size(),(i,t)->{
                text(l,t+5,cw-50,view.ports().get(i),WHITE);
                btn(r-46,t,46,"移除",2,()->confirm("移除此位置",()->send("remove",""+i,"ports")));
            });
            status("满盒口按盒保留，其他货源按件保留。工地箱用于交付。");
            return;
        }
        row(a,new String[]{"仓储与工地","物料默认值","取货范围"},-1,i->{reserve="0";if(i==2)openScope();else show(i==0?"ports":"defaults");});
        var opts=JsonParser.parseString(view.options()).getAsJsonObject();
        String[] flags={"difference","exact","spare","flight","split","fill","sensitive"};
        String[] labels={"扣除已有材料","默认精准","少量加备","鞘翅飞掠","拆满盒补散货","默认按槽填充","默认敏感组件"};
        for(int i=0;i<flags.length;i++){
            String f=flags[i];
            boolean on=!f.equals("spare")&&opts.get(f).getAsBoolean();
            String val=f.equals("spare")?"+"+opts.get(f).getAsInt():on?"开":"关";
            btn(l+(i%2)*(cw/2),a+26+21*(i/2),cw/2-2,labels[i]+"   "+val,on?1:0,()->send("switch",f,"prefs"));
        }
        status("存档偏好   ·   装填与敏感选项作为新工程的默认值");
    }
}
