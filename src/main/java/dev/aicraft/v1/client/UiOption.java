package dev.aicraft.v1.client;

import com.google.gson.*;
import java.util.*;

/** Local values retain the existing aicraft-ui.json representation, including optional key bindings. */
final class UiOption {
    enum Kind { FLAG, INTEGER, DECIMAL, COLOR, ALIGNMENT, KEY }
    enum Alignment {
        TOP_LEFT("左上"), TOP_CENTER("上方居中"), TOP_RIGHT("右上"),
        CENTER_LEFT("左侧居中"), CENTER("居中"), CENTER_RIGHT("右侧居中"),
        BOTTOM_LEFT("左下"), BOTTOM_CENTER("下方居中"), BOTTOM_RIGHT("右下");
        final String label;
        Alignment(String label){this.label=label;}
    }
    final String id;
    final Kind kind;
    final Object initial;
    final double min,max;
    final boolean bindable;
    String label,hint;
    String keys="";
    private Object value;

    private UiOption(String id,Kind kind,Object initial,double min,double max,boolean bindable){
        this.id=id;this.kind=kind;this.value=this.initial=initial;this.min=min;this.max=max;this.bindable=bindable;
    }
    static UiOption flag(String id,boolean value){return new UiOption(id,Kind.FLAG,value,0,0,false);}
    static UiOption toggle(String id,boolean value){return new UiOption(id,Kind.FLAG,value,0,0,true);}
    static UiOption number(String id,int value,int min,int max){return new UiOption(id,Kind.INTEGER,value,min,max,false);}
    static UiOption decimal(String id,double value,double min,double max){return new UiOption(id,Kind.DECIMAL,value,min,max,false);}
    static UiOption color(String id,String value){return new UiOption(id,Kind.COLOR,value,0,0,false);}
    static UiOption alignment(String id){return new UiOption(id,Kind.ALIGNMENT,Alignment.TOP_LEFT,0,0,false);}
    static UiOption key(String id){return new UiOption(id,Kind.KEY,"",0,0,true);}
    int getIntegerValue(){return kind==Kind.COLOR?Integer.parseUnsignedInt(value.toString().substring(1),16):(int)value;}
    double getDoubleValue(){return (double)value;}
    boolean getBooleanValue(){return (boolean)value;}
    Alignment alignment(){return (Alignment)value;}
    void toggleBooleanValue(){value=!getBooleanValue();}
    void next(){
        if(kind==Kind.FLAG)toggleBooleanValue();
        else value=Alignment.values()[(alignment().ordinal()+1)%Alignment.values().length];
    }
    UiOption copyDefault(){return new UiOption(id,kind,initial,min,max,bindable);}
    void reset(){value=initial;keys="";}
    String display(){
        return switch(kind){
            case FLAG -> getBooleanValue()?"§a开启":"§c关闭";
            case ALIGNMENT -> alignment().label;
            default -> value.toString();
        };
    }
    boolean parse(String input){
        try{
            var text=input.strip();
            switch(kind){
                case FLAG -> {
                    if(!text.equalsIgnoreCase("true")&&!text.equalsIgnoreCase("false"))return false;
                    value=Boolean.parseBoolean(text);
                }
                case INTEGER -> {
                    int n=Integer.parseInt(text);
                    if(n<min||n>max)return false;
                    value=n;
                }
                case DECIMAL -> {
                    double n=Double.parseDouble(text);
                    if(!Double.isFinite(n)||n<min||n>max)return false;
                    value=n;
                }
                case COLOR -> {
                    if(!text.matches("#?[0-9a-fA-F]{8}"))return false;
                    value="#"+text.replace("#","").toUpperCase(Locale.ROOT);
                }
                case ALIGNMENT -> value=Alignment.valueOf(text.toUpperCase(Locale.ROOT));
                default -> {return false;}
            }
            return true;
        }catch(IllegalArgumentException invalid){return false;}
    }
    JsonElement primitive(){
        if(value instanceof Number n)return new JsonPrimitive(n);
        if(value instanceof Boolean b)return new JsonPrimitive(b);
        return new JsonPrimitive(kind==Kind.ALIGNMENT?alignment().name().toLowerCase(Locale.ROOT):value.toString());
    }
    void read(JsonElement entry){
        if(entry==null||entry.isJsonNull())return;
        if(entry.isJsonPrimitive()){parse(entry.getAsString());return;}
        var obj=entry.getAsJsonObject();
        if(kind==Kind.FLAG&&obj.has("enabled"))parse(obj.get("enabled").getAsString());
        if(bindable){
            var binding=obj.has("hotkey")?obj.getAsJsonObject("hotkey"):obj;
            if(binding.has("keys")){
                keys=binding.get("keys").getAsString().toUpperCase(Locale.ROOT).replace(" ","");
                if(Arrays.stream(keys.split(",")).anyMatch(Set.of("F8","F9","T")::contains))keys="";
            }
        }
    }
    JsonElement write(JsonElement previous){
        if(!bindable)return primitive();
        var obj=previous!=null&&previous.isJsonObject()?previous.getAsJsonObject():new JsonObject();
        var binding=obj;
        if(kind==Kind.FLAG){
            obj.addProperty("enabled",getBooleanValue());
            binding=obj.has("hotkey")&&obj.get("hotkey").isJsonObject()?obj.getAsJsonObject("hotkey"):new JsonObject();
            obj.add("hotkey",binding);
        }
        binding.addProperty("keys",keys);
        return obj;
    }
}
