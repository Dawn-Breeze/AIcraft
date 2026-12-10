package dev.aicraft.v1;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Owns the armor swap from actual takeoff preparation through confirmed grounding. */
final class FlightGear {
    private boolean preparing, sawGlide, restoreChest;
    private int chestPackSlot=-1;

    boolean available(RobotBody body,int durability) {
        var actor=body.player();
        return usable(actor.getItemBySlot(EquipmentSlot.CHEST),durability)
                || !actor.isFallFlying() && HandInventory.find(actor,body.cargoSlot(),stack -> usable(stack,durability))>=0;
    }

    boolean prepare(RobotBody body,int durability) {
        var actor=body.player();
        if (!usable(actor.getItemBySlot(EquipmentSlot.CHEST),durability)) {
            if (!actor.onGround() || actor.isUsingItem() || actor.containerMenu!=actor.inventoryMenu) return false;
            int source=HandInventory.find(actor,body.cargoSlot(),stack -> usable(stack,durability));
            if (source<0 || !HandInventory.equipFromPack(actor,source)) return false;
            if (actor.getInventory().getItem(source).is(ItemTags.CHEST_ARMOR)) chestPackSlot=source;
        }
        preparing=true;
        return true;
    }

    void finish() {
        preparing=false;
        restoreChest=true;
    }

    Map<String,String> maintain(RobotBody body) {
        var actor=body.player();
        if (actor.isFallFlying()) sawGlide=true;
        if (!actor.isAlive() || !actor.onGround() || actor.isFallFlying() || actor.isUsingItem()
                || actor.containerMenu!=actor.inventoryMenu) return Map.of();
        if (sawGlide && !preparing) restoreChest=true;
        var changes=new LinkedHashMap<String,String>();
        for (var slot : new EquipmentSlot[]{EquipmentSlot.HEAD,EquipmentSlot.CHEST,EquipmentSlot.LEGS,EquipmentSlot.FEET}) {
            var worn=actor.getItemBySlot(slot);
            boolean restore=slot==EquipmentSlot.CHEST && !preparing && restoreChest;
            if (!worn.isEmpty() && !(restore && worn.is(Items.ELYTRA))) continue;
            if (slot==EquipmentSlot.CHEST && preparing) continue;
            var tag=switch (slot) {
                case HEAD -> ItemTags.HEAD_ARMOR;
                case CHEST -> ItemTags.CHEST_ARMOR;
                case LEGS -> ItemTags.LEG_ARMOR;
                case FEET -> ItemTags.FOOT_ARMOR;
                default -> throw new IllegalArgumentException("NOT_ARMOR_SLOT");
            };
            int source=restore && chestPackSlot>=0 && !body.cargoSlot().test(chestPackSlot)
                    && actor.getInventory().getItem(chestPackSlot).is(tag)
                    ? chestPackSlot : HandInventory.find(actor,body.cargoSlot(),stack -> stack.is(tag));
            if (source>=0 && HandInventory.equipFromPack(actor,source))
                changes.put(slot.getName(),WorldAccess.item(actor.getItemBySlot(slot)));
        }
        if (restoreChest && !actor.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) {
            sawGlide=false;
            restoreChest=false;
            chestPackSlot=-1;
        }
        return changes;
    }

    void reset() {
        preparing=false;
        sawGlide=false;
        restoreChest=false;
        chestPackSlot=-1;
    }

    private static boolean usable(ItemStack stack,int durability) {
        return stack.is(Items.ELYTRA) && (!stack.isDamageableItem() || stack.getMaxDamage()-stack.getDamageValue()>=durability);
    }
}
