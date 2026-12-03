package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class TravelWork implements Work {
    private record Shot(Vec3 direction, Vec3 landing, double error) {}
    private final RobotBody body;
    private final ServerPlayer actor;
    private final BlockPos target;
    private final Vec3 destination, origin;
    private final String method;
    private final int radius, maxRockets;
    private final float health;
    private Shot shot;
    private ThrownEnderpearl pearl;
    private int ticks, rockets, lastBoost=-60;
    private boolean launched, airborne, abort;

    static void register(Tools tools) {
        tools.register("travel.assess","评估到 pos（站立脚位）的步行、末影珍珠和鞘翅方式。含到达半径 radius（默认3）及烟花预算 maxRockets（默认0）。步行可用只表示可以尝试寻路。","pos","radius maxRockets",
                (body,args) -> Work.immediate(() -> new TravelWork(body,args,"assess").assess()));
        tools.register("travel.go","前往 pos（站立脚位），method=auto|walk|pearl|elytra。auto 步行遇阻后搜索换乘点，按 maxPearls 和 maxRockets 的授权预算执行。显式 pearl 或 elytra 按 radius 验收落点。","pos method","radius maxRockets maxPearls allowElytra",TravelWork::create);
    }
    private static Work create(RobotBody body,JsonObject args) {
        String method=Tools.string(args,"method",12);
        if (method.equals("auto")) return MixedNavigation.create(body,args,Navigation.Mode.FEET,null,1,1);
        if (!Set.of("walk","pearl","elytra").contains(method)) throw new IllegalArgumentException("EXPECTED_WALK_PEARL_ELYTRA");
        var travel=new TravelWork(body,args,method);
        return method.equals("walk") ? new Navigation(body,travel.target,Navigation.Mode.FEET,null) : travel;
    }
    private TravelWork(RobotBody body,JsonObject args,String method) {
        this(body,Tools.position(args,"pos"),method,
                args.has("radius") ? Tools.integer(args.get("radius"),"radius",1,8) : 3,
                args.has("maxRockets") ? Tools.integer(args.get("maxRockets"),"maxRockets",0,16) : 0);
    }
    TravelWork(RobotBody body,BlockPos target,String method,int radius,int maxRockets) {
        this.body=body;
        actor=body.player();
        this.method=method;
        this.target=target;
        destination=Vec3.atBottomCenterOf(target);
        origin=actor.position();
        health=actor.getHealth();
        this.radius=radius;
        this.maxRockets=maxRockets;
    }
    private Receipt assess() {
        String pearlStatus=pearlStatus();
        String flightStatus=flightStatus();
        var result=new LinkedHashMap<String,Object>();
        result.put("target",WorldAccess.coords(target));
        result.put("distance",Math.sqrt(origin.distanceToSqr(destination)));
        result.put("walk","PATH_SEARCH_ON_EXECUTION");
        result.put("pearl",pearlStatus);
        if (shot!=null) result.put("predictedPearlLanding",xyz(shot.landing));
        result.put("elytra",flightStatus);
        result.put("usablePearls",quantity(Items.ENDER_PEARL));
        result.put("usableRockets",quantity(Items.FIREWORK_ROCKET));
        result.put("rocketBudget",maxRockets);
        return Receipt.verified(result);
    }
    private String pearlStatus() {
        if (!actor.onGround() || actor.getHealth()<=6) return "NEED_STABLE_FOOTING_AND_HEALTH";
        if (quantity(Items.ENDER_PEARL)==0) return "NEED_PEARL";
        if (!WorldAccess.standable(actor.level(),actor,target)) return "TARGET_NOT_STANDABLE";
        double distance=origin.distanceTo(destination);
        if (distance<4 || distance>48) return "OUTSIDE_PEARL_RANGE";
        shot=findShot(actor.getEyePosition().add(0,-.1,0),actor.getDeltaMovement());
        return shot==null ? "NO_PREDICTED_LANDING" : "PREDICTED_LANDING_AVAILABLE";
    }
    private String flightStatus() {
        return flightStatus(origin,actor.getEyePosition(),actor.onGround());
    }
    private String flightStatus(Vec3 start,Vec3 eye,boolean grounded) {
        ItemStack wings=actor.getItemBySlot(EquipmentSlot.CHEST);
        if (!wings.is(Items.ELYTRA) || wings.isDamageableItem() && wings.getMaxDamage()-wings.getDamageValue()<4)
            return "NEED_USABLE_ELYTRA_EQUIPPED";
        if (!WorldAccess.standable(actor.level(),actor,target)) return "TARGET_NOT_STANDABLE";
        double distance=start.distanceTo(destination);
        if (distance<12 || distance>160) return "OUTSIDE_OPEN_FLIGHT_RANGE";
        double ascent=target.getY()-start.y;
        boolean boost=maxRockets>0 && quantity(Items.FIREWORK_ROCKET)>0;
        if (grounded && !boost) return "NEED_ROCKET_FOR_GROUND_TAKEOFF";
        if (!boost && start.y-destination.y<distance*.18) return "NEED_MORE_GLIDE_HEIGHT_OR_ROCKETS";
        var cruise=destination.add(0,Math.max(5, Math.min(14,ascent+8)),0);
        if (!clear(eye,cruise) || !clear(cruise,destination.add(0,1,0)))
            return "CORRIDOR_OBSTRUCTED_OR_UNLOADED";
        return "OPEN_CORRIDOR_AVAILABLE";
    }
    String preview(BlockPos from) {
        var start=Vec3.atBottomCenterOf(from);
        var eye=start.add(0,actor.getEyeHeight(),0);
        if (method.equals("elytra")) return flightStatus(start,eye,true);
        if (actor.getHealth()<=6 || quantity(Items.ENDER_PEARL)==0) return "NEED_PEARL_AND_HEALTH";
        double distance=start.distanceTo(destination);
        if (distance<4 || distance>48) return "OUTSIDE_PEARL_RANGE";
        return findShot(eye.add(0,-.1,0),Vec3.ZERO)==null ? "NO_PREDICTED_LANDING" : "PREDICTED_LANDING_AVAILABLE";
    }
    private Shot findShot(Vec3 start,Vec3 motion) {
        var delta=destination.subtract(start);
        double yaw=Math.atan2(delta.z,delta.x);
        Shot best=null;
        for (int pitch=-65;pitch<=70;pitch+=2) {
            double v=Math.toRadians(pitch);
            Vec3 direction=new Vec3(Math.cos(yaw)*Math.cos(v),Math.sin(v),Math.sin(yaw)*Math.cos(v));
            Vec3 at=start, velocity=direction.scale(1.5).add(motion.x,0,motion.z);
            for (int t=0;t<75;t++) {
                velocity=velocity.add(0,-.03,0).scale(.99);
                Vec3 next=at.add(velocity);
                if (!WorldAccess.loadedRay(actor.level(),at,next)) break;
                var hit=actor.level().clip(new ClipContext(at,next,ClipContext.Block.COLLIDER,ClipContext.Fluid.ANY,actor));
                if (hit.getType()!=net.minecraft.world.phys.HitResult.Type.MISS) {
                    var landing=hit.getBlockPos().above();
                    double error=hit.getLocation().distanceTo(destination);
                    if (hit.getDirection()==net.minecraft.core.Direction.UP && error<=radius
                            && (best==null || error<best.error) && WorldAccess.standable(actor.level(),actor,landing))
                        best=new Shot(direction,hit.getLocation(),error);
                    break;
                }
                at=next;
            }
        }
        return best;
    }
    private boolean clear(Vec3 start, Vec3 end) {
        return WorldAccess.loadedRay(actor.level(),start,end) &&
                actor.level().clip(new ClipContext(start,end,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,actor))
                        .getType()==net.minecraft.world.phys.HitResult.Type.MISS;
    }
    @Override public Receipt tick() {
        ticks++;
        if (actor.containerMenu!=actor.inventoryMenu) return failure("MENU_BUSY");
        if (method.equals("pearl")) return pearlTick();
        return flightTick();
    }
    private Receipt pearlTick() {
        if (!launched) {
            String ready=pearlStatus();
            if (shot==null) return failure(ready);
            body.lookAt(actor.getEyePosition().add(shot.direction));
            var nearby=new AABB(actor.blockPosition()).inflate(4);
            var old=actor.level().getEntitiesOfClass(ThrownEnderpearl.class,nearby,p->p.getOwner()==actor);
            if (!use(Items.ENDER_PEARL)) return failure("PEARL_USE_FAILED");
            launched=true;
            pearl=actor.level().getEntitiesOfClass(ThrownEnderpearl.class,nearby,p->p.getOwner()==actor && !old.contains(p))
                    .stream().findFirst().orElse(null);
            return null;
        }
        if (pearl!=null && pearl.isRemoved() && actor.position().distanceTo(origin)>2) {
            if (!actor.onGround() && ticks<120) return null;
            return arrived() ? Receipt.verified(progress()) : failure("PEARL_LANDED_OUTSIDE_TARGET");
        }
        return ticks>=120 ? failure("EFFECT_UNCONFIRMED") : null;
    }
    private Receipt flightTick() {
        if (ticks==1) {
            String ready=flightStatus();
            if (!ready.equals("OPEN_CORRIDOR_AVAILABLE")) return failure(ready);
            if (actor.onGround()) body.input(0,0,false,false,true,false,false);
        }
        if (actor.onGround() && airborne) return arrived() ? Receipt.verified(progress()) : failure("LANDED_OUTSIDE_TARGET");
        if (!actor.onGround() && !actor.isFallFlying() && !airborne) actor.tryToStartFallFlying();
        if (!actor.isFallFlying()) {
            if (!actor.onGround() && airborne && ticks<640) return null;
            return ticks>=25 ? failure("GLIDE_NOT_ACTIVE") : null;
        }
        if (!airborne) body.stop();
        airborne=true;
        launched=true;
        double horizontal=destination.subtract(actor.position()).horizontalDistance();
        if (ticks>=480) abort=true;
        Vec3 aim=abort ? actor.getEyePosition().add(actor.getLookAngle().multiply(8,0,8)).add(0,-2,0) :
                destination.add(0,horizontal>12 ? Math.max(6,Math.min(18,horizontal*.17)) : .4,0);
        var delta=aim.subtract(actor.getEyePosition());
        var direction=delta.normalize();
        double lookAhead=Math.max(4,actor.getDeltaMovement().length()*4);
        var eye=actor.getEyePosition();
        var feet=actor.position().add(0,.2,0);
        var offset=direction.scale(lookAhead);
        if (delta.length()>lookAhead && (!clear(eye,eye.add(offset)) || !clear(feet,feet.add(offset)))) {
            abort=true;
            var forward=actor.getLookAngle();
            aim=actor.getEyePosition().add(forward.x*6,2,forward.z*6);
        }
        body.lookAt(aim);
        if (!abort && horizontal>9 && rockets<maxRockets && ticks-lastBoost>=45 &&
                (rockets==0 || actor.getDeltaMovement().horizontalDistance()<.65) && use(Items.FIREWORK_ROCKET)) {
            rockets++;
            lastBoost=ticks;
        }
        return ticks>=640 ? failure("EFFECT_UNCONFIRMED") : null;
    }
    private boolean arrived() { return actor.onGround() && actor.position().distanceTo(destination)<=radius; }
    private int quantity(Item item) {
        int count=actor.getOffhandItem().is(item) ? actor.getOffhandItem().getCount() : 0;
        for (int i=0;i<9;i++) if (actor.getInventory().getItem(i).is(item)) count+=actor.getInventory().getItem(i).getCount();
        return count;
    }
    private boolean use(Item item) {
        if (actor.getOffhandItem().is(item))
            return actor.gameMode.useItem(actor,actor.level(),actor.getOffhandItem(),InteractionHand.OFF_HAND).consumesAction();
        int selected=actor.getInventory().getSelectedSlot();
        for (int slot=0;slot<9;slot++) if (actor.getInventory().getItem(slot).is(item)) {
            actor.getInventory().setSelectedSlot(slot);
            try { return actor.gameMode.useItem(actor,actor.level(),actor.getMainHandItem(),InteractionHand.MAIN_HAND).consumesAction(); }
            finally { actor.getInventory().setSelectedSlot(selected); }
        }
        return false;
    }
    private Receipt failure(String reason) { return launched ? Receipt.partial(reason,progress()) : Receipt.blocked(reason,progress()); }
    private static java.util.List<Double> xyz(Vec3 p) { return java.util.List.of(p.x,p.y,p.z); }
    @Override public Object progress() {
        return Map.of("method",method,"position",xyz(actor.position()),"target",WorldAccess.coords(target),
                "distance",actor.position().distanceTo(destination),"healthLost",Math.max(0,health-actor.getHealth()),
                "rocketsUsed",rockets,"grounded",actor.onGround(),"launched",launched,"abort",abort);
    }
    @Override public void cancel() { body.stop(); }
    boolean launched() { return launched; }
    int rocketsUsed() { return rockets; }
}
