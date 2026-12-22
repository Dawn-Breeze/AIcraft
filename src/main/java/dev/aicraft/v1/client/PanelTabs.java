package dev.aicraft.v1.client;

import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.Font;

/** Shared geometry for both settings and the world-management screens. */
public final class PanelTabs {
    private PanelTabs(){}
    public static final String VERSION=FabricLoader.getInstance().getModContainer("aicraft").orElseThrow()
            .getMetadata().getVersion().getFriendlyString().split("[+]",2)[0];
    public static final String MANAGEMENT="AICraft v"+VERSION+" 主菜单";
    public static final String SETTINGS=MANAGEMENT+"  >  配置菜单";

    @FunctionalInterface public interface Draw {void tab(int i,String label,int x,int y,int width);}
    public static int layout(Font font,int width,int y,List<String> labels,Draw draw){
        int x=8;
        for(int i=0;i<labels.size();i++){
            var name=labels.get(i);
            int size=font.width(name)+10;
            if(x>8&&x+size>width-8){x=8;y+=22;}
            draw.tab(i,name,x,y,size);
            x+=size+2;
        }
        return y+22;
    }
}
