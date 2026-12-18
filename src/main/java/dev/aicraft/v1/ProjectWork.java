package dev.aicraft.v1;

import java.util.*;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.*;
import net.minecraft.world.phys.shapes.CollisionContext;
import static dev.aicraft.v1.PrintBlueprint.*;
import static dev.aicraft.v1.ProjectStock.*;

/** A single tick owner for logistics, navigation, placement and delayed reconciliation. */
final class ProjectWork implements Work {
    enum Phase { COUNT, SUPPLY, BUILD, FILL, VERIFY }
    record Review(int tick,long key,long companion,int units){}
    final ProjectDesk d;
    final PrintBlueprint plan;
    final RobotBody body;
    final ProjectSupply supply;
    final ServerLevel world;
    final String op;
    final Queue<Review> reviews=new ArrayDeque<>();
    final Map<Long,Integer> retries=new HashMap<>();
    final Map<String,Integer> deficits=new TreeMap<>();
    final Set<Long> retried=new HashSet<>();
    final BitSet processed=new BitSet(),deferred=new BitSet();
    boolean revisiting;

    final List<Long> fillKeys;
    Phase phase;
    Work moving;
    boolean flight,ended;
    int first,end,scan,correct,missing,wrong,manual,unknown,fillErrors,placed,attempts,lastTick=Integer.MIN_VALUE,fillAt;
    int aimed=-1,flyPasses;
    int now(){return d.server.getTickCount();}
    ServerPlayer actor(){return body.player();}
    Container pack(){return actor().getInventory();}
    ProjectWork(ProjectDesk desk,RobotBody body,String op){
        d=desk;plan=d.plan;this.body=body;this.op=op;
        world=MachineFiles.level(d.server,plan.spec.dimension());
        if(world==null)throw new IllegalArgumentException("工程维度不可用");
        if(!op.equals("supply.prepare")&&plan.order.length==0)throw new IllegalArgumentException("请先提交原理图");
        supply=new ProjectSupply(d,body);
        fillKeys=new ArrayList<>(plan.fills.keySet());Collections.sort(fillKeys);
        phase=switch(op){
            case "schematic.verify" -> Phase.VERIFY;
            case "supply.prepare" -> Phase.SUPPLY;
            default -> Phase.BUILD;
        };
        if(phase==Phase.SUPPLY)d.checkpoint.shortfall.clear();
        d.status="正在执行 "+op;d.checkpoint.job=op;
        d.order.stage=phase==Phase.SUPPLY?"supply":phase==Phase.BUILD?"build":"verify";
        d.order.resume=d.order.stage;publish();
    }
    @Override public boolean allowsTransit(String dim){return supply.child!=null&&supply.child.allowsTransit(dim)
            ||moving!=null&&moving.allowsTransit(dim);}
    @Override public boolean yieldForDefense(){return !flight&&moving==null&&supply.child==null;}
    @Override public Object progress(){
        return Map.of("phase",phase.name(),"project",d.name,"placed",placed,"attempts",attempts,
                "verified",correct,"missing",missing,"conflicts",wrong,"manual",manual,
                "unloaded",unknown,"fillDifferences",fillErrors);
    }
    @Override public void cancel(){
        if(moving!=null)moving.cancel();
        supply.cancel();body.stop();
        if(!ended){d.log("cancel",Map.of("op",op,"phase",phase.name(),"status",d.status));d.status="已暂停 · 再次启动会重查现场";d.order.stage="paused";ProjectOverlay.clear();}
        d.checkpoint.last=d.status;d.running=null;d.save();
    }
    private Receipt finish(Receipt r){
        ended=true;
        boolean ok=r.state().equals("verified");
        if(phase==Phase.SUPPLY){
            d.status=(ok?"已备齐 ":"尚有缺口 · 已备齐 ")+Math.max(0,supply.cursor-supply.shortages)+" / "+supply.keys.size()+" 种 · "+(supply.sites.isEmpty()?"背包":supply.sites.getFirst().pos().toShortString());
        }else d.status="放置 "+placed+" · 正确 "+correct+" · 缺 "+missing+" · 冲突 "+wrong+" · 人工 "+manual+" · 未读 "+unknown+" · 填充差异 "+fillErrors;
        if(!ok){d.note(d.status);d.status=r.code()+" · "+d.status;}
        d.log("finish",Map.of("operation",op,"result",r.state(),"status",d.status));
        d.finished(phase==Phase.SUPPLY?(ok?"ready":"short"):(ok?"done":"review"));
        return r;
    }
    private Receipt blocked(String reason){return finish(Receipt.partial(reason,progress()));}
    private boolean ignored(Cell c){
        return !c.item().isEmpty()&&d.buildMode(material(c.item())).equals("ignore");
    }
    private boolean hand(Cell c){
        return c.manual()||c.sensitive()&&!d.order.sensitive||!c.item().isEmpty()&&(d.policy(material(c.item())).equals("hold")||d.buildMode(material(c.item())).equals("manual"));
    }
    static boolean matches(BlockState actual,BlockState expected){
        if(actual==expected)return true;
        if(actual==null||!actual.is(expected.getBlock()))return false;
        var props=WorldAccess.properties(expected);var found=WorldAccess.properties(actual);
        for(var e:props.entrySet()){
            if(Set.of("power","distance","triggered","occupied","unstable","signal_fire").contains(e.getKey()))continue;
            if(e.getKey().equals("powered")&&!(expected.getBlock() instanceof LeverBlock))continue;
            if(e.getKey().equals("persistent")&&expected.getBlock() instanceof LeavesBlock)continue;
            if(e.getKey().equals("lit")&&(expected.getBlock() instanceof AbstractFurnaceBlock||expected.getBlock() instanceof RedstoneTorchBlock))continue;
            if(!Objects.equals(found.get(e.getKey()),e.getValue()))return false;
        }
        return true;
    }
    private String material(ItemStack s){return d.material(s);}
    private boolean canUpgrade(BlockState old,Cell c){
        return old.is(c.state().getBlock())&&old.getBlock() instanceof SlabBlock&&c.units()==2&&!prop(old,"type").equals("double")
                &&old.getFluidState().isEmpty();
    }
    private void deficit(ItemStack s,int n){if(!s.isEmpty()&&n>0)deficits.merge(material(s),n,Integer::sum);}
    private void scanFill(long k,BlockPos p){
        var f=plan.fills.get(k);if(f==null)return;
        if(!MachineAccess.permitted(world,p,"read")){fillErrors++;return;}
        var be=world.getBlockEntity(p);
        if(be instanceof RandomizableContainerBlockEntity loot&&loot.getLootTable()!=null){fillErrors++;return;}
        Container c=be instanceof Container container?container:null;
        for(var e:f.slots().entrySet()){
            var want=e.getValue();
            var have=c!=null&&e.getKey()<c.getContainerSize()?c.getItem(e.getKey()):ItemStack.EMPTY;
            int diff=want.getCount()-(same(have,want)?have.getCount():0);
            if(diff!=0){
                deficit(want,diff);
                if(++fillErrors<=32)d.note("填充 "+p.toShortString()+" 槽 "+e.getKey()+" 需 "+want+" 实有 "+have);
            }
        }
        if(c!=null)for(int i=0;i<c.getContainerSize();i++){
            if(!f.slots().containsKey(i)&&!c.getItem(i).isEmpty())fillErrors++;
            if(c instanceof CrafterBlockEntity a&&a.isSlotDisabled(i)!=f.disabled().contains(i))fillErrors++;
        }
    }
    private Receipt scan(){
        int until=Math.min(scan+2048,plan.order.length);
        for(;scan<until;scan++){
            long k=plan.order[scan];var c=plan.cell(k);if(ignored(c))continue;
            var p=pos(k);var old=WorldAccess.state(world,p);
            if(old==null){unknown++;continue;}
            if(matches(old,c.state()))correct++;
            else if(hand(c))manual++;
            else if(old.isAir()||canUpgrade(old,c)){
                deficit(c.item(),c.units()-(old.isAir()?0:1));
                if(++missing<=32){d.note("缺 "+p.toShortString()+" "+WorldAccess.id(c.state()));
                    d.log("build.missing",Map.of("position",p.toShortString(),"expected",WorldAccess.id(c.state())));}
            }else if(++wrong<=32)d.note("冲突 "+p.toShortString()+" 需 "+c.state()+" 实有 "+old);
            scanFill(k,p);
        }
        d.status="现场复核 "+scan+" / "+plan.order.length;
        if(scan<plan.order.length)return null;
        if(unknown==0){
            d.delta.clear();for(String key:plan.materials.keySet())d.delta.put(key,deficits.getOrDefault(key,0));
        }
        if(phase==Phase.COUNT){
            if(unknown>0)return blocked("现场部分未加载，请靠近或切换全图备货");
            phase=Phase.SUPPLY;return null;
        }
        return missing+wrong+manual+unknown+fillErrors==0?finish(Receipt.verified(progress())):blocked("工程待复核");
    }
    private boolean reach(BlockPos p){
        if(actor().level()!=world||!close(actor(),p))return false;
        if(actor().isFallFlying()){
            var path=actor().getBoundingBox().expandTowards(actor().getDeltaMovement().scale(3)).inflate(.35);
            if(path.intersects(new AABB(p)))return false;
        }
        return true;
    }
    private long pair(long k,Cell c){
        var p=pos(k);BlockPos other=null;
        if("lower".equals(prop(c.state(),"half")))other=p.above();
        if("foot".equals(prop(c.state(),"part")))other=p.relative(c.state().getValue(BedBlock.FACING));
        if(other==null)return k;
        var b=plan.cell(key(other));
        if(b==null||b.state().getBlock()!=c.state().getBlock()||b.units()!=0)return Long.MIN_VALUE;
        return key(other);
    }
    private boolean valid(BlockPos p,BlockState target){
        return reach(p)&&!world.isOutsideBuildHeight(p)&&world.getWorldBorder().isWithinBounds(p)
                &&world.isUnobstructed(target,p,CollisionContext.empty());
    }
    private void loss(long k,int units){
        var c=plan.cell(k);
        d.checkpoint.loss.merge(material(c.item()),units,Integer::sum);
        d.note("落块后消失或改变 "+pos(k).toShortString()+" · "+c.state()+" · 核对掉落物与更新");
        int n=retries.merge(k,1,Integer::sum);
        if(n<2&&WorldAccess.state(world,pos(k))!=null&&world.getBlockState(pos(k)).isAir()
                &&!PrintBlueprint.PROTECTED.contains(shortId(id(c.item())))){
            int at=Arrays.binarySearch(plan.order,k);
            if(at>=0){processed.clear(at);first=Math.min(first,at);end=0;}
        }else supply.stalled="重复损失或状态异常 "+pos(k).toShortString();
        d.save();
    }
    private boolean present(long k){
        var current=WorldAccess.state(world,pos(k));
        return current!=null&&current.is(plan.cell(k).state().getBlock());
    }
    private void reconcile(){
        while(!reviews.isEmpty()&&reviews.peek().tick()<=now()){
            var r=reviews.remove();
            if(WorldAccess.state(world,pos(r.key()))==null||WorldAccess.state(world,pos(r.companion()))==null){
                d.note("延迟复核区域未加载 "+pos(r.key()).toShortString());continue;
            }
            if(!present(r.key())||!present(r.companion()))loss(r.key(),r.units());
        }
    }
    private boolean consume(ItemStack item,int amount){
        if(loose(pack(),item)<amount)return false;
        while(amount>0){
            int slot=find(pack(),item);
            int n=Math.min(amount,pack().getItem(slot).getCount());
            pack().removeItem(slot,n);amount-=n;
        }
        pack().setChanged();return true;
    }
    final Map<Long,Set<BlockPos>> triedFeet=new HashMap<>();
    BlockPos walkingTo;
    boolean retreating;
    private boolean futureObstacle(BlockPos p){
        var cell=plan.cell(key(p));
        return cell!=null&&!ignored(cell)&&!cell.state().getCollisionShape(world,p).isEmpty();
    }
    private boolean openColumn(BlockPos f){
        for(int j=0;j<=3;j++)if(futureObstacle(f.above(j)))return false;
        return true;
    }
    // Bounded two-block-high escape search, treating the candidate and its companion as occupied.
    private boolean escape(BlockPos start,BlockPos closing,BlockPos mate){
        if(openColumn(start))return true;
        var queue=new ArrayDeque<BlockPos>();var seen=new HashSet<BlockPos>();
        queue.add(start);seen.add(start);
        while(!queue.isEmpty()&&seen.size()<128){
            var f=queue.remove();
            for(var dir:Direction.Plane.HORIZONTAL)for(int dy:new int[]{0,1,-1}){
                var q=f.relative(dir).above(dy);
                if(q.distSqr(start)>100||q.equals(closing)||q.above().equals(closing)||q.equals(mate)||q.above().equals(mate)||seen.contains(q))continue;
                if(dy!=0){
                    var extra=(dy>0?f:q).above(2);var s=WorldAccess.state(world,extra);
                    if(extra.equals(closing)||extra.equals(mate)||s==null||!s.getCollisionShape(world,extra).isEmpty())continue;
                }
                if(!WorldAccess.standable(world,actor(),q))continue;
                if(openColumn(q))return true;
                seen.add(q);queue.add(q);
            }
        }
        return false;
    }
    private boolean moveToStand(int index,boolean retreat){
        var target=pos(plan.order[index]);var feet=actor().blockPosition();
        var tried=triedFeet.computeIfAbsent(plan.order[index],unused->new HashSet<>());
        if(tried.size()>=5)return false;
        BlockPos best=null;double score=Double.MAX_VALUE;
        double reach=actor().blockInteractionRange()-.15;
        var box=new AABB(target);
        for(var at:BlockPos.betweenClosed(target.offset(-5,-5,-5),target.offset(5,4,5))){
            if(at.equals(feet)||at.equals(target)||at.above().equals(target)||tried.contains(at))continue;
            var eye=Vec3.atBottomCenterOf(at).add(0,actor().getEyeHeight(),0);
            if(box.distanceToSqr(eye)>reach*reach||!WorldAccess.standable(world,actor(),at))continue;
            boolean outside=openColumn(at);
            if(!outside&&(retreat||!escape(at,target,target)))continue;
            double cost=at.distSqr(feet)+.2*at.distSqr(target)+(outside?0:20000);
            if(cost<score){score=cost;best=at.immutable();}
        }
        if(best==null)return false;
        aimed=index;walkingTo=best;retreating=retreat;tried.add(best);
        d.log(retreat?"build.retreat":"build.stand",Map.of("from",feet.toShortString(),"goal",target.toShortString(),"stand",best.toShortString()));
        moving=new Navigation(body,best,Navigation.Mode.FEET,null).traversalOnly();return true;
    }
    private void place(int index){
        long k=plan.order[index];var p=pos(k);var c=plan.cell(k);
        var state=c.state();var old=WorldAccess.state(world,p);
        if(old==null||!old.isAir()&&!canUpgrade(old,c)||!valid(p,state))return;
        long other=pair(k,c);
        if(other==Long.MIN_VALUE||!state.canSurvive(world,p)
                ||state.getBlock() instanceof FallingBlock&&FallingBlock.isFree(world.getBlockState(p.below()))){
            processed.set(index);
            if(!revisiting)deferred.set(index);
            else d.note("等待支撑或成套方块 "+p.toShortString());
            return;
        }
        if(k!=other&&(!valid(pos(other),plan.cell(other).state())||!world.getBlockState(pos(other)).isAir())){
            processed.set(index);d.note("成套位置不可用 "+p.toShortString());return;
        }
        if(!flight&&!state.getCollisionShape(world,p).isEmpty()&&!escape(actor().blockPosition(),p,pos(other))){
            if(moveToStand(index,true))return;
            processed.set(index);
            if(!revisiting)deferred.set(index);
            else supply.stalled="封口前找不到安全退路 · "+p.toShortString();
            d.note("暂缓封口 "+p.toShortString());d.log("build.defer",Map.of("target",p.toShortString(),"feet",actor().blockPosition().toShortString()));
            return;
        }
        if(MachineAccess.protectedAt(world,p)||MachineAccess.protectedAt(world,pos(other))){
            processed.set(index);supply.stalled="机器保护范围内禁止施工 "+p.toShortString();return;
        }
        triedFeet.remove(k);
        int units=c.units()-(old.isAir()?0:1);
        if(now()==lastTick||!consume(c.item(),units))return;
        lastTick=now();attempts++;
        processed.set(index);
        if(state.getBlock() instanceof LeavesBlock)state=state.setValue(LeavesBlock.PERSISTENT,true);
        int flags=k==other?Block.UPDATE_ALL:Block.UPDATE_CLIENTS|Block.UPDATE_KNOWN_SHAPE;
        boolean wrote=world.setBlock(p,state,flags,512);
        if(!wrote&&world.getBlockState(p)==old){
            var refund=c.item().copyWithCount(units);
            actor().getInventory().placeItemBackInInventory(refund,net.minecraft.util.Prediction.SERVER_ONLY);
            d.note("写入被拒，已退回 "+p.toShortString());return;
        }
        if(other!=k&&present(k)&&world.getBlockState(pos(other)).isAir()){
            world.setBlock(pos(other),plan.cell(other).state(),Block.UPDATE_ALL,512);
            world.updateNeighborsAt(p,state.getBlock());
        }
        if(!present(k)||!present(other)){loss(k,units);return;}
        actor().swing(InteractionHand.MAIN_HAND,SwingAnimation.DEFAULT,true);
        placed++;reviews.add(new Review(now()+4,k,other,units));
    }
    private boolean arrive(BlockPos target){
        if(actor().level()==world&&actor().blockPosition().distSqr(target)<120*120)return true;
        BlockPos foot=target;
        if(WorldAccess.state(world,target)!=null){
            outer:for(int y=2;y>=-4;y--)for(int x=-2;x<=2;x++)for(int z=-2;z<=2;z++){
                var f=target.offset(x,y,z);
                if(WorldAccess.standable(world,actor(),f)){foot=f;break outer;}
            }
        }
        moving=new RouteTravel(d.routes,body,new RouteBook.Point("@build",plan.spec.dimension(),WorldAccess.coords(foot),null,""),0)
                .withRockets(d.config.flight?16:0);
        return false;
    }
    private boolean flightPass(BlockPos target){
        if(!d.config.flight||flyPasses>=2||actor().level()!=world)return false;
        var delta=Vec3.atCenterOf(target).subtract(actor().position());
        double len=Math.max(.1,delta.horizontalDistance());
        for(int r=12;r<=60;r+=3)for(int y=4;y>=-12;y--){
            var land=target.offset((int)Math.round(r*delta.x/len),y,(int)Math.round(r*delta.z/len));
            if(WorldAccess.state(world,land)!=null&&WorldAccess.standable(world,actor(),land)){
                moving=new ElytraJourney(body,land,2,8);flight=true;flyPasses++;return true;
            }
        }
        return false;
    }
    private Receipt build(){
        if(moving!=null){
            var r=moving.tick();
            if(r!=null){
                boolean wasFlight=flight;flight=false;
                moving.cancel();moving=null;
                if(walkingTo!=null){
                    walkingTo=null;
                    if(!r.state().equals("verified")){
                        d.log("build.routeFailed",Map.of("target",pos(plan.order[aimed]).toShortString(),"error",r.code()));
                        if(moveToStand(aimed,retreating))return null;
                        if(retreating)return blocked("无法撤离，请检查施工通道 "+actor().blockPosition().toShortString());
                    }
                }
                if(!r.state().equals("verified")){
                    if(aimed>=0&&!wasFlight&&flightPass(pos(plan.order[aimed])))return null;
                    if(aimed>=0){d.note("无法进入 "+pos(plan.order[aimed]).toShortString()+" "+r.code());processed.set(aimed);}
                    else return blocked(r.code());
                }
            }else if(!flight)return null;
        }
        first=processed.nextClearBit(first);
        if(first>=plan.order.length){
            if(!reviews.isEmpty()||moving!=null)return null;
            if(!deferred.isEmpty()&&!revisiting){
                revisiting=true;processed.andNot(deferred);deferred.clear();
                first=0;end=0;retried.clear();return null;
            }
            phase=d.order.fill?Phase.FILL:Phase.VERIFY;return null;
        }
        long lead=plan.order[first];var start=pos(lead);
        if(end<=first){
            end=first+1;while(end<plan.order.length&&(plan.order[end]>>8)==(lead>>8))end++;
            if(d.checkpoint.layer!=start.getY()){d.checkpoint.layer=start.getY();d.save();}
            flyPasses=0;
        }
        d.status="Y "+start.getY()+" · "+first+"/"+plan.order.length+" · 放置 "+placed;
        int best=-1,candidate=-1,shortAt=-1;
        double score=Double.MAX_VALUE;
        var inHand=new IdentityHashMap<Item,Integer>();
        for(int i=first;i<end;i++){
            if(processed.get(i))continue;
            var k=plan.order[i];var p=pos(k);var c=plan.cell(k);
            var old=WorldAccess.state(world,p);
            if(ignored(c)||hand(c)||c.units()==0||matches(old,c.state())||old!=null&&!old.isAir()&&!canUpgrade(old,c)){
                processed.set(i);continue;
            }
            if(old==null||!valid(p,c.state())){
                if(candidate<0)candidate=i;
                continue;
            }
            int n=c.units()-(old.isAir()?0:1);
            if(inHand.computeIfAbsent(c.item().getItem(),unused->loose(pack(),c.item()))<n){if(shortAt<0)shortAt=i;continue;}
            var v=Vec3.atCenterOf(p).subtract(actor().getEyePosition());
            double priority=flight?v.dot(actor().getDeltaMovement()):v.lengthSqr();
            if(priority<score){score=priority;best=i;}
        }
        if(best>=0){place(best);return null;}
        if(moving!=null)return null;
        if(shortAt>=0){
            var item=plan.cell(plan.order[shortAt]).item();
            if(d.config.split&&unpack(pack(),item))return null;
            int n=0;
            for(int i=first;i<Math.min(plan.order.length,first+4096);i++){
                if(processed.get(i))continue;
                var c=plan.cell(plan.order[i]);
                if(same(c.item(),item)&&!matches(WorldAccess.state(world,pos(plan.order[i])),c.state()))n+=c.units();
            }
            var target=plan.cell(plan.order[shortAt]);
            int min=target.units()-(world.getBlockState(pos(plan.order[shortAt])).isAir()?0:1);
            supply.request(item,min,n);
            return null;
        }
        if(candidate>=0){
            var target=pos(plan.order[candidate]);aimed=candidate;
            if(world.isOutsideBuildHeight(target)||!world.getWorldBorder().isWithinBounds(target)){
                processed.set(candidate);return null;
            }
            if(!arrive(target))return null;
            if(moveToStand(candidate,false))return null;
            if(!retried.add(plan.order[candidate])){
                if(!flightPass(target))processed.set(candidate);
                return null;
            }
            if(!flightPass(target)){
                processed.set(candidate);
                if(!revisiting)deferred.set(candidate);
                d.log("build.unreachable",Map.of("target",target.toShortString(),"feet",actor().blockPosition().toShortString()));
            }
        }
        return null;
    }
    private Receipt fill(){
        if(moving!=null){
            var r=moving.tick();if(r==null)return null;
            moving.cancel();moving=null;
            if(!r.state().equals("verified"))return blocked("填充位置不可达 "+r.code());
        }
        if(fillAt>=fillKeys.size()){phase=Phase.VERIFY;return null;}
        long k=fillKeys.get(fillAt);var p=pos(k);var f=plan.fills.get(k);
        if(ignored(plan.cell(k))||hand(plan.cell(k))){fillAt++;return null;}
        if(!arrive(p))return null;
        if(MachineAccess.protectedAt(world,p))return blocked("机器保护范围内禁止改写容器 "+p.toShortString());
        if(!matches(WorldAccess.state(world,p),plan.cell(k).state())||!(world.getBlockEntity(p) instanceof Container c)
                ||c instanceof RandomizableContainerBlockEntity loot&&loot.getLootTable()!=null){
            d.note("无法填充 "+p.toShortString());fillAt++;return null;
        }
        if(!close(actor(),p)){moving=new Navigation(body,p,Navigation.Mode.TOUCH,null).traversalOnly();return null;}
        d.status="按槽填充 "+(fillAt+1)+" / "+fillKeys.size();
        if(c instanceof CrafterBlockEntity crafter)for(int i=0;i<9;i++){
            if(crafter.isSlotDisabled(i)!=f.disabled().contains(i)&&c.getItem(i).isEmpty())crafter.setSlotState(i,!f.disabled().contains(i));
        }
        for(var e:f.slots().entrySet()){
            int slot=e.getKey();var want=e.getValue();
            if(slot>=c.getContainerSize())return blocked("槽位越界 "+p.toShortString());
            var old=c.getItem(slot);
            if(!old.isEmpty()&&!same(old,want)||old.getCount()>want.getCount())return blocked("槽位冲突 "+p.toShortString()+" #"+slot);
            int need=want.getCount()-old.getCount();if(need==0)continue;
            if(d.policy(material(want)).equals("hold")||!d.buildMode(material(want)).equals("auto"))continue;
            int from=find(pack(),want);
            if(from<0){
                if(!d.config.split||!unpack(pack(),want))supply.request(want,1,need);
                return null;
            }
            if(!fillAttempts.add(k+":"+slot+":"+old.getCount()))return blocked("填充物被抽走 "+p.toShortString());
            int moved=move(pack(),from,c,slot,need);
            if(moved==0)return blocked("容器拒绝填充 "+p.toShortString()+" #"+slot);
            return null;
        }
        fillAt++;return null;
    }
    final Set<String> fillAttempts=new HashSet<>();
    private int lastSample,previousPlaced,speed;
    void publish(){
        if(d.analyzing||supply.waiting)return;
        if(now()-lastSample>=20){
            speed=placed-previousPlaced;previousPlaced=placed;lastSample=now();
        }
        String label=switch(phase){
            case SUPPLY -> "备货";
            case VERIFY -> "复核";
            case COUNT -> "差量";
            case FILL -> "填充";
            case BUILD -> "打印 · Y "+d.checkpoint.layer;
        };
        int done=switch(phase){case SUPPLY->Math.max(0,supply.cursor-supply.shortages);case FILL->fillAt;case BUILD->first;default->scan;};
        int total=switch(phase){case SUPPLY->supply.keys.size();case FILL->fillKeys.size();default->plan.order.length;};
        ProjectOverlay.show(new ProjectOverlay.Frame(label,d.status,done+" / "+total,done,total,speed,false));
    }
    @Override public Receipt tick(){
        try{
            if((phase==Phase.BUILD||phase==Phase.FILL)&&!d.valid())return blocked("投影已变化或卸载，已停止放置，请重新选择");
            if(now()%4==0)publish();
            reconcile();
            if(!supply.stalled.isEmpty())return blocked(supply.stalled);
            if(phase!=Phase.VERIFY&&phase!=Phase.COUNT&&supply.search.tick())return null;
            if(supply.busy()||supply.producing()||supply.restocking())return null;
            if((phase==Phase.SUPPLY||phase==Phase.BUILD||phase==Phase.FILL)&&moving==null&&!flight&&actor().onGround()
                    &&supply.production.isEmpty()&&d.logistics.critical(actor())){
                supply.child=d.logistics.create(body,false);d.status="随身物资低于最低值，优先补给";return null;
            }
            return switch(phase){
                case COUNT,VERIFY->scan();
                case SUPPLY->{
                    var r=supply.prepare();
                    if(r==null)yield null;
                    if(r.state().equals("verified")&&d.order.construct&&d.order.automatic&&d.valid()
                            &&plan.order.length>0&&!d.order.fill&&!d.order.sensitive&&plan.fills.isEmpty()
                            &&plan.palette.stream().noneMatch(Cell::sensitive)){
                        phase=Phase.BUILD;d.order.stage="build";d.order.resume="build";d.status="备货完成，开始建造";d.save();yield null;
                    }
                    yield finish(r);
                }
                case BUILD->build();
                case FILL->fill();
            };
        }catch(RuntimeException error){
            AICraft.LOG.error("工程执行中断",error);
            return blocked("请复核现场 "+error.getMessage());
        }
    }
}
