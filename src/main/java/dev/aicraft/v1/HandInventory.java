package dev.aicraft.v1;

import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.state.BlockState;

/** Inventory changes owned by a single body on the server thread. */
final class HandInventory {
    static final class Temporary implements AutoCloseable {
        private final Inventory inv;
        private final int selected,source,hand;
        private final ItemStack displaced;
        Temporary(RobotBody body,String item){
            this(body,find(body.player(),body.cargoSlot(),s->!s.isEmpty()&&WorldAccess.item(s).equals(item)));
        }
        Temporary(RobotBody body,int slot){
            var actor=body.player();inv=actor.getInventory();selected=inv.getSelectedSlot();
            source=slot;
            hand=source<0?-1:hold(actor,source,body.cargoSlot());
            displaced=source<9?ItemStack.EMPTY:inv.getItem(source);
        }
        boolean ready(){return hand>=0;}
        public void close(){
            if(hand<0)return;
            if(source>=9 && inv.getItem(source)==displaced){
                var remaining=inv.getItem(hand);
                inv.setItem(hand,displaced);inv.setItem(source,remaining);inv.setChanged();
            }
            if(inv.getSelectedSlot()==hand)inv.setSelectedSlot(selected);
        }
    }
    enum Mining { AUTO, HELD, SILK_TOUCH, FORTUNE, DROPS }

    private record ToolChoice(int slot, int reserve, int drops, float speed) {
        boolean betterThan(ToolChoice other) {
            if (other == null || drops != other.drops) return other == null || drops > other.drops;
            if (reserve != other.reserve) return reserve > other.reserve;
            return speed > other.speed;
        }
    }

    static int selectTool(RobotBody body, BlockState state, String item, Mining mode, int minimum, boolean allowLastUses) {
        return selectTool(body.player(), state, item, mode, minimum, allowLastUses, body.cargoSlot());
    }

    static int selectTool(ServerPlayer actor, BlockState state, String item, Mining mode, int minimum, boolean allowLastUses) {
        return selectTool(actor, state, item, mode, minimum, allowLastUses, slot -> false);
    }

