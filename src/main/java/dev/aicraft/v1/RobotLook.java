package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/** Integrated worlds share the immutable settings snapshot with the render thread. */
public record RobotLook(String name,String png,boolean slim) {
    static volatile RobotLook current=new RobotLook("","",false);
    static volatile UUID actor;
    static String label(){return current.name.isEmpty()?"机器人":current.name;}
    public static RobotLook active(){return actor==null?null:current;}
    public static RobotLook forPlayer(UUID id){return id.equals(actor)?current:null;}
    static void load(Path dir){
        actor=null;
        current=new RobotLook("","",false);
        try{current=parse(MachineFiles.read(dir.resolve("appearance.json")));}
        catch(RuntimeException bad){System.err.println("AICraft: 忽略损坏的外观配置");}
    }
    static void save(Path dir,JsonObject args){
        RobotLook next=parse(args);
        MachineFiles.write(dir.resolve("appearance.json"),AICraft.JSON.toJsonTree(next).getAsJsonObject());
        current=next;
    }
    private static RobotLook parse(JsonObject args){
        String name=Warehouse.get(args,"name","").strip();
        if(!name.matches("[\\p{L}\\p{N}_ -]{0,16}"))throw new IllegalArgumentException("名称最多 16 个字，可含空格、下划线和短横线");
        String png=Warehouse.get(args,"png",current.png);
        if(!png.isEmpty()&&!png.equals(current.png)){
            if(png.length()>350000)throw new IllegalArgumentException("皮肤文件过大");
            png=encode(Base64.getDecoder().decode(png));
        }
        return new RobotLook(name,png,args.has("slim")&&args.get("slim").getAsBoolean());
    }
    static String importFile(Path file){
        try(var in=Files.newInputStream(file)){return encode(in.readNBytes(262145));}
        catch(IOException e){throw new IllegalArgumentException("无法读取本地皮肤文件");}
    }
    // Inspect IHDR before decoding. Re-encode pixels only, without paths, comments or metadata.
    private static String encode(byte[] bytes){
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))){
            if(bytes.length>262144||in.readLong()!=0x89504e470d0a1a0aL||in.readInt()!=13||in.readInt()!=0x49484452
                    ||in.readInt()!=64||in.readInt()!=64)throw new IOException();
            var image=ImageIO.read(new ByteArrayInputStream(bytes));
            if(image==null||image.getWidth()!=64||image.getHeight()!=64)throw new IOException();
            var out=new ByteArrayOutputStream();
            ImageIO.write(image,"png",out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        }catch(IOException e){throw new IllegalArgumentException("请选择 64×64 的 PNG 皮肤，最大 256 KiB");}
    }
}
