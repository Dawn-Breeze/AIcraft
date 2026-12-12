package dev.aicraft.v1;

import com.google.gson.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import net.fabricmc.api.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import static dev.aicraft.v1.PrintBlueprint.*;

@Environment(EnvType.CLIENT)
public final class ProjectScreen extends Screen {
    private static final String[] TABS={"原理图","材料","物流","生产","复核","设置"};
    private static final String[] FLAGS={"fill","sensitive","flight","split","exact","difference","spare"};
    private static final String[] LABELS={"按槽实装（先隔离机器）","敏感组件","鞘翅飞掠","拆满盒补散货","精确备货","现场差量","小量加备"};
    private static final int WHITE=0xffeaf3f3,MUTED=0xffacc3cd,ACCENT=0xff7fe3ce,GOLD=0xffffcc75;
    private final List<String> files=new ArrayList<>();
    private ProjectDesk.View view;
    private int tab,page,left,w,base,limit,ticks;
    private boolean sending;
    private String error="",origin="",region="",port="",rule="",custom="";
    private int rot,mirror;
    private ProjectScreen(){super(Component.literal("AICraft · 工程控制台"));}
    private Screen parent;
    @Override public void onClose(){minecraft.gui.setScreen(parent);}
    public static void open(){open(null);}
    static void open(Screen parent){
        var client=Minecraft.getInstance();
        client.execute(()->{
            if(!client.hasSingleplayerServer()||client.player==null)return;
            var ui=new ProjectScreen();ui.parent=parent;
            ui.origin=client.player.blockPosition().toShortString().replace(",","");
            ui.listFiles();
            client.gui.setScreen(ui);ui.send("refresh","");
        });
    }
    private void listFiles(){
        files.clear();
        try{
            var root=ProjectDesk.library();Files.createDirectories(root);
            try(var paths=Files.walk(root,5)){
                paths.filter(p->Files.isRegularFile(p)&&p.toString().endsWith(".litematic"))
                    .map(root::relativize).map(Path::toString).sorted().limit(4096).forEach(files::add);
            }
        }catch(Exception e){error=e.getMessage();}
    }
    private void send(String action,String value){
        if(sending)return;
        var client=Minecraft.getInstance();var server=client.getSingleplayerServer();
        if(server==null||client.player==null){error="仅限未公开的单人存档";return;}
        var owner=client.player.getUUID();sending=true;
        server.execute(()->{
            try{
                var player=server.getPlayerList().getPlayer(owner);
                if(player==null)throw new IllegalStateException("角色已离线");
                var partner=AICraft.instance.localPartner(player);
                partner.engineering.act(partner,player,action,value);
                var next=partner.engineering.view(player);
                client.execute(()->{
                    sending=false;
                    boolean refresh=action.equals("refresh");
                    boolean changed=view==null||view.busy()!=next.busy()||!view.status().equals(next.status());
                    view=next;
                    if(!refresh)error="";
                    if(client.gui.screen()==this&&(!refresh||changed))rebuildWidgets();
                });
            }catch(Exception e){client.execute(()->{sending=false;error=String.valueOf(e.getMessage());});}
        });
    }
    private static Object call(Object obj,String method)throws ReflectiveOperationException{
        return obj.getClass().getMethod(method).invoke(obj);
    }
    private static Transform transform(Object obj,String name,boolean main)throws ReflectiveOperationException{
        var p=(BlockPos)call(obj,name);
        boolean enabled=main||(boolean)call(obj,"isEnabled");
        return new Transform(p.getX(),p.getY(),p.getZ(),((Enum<?>)call(obj,"getRotation")).name(),
                ((Enum<?>)call(obj,"getMirror")).name(),enabled);
    }
    // Optional adapter: no Litematica classes on the mod's mandatory classpath.
    private void selected(){
        if(view==null)return;
        try{
            var manager=Class.forName("fi.dy.masa.litematica.data.DataManager").getMethod("getSchematicPlacementManager").invoke(null);
            var placement=call(manager,"getSelectedSchematicPlacement");
            if(placement==null){error="请先在 Litematica 中选中已保存的投影";return;}
            var file=(Path)call(placement,"getSchematicFile");
            var sub=new TreeMap<String,Transform>();
            for(var entry:(Collection<?>)call(placement,"getAllSubRegionsPlacements"))
                sub.put((String)call(entry,"getName"),transform(entry,"getPos",false));
            String relative=ProjectDesk.library().toRealPath().relativize(file.toRealPath()).toString();
            submit(new Spec(relative,view.dimension(),transform(placement,"getOrigin",true),sub,region.strip()));
        }catch(Exception|LinkageError e){error="选中投影读取失败，请使用文件导入 · "+e.getClass().getSimpleName();}
    }
    private void submit(Spec spec){tab=1;page=0;send("load",AICraft.JSON.toJson(spec));rebuildWidgets();}
    private void load(String path){
        if(view==null)return;
        try{
            var s=origin.trim().split("[,， ]+");
            if(s.length!=3)throw new IllegalArgumentException();
            var t=new Transform(Integer.parseInt(s[0]),Integer.parseInt(s[1]),Integer.parseInt(s[2]),
                    net.minecraft.world.level.block.Rotation.values()[rot].name(),net.minecraft.world.level.block.Mirror.values()[mirror].name(),true);
            submit(new Spec(path,view.dimension(),t,Map.of(),region.trim()));
        }catch(RuntimeException e){error="原点格式为 x y z";}
    }
    private static final int DARK=0xff102029,SOFT=0xff1c303b,EDGE=0xff34515c,TEAL=0xff275f59;
    private final class Tile extends Button {
        final String label;
        final int index;
        final ItemStack icon;
        Tile(String s,int x,int y,int width,Runnable on,int idx){
            super(x,y,width,18,Component.literal(s),unused->on.run(),DEFAULT_NARRATION);
            label=s;index=idx;
            icon=index>=0&&tab==1?BuiltInRegistries.ITEM.getValue(Identifier.parse(view.table().get(idx).item())).getDefaultInstance():ItemStack.EMPTY;
            if(font.width(s)>width-12||idx>=0)setTooltip(Tooltip.create(Component.literal(s)));
        }
        @Override protected void extractContents(GuiGraphicsExtractor g,int mx,int my,float dt){
            int x=getX(),y=getY(),w=getWidth();
            boolean over=isHoveredOrFocused();
            boolean activeTab=y==30&&label.equals(TABS[tab]);
            boolean hot=label.startsWith("确认生产")||label.startsWith("规划")||label.startsWith("读取已保存")||label.endsWith("  开");
            boolean warning=label.contains("暂停")||label.equals("移除")||label.startsWith("新批次");
            int ink=warning?0xffffac98:activeTab||hot?ACCENT:WHITE;
            int bg=over?0xff345765:activeTab||hot?TEAL:warning?0xff422f33:index>=0&&index%2==1?0xff182831:SOFT;
            g.fill(x,y,x+w,y+18,bg);
            g.fill(x,y+17,x+w,y+18,over||activeTab?ACCENT:EDGE);
            if(index>=0){
                int tone=label.startsWith("开机")||label.startsWith("人工")||label.contains("冲突")?GOLD:ACCENT;
                if(tab==1){
                    var mat=view.table().get(index);
                    tone=mat.rule().equals("hold")?GOLD:mat.rule().equals("skip")?MUTED:ACCENT;
                    g.item(icon,x+4,y+1);
                    int unit=Math.min(72,w/8);
                    int divider=x+w-5*unit;
                    g.text(font,font.plainSubstrByWidth(mat.label(),divider-x-25),x+25,y+5,tone,false);
                    int[] amounts={mat.needed(),mat.target(),mat.fill(),mat.shipped(),mat.lost()};
                    for(int i=0;i<5;i++){
                        String text=font.plainSubstrByWidth(Integer.toString(amounts[i]),unit-2);
                        int color=i==4&&amounts[i]>0?0xffffac98:i==1?ACCENT:i==2?GOLD:amounts[i]==0?0xff78939b:WHITE;
                        g.text(font,text,divider+(i+1)*unit-5-font.width(text),y+5,color,false);
                    }
                    if(mat.target()>0&&mat.shipped()>0)g.fill(x+23,y+16,x+23+(int)((long)(divider-x-24)*
                            Math.min(mat.shipped(),mat.target())/mat.target()),y+17,ACCENT);
                }else{
                    String no=Integer.toString(index+1);
                    g.text(font,no,x+6,y+5,MUTED,false);
                    int offset=Math.max(25,font.width(no)+10);
                    g.text(font,font.plainSubstrByWidth(label,w-offset-7),x+offset,y+5,tone==GOLD?GOLD:WHITE,false);
                }
                g.fill(x,y+2,x+2,y+16,tone);
            }else{
                var text=font.plainSubstrByWidth(label,Math.max(1,w-6));
                g.text(font,text,x+(w-font.width(text))/2,y+5,ink,false);
            }
        }
    }
    private void btn(String s,int x,int y,int width,Runnable command){
        addRenderableWidget(new Tile(s,x,y,width,command,-1));
    }
    private void row(int y,String[] names,java.util.function.IntConsumer action){
        int cell=w/names.length;
        for(int i=0;i<names.length;i++){int n=i;btn(names[i],left+cell*i,y,cell-2,()->action.accept(n));}
    }
    private void field(int x,int y,int width,String hint,String text,Consumer<String> store){
        var edit=addRenderableWidget(new EditBox(font,x,y,width,17,Component.literal(hint)));
        edit.setMaxLength(4096);edit.setHint(Component.literal(hint));edit.setValue(text);edit.setResponder(store);
    }
    private void change(int n){
        if(n==4&&tab!=4&&view!=null&&!sending)error="";
        tab=n;page=0;error="";rebuildWidgets();
    }
    private void propose(String op){change(3);send(op,"");}
    private void manual(){
        try{
            var items=new JsonObject();
            for(String entry:custom.split("[,，]")){
                var parts=entry.strip().split("=");
                items.addProperty(parts[0].strip(),Integer.parseInt(parts[1].strip()));
            }
            send("manual",items.toString());change(1);
        }catch(Exception e){error="格式示例 stone=128,glass=100";}
    }
    private List<String> entries(){
        if(view==null)return List.of();
        return switch(tab){
            case 0->files;
            case 1->view.materials();
            case 2->view.ports();
            case 3->view.machines();
            case 4->view.details();
            default->List.of();
        };
    }
    @Override protected void init(){
        w=Math.min(580,width-24);left=(width-w)/2;
        row(30,TABS,i->{change(i);if(i==4)send("refresh","");});
        base=76;
        if(tab==0){
            row(52,new String[]{"读取已保存投影","上次工程","刷新文件"},i->{
                if(i==0)selected();else if(i==1)send("last","");else{listFiles();page=0;rebuildWidgets();}
            });
            field(left,74,w/3-4,"原点 x y z",origin,s->origin=s);
            field(left+w/3,74,w/3-5,"子区名（可空）",region,s->region=s);
            btn("旋转 "+rot*90+"°",left+2*w/3,74,w/6-2,()->{rot=(rot+1)%4;rebuildWidgets();});
            btn(new String[]{"无镜像","左右镜像","前后镜像"}[mirror],left+5*w/6,74,w/6-2,()->{mirror=(mirror+1)%3;rebuildWidgets();});
            field(left,96,w-82,"独立备货 stone=128,glass=100",custom,s->custom=s);
            btn("新建物料单",left+w-78,96,76,this::manual);base=119;
        }else if(tab==1){
            row(52,new String[]{"规划备货","规划打印","比对现场"},i->{
                if(i==2){change(4);send("schematic.verify","");}else propose(i==0?"supply.prepare":"schematic.print");
            });
            field(left,75,w-75,"例 bedrock allow 1 或 stone normal 0 17280",rule,s->rule=s);
            btn("保存策略",left+w-72,75,70,()->send("rule",rule));base=111;
        }else if(tab==2){
            field(left,52,w-75,"类型 x y z [等待刻] [保留量]",port,s->port=s);
            btn("保存端口",left+w-72,52,70,()->send("port",port));
            row(74,new String[]{"工地","仓库","满盒","散货","熔炉"},i->{
                var mc=Minecraft.getInstance();
                var p=mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit?hit.getBlockPos():mc.player.blockPosition();
                port=new String[]{"site","stock","bulk","loose","furnace"}[i]+" "+p.toShortString().replace(",","");
                rebuildWidgets();
            });base=97;
        }else if(tab==3){
            row(52,new String[]{"确认生产并执行","仅用库存执行","取消 / 暂停"},i->send(new String[]{"confirm","stockOnly","pause"}[i],""));
        }else if(tab==4){
            row(52,new String[]{"刷新","现场复核","暂停"},i->send(new String[]{"refresh","schematic.verify","pause"}[i],""));
        }else{
            var cfg=view==null?new JsonObject():JsonParser.parseString(view.options()).getAsJsonObject();
            for(int i=0;i<FLAGS.length;i++){
                String f=FLAGS[i];var v=cfg.get(f);
                String value=v==null?"…":f.equals("spare")?"+"+v.getAsInt():v.getAsBoolean()?"开":"关";
                btn(LABELS[i]+"  "+value,left+(i%2)*(w/2),53+21*(i/2),w/2-2,()->send("switch",f));
            }
            btn("模型设置",left+w/2,116,w/2-2,()->ControlScreen.open("model",this));
            btn("新批次 · 清空当前交付记录",left,137,w-2,()->{
                if(error.equals("再次点击开始新批次"))send("reset","");else error="再次点击开始新批次";
            });
        }
        limit=Math.max(1,(height-63-base)/20);
        var rows=entries();
        page=Math.min(page,Math.max(0,(rows.size()-1)/limit));
        for(int i=0;i<limit&&page*limit+i<rows.size();i++){
            int idx=page*limit+i;String val=rows.get(idx);
            addRenderableWidget(new Tile(val,left,base+i*20,w-(tab==2?46:2),()->{
                if(tab==0)load(val);
                else if(tab==1){
                    var m=view.table().get(idx);
                    rule=shortId(m.item())+" "+(m.rule().equals("mother")?"allow":m.rule());
                    change(4);send("inspect",m.key());
                }else error=val;
            },idx));
            if(tab==2)btn("移除",left+w-44,base+i*20,42,()->send("remove",""+idx));
        }
        row(height-25,new String[]{"上一页",(page+1)+" / "+Math.max(1,(rows.size()+limit-1)/limit),"下一页","暂停工程",parent==null?"关闭":"返回"},i->{
            if(i==0)page=Math.max(0,page-1);else if(i==2)page++;else if(i==3)send("pause","");else if(i==4){onClose();return;}
            rebuildWidgets();
        });
    }
    @Override public boolean mouseScrolled(double x,double y,double horizontal,double vertical){
        if(vertical==0)return false;
        page=Math.max(0,page+(vertical<0?1:-1));rebuildWidgets();return true;
    }
    @Override public boolean isPauseScreen(){return false;}
    @Override public void tick(){
        super.tick();
        if(++ticks%20==0&&(view==null||view.busy()))send("refresh","");
    }
    @Override public void extractBackground(GuiGraphicsExtractor g,int mx,int my,float dt){
        g.fill(0,0,width,height,0xbe081016);
        g.fill(left-6,6,left+w+8,height-1,0x80030609);
        g.fill(left-8,3,left+w+6,height-4,EDGE);
        g.fill(left-7,4,left+w+5,height-5,DARK);
        g.fill(left-7,4,left+w+5,27,0xff192e38);
        g.fill(left-7,4,left-5,27,ACCENT);
        g.fill(left,height-61,left+w-2,height-60,EDGE);
        if(tab!=5&&entries().isEmpty()&&height-base>85){
            String label=view==null?"正在读取存档":switch(tab){
                case 0->"schematics 目录中没有 .litematic 文件";
                case 1->"导入投影或新建独立物料单";
                case 2->"准星指向目标容器，选择类型后保存";
                case 3->"在材料页发起备货或打印计划";
                default->"暂无复核记录";
            };
            g.centeredText(font,Component.literal(label),width/2,(base+height-64)/2-4,MUTED);
        }
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float dt){
        super.extractRenderState(g,mx,my,dt);
        for(int i=0;i<3;i++)for(int j=0;j<3;j++){
            int x=left+2+i*5,y=9+j*5;
            g.fill(x,y,x+4,y+4,i+j==2?ACCENT:i+j<2?0xff46707a:0xff3c9888);
        }
        g.text(font,"AICRAFT",left+22,12,ACCENT,false);
        String stats=view==null?"3.7":view.blocks()+" 格  /  "+view.inventories()+" 容器";
        int sw=Math.min(w/3,font.width(stats));
        g.text(font,font.plainSubstrByWidth(stats,sw),left+w-sw-3,12,MUTED,false);
        g.text(font,font.plainSubstrByWidth(view==null?"连接存档…":view.name(),w-sw-93),left+76,12,WHITE,false);
        if(tab==1){
            int unit=Math.min(72,(w-2)/8);
            g.text(font,"物料 / 查库存",left+5,98,MUTED,false);
            String[] cols={"净需","备货","填充","交付","损耗"};
            for(int i=0;i<5;i++)g.text(font,cols[i],left+w-7-(4-i)*unit-font.width(cols[i]),98,i==1?ACCENT:MUTED,false);
        }
        var frame=ProjectOverlay.frame();
        if(frame!=null&&frame.total()>0)
            g.fill(left,height-61,left+(int)((long)(w-2)*frame.done()/frame.total()),height-59,ACCENT);
        if(tab==5&&view!=null&&height>240)g.text(font,font.plainSubstrByWidth(view.rules(),w-8),left+3,163,MUTED,false);
        String hint=switch(tab){
            case 0->"点击文件导入 · 实例 schematics 目录 · 选中投影需先保存文件";
            case 1->"点物品查库存 · normal 常规 / exact 精确 / hold 待定 / allow 特殊 / skip 跳过";
            case 2->"准星对准箱子后点击类型 · 满盒保留按盒，其余按件";
            case 3->"请核对所有拟开机和工序 · 仅库存不会开机或加工";
            case 4->"记录含坐标及原图槽位 · 机器功能仍需人工验收";
            default->"实装须先隔离机器 · 敏感组件可能触发红石更新";
        };
        g.text(font,font.plainSubstrByWidth(view==null?"":view.status(),w),left,height-55,ACCENT);
        g.text(font,font.plainSubstrByWidth(error.isEmpty()?hint:error,w),left,height-40,error.isEmpty()?MUTED:GOLD);
    }
}
