package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** A bounded main-hand input, never a navigation goal or an automatic retry. */
final class EmergencyInput implements Work {
    static final String TOOL="body.emergency";
    static boolean motion(JsonObject action){
        return action!=null && TOOL.equals(Warehouse.get(action,"tool",""))
                && action.get("args") instanceof JsonObject args && "move".equals(Warehouse.get(args,"op",""))
                && !args.has("pos") && !args.has("face") && !action.has("writeIntent") && !action.has("receipt")
                && !Set.of("EFFECT_UNCONFIRMED","TRANSFER_NOT_VERIFIED").contains(Warehouse.get(action,"code",""));
    }
    static final String HELP="仅 emergencyReady 时现场脱困，绕过寻路与站位。op=move|left|right，reason 说明常规失败原因，ticks 1..80 默认1。move 用 forward/strafe 整数 -1..1（正为前/左），可选 jump sneak sprint 及 look 坐标。左右键用 pos 锁定可触及方块，可选 face；右键省略 pos 使用手中物品。长按给 ticks。执行后核对变化。";

    /** One ticket per recent failure, tied to this body, task revision and vicinity. */
    static final class Gate {
        private String id;
        private int revision,generation,until,next;
        private BlockPos origin;
        private String dimension;
        void arm(GoalLedger ledger,RobotBody body,int tick){
            var p=body.player();
            id=ledger.id();revision=ledger.revision();generation=body.generation();
            origin=p.blockPosition();dimension=WorldAccess.dimension(p.level());until=tick+1200;
        }
        boolean ready(GoalLedger ledger,RobotBody body,int tick,boolean stranded){
            if(body==null||!body.online()||!"active".equals(ledger.state())||tick<next)return false;
            var g=ledger.goal;
            if(g.has("transfer")||g.has("action")||g.has("uncertainWrite")||g.has("cancelRequested")
                    ||g.get("learning").getAsBoolean()||DeliveryProof.cargo(g)!=null)return false;
            var p=body.player();
            return stranded&&p.isInWater() || id!=null&&id.equals(ledger.id())&&revision==ledger.revision()
                    &&tick<=until&&generation==body.generation()&&dimension.equals(WorldAccess.dimension(p.level()))
                    &&origin.distSqr(p.blockPosition())<=16;
        }
        void consume(int tick){id=null;next=tick+100;}
    }

    private final RobotBody body;
    private final ServerPlayer player;
    private final Vec3 start;
    private final String op;
    private final int limit,forward,strafe;
    private final boolean jump,sneak,sprint;
    private final BlockPos target,look;
    private final Direction face;
    private final BlockState initial;
    private final ItemStack held;
    private int ticks,uses;
    private boolean using;

