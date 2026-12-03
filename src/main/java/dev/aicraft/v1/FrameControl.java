package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Normal and glow frames feed comparators through the frame's supporting block. */
final class FrameControl implements Work {
    private final RobotBody body;
    private final BlockPos pos;
    private final String op, item;
    private final int rotation;
    private UUID id;
    private Navigation nav;
    private int clicks;

    FrameControl(RobotBody body,JsonObject args) {
        this.body=body;
        pos=Tools.position(args,"pos");
        op=Tools.string(args,"op",12);
        if (!java.util.Set.of("inspect","insert","rotate","remove").contains(op)) throw new IllegalArgumentException("EXPECTED_FRAME_OPERATION");
        item=args.has("item") ? SurvivalSkills.item(args) : null;
        if (op.equals("insert")!=(item!=null)) throw new IllegalArgumentException("INSERT_REQUIRES_ITEM");
        rotation=op.equals("rotate") ? Tools.integer(args.get("rotation"),"rotation",0,7) : -1;
        if (args.has("entity")) id=UUID.fromString(Tools.string(args,"entity",36));
    }
    public Receipt tick() {
        var actor=body.player();
        var world=actor.level();
        if (!world.isLoaded(pos)) return Receipt.blocked("TARGET_UNLOADED");
        var found=world.getEntitiesOfClass(ItemFrame.class,new AABB(pos),f -> f.blockPosition().equals(pos) && (id==null || f.getUUID().equals(id)));
        if (found.size()!=1) return Receipt.blocked("EXPECTED_ONE_FRAME",Map.of("entities",found.stream().map(f->f.getUUID().toString()).toList()));
        var f=found.getFirst();
        id=f.getUUID();
        if (op.equals("inspect")) return Receipt.verified(snapshot(f));
        if (!world.mayInteract(actor,pos) || actor.isSpectator() || !actor.getAbilities().mayBuild) return Receipt.blocked("ACTION_DENIED");
        if (!actor.isWithinEntityInteractionRange(f,0) || !actor.hasLineOfSight(f)) {
            if (nav==null) nav=new Navigation(body,pos.relative(f.getDirection().getOpposite()),Navigation.Mode.TOUCH,null,f.getDirection());
            var reached=nav.tick();
            return reached!=null && reached.state().equals("verified") ? Receipt.blocked("FRAME_OUT_OF_REACH") : reached;
        }
        if (op.equals("rotate") && !f.getItem().isEmpty() && rotation==f.getRotation()) return Receipt.verified(snapshot(f));
        if (op.equals("insert")) {
            if (!f.getItem().isEmpty()) return Receipt.blocked("FRAME_OCCUPIED",snapshot(f));
            int i=0;
            while (i<9 && !WorldAccess.item(actor.getInventory().getItem(i)).equals(item)) i++;
            if (i==9) return Receipt.blocked("ITEM_NOT_ON_HOTBAR");
            actor.getInventory().setSelectedSlot(i);
        } else if (f.getItem().isEmpty()) return Receipt.blocked("FRAME_EMPTY",snapshot(f));
        int before=f.getRotation();
        if (op.equals("remove")) f.hurtServer(world,actor.damageSources().playerAttack(actor),1);
        else actor.interactOn(f,InteractionHand.MAIN_HAND,Vec3.ZERO);
        clicks++;
        if (op.equals("rotate") && before!=f.getRotation() && rotation!=f.getRotation() && clicks<7) return null;
        boolean ok=switch(op) {
            case "remove" -> f.isAlive() && f.getItem().isEmpty();
            case "rotate" -> rotation==f.getRotation();
            default -> item.equals(WorldAccess.item(f.getItem()));
        };
        return ok ? Receipt.verified(snapshot(f)) : Receipt.blocked("EFFECT_UNCONFIRMED",snapshot(f));
    }
    private Map<String,Object> snapshot(ItemFrame f) {
        return Map.of("position",WorldAccess.coords(pos),"entity",f.getUUID().toString(),"rotation",f.getRotation(),
                "item",WorldAccess.item(f.getItem()),"signal",f.getAnalogOutput(),"clicks",clicks);
    }
    @Override public Object progress() { return Map.of("clicks",clicks,"position",WorldAccess.coords(pos)); }
    @Override public void cancel() { if (nav!=null) nav.cancel(); }
}
