package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.phys.Vec3;

/** Dispatches the block's native interaction, including blocks with no persistent toggle property. */
final class RedstoneInteraction implements Work {
    private final RobotBody body;
    private final BlockPos pos;
    private final String op, expected, item;
    private final Navigation navigation;
    private final int hold, menuButton;
    private final InteractionHand hand;
    private final boolean sneak;
    private final Map<String,Object> evidence=new LinkedHashMap<>();
    private AbstractContainerMenu opened;
    private int heldTicks;
    private boolean dispatched;
    private boolean drawing;

    RedstoneInteraction(RobotBody body,JsonObject args) {
        this.body=body;
        pos=Tools.position(args,"pos");
        op=Tools.string(args,"op",12);
        if (!Set.of("use","attack","step","shoot").contains(op)) throw new IllegalArgumentException("EXPECTED_USE_ATTACK_STEP_SHOOT");
        expected=Tools.optionalId(args,"block");
        item=Tools.optionalId(args,"item");
        hold=args.has("holdTicks") ? Tools.integer(args.get("holdTicks"),"holdTicks",0,1200) : 0;
        menuButton=args.has("menuButton") ? Tools.integer(args.get("menuButton"),"menuButton",0,32767) : -1;
        sneak=args.has("sneak") && Tools.bool(args,"sneak");
        hand=switch (args.has("hand") ? Tools.string(args,"hand",8) : "main") {
            case "main" -> InteractionHand.MAIN_HAND;
            case "off" -> InteractionHand.OFF_HAND;
            default -> throw new IllegalArgumentException("EXPECTED_MAIN_OR_OFF");
        };
        if (!op.equals("use") && (menuButton>=0 || args.has("sneak") || args.has("hand") || item!=null))
            throw new IllegalArgumentException("HAND_ITEM_SNEAK_MENU_REQUIRE_USE");
        if (op.equals("step") && (args.has("hit") || args.has("face"))) throw new IllegalArgumentException("STEP_EXPECTS_FEET_POSITION");
        navigation=new Navigation(body,pos,op.equals("step") ? Navigation.Mode.FEET : Navigation.Mode.TOUCH,
                expected,args.has("face") ? RedstoneSkills.face(args) : null);
        if (args.has("hit")) {
            var a=args.getAsJsonArray("hit");
            if (a==null || a.size()!=3) throw new IllegalArgumentException("EXPECTED_LOCAL_HIT_XYZ");
            double[] xyz=new double[3];
            for (int i=0;i<3;i++) {
                if (!a.get(i).isJsonPrimitive() || !a.get(i).getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("EXPECTED_NUMERIC_HIT");
                xyz[i]=a.get(i).getAsDouble();
                if (!(xyz[i]>=0 && xyz[i]<=1)) throw new IllegalArgumentException("HIT_OUTSIDE_BLOCK");
            }
            navigation.aimAt(new Vec3(xyz[0],xyz[1],xyz[2]));
        }
    }
    public Receipt tick() {
        var actor=body.player();
        var world=actor.level();
        if(MachineAccess.protectedAt(world,pos))return Receipt.blocked("请使用登记的机器操作流程");
        if (!dispatched) {
            var state=WorldAccess.state(world,pos);
            if (state==null) return Receipt.blocked("TARGET_UNAVAILABLE");
            if (expected!=null && !expected.equals(WorldAccess.id(state))) return Receipt.blocked("TARGET_CHANGED");
            evidence.putIfAbsent("before",WorldAccess.properties(state));
            var arrival=navigation.tick();
            if (arrival==null || !arrival.state().equals("verified")) return arrival;
            if (!world.mayInteract(actor,pos) || actor.isSpectator()) return Receipt.blocked("ACTION_DENIED");
            if (actor.containerMenu!=actor.inventoryMenu) return Receipt.blocked("MENU_BUSY");
            evidence.put("position",WorldAccess.coords(pos));
            evidence.put("op",op);
            evidence.put("block",WorldAccess.id(state));
            if (op.equals("shoot")) {
                if (!state.is(net.minecraft.world.level.block.Blocks.TARGET) && !state.is(net.minecraft.tags.BlockTags.WOODEN_BUTTONS))
                    return Receipt.blocked("EXPECTED_PROJECTILE_CONTROL");
                if (!drawing) {
                    if (actor.isUsingItem()) return Receipt.blocked("HAND_BUSY");
                    int slot=0;
                    while(slot<9 && !actor.getInventory().getItem(slot).is(net.minecraft.world.item.Items.BOW)) slot++;
                    if (slot==9) return Receipt.blocked("NEED_BOW_ON_HOTBAR");
                    actor.getInventory().setSelectedSlot(slot);
                    var use=actor.gameMode.useItem(actor,world,actor.getMainHandItem(),InteractionHand.MAIN_HAND);
                    if (!use.consumesAction() || !actor.isUsingItem()) return Receipt.blocked("CANNOT_DRAW_BOW_CHECK_AMMUNITION");
                    drawing=true;
                }
                if (!actor.getUseItem().is(net.minecraft.world.item.Items.BOW)) return Receipt.blocked("DRAW_INTERRUPTED");
                body.lookAt(navigation.contact().getLocation());
                if (actor.getTicksUsingItem()<20) return null;
                actor.releaseUsingItem();
                drawing=false;
            } else if (op.equals("attack")) {
                if (!actor.getAbilities().mayBuild) return Receipt.blocked("ACTION_DENIED");
                state.attack(world,pos,actor);
            } else if (op.equals("use")) {
                if (item!=null && !item.equals(WorldAccess.item(actor.getItemInHand(hand)))) {
                    if (hand!=InteractionHand.MAIN_HAND) return Receipt.blocked("OFFHAND_ITEM_MISMATCH");
                    int i=0;
                    while(i<9 && !item.equals(WorldAccess.item(actor.getInventory().getItem(i)))) i++;
                    if (i==9) return Receipt.blocked("ITEM_NOT_ON_HOTBAR");
                    actor.getInventory().setSelectedSlot(i);
                }
                boolean previous=actor.isShiftKeyDown();
                try {
                    actor.setShiftKeyDown(sneak);
                    var result=RobotBody.use(actor,navigation.contact(),hand);
                    if (actor.containerMenu!=actor.inventoryMenu) opened=actor.containerMenu;
                    evidence.put("openedMenu",opened!=null);
                    if (!result.consumesAction() && opened==null) return Receipt.blocked("USE_NOT_CONSUMED",evidence);
                } finally { actor.setShiftKeyDown(previous); }
                if (menuButton>=0) {
                    if (opened==null || !opened.stillValid(actor) || !opened.clickMenuButton(actor,menuButton))
                        return Receipt.partial("MENU_BUTTON_REJECTED",evidence);
                    evidence.put("menuButton",menuButton);
                    if (opened instanceof net.minecraft.world.inventory.LecternMenu lectern) evidence.put("page",lectern.getPage());
                }
            }
            dispatched=true;
            evidence.put("dispatched",true);
            evidence.put("interactionTick",world.getGameTime());
        } else if (opened!=null && (actor.containerMenu!=opened || !opened.stillValid(actor))) {
            return Receipt.partial("MENU_CLOSED_DURING_HOLD",evidence);
        }
        if (op.equals("step") && !actor.blockPosition().equals(pos)) return Receipt.partial("LEFT_TRIGGER_POSITION",evidence);
        if (op.equals("shoot")) {
            var target=WorldAccess.state(world,pos);
            if (target!=null) {
                var props=WorldAccess.properties(target);
                if ("true".equals(props.get("powered")) || props.containsKey("power") && !props.get("power").equals("0"))
                    evidence.put("signalObserved",true);
            }
            if (heldTicks<12) { heldTicks++; return null; }
            evidence.putIfAbsent("signalObserved",false);
        }
        if (heldTicks++<hold) return null;
        evidence.put("observed",signals(world,pos));
        return Receipt.verified(evidence);
    }
    static Map<String,Object> signals(ServerLevel world,BlockPos pos) {
        var result=new LinkedHashMap<String,Object>();
        result.put("dimension",WorldAccess.dimension(world)); result.put("position",WorldAccess.coords(pos));
        result.put("gameTime",world.getGameTime());
        var state=WorldAccess.state(world,pos);
        result.put("loaded",state!=null);
        if (state==null) return result;
        result.put("block",WorldAccess.id(state));
        result.put("properties",WorldAccess.properties(state));
        // A conducting neighbor can consult its own neighbors. Avoid loading a missing chunk to read power.
        for(int dx:new int[]{-2,2}) for(int dz:new int[]{-2,2})
            if (!world.isLoaded(pos.offset(dx,0,dz))) { result.put("signalStatus","NEIGHBOR_UNLOADED"); return result; }
        var inputs=new LinkedHashMap<String,Integer>();
        var outputs=new LinkedHashMap<String,Integer>();
        var direct=new LinkedHashMap<String,Integer>();
        var analog=new LinkedHashMap<String,Integer>();
        for (var face:Direction.values()) {
            inputs.put(face.getName(),world.getSignal(pos.relative(face),face));
            outputs.put(face.getName(),state.getSignal(world,pos,face.getOpposite()));
            direct.put(face.getName(),state.getDirectSignal(world,pos,face.getOpposite()));
            if (state.hasAnalogOutputSignal()) analog.put(face.getName(),state.getAnalogOutputSignal(world,pos,face));
        }
        result.put("incoming",inputs);
        result.put("outgoing",outputs);
        result.put("directOutgoing",direct);
        if (!analog.isEmpty()) result.put("analogOutput",analog);
        return result;
    }
    @Override public Object progress() { return Map.copyOf(evidence); }
    @Override public void cancel() {
        navigation.cancel();
        if (drawing && body.player().getUseItem().is(net.minecraft.world.item.Items.BOW)) body.player().stopUsingItem();
        if (opened!=null && body.player().containerMenu==opened) body.player().closeContainer();
    }
}
