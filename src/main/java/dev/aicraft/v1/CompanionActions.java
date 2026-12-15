package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.Vec3;

final class CompanionActions {
    static void register(Tools tools){
        tools.register("companion.move","到玩家身边或持续跟随，mode=come|follow，distance 1..6，seconds 跟随秒数，0 为持续至停止。同维度按实时位置更新，不拆建。","mode","distance seconds",Follow::new);
        tools.register("body.wait","原地等待 seconds 秒，按游戏时间，最多 3600 秒。", "seconds","",(body,a)->new Work(){
            final int goal=Tools.integer(a.get("seconds"),"seconds",1,3600)*20;
            int waited;
            public Receipt tick(){body.stop();return ++waited>=goal?Receipt.verified(progress()):null;}
            public Object progress(){return Map.of("waitedTicks",waited,"goalTicks",goal);}
            public boolean yieldForDefense(){return true;}
        });
        tools.register("world.sweep","拾取附近各类掉落物，选填 item、radius 1..24 和 center，默认 12 格，不拆建。返回实际拾取数量，按开始时已加载的掉落物追踪。","","item radius center",Sweep::new);
    }
    static ServerPlayer owner(ServerPlayer p){
        return p.level().players().stream().filter(v->p.level().getServer().isSingleplayerOwner(v.nameAndId())&&v.isAlive()&&!v.isSpectator()).findFirst().orElse(null);
    }
    static final class Follow implements Work {
        final RobotBody body;
        final boolean follow;
        final int range,ticks;
        int age,failures,retry;
        BlockPos last;
        Navigation walk;
        Follow(RobotBody body,JsonObject a){
            this.body=body;follow=switch(Tools.string(a,"mode",6)){
                case "come"->false;case "follow"->true;default->throw new IllegalArgumentException("请选择 come 或 follow");};
            range=a.has("distance")?Tools.integer(a.get("distance"),"distance",1,6):2;
            ticks=follow?(a.has("seconds")?Tools.integer(a.get("seconds"),"seconds",0,3600)*20:0):2400;
        }
        public Receipt tick(){
            var p=body.player();var player=owner(p);
            if(player==null)return Receipt.blocked("玩家不在本维度或不可跟随",progress());
            age++;
            if(follow&&ticks>0&&age>=ticks)return Receipt.verified(progress());
            if(!follow&&age>ticks)return Receipt.partial("接近玩家超时",progress());
            if(p.distanceToSqr(player)<=(range+.75)*(range+.75)&&p.hasLineOfSight(player)){
                cancel();failures=0;body.lookAt(player.getEyePosition());
                return follow?null:Receipt.verified(progress());
            }
            if(age<retry)return null;
            if(walk!=null&&age%10==0&&last.distSqr(player.blockPosition())>4)cancel();
            if(walk==null){
                last=player.blockPosition().immutable();
                walk=new Navigation(body,last,Navigation.Mode.NEAR,null,null,1,1).traversalOnly();
            }
            var result=walk.tick();
            if(result!=null){
                cancel();retry=age+10;
                if(++failures>=6)return Receipt.partial("无法到达玩家附近",progress());
            }
            return null;
        }
        public void cancel(){if(walk!=null){walk.cancel();walk=null;}body.stop();}
        public Object progress(){return Map.of("following",follow,"ticks",age,"feet",WorldAccess.coords(body.player().blockPosition()));}
        public boolean yieldForDefense(){return true;}
    }
    static final class Sweep implements Work {
        final RobotBody body;
        final ServerPlayer p;
        final Vec3 center;
        final int radius;
        final Map<Item,Integer> before=new HashMap<>();
        final List<ItemEntity> drops=new ArrayList<>();
        ItemEntity current;
        Navigation walk;
        int age,attempts,skipped;
        boolean truncated;
        Sweep(RobotBody b,JsonObject a){
            body=b;p=b.player();
            center=a.has("center")?Vec3.atCenterOf(Tools.position(a,"center")):p.position();
            if(center.distanceToSqr(p.position())>24*24)throw new IllegalArgumentException("请先前往拾取区域");
            radius=a.has("radius")?Tools.integer(a.get("radius"),"radius",1,24):12;
            var id=a.has("item")?ProjectDesk.itemId(Tools.string(a,"item",128)):null;
            var bounds=new net.minecraft.world.phys.AABB(center,center).inflate(radius);
            drops.addAll(p.level().getEntitiesOfClass(ItemEntity.class,bounds,e->!Discard.marked(e)&&e.isAlive()&&e.distanceToSqr(center)<=radius*radius
                    &&(id==null||WorldAccess.item(e.getItem()).equals(id))));
            drops.sort(Comparator.comparingDouble(p::distanceToSqr));
            if(drops.size()>128){truncated=true;drops.subList(128,drops.size()).clear();}
            for(var e:drops)before.putIfAbsent(e.getItem().getItem(),picked(e.getItem().getItem()));
        }
        int picked(Item item){return p.getStats().getValue(Stats.ITEM_PICKED_UP.get(item));}
        public void cancel(){if(walk!=null){walk.cancel();walk=null;}}
        void next(boolean missed){cancel();if(missed)skipped++;drops.remove(current);current=null;attempts=0;}
        public Receipt tick(){
            if(++age>3600)return Receipt.partial("拾取超时",progress());
            drops.removeIf(e->!e.isAlive());
            if(current!=null&&!current.isAlive())next(false);
            if(drops.isEmpty())return truncated||skipped>0?Receipt.partial("部分掉落物未处理",progress()):Receipt.verified(progress());
            if(current==null)current=drops.stream().min(Comparator.comparingDouble(p::distanceToSqr)).orElseThrow();
            if(++attempts>200||current.level()!=p.level()||current.distanceToSqr(center)>radius*radius){next(true);return null;}
            if(current.getBoundingBox().intersects(p.getBoundingBox().inflate(1,.5,1))){
                cancel();
                if(!current.hasPickUpDelay()){
                    current.playerTouch(p);
                    if(!current.isAlive())next(false);else if(attempts>=30)next(true);
                }
                return null;
            }
            if(walk==null)walk=new Navigation(body,current.blockPosition(),Navigation.Mode.NEAR,null,null,1,1).traversalOnly();
            var result=walk.tick();
            if(result!=null){cancel();if(!result.state().equals("verified"))next(true);}
            return null;
        }
        public Object progress(){
            var items=new TreeMap<String,Integer>();
            before.forEach((i,n)->{int amount=picked(i)-n;if(amount>0)items.put(WorldAccess.item(i.getDefaultInstance()),amount);});
            return Map.of("collected",items,"skipped",skipped,"remaining",drops.size(),"truncated",truncated);
        }
        public boolean yieldForDefense(){return true;}
    }
    static String summary(String tool,Work.Receipt result,com.google.gson.JsonElement raw){
        if(raw==null||!raw.isJsonObject())return null;
        var e=raw.getAsJsonObject();
        String tail=result.state().equals("verified")?"":" · "+result.code();
        return switch(tool){
            case "pack.give","pack.drop" -> {
                String key=tool.equals("pack.give")?"delivered":"dropped";
                yield e.has(key)?(key.equals("delivered")?"已交到背包 ":"已抛出 ")+e.get("item").getAsString()+" ×"+e.get(key)+tail:"未转移物品"+tail;
            }
            case "world.sweep" -> "已拾取 "+e.get("collected")+" · 跳过 "+e.get("skipped")+tail;
            case "combat.clear" -> !e.has("skipped")?"清怪中止"+tail:"清怪结束 · 确认击杀 "+e.get("defeats")+" / "+e.get("requested")+" · 跳过 "+e.getAsJsonObject("skipped").size()+tail;
            case "companion.move" -> result.state().equals("verified")?"已到达或跟随结束":"移动中止"+tail;
            case "body.wait" -> "等待结束"+tail;
            default -> null;
        };
    }
    record Quick(String tool,JsonObject args){}
    // Whole utterances only. Compound requests stay with the planner.
    static Quick quick(String text,Knowledge knowledge,ServerPlayer player,RobotBody body){
        var s=text.strip().replaceAll("[。！!]+$","").replaceFirst("^(请|麻烦你)","");
        var a=new JsonObject();
        if(Set.of("跟我","跟着我","跟紧我","跟随我","跟我走","过来","过来一下","到我这里","来我这里","到我身边").contains(s)){
            a.addProperty("mode",s.startsWith("跟")?"follow":"come");return new Quick("companion.move",a);
        }
        if(Set.of("到我指的地方","去我指的地方","去我看的地方","去我指的方块旁边").contains(s)){
            if(body.player().level()!=player.level())return null;
            var anchor=Perception.anchor(player);
            if(!anchor.has("focus"))return null;
            a.add("pos",anchor.get("focus"));a.addProperty("mode","near");a.addProperty("radius",2);
            return new Quick("world.goto",a);
        }
        if(Set.of("清怪","清理附近的怪物","清理附近的怪","清一下附近的怪","清理周围的怪物").contains(s))
            return new Quick("combat.clear",a);
        if(Set.of("捡起附近的掉落物","捡起周围的掉落物","捡东西","清理掉落物","把附近的掉落物捡起来").contains(s))
            return new Quick("world.sweep",a);
        var wait=Pattern.compile("(?:原地)?(?:等|等待)([0-9]{1,4})秒").matcher(s);
        if(wait.matches()){a.addProperty("seconds",Integer.parseInt(wait.group(1)));return new Quick("body.wait",a);}
        var mobs=Pattern.compile("(清理|清掉|击杀|杀掉|打掉|杀死|消灭|杀|打)(?:附近|周围)?(?:([0-9]{1,2})格(?:内)?)?的?(?:所有|全部)?(?:([0-9]{1,2}|一|两|三)只)?(怪|怪物|敌对生物|僵尸|小白|骷髅|苦力怕|爬行者|蜘蛛|溺尸|史莱姆|女巫|烈焰人)").matcher(s);
        if(mobs.matches()){
            var type=switch(mobs.group(4)){
                case "僵尸"->"zombie";case "小白","骷髅"->"skeleton";case "苦力怕","爬行者"->"creeper";
                case "蜘蛛"->"spider";case "溺尸"->"drowned";case "史莱姆"->"slime";case "女巫"->"witch";case "烈焰人"->"blaze";default->"";};
            if(!type.isBlank())a.addProperty("type","minecraft:"+type);
            if(mobs.group(2)!=null)a.addProperty("radius",Integer.parseInt(mobs.group(2)));
            if(mobs.group(3)!=null)a.addProperty("count",number(mobs.group(3)));
            return new Quick("combat.clear",a);
        }
        var m=Pattern.compile("(扔掉|扔出|丢掉|丢弃|丢出|扔给我|丢给我|给我)([0-9]{1,4}|一|两|三)(个|组|块|根|只|把|颗|枚|份)([a-z0-9_:.一-龥]+)").matcher(s);
        if(!m.matches()||!BoxedItems.term(m.group(4)).prefix().isEmpty())return null;
        try{
            String id=knowledge.itemId(m.group(4));
            int n=number(m.group(2));
            if(m.group(3).equals("组"))n*=AssemblyStation.stack(id).getMaxStackSize();
            a.addProperty("item",id);a.addProperty("amount",n);
            if(m.group(1).endsWith("给我")){
                if(player.level()!=body.player().level()||player.distanceToSqr(body.player())>16||!body.player().hasLineOfSight(player)
                    ||ProjectStock.loose(body.player().getInventory(),AssemblyStation.stack(id))<n)return null;
                if(m.group(1).equals("给我"))return new Quick("pack.give",a);
            }
            if(m.group(1).endsWith("给我"))a.addProperty("toOwner",true);
            return new Quick("pack.drop",a);
        }catch(IllegalArgumentException unmatched){return null;}
    }
    static int number(String n){return switch(n){case "一"->1;case "两"->2;case "三"->3;default->Integer.parseInt(n);};}
}
