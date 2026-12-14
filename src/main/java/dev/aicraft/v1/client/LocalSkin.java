package dev.aicraft.v1.client;

import com.mojang.blaze3d.platform.NativeImage;
import dev.aicraft.v1.RobotLook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.ClientAsset;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.*;
import java.util.*;

public final class LocalSkin {
    private static final Identifier ID=Identifier.fromNamespaceAndPath("aicraft","dynamic/companion");
    private static RobotLook last;
    private static PlayerSkin skin;
    public static PlayerSkin get(UUID id){
        return last!=null&&last==RobotLook.forPlayer(id)?skin:null;
    }
    static void update(Minecraft game){
        RobotLook next=game.player==null||!game.hasSingleplayerServer()?null:RobotLook.active();
        if(next==last)return;
        if(skin!=null)game.getTextureManager().release(ID);
        skin=null;last=next;
        if(next==null||next.png().isEmpty())return;
        try{
            var image=NativeImage.read(Base64.getDecoder().decode(next.png()));
            game.getTextureManager().register(ID,new DynamicTexture(()->"AICraft companion",image));
            skin=PlayerSkin.insecure(new ClientAsset.ResourceTexture(ID,ID),null,null,next.slim()?PlayerModelType.SLIM:PlayerModelType.WIDE);
        }catch(Exception e){AICraftClient.LOG.warn("无法载入机器人皮肤",e);}
    }
}
