package dev.aicraft.v1;

import java.util.*;
import com.google.gson.*;
import static dev.aicraft.v1.PrintBlueprint.*;

/** Saved per placement. A material's sourcing decision is independent of its construction decision. */
final class ProjectOrder {
    Map<String,String> mode=new TreeMap<>(),build=new TreeMap<>();
    Map<String,Integer> amounts=new TreeMap<>();
    Set<String> released=new TreeSet<>();
    String memo="",source="auto",stage="materials",resume="supply";
    transient boolean stagedOnly=true;
    boolean construct,automatic,fill,sensitive,configured,carry;
    ProjectStock.Port destination;
    void apply(ProjectDesk d,JsonObject form){
        String op=Tools.string(form,"op",24);
        String key=form.has("key")?form.get("key").getAsString():"";
        if(!key.isEmpty()&&!d.plan.materials.containsKey(key))throw new IllegalArgumentException("清单已改变，请刷新");
        String value=form.has("value")?form.get("value").getAsString().strip():"";
        if(key.isBlank()&&Set.of("amount","release","build").contains(op))throw new IllegalArgumentException("请选择材料");
        switch(op){
            case "provided" -> {
                for(String k:provided(d)){
                    mode.put(k,"none");amounts.remove(k);
                }
            }
            case "mode" -> {
                if(!Set.of("normal","exact","none").contains(value))throw new IllegalArgumentException("无效备货方式");
                for(String k:d.plan.materials.keySet()){
                    if(!key.isEmpty()&&!key.equals(k))continue;
                    if(key.isEmpty()&&(d.policy(k).equals("hold")||d.protectedKey(k)))continue;
                    if(!value.equals("none")&&d.protectedKey(k)&&!released.contains(k))
                        throw new IllegalArgumentException("请在物料详情单独允许特殊物品");
                    mode.put(k,value);amounts.remove(k);
                }
            }
            case "amount" -> {
                int n=Integer.parseInt(value);
                if(n<0||n>100000000)throw new IllegalArgumentException("请输入 0 至 1 亿的数量");
                if(n>0&&d.protectedKey(key)&&!released.contains(key))throw new IllegalArgumentException("母方块需单独授权");
                if(n==0){mode.put(key,"none");amounts.remove(key);}
                else{mode.put(key,"exact");amounts.put(key,n);}
            }
            case "release" -> {
                if(!d.protectedKey(key))throw new IllegalArgumentException("无需特殊授权");
                if(!released.add(key)){released.remove(key);amounts.remove(key);mode.remove(key);}
                else mode.put(key,"exact");
            }
            case "build" -> {
                if(!Set.of("auto","manual","ignore").contains(value))throw new IllegalArgumentException("无效建造方式");
                build.put(key,value);
                if(value.equals("ignore")){mode.put(key,"none");amounts.remove(key);}
            }
            case "source" -> {
                if(!Set.of("auto","warehouse","stock").contains(value))throw new IllegalArgumentException("无效来源");
                source=value;
            }
            case "memo" -> {
                if(value.length()>2000)throw new IllegalArgumentException("备注最多 2000 字");
                memo=value;
            }
            case "destination" -> {
                if(value.equals("default")||value.equals("pack")){destination=null;carry=value.equals("pack");}
                else{
                    var pos=Tools.position(form,"pos");
                    var level=MachineFiles.level(d.server,Tools.string(form,"dimension",96));
                    if(level==null||ProjectStock.at(level,pos)==null||level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.AbstractFurnaceBlock)
                        throw new IllegalArgumentException("请将准星对准可用箱子或木桶，再打开工程");
                    if(level==MachineFiles.level(d.server,d.plan.spec.dimension())&&d.plan.cells.containsKey(PrintBlueprint.key(pos)))
                        throw new IllegalArgumentException("请使用投影范围之外的交付箱");
                    destination=new ProjectStock.Port("site",WorldAccess.dimension(level),pos.getX(),pos.getY(),pos.getZ(),0,0,"");carry=false;
                }
                d.checkpoint.shipped.clear();
            }
            case "automatic" -> {automatic=!automatic;if(automatic)construct=true;}
            case "construct" -> {construct=!construct;if(!construct)automatic=false;}
            case "fill" -> fill=!fill;
            case "sensitive" -> sensitive=!sensitive;
            default -> throw new IllegalArgumentException("未知清单操作");
        }
    }
    List<String> provided(ProjectDesk d){
        if(memo.isBlank())return List.of();
        var result=new ArrayList<String>();
        for(var e:d.plan.materials.entrySet()){
            String label=e.getValue().getHoverName().getString();
            if(d.target(e.getKey(),d.need(e.getKey()))<=0||label.isBlank())continue;
            for(String line:memo.split("[，。；,;\\n]")){
                if(!line.contains(label))continue;
                if(line.contains("我提供")||line.contains("我自己提供")||line.contains("我来准备")||
                    line.contains("我自备")||line.contains("不用备货")||line.contains("不需要备货")){
                    result.add(e.getKey());break;
                }
            }
        }
        return result;
    }
    boolean warehouse(){
        return source.equals("warehouse")||memo.matches("(?s).*(只从仓库|只用仓库|仅从仓库|仅用仓库|只从全物品|只用全物品).*");
    }
    boolean stockOnly(){
        return warehouse()||source.equals("stock")||memo.matches("(?s).*(只用库存|仅用库存|不要生产|禁止生产|不允许生产|不需要合成|不要合成|不用合成|无需合成|禁止合成|不允许合成|不合成|别合成|只取成品|只用成品|都是现成的).*");
    }
    boolean needsPolicy(){
        if(memo.isBlank())return false;
        // Unambiguous inventory-only instructions work offline. Resolve other constraints before touching stock.
        if(memo.matches("(只从|仅从|只用|仅用)(仓库|全物品)(取货|拿货)?[。！]?"))return false;
        if(memo.matches("(优先|先)(搜索|拿|取|找|用|获取)?(现成的?)?(库存|成品|成品方块)([，, ]*(不足|不够|缺口|缺的)(再|才)(合成|生产|加工))?[。！]?"))return false;
        return !stockOnly()||memo.matches("(?s).*(保留|留[下给出]|最多|不超过|限|除了|只从|仅从|优先|禁止取|不要取|别取|不许|不准|别动|不要动|不能|不动|不取|不拿|不要用|不用拿|不要拿|[0-9]|仓库|全物品|箱|机器|区域|坐标|基地|不允许取).*");
    }
    boolean noStart(){
        return stockOnly()||memo.matches("(?s).*(不能|不要|禁止|不允许|不准|别).{0,6}(开机|启动|开.*机).*");
    }
    boolean authorized(String name){
        return !noStart()&&memo.lines().flatMap(l->Arrays.stream(l.split("[，。；,;]"))).anyMatch(clause->
            !clause.matches(".*(不|别|禁止|仅|除非|先问|如果).*")&&
            (clause.strip().equals("允许启动"+name)||clause.strip().equals("可以开"+name)||clause.strip().equals("允许开"+name)));
    }
    List<ProjectStock.Port> sites(ProjectDesk d){
        if(carry)return List.of();
        return destination!=null?List.of(destination):d.config.ports.stream().filter(ProjectStock.Port::site).toList();
    }
}
