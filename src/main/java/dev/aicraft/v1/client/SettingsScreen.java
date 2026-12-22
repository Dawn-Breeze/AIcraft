package dev.aicraft.v1.client;

import dev.aicraft.v1.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import static com.mojang.blaze3d.platform.InputConstants.*;
import static dev.aicraft.v1.client.UiOptions.*;

/** Local settings use native widgets. The two world editors keep their original submit semantics. */
public final class SettingsScreen extends Screen implements PanelSession.Panel {
    private static final int STEP=23;
    private record Editor(UiOption own,UiOption shown,EditBox box,String original){}
    private final List<Editor> editors=new ArrayList<>();
    private final List<UiOption> visible=new ArrayList<>();
    private final Screen parent;
    private int tab,top,left,control,scroll,capacity,max;
    private String filter="",message="";
    private EditBox search;
    private UiOption capture;
    private final Set<String> chord=new LinkedHashSet<>();
    private boolean dragging;

    public SettingsScreen(){this(null);}
    public SettingsScreen(Screen parent){super(Component.literal(PanelTabs.SETTINGS));this.parent=parent;}
    @Override public boolean isPauseScreen(){return false;}
    public static List<String> tabs(){return List.of(TABS);}
    public static String hudLabel(){return "信息显示  "+HUD.display();}
    public static void toggleHud(){HUD.toggleBooleanValue();UiOptions.save();}
    public void openTab(int next){
        var mc=Minecraft.getInstance();
        commit();cancelCapture();
        if(next==1||next==2){
            ControlScreen.open(next==1?"body":"model",this);
        }else{
            tab=next;filter="";scroll=0;
            if(mc.gui.screen()==this)rebuildWidgets();else mc.gui.setScreen(this);
        }
    }
    private void commit(){
        if(capture==null)message="";
        for(var e:editors){
            String text=e.box.getValue();
            if(e.original.equals(text))continue;
            if(e.shown.parse(text))MiniLink.commit(e.own,e.shown);
            else message=e.own.label+" 无效，已保留原值";
        }
        editors.clear();
        UiOptions.save();
    }
    private void refresh(){commit();rebuildWidgets();}
    @Override public void removed(){commit();cancelCapture();dragging=false;super.removed();}
    @Override public void onClose(){minecraft.gui.setScreen(parent);}
    private PanelButton button(int x,int y,int w,String label,Runnable run){
        return addRenderableWidget(new PanelButton(x,y,w,20,label,0,null,run));
    }
    private void describe(AbstractWidget widget,UiOption option){
        String hint=option.hint;
        if(option.kind==UiOption.Kind.INTEGER||option.kind==UiOption.Kind.DECIMAL)
            hint+="  ("+option.min+" – "+option.max+")";
        if(option.kind==UiOption.Kind.COLOR)hint+="  #AARRGGBB";
        widget.setTooltip(Tooltip.create(Component.literal(hint)));
    }
    @Override protected void init(){
        if(!editors.isEmpty())commit();
        visible.clear();
        button(width-56,4,44,"返回",this::onClose);
        int y=PanelTabs.layout(font,width,26,tabs(),(i,label,x,row,w)->{
            var b=button(x,row,w,label,()->openTab(i));
            b.active=tab!=i&&((i!=1&&i!=2)||PanelSession.valid(minecraft));
        })+5;
        search=addRenderableWidget(new EditBox(font,12,y,Math.min(width-88,174),18,Component.literal("搜索")));
        search.setMaxLength(90);search.setHint(Component.literal("搜索选项"));search.setValue(filter);
        search.setResponder(value->filter=value);
        button(search.getX()+search.getWidth()+4,y-1,46,"搜索",()->{scroll=0;refresh();});
        top=y+25+(tab==GENERAL||tab==KEYS?16:0);
        capacity=Math.max(1,(height-top-18)/STEP);
        var matches=page(tab).stream().filter(o->(o.label+" "+o.id).toLowerCase(Locale.ROOT)
                .contains(filter.strip().toLowerCase(Locale.ROOT))).toList();
        max=Math.max(0,matches.size()-capacity);
        scroll=Math.clamp(scroll,0,max);
        left=Math.min(164,Math.max(103,width/4));
        control=Math.min(205,width-left-65);
        for(int i=scroll;i<Math.min(scroll+capacity,matches.size());i++){
            var own=matches.get(i);visible.add(own);
            var shown=MiniLink.value(own);
            int row=top+(i-scroll)*STEP;
            int w=control;
            if(own.bindable){
                int bind=own.kind==UiOption.Kind.KEY?w:w*3/5;
                var label=capture==own?"按下组合键":own.keys.isEmpty()?"无":own.keys.replace(","," + ");
                var b=button(left+w-bind,row,bind,label,()->{
                    commit();capture=own;chord.clear();message="按键后松开保存，退格清除，Esc 取消";rebuildWidgets();
                });
                describe(b,own);w-=bind+2;
            }
            switch(own.kind){
                case FLAG,ALIGNMENT -> {
                    var b=button(left,row,w,shown.display(),()->{
                        commit();shown.next();MiniLink.commit(own,shown);UiOptions.save();rebuildWidgets();
                    });
                    describe(b,own);
                }
                case KEY -> {}
                default -> {
                    var box=addRenderableWidget(new EditBox(font,left+1,row+1,w-2,18,Component.literal(own.label)));
                    box.setMaxLength(24);box.setValue(shown.display());
                    describe(box,own);
                    editors.add(new Editor(own,shown,box,shown.display()));
                }
            }
            button(left+control+3,row,36,"重置",()->{
                commit();shown.reset();MiniLink.commit(own,shown);UiOptions.save();rebuildWidgets();
            });
        }
    }
    boolean capturing(){return capture!=null;}
    private void cancelCapture(){if(capture!=null)message="";capture=null;chord.clear();}
    @Override public boolean keyPressed(KeyEvent e){
        if(capture!=null){
            if(e.isEscape()){cancelCapture();rebuildWidgets();}
            else if(e.key()==KEY_BACKSPACE||e.key()==KEY_DELETE){capture.keys="";cancelCapture();refresh();}
            else if(e.key()==KEY_F8||e.key()==KEY_F9||e.key()==KEY_T)message="该按键不可绑定";
            else if(chord.size()<4)chord.add(ChatChord.name(e));
            return true;
        }
        if(e.key()==KEY_RETURN||e.key()==KEY_NUMPADENTER){
            if(getFocused()==search)scroll=0;
            if(getFocused() instanceof EditBox){refresh();return true;}
        }
        return super.keyPressed(e);
    }
    @Override public boolean keyReleased(KeyEvent e){
        if(capture==null)return super.keyReleased(e);
        if(chord.contains(ChatChord.name(e))){
            var binding=String.join(",",chord);
            var conflict=keys.stream().filter(o->o!=capture&&o.keys.equalsIgnoreCase(binding)).findFirst();
            if(conflict.isEmpty())capture.keys=binding;
            cancelCapture();
            refresh();
            conflict.ifPresent(o->message="已被「"+o.label+"」使用");
        }
        return true;
    }
    private int track(){return capacity*STEP;}
    private int thumb(){return Math.max(10,track()*capacity/(capacity+max));}
    private void move(int next){
        int at=Math.clamp(next,0,max);
        if(scroll!=at){scroll=at;refresh();}
    }
    private void drag(double y){move((int)Math.round((y-top-thumb()/2d)*max/Math.max(1,track()-thumb())));}
    @Override public boolean mouseScrolled(double x,double y,double dx,double dy){
        if(dy==0||capturing())return false;
        move(scroll+(dy<0?1:-1));return true;
    }
    @Override public boolean mouseClicked(MouseButtonEvent e,boolean dbl){
        if(capturing()){cancelCapture();rebuildWidgets();return true;}
        if(e.button()==0&&max>0&&e.x()>=width-21&&e.y()>=top&&e.y()<top+track()){
            dragging=true;drag(e.y());return true;
        }
        return super.mouseClicked(e,dbl);
    }
    @Override public boolean mouseDragged(MouseButtonEvent e,double dx,double dy){
        if(dragging){drag(e.y());return true;}return super.mouseDragged(e,dx,dy);
    }
    @Override public boolean mouseReleased(MouseButtonEvent e){dragging=false;return super.mouseReleased(e);}
    @Override public void extractBackground(GuiGraphicsExtractor g,int x,int y,float dt){g.fill(0,0,width,height,0xb0000000);}
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float dt){
        super.extractRenderState(g,mx,my,dt);
        g.text(font,font.plainSubstrByWidth(PanelTabs.SETTINGS,width-82),16,10,0xffffffff,true);
        if(tab==GENERAL||tab==KEYS)g.text(font,font.plainSubstrByWidth(tab==GENERAL?MiniLink.status():
                "T+C  主菜单 / 收起    Esc  返回上一级",width-30),12,top-14,0xffbbbbbb,true);
        if(visible.isEmpty())g.text(font,"没有匹配的选项",12,top+6,0xffaaaaaa,true);
        for(int i=0;i<visible.size();i++){
            var o=visible.get(i);
            g.text(font,font.plainSubstrByWidth(o.label,left-17),12,top+i*STEP+6,0xffeeeeee,true);
            if(o.kind==UiOption.Kind.COLOR){
                int y=top+i*STEP+4;
                g.fill(left-16,y,left-4,y+12,MiniLink.value(o).getIntegerValue());
            }
        }
        if(max>0){
            int y=top+(track()-thumb())*scroll/max;
            g.fill(width-19,top,width-11,top+track(),0x60aaaaaa);
            g.fill(width-18,y,width-12,y+thumb(),0xffffffff);
        }
        if(!message.isEmpty())g.text(font,font.plainSubstrByWidth(message,width-24),12,height-14,0xffffff55,true);
    }
}
