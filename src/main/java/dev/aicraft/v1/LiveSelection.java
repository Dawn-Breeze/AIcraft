package dev.aicraft.v1;

import net.minecraft.core.BlockPos;
import java.util.*;

/** Copy only immutable selection coordinates on the client thread. Never merge gaps between subregions. */
final class LiveSelection {
    record Box(String name,BlockPos a,BlockPos b){
        String coordinates(){return (a.toShortString()+" "+b.toShortString()).replace(",","");}
    }
    static List<Box> read(boolean all){
        try{
            var manager=Class.forName("fi.dy.masa.litematica.data.DataManager").getMethod("getSelectionManager").invoke(null);
            var area=manager.getClass().getMethod("getCurrentSelection").invoke(manager);
            if(area==null)throw new IllegalArgumentException("请先用投影工具框选区域");
            var selected=area.getClass().getMethod("getSelectedSubRegionBox").invoke(area);
            var boxes=(List<?>)area.getClass().getMethod("getAllSubRegionBoxes").invoke(area);
            if(!all&&selected==null&&boxes.size()>1)throw new IllegalArgumentException("请选中一个子区域");
            var result=new ArrayList<Box>();
            for(var b:!all&&selected!=null?List.of(selected):boxes){
                var a=(BlockPos)b.getClass().getMethod("getPos1").invoke(b);
                var end=(BlockPos)b.getClass().getMethod("getPos2").invoke(b);
                if(a==null||end==null)throw new IllegalArgumentException("选框缺少角点，请先补齐");
                result.add(new Box(String.valueOf(b.getClass().getMethod("getName").invoke(b)),a.immutable(),end.immutable()));
            }
            if(result.isEmpty())throw new IllegalArgumentException("没有可用选区");
            return result;
        }catch(ReflectiveOperationException|LinkageError e){throw new IllegalArgumentException("无法读取 Litematica 选框，请手填坐标");}
    }
}
