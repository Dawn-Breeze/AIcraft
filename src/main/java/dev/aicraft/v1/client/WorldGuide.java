package dev.aicraft.v1.client;

import dev.aicraft.v1.GuideFeed;
import net.minecraft.client.Minecraft;
import net.minecraft.gizmos.*;
import net.minecraft.world.phys.*;
import static dev.aicraft.v1.client.UiOptions.*;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;

/** Client render extraction only. Never change the entity's flags, team or position. */
public final class WorldGuide {
    private static boolean visible(Minecraft mc,GuideFeed.Actor actor){
        return actor!=null&&WORLD.getBooleanValue()&&mc.player!=null&&mc.level!=null
                &&mc.hasSingleplayerServer()&&!mc.getSingleplayerServer().isPublished()
                &&!mc.gui.hud.isHidden()&&actor.dimension().equals(mc.level.dimension().identifier().toString());
    }

    // Vanilla has already interpolated the model, its pose and equipment for this frame.
    public static void outline(Entity entity,EntityRenderState state){
        if(state==null||state.appearsGlowing())return;
        var frame=GuideFeed.frame();
        var actor=frame.actor();
        if(actor==null)return;
        boolean partner=entity.getId()==actor.entityId()&&entity.getUUID().equals(actor.uuid());
        if(partner){
            if(!ACTOR.getBooleanValue())return;
        }else{
            var route=frame.route();
            if(!ENTITY.getBooleanValue()||route==null||!entity.getUUID().equals(route.entity())
                    ||!actor.dimension().equals(route.dimension()))return;
        }
        var mc=Minecraft.getInstance();
        if(!visible(mc,actor)||entity.level()!=mc.level||!entity.isAlive())return;
        double radius=RANGE.getIntegerValue();
        if(mc.player.getEyePosition().distanceToSqr(state.x,state.y,state.z)<=radius*radius)
            state.outlineColor=0xff000000|BOX.getIntegerValue();
    }
    private static void submit(GizmoProperties shape){
        if(XRAY.getBooleanValue())shape.setAlwaysOnTop();
    }
    private static void box(AABB bounds,Vec3 eye,double range,GizmoStyle style){
        if(bounds!=null&&eye.distanceToSqr(bounds.getCenter())<=range)
            submit(Gizmos.cuboid(bounds.inflate(.004),style));
    }
    public static void draw(Minecraft mc,LevelExtractor extractor){
        var frame=GuideFeed.frame();
        var actor=frame.actor();
        var route=frame.route();
        if(route==null||!visible(mc,actor)||!actor.dimension().equals(route.dimension()))return;
        try(var scope=extractor.collectPerFrameMainThreadGizmos()){
            drawRoute(mc,actor,route);
        }
    }
    private static void drawRoute(Minecraft mc,GuideFeed.Actor actor,GuideFeed.Route route){
        float tick=mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var eye=mc.player.getEyePosition(tick);
        double r=RANGE.getIntegerValue(),range=r*r;
        int color=RED.getIntegerValue();
        float width=STROKE.getIntegerValue();
        var outline=GizmoStyle.stroke(BOX.getIntegerValue(),width);
        if(TARGET.getBooleanValue()&&route.target()!=null)box(new AABB(route.target()),eye,range,outline);
        if(OBSTACLE.getBooleanValue()&&route.blocker()!=null)box(new AABB(route.blocker()),eye,range,outline);
        var nodes=route.nodes();
        if(END.getBooleanValue()&&!nodes.isEmpty())box(new AABB(nodes.getLast()),eye,range,outline);
        if(!PATH.getBooleanValue()&&!NODES.getBooleanValue())return;
        var body=mc.level.getEntity(actor.entityId());
        Vec3 feet=actor.feet();
        if(body!=null&&body.getUUID().equals(actor.uuid())){
            // Same endpoints as EntityRenderer.extractRenderState. Never blend server snapshots across teleports.
            feet=new Vec3(body.xOld,body.yOld,body.zOld).lerp(body.position(),tick);
        }
        var previous=feet.add(0,.08,0);
        for(var node:nodes){
            var point=Vec3.atBottomCenterOf(node).add(0,.08,0);
            if(point.distanceToSqr(eye)<=range){
                if(PATH.getBooleanValue()&&previous.distanceToSqr(eye)<=range&&point.distanceToSqr(previous)>.0001)
                    submit(Gizmos.line(previous,point,color,width));
                if(NODES.getBooleanValue())submit(Gizmos.line(point,point.add(0,.18,0),color,width));
            }
            previous=point;
        }
    }
}
