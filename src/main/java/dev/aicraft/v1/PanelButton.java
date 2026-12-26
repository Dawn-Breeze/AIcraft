package dev.aicraft.v1;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

/** The same native button sprite and keyboard focus on every AICraft screen. */
public final class PanelButton extends Button {
    private final String caption;
    private final int style;
    private final ItemStack icon;

    public PanelButton(int x,int y,int w,int h,String text,int style,ItemStack icon,Runnable click){
        super(x,y,w,h,Component.literal(text),b->click.run(),DEFAULT_NARRATION);
        this.icon=icon;
        var font=Minecraft.getInstance().font;
        int room=Math.max(1,w-(icon==null?8:28));
        String label=text.replace('\n',' ');
        if(font.width(label)>room){
            setTooltip(Tooltip.create(Component.literal(text)));
            label=font.plainSubstrByWidth(label,Math.max(1,room-font.width("…")))+"…";
        }
        String tint=switch(style){
            case 1->"§a";
            case 2->"§c";
            case 4,5->"§6";
            case 6->"§7";
            default->"";
        };
        caption=tint+label;
        this.style=style;
    }
    @Override protected void extractContents(GuiGraphicsExtractor g,int mx,int my,float dt){
        int x=getX(),y=getY(),h=getHeight();
        var font=Minecraft.getInstance().font;
        boolean list=style==3||style==5||icon!=null;
        if(list){
            g.fill(x,y,x+getWidth(),y+h,isHoveredOrFocused()?0x70999999:0x60373737);
            if(icon!=null)g.item(icon,x+3,y+(h-16)/2);
        }else{
            extractDefaultSprite(g);
            if(style==1){
                int edge=!active?0xff666666:isHoveredOrFocused()?0xffd8ffd8:0xffaaffaa;
                g.fill(x,y,x+getWidth(),y+1,edge);
                g.fill(x,y+h-1,x+getWidth(),y+h,edge);
                g.fill(x,y,x+1,y+h,edge);
                g.fill(x+getWidth()-1,y,x+getWidth(),y+h,edge);
            }
        }
        int left=list?x+(icon==null?5:23):x+(getWidth()-font.width(caption))/2;
        g.text(font,caption,left,y+(h-font.lineHeight+1)/2,active?0xffffffff:0xff999999,true);
    }
}
