package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import static dev.aicraft.v1.ProjectStock.*;

/** Only feeds a newly placed, initially empty furnace. Never commandeer a nearby player station. */
final class CookingWork implements Work {
    record Batch(ItemStack input,ItemStack output,int cycles,int ticks){}
    private final RobotBody body;
    private final ServerLevel world;
    private final Batch batch;
    private final BlockPos pos;
    private final Map<String,Integer> reserved;
    private ItemStack fuel;
    private BlockWork placing;
    private FurnaceBlockEntity oven;
    private int collected,fed,elapsed;
    private boolean placed;
    private CookingWork(RobotBody body,Batch batch,BlockPos pos,Map<String,Integer> reserved,ItemStack fuel){
        this.body=body;world=body.player().level();this.batch=batch;this.pos=pos;this.reserved=reserved;this.fuel=fuel;
        if(world.getBlockEntity(pos)==null)placing=new BlockWork(body,pos,BlockWork.Operation.PLACE,Direction.UP,"minecraft:air","minecraft:furnace");
    }

    record Station(BlockPos pos,FurnaceBlockEntity oven){}
    Station station(){return new Station(pos,oven);}
    static Work plan(RobotBody b,BatchRecipes.Step step,int cookTicks,Map<String,Integer> reserved,Station prior){
        var actor=b.player();var world=actor.level();var pack=actor.getInventory();
        if(step.inputs().size()!=1||step.runs()<1||cookTicks<=0)return Work.immediate(()->Receipt.blocked("COOKING_RECIPE_CHANGED"));
        var output=AssemblyStation.stack(step.output()).copyWithCount(step.count()/step.runs());
        Batch best=new Batch(AssemblyStation.stack(step.inputs().getFirst()),output,step.runs(),cookTicks);
        if(prior==null&&loose(pack,Items.FURNACE.getDefaultInstance())<=reserved.getOrDefault("minecraft:furnace",0))
            return Work.immediate(()->Receipt.blocked("PORTABLE_FURNACE_NEEDED"));
        ItemStack fuel=ItemStack.EMPTY;
        for(var item:List.of(Items.COAL,Items.CHARCOAL)){
            var s=item.getDefaultInstance();
            if(loose(pack,s)>reserved.getOrDefault(WorldAccess.item(s),0)){fuel=s;break;}
        }
        if(fuel.isEmpty()&&prior==null)return Work.immediate(()->Receipt.blocked("NEED_COOKING_FUEL"));
        if(prior!=null){
            if(world.getBlockEntity(prior.pos())!=prior.oven()||!prior.oven().isEmpty())
                return Work.immediate(()->Receipt.blocked("FURNACE_RECHECK"));
            var work=new CookingWork(b,best,prior.pos(),reserved,fuel);
            work.placing=null;work.placed=true;work.oven=prior.oven();
            return work;
        }
        var feet=actor.blockPosition();
        for(var cursor:BlockPos.withinManhattan(feet,4)){
            var p=cursor.immutable();
            if(Math.abs(p.getY()-feet.getY())>1||p.getX()==feet.getX()&&p.getZ()==feet.getZ())continue;
            var floor=WorldAccess.state(world,p.below());var current=WorldAccess.state(world,p);
            if(current!=null&&current.isAir()&&SafeExcavation.dry(floor)&&!floor.hasBlockEntity()
                    &&floor.isFaceSturdy(world,p.below(),Direction.UP)&&WorldGuard.risk(world,p).isEmpty()
                    &&world.mayInteract(actor,p)&&world.noCollision(new net.minecraft.world.phys.AABB(p))
                    &&WorldAccess.contact(actor,actor.getEyePosition(),p.below(),Direction.UP)!=null)
                return new CookingWork(b,best,p,reserved,fuel);
        }
        return Work.immediate(()->Receipt.blocked("NO_SAFE_FURNACE_SPACE"));
    }
    public List<List<Integer>> recoveryTargets(){return List.of(WorldAccess.coords(pos));}
    public Object progress(){return Map.of("pos",WorldAccess.coords(pos),"input",WorldAccess.item(batch.input()),
            "output",WorldAccess.item(batch.output()),"cycles",batch.cycles(),"fed",fed,"collected",collected,"placed",placed);}
    public void cancel(){if(placing!=null)placing.cancel();}
    public boolean yieldForDefense(){return placing==null||placing.yieldForDefense();}
    private Receipt stop(String code){return placed?Receipt.partial(code,progress()):Receipt.blocked(code,progress());}
    public Receipt tick(){
        var actor=body.player();
        if(actor.level()!=world || ++elapsed>1200L+2L*batch.ticks()*batch.cycles())return stop("COOKING_INTERRUPTED");
        if(placing!=null){
            var result=placing.tick();if(result==null)return null;
            placing.cancel();placing=null;
            if(!result.state().equals("verified"))return result;
            placed=true;
            if(!(world.getBlockEntity(pos) instanceof FurnaceBlockEntity created)||!created.isEmpty())
                return stop("FURNACE_OCCUPIED");
            oven=created;
            FacilityManager.deployed(body,pos);
        }
        if(oven==null||!world.hasChunkAt(pos)||world.getBlockEntity(pos)!=oven||!world.getBlockState(pos).is(Blocks.FURNACE)
                ||!world.mayInteract(actor,pos)||!WorldGuard.risk(world,pos).isEmpty()
                ||WorldAccess.contact(actor,actor.getEyePosition(),pos,null)==null)return stop("FURNACE_RECHECK");
        var pack=actor.getInventory();
        var output=oven.getItem(2);
        if(!output.isEmpty()){
            if(!same(output,batch.output()))return stop("FURNACE_OUTPUT_CHANGED");
            int slot=spaceSlot(pack,output);
            if(slot<0)return stop("BATCH_NEEDS_INVENTORY_SPACE");
            int n=move(oven,2,pack,slot,batch.cycles()*batch.output().getCount()-collected);
            if(n<=0)return stop("COOKING_OUTPUT_BLOCKED");
            collected+=n;
            if(collected>=batch.cycles()*batch.output().getCount())return Receipt.verified(progress());
        }
        var input=oven.getItem(0);
        if(!input.isEmpty()&&!same(input,batch.input()))return stop("FURNACE_INPUT_CHANGED");
        if(fed<batch.cycles() && input.getCount()<batch.input().getMaxStackSize()){
            int i=find(pack,batch.input());
            int free=loose(pack,batch.input())-reserved.getOrDefault(WorldAccess.item(batch.input()),0);
            if(i<0||free<=0)return stop("COOKING_INPUT_MISSING");
            int moved=move(pack,i,oven,0,Math.min(free,batch.cycles()-fed));
            if(moved<=0)return stop("COOKING_INPUT_BLOCKED");
            fed+=moved;
        }
        if(oven.getItem(1).isEmpty()&&!oven.getItem(0).isEmpty()&&!world.getBlockState(pos).getValue(AbstractFurnaceBlock.LIT)){
            if(fuel.isEmpty()||loose(pack,fuel)<=reserved.getOrDefault(WorldAccess.item(fuel),0)){
                fuel=ItemStack.EMPTY;
                for(var type:List.of(Items.COAL,Items.CHARCOAL)){
                    var s=type.getDefaultInstance();
                    if(loose(pack,s)>reserved.getOrDefault(WorldAccess.item(s),0)){fuel=s;break;}
                }
                if(fuel.isEmpty())return stop("NEED_COOKING_FUEL");
            }
            int slot=find(pack,fuel);
            if(slot<0||loose(pack,fuel)<=reserved.getOrDefault(WorldAccess.item(fuel),0)
                    ||move(pack,slot,oven,1,1)!=1)return stop("NEED_COOKING_FUEL");
        }
        return null;
    }
}