    private static int selectTool(ServerPlayer actor, BlockState state, String item, Mining mode, int minimum, boolean allowLastUses, IntPredicate reserved) {
        var inventory = actor.getInventory();
        var enchantments = actor.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        var silkTouch = enchantments.getOrThrow(Enchantments.SILK_TOUCH);
        var fortune = enchantments.getOrThrow(Enchantments.FORTUNE);
        var efficiency = enchantments.getOrThrow(Enchantments.EFFICIENCY);
        int selected = inventory.getSelectedSlot();
        ToolChoice best = null;
        for (int offset = 0; offset < 36; offset++) {
            // Keep the selected slot on ties, then prefer other hotbar slots.
            int slot = offset < 9 ? (selected + offset) % 9 : offset;
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || reserved.test(slot) || PortableStorage.reserved(stack) || item != null && !item.equals(WorldAccess.item(stack))) continue;
            if (state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) continue;
            int left = stack.isDamageableItem() ? stack.getMaxDamage() - stack.getDamageValue() : Integer.MAX_VALUE;
            if (left < (allowLastUses ? 1 : minimum)) continue;
            int silk = EnchantmentHelper.getItemEnchantmentLevel(silkTouch, stack);
            int fortuneLevel = EnchantmentHelper.getItemEnchantmentLevel(fortune, stack);
            if (mode == Mining.DROPS && silk != 0) continue;
            if (mode == Mining.SILK_TOUCH && silk == 0 || mode == Mining.FORTUNE && fortuneLevel == 0) continue;
            float speed = stack.getDestroySpeed(state);
            if (speed <= 1 && item == null && !state.requiresCorrectToolForDrops()) continue;
            if (speed > 1) {
                int level = EnchantmentHelper.getItemEnchantmentLevel(efficiency, stack);
                if (level > 0) speed += level * level + 1;
            }
            int drops = switch (mode) {
                case AUTO -> silk == 0 ? 1 : 0;
                case FORTUNE, DROPS -> fortuneLevel;
                default -> 0;
            };
            var choice = new ToolChoice(slot, left >= minimum ? 1 : 0, drops, speed);
            if (choice.betterThan(best)) best = choice;
        }
        if(best==null && item==null && mode==Mining.DROPS && !state.requiresCorrectToolForDrops()){
            // A slow harvest is preferable to a tool that makes the requested drop impossible.
            for(int slot=0;slot<36;slot++){
                var s=inventory.getItem(slot);
                if(reserved.test(slot))continue;
                if(s.isEmpty()||!PortableStorage.reserved(s)&&!s.isDamageableItem()
                        &&EnchantmentHelper.getItemEnchantmentLevel(silkTouch,s)==0)return hold(actor,slot,reserved);
            }
        }
        return best == null ? -1 : hold(actor, best.slot(), reserved);
    }

    static int hold(ServerPlayer actor, int sourceSlot) {
        return hold(actor, sourceSlot, ignored -> false);
    }

    static int hold(ServerPlayer actor, int sourceSlot, IntPredicate reserved) {
        var inventory = actor.getInventory();
        if (reserved.test(sourceSlot) || PortableStorage.reserved(inventory.getItem(sourceSlot))) return -1;
        if (sourceSlot < 9) {
            inventory.setSelectedSlot(sourceSlot);
            return sourceSlot;
        }
        int destination = inventory.getSelectedSlot();
        if (!inventory.getItem(destination).isEmpty()) {
            for (int slot = 0; slot < 9; slot++) {
                if (reserved.test(slot) || !inventory.getItem(slot).isEmpty()) continue;
                destination = slot;
                break;
            }
        }
        if (reserved.test(destination) || PortableStorage.reserved(inventory.getItem(destination))) {
            destination = -1;
            for (int slot = 0; slot < 9; slot++) {
                if (reserved.test(slot) || PortableStorage.reserved(inventory.getItem(slot))) continue;
                destination = slot;
                break;
            }
            if (destination < 0) return -1;
        }
        var source = inventory.getItem(sourceSlot);
        var previous = inventory.getItem(destination);
        inventory.setItem(sourceSlot, previous);
        inventory.setItem(destination, source);
        inventory.setSelectedSlot(destination);
        inventory.setChanged();
        return destination;
    }

    static int find(ServerPlayer actor, IntPredicate reserved, Predicate<ItemStack> matches) {
        for (int slot=0;slot<36;slot++) {
            var stack=actor.getInventory().getItem(slot);
            if (!reserved.test(slot) && !PortableStorage.reserved(stack) && matches.test(stack)) return slot;
        }
        return -1;
    }

    static boolean equipFromPack(ServerPlayer actor,int slot) {
        var inventory=actor.getInventory();
        var stack=inventory.getItem(slot);
        var equipment=stack.get(DataComponents.EQUIPPABLE);
        if (equipment==null || !actor.canUseSlot(equipment.slot())) return false;
        var result=equipment.swapWithEquipmentSlot(stack,actor);
        if (!(result instanceof InteractionResult.Success success)) return false;
        if (success.heldItemTransformedTo()!=null) inventory.setItem(slot,success.heldItemTransformedTo());
        inventory.setChanged();
        return true;
    }

    static void restock(Inventory inventory, int slot, int target, Predicate<ItemStack> matches) {
        restock(inventory,slot,target,matches,i->false);
    }
    static void restock(Inventory inventory, int slot, int target, Predicate<ItemStack> matches,IntPredicate reserved) {
        var destination = inventory.getItem(slot);
        if (reserved.test(slot)||PortableStorage.reserved(destination)) return;
        for (int i = 0; i < 36 && destination.getCount() < target; i++) {
            var source = inventory.getItem(i);
            if (i == slot || reserved.test(i) || source.isEmpty() || PortableStorage.reserved(source) || !matches.test(source)
                    || !destination.isEmpty() && !ItemStack.isSameItemSameComponents(source, destination)) continue;
            int amount = Math.min(source.getCount(), Math.min(target, source.getMaxStackSize()) - destination.getCount());
            if (amount <= 0) continue;
            var taken = inventory.removeItem(i, amount);
            if (destination.isEmpty()) {
                inventory.setItem(slot, taken);
                destination = taken;
            } else {
                destination.grow(taken.getCount());
            }
            inventory.setChanged();
        }
    }

    static int refillTotem(ServerPlayer actor, IntPredicate reserved) {
        if (!actor.isAlive() || actor.isUsingItem() || actor.containerMenu != actor.inventoryMenu || !actor.getOffhandItem().isEmpty())
            return -1;
        var inventory = actor.getInventory();
        for (int i = 0; i < 36; i++) {
            var stack = inventory.getItem(i);
            if (!stack.is(Items.TOTEM_OF_UNDYING) || PortableStorage.reserved(stack) || reserved.test(i)) continue;
            actor.setItemSlot(EquipmentSlot.OFFHAND, inventory.removeItem(i, 1));
            inventory.setChanged();
            return i;
        }
        return -1;
    }
}