    EmergencyInput(RobotBody body,JsonObject a){
        this.body=body;player=body.player();start=player.position();
        Tools.string(a,"reason",160);
        op=Tools.string(a,"op",8);
        if(!Set.of("move","left","right").contains(op))throw new IllegalArgumentException("EXPECTED_move_left_right");
        limit=a.has("ticks")?Tools.integer(a.get("ticks"),"ticks",1,80):1;
        forward=a.has("forward")?Tools.integer(a.get("forward"),"forward",-1,1):0;
        strafe=a.has("strafe")?Tools.integer(a.get("strafe"),"strafe",-1,1):0;
        jump=a.has("jump")&&Tools.bool(a,"jump");
        sneak=a.has("sneak")&&Tools.bool(a,"sneak");
        sprint=a.has("sprint")&&Tools.bool(a,"sprint");
        target=a.has("pos")?Tools.position(a,"pos"):null;
        look=a.has("look")?Tools.position(a,"look"):null;
        face=a.has("face")?Direction.valueOf(Tools.string(a,"face",8).toUpperCase(Locale.ROOT)):null;
        if(op.equals("move")&&(target!=null||forward==0&&strafe==0&&!jump&&!sneak)
                ||op.equals("left")&&target==null||face!=null&&target==null
                ||!op.equals("move")&&(forward!=0||strafe!=0||jump||sprint||sneak)
                ||look!=null&&target!=null)throw new IllegalArgumentException("INVALID_EMERGENCY_INPUT");
        if(player.isUsingItem()||player.containerMenu!=player.inventoryMenu||player.isPassenger()||player.isFallFlying())
            throw new IllegalArgumentException("BODY_BUSY");
        held=player.getMainHandItem().copy();
        initial=target==null?null:WorldAccess.state(player.level(),target);
        if(target!=null&&(initial==null||initial.isAir()))throw new IllegalArgumentException("TARGET_UNAVAILABLE");
    }
    public Receipt tick(){
        if(body.player()!=player||!player.isAlive()||player.isPassenger()||player.isFallFlying())
            return stop("BODY_CHANGED");
        if(player.containerMenu!=player.inventoryMenu)return stop("MENU_OPENED");
        if(target!=null&&WorldAccess.state(player.level(),target)!=initial)
            return stop("TARGET_CHANGED");
        if(ticks>=limit)return stop("INPUT_ENDED");
        if(ticks==0){
            body.stop();
            if(look!=null)body.lookAt(Vec3.atCenterOf(look));
        }
        if(op.equals("move")){
            body.input(forward,strafe,sprint,sneak,jump,false,false);
        }else{
            var hand=player.getMainHandItem();
            if(!ItemStack.isSameItem(held,hand)||PortableStorage.reserved(hand)||body.cargoSlot().test(player.getInventory().getSelectedSlot()))return stop("HAND_CHANGED");
            if(hand.getItem() instanceof net.minecraft.world.item.ProjectileWeaponItem && op.equals("right")
                    ||op.equals("right")&&player.fishing!=null&&player.fishing.getHookedIn()!=null)
                return stop("USE_EXPLICIT_ENTITY_ACTION");
            var w=player.level();
            if(op.equals("right")&&target==null&&hand.getItem() instanceof net.minecraft.world.item.BucketItem)
                return stop("USE_WORLD_INTERACT_FOR_BUCKET");
            if(target!=null){
                var hit=WorldAccess.contact(player,player.getEyePosition(),target,face);
                if(hit==null||!w.mayInteract(player,target)||!WorldGuard.risk(w,target).isEmpty())
                    return stop("CONTACT_OR_PROTECTION");
                body.lookAt(hit.getLocation());
                if(op.equals("left")){
                    if(WorldGuard.denyBreak(player,target)||AICraft.partner(player).places().placed(WorldAccess.dimension(w),target))
                        return stop("PROTECTED_BLOCK");
                    body.holdBreakAt(target);
                }else if(ticks%4==0&&!player.isUsingItem()){
                    var adjacent=target.relative(hit.getDirection());
                    if(!WorldGuard.risk(w,adjacent).isEmpty()||!w.mayInteract(player,adjacent))return stop("PROTECTED_BLOCK");
                    if(RobotBody.use(player,hit,InteractionHand.MAIN_HAND).consumesAction())uses++;
                }
            }else if(ticks%4==0&&!player.isUsingItem()){
                if(hand.isEmpty()||!WorldGuard.risk(w,player.blockPosition()).isEmpty())return stop("UNSAFE_HAND_USE");
                if(player.gameMode.useItem(player,w,hand,InteractionHand.MAIN_HAND).consumesAction())uses++;
            }
            using|=player.isUsingItem();
        }
        ticks++;
        return null;
    }
    private Receipt stop(String cause){
        if(ticks==0)return Receipt.blocked(cause,progress());
        if(op.equals("move")&&player.position().distanceToSqr(start)>.01
                ||op.equals("left")&&WorldAccess.state(player.level(),target)!=null&&WorldAccess.state(player.level(),target).isAir()
                ||op.equals("right")&&uses>0)return Receipt.verified(progress());
        return Receipt.partial(cause,progress());
    }
    public Object progress(){
        return Map.of("op",op,"ticks",ticks,"acceptedUses",uses,"distance",player.position().distanceTo(start),
                "feet",WorldAccess.coords(player.blockPosition()));
    }
    public void cancel(){
        body.stop();
        if(using&&player.isUsingItem())player.stopUsingItem();
        if(uses>0&&player.containerMenu!=player.inventoryMenu)player.closeContainer();
        if(uses>0&&player.isSleeping())player.stopSleepInBed(true,true);
    }
}
