package dev.aicraft.v1;

import com.mojang.serialization.DynamicOps;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import static dev.aicraft.v1.PrintBlueprint.*;

/** Read the optional client mod on its owner thread. Only a detached snapshot enters the server. */
public final class LivePlacements {
    record Row(String id,Spec spec,int blocks,boolean selected,long modified) {
        String title(){return (selected?"◆ ":"")+spec.file()+"   ·   "+spec.main().origin().toShortString()+"   ·   "+blocks+" 格";}
    }
    record Capture(Row row,CompoundTag data,Guard guard){}
    static final class Guard {
        private final Row row;
        private volatile boolean valid=true;
        Guard(Row row){this.row=row;}
        boolean valid(){return valid;}
    }
    private static volatile Guard watched;
    private LivePlacements(){}
    private static Object call(Object object,String method)throws ReflectiveOperationException{
        return object.getClass().getMethod(method).invoke(object);
    }
    private static Object manager()throws ReflectiveOperationException{
        return Class.forName("fi.dy.masa.litematica.data.DataManager").getMethod("getSchematicPlacementManager").invoke(null);
    }
    private static Transform transform(Object object,boolean main)throws ReflectiveOperationException{
        var pos=(BlockPos)call(object,main?"getOrigin":"getPos");
        return new Transform(pos.getX(),pos.getY(),pos.getZ(),((Enum<?>)call(object,"getRotation")).name(),
                ((Enum<?>)call(object,"getMirror")).name(),(boolean)call(object,"isEnabled"));
    }
    private static Row read(Object placement,String dim,boolean selected)throws ReflectiveOperationException{
        var subs=new TreeMap<String,Transform>();
        for(var part:(Collection<?>)call(placement,"getAllSubRegionsPlacements"))
            subs.put((String)call(part,"getName"),transform(part,false));
        var spec=new Spec((String)call(placement,"getName"),dim,transform(placement,true),Collections.unmodifiableMap(subs),"");
        var meta=call(call(placement,"getSchematic"),"getMetadata");
        return new Row(String.valueOf(call(placement,"getHashId")),spec,(int)call(meta,"getTotalBlocks"),selected,(long)call(meta,"getTimeModified"));
    }
    static List<Row> list(String dim)throws ReflectiveOperationException{
        var manager=manager();
        var selected=call(manager,"getSelectedSchematicPlacement");
        var result=new ArrayList<Row>();
        for(var p:(List<?>)call(manager,"getAllSchematicsPlacements"))
            if((boolean)call(p,"isEnabled"))result.add(read(p,dim,p==selected));
        result.sort(Comparator.comparing(Row::selected).reversed());
        return result;
    }
    private static Object find(Row row)throws ReflectiveOperationException{
        for(var p:(List<?>)call(manager(),"getAllSchematicsPlacements")){
            if(!row.id().equals(String.valueOf(call(p,"getHashId"))))continue;
            var now=read(p,row.spec().dimension(),row.selected());
            if(row.equals(now))return p;
        }
        return null;
    }
    @SuppressWarnings("unchecked")
    static Capture capture(Row row)throws ReflectiveOperationException{
        var p=find(row);
        if(p==null)throw new IllegalArgumentException("投影已变化，请刷新后重新选择");
        Object raw=call(call(p,"getSchematic"),"writeToData");
        var ops=(DynamicOps<Object>)Class.forName("fi.dy.masa.malilib.util.data.tag.util.DataOps").getField("INSTANCE").get(null);
        var nbt=(CompoundTag)ops.convertTo(NbtOps.INSTANCE,raw);
        if(!nbt.contains("Regions"))throw new IllegalArgumentException("无法读取投影区域");
        var guard=new Guard(row);
        return new Capture(row,nbt,guard);
    }
    static void watch(Guard next){watched=next;}
    public static void tick(String dimension){
        var guard=watched;
        if(guard==null||!guard.valid)return;
        if(dimension==null){guard.valid=false;watched=null;return;}
        if(!guard.row.spec().dimension().equals(dimension))return;
        try{if(find(guard.row)==null)guard.valid=false;}
        catch(ReflectiveOperationException|LinkageError|RuntimeException e){guard.valid=false;}
    }
}
