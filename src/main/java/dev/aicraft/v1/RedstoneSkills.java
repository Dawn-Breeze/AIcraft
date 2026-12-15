package dev.aicraft.v1;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.block.*;

final class RedstoneSkills {
    static void register(Tools tools) {
        tools.register("redstone.frame","操作普通或荧光物品展示框。pos 是框所在格，可用 entity 指定 UUID。op=inspect|insert|rotate|remove；insert 传 item；rotate 传 rotation=0..7。返回框内物品、转角及比较器读数。","pos op","item rotation entity",FrameControl::new);
        tools.register("redstone.interact","使用目标方块自身的原版交互。op=use|attack|step|shoot（右键、单次左键、走到触发格、用弓触发标靶或木按钮）。use 可选 hand=main|off、item、sneak、menuButton（讲台页码从0开始，按钮编号100+页码）；hit=[0..1,0..1,0..1] 是方块内表面命中点，可指定书架槽位，face 为该面的绝对方向。holdTicks 保持菜单或站位。回执区分动作发出与信号观测。","pos op",
                "block face item hand hit sneak menuButton holdTicks",RedstoneInteraction::new);
        tools.register("redstone.inspect","读取任意方块属性、六侧输入信号，以及原版支持的比较器模拟输出。","pos","",
                (body,args) -> Work.immediate(() -> Work.Receipt.verified(RedstoneInteraction.signals(body.player().level(),Tools.position(args,"pos")))));
        tools.register("build.faces","枚举目标空位 pos 四周和上下的可点击支撑块及其朝向目标的面。visibleNow 只表示当前眼位触及且射线可见，具体物品能否安装由放置试算决定。","pos","",
                (body,args) -> Work.immediate(() -> faces(body,Tools.position(args,"pos"))));
        tools.register("build.place_on","点 support 方块的 face 面放置 item。face=north 表示成品在支撑块北侧。支持容器表面、墙面/地面/天花板按钮与拉杆、立式/壁挂火把；中继器和比较器可传成品原版 facing。可选 supportBlock 校验支撑块 ID。","support face item","supportBlock facing properties temporary",RedstoneSkills::place);
        tools.register("redstone.press","对 pos 的原版按钮按一次，验证 powered 从 false 变为 true。已按下时报告 BUTTON_ALREADY_POWERED。","pos","",
                (body,args) -> new Control(body,Tools.position(args,"pos"),"powered","true",1));
        tools.register("redstone.configure","设置中继器 delay（1..4 整数）或比较器 mode（compare/subtract），两者选一。逐次原版右键，回读直到达标。","pos","delay mode",
                (body,args) -> {
                    if (args.has("delay")==args.has("mode")) throw new IllegalArgumentException("SPECIFY_DELAY_OR_MODE");
                    var pos=Tools.position(args,"pos");
                    if (args.has("delay")) return new Control(body,pos,"delay",Integer.toString(Tools.integer(args.get("delay"),"delay",1,4)),3);
                    String mode=Tools.string(args,"mode",12);
                    if (!List.of("compare","subtract").contains(mode)) throw new IllegalArgumentException("EXPECTED_COMPARE_OR_SUBTRACT");
                    return new Control(body,pos,"mode",mode,1);
                });
    }

    static Direction face(JsonObject args) {
        var face=Direction.byName(Tools.string(args,"face",8));
        if (face==null) throw new IllegalArgumentException("INVALID_FACE");
        return face;
    }

    private static Work.Receipt faces(RobotBody body,BlockPos target) {
        var actor=body.player();
        var world=actor.level();
        var at=WorldAccess.state(world,target);
        if (at==null) return Work.Receipt.blocked("TARGET_UNAVAILABLE");
        var candidates=new ArrayList<Map<String,Object>>();
        var unknown=new ArrayList<String>();
        for (Direction face : Direction.values()) {
            var support=target.relative(face.getOpposite());
            var state=WorldAccess.state(world,support);
            if (state==null) { unknown.add(face.getName()); continue; }
            if (state.canBeReplaced() || state.getShape(world,support).isEmpty()) continue;
            candidates.add(Map.of("support",WorldAccess.coords(support),"supportBlock",WorldAccess.id(state),
                    "face",face.getName(),"visibleNow",WorldAccess.contact(actor,actor.getEyePosition(),support,face)!=null));
        }
        return Work.Receipt.verified(Map.of("dimension",WorldAccess.dimension(world),"gameTime",world.getGameTime(),
                "position",WorldAccess.coords(target),"replaceable",at.canBeReplaced(),"candidates",candidates,"unreadFaces",unknown));
    }

    private static Work place(RobotBody body,JsonObject args) {
        var support=Tools.position(args,"support");
        var side=face(args);
        String id=SurvivalSkills.item(args);
        if (!(BuiltInRegistries.ITEM.getValue(Identifier.parse(id)) instanceof BlockItem item))
            throw new IllegalArgumentException("EXPECTED_BLOCK_ITEM");
        var desired=Tools.placementProperties(args);
        Block base=item.getBlock();
        Block result=base;
        boolean wall=side.getAxis().isHorizontal();
        if (base instanceof FaceAttachedHorizontalDirectionalBlock) {
            require(desired,"face",wall ? "wall" : side==Direction.UP ? "floor" : "ceiling");
            if (wall) require(desired,"facing",side.getName());
        } else if (base==Blocks.REDSTONE_TORCH || base==Blocks.TORCH || base==Blocks.SOUL_TORCH) {
            if (side==Direction.DOWN) throw new IllegalArgumentException("TORCH_REQUIRES_FLOOR_OR_WALL");
            if (wall) {
                result=base==Blocks.REDSTONE_TORCH ? Blocks.REDSTONE_WALL_TORCH :
                        base==Blocks.TORCH ? Blocks.WALL_TORCH : Blocks.SOUL_WALL_TORCH;
                require(desired,"facing",side.getName());
            }
        } else if ((base instanceof DiodeBlock || base==Blocks.REDSTONE_WIRE) && side!=Direction.UP) {
            throw new IllegalArgumentException("COMPONENT_REQUIRES_TOP_OF_SUPPORT");
        }
        return new BlockWork(body,support.relative(side),BlockWork.Operation.PLACE,side,null,id,desired,
                Tools.optionalId(args,"supportBlock"),BuiltInRegistries.BLOCK.getKey(result).toString());
    }
    private static void require(Map<String,String> desired,String key,String value) {
        String requested=desired.putIfAbsent(key,value);
        if (requested!=null && !requested.equals(value)) throw new IllegalArgumentException("ATTACHMENT_CONFLICT "+key+"="+value);
    }

    private static final class Control implements Work {
        private final RobotBody body;
        private final BlockPos pos;
        private final String property, desired;
        private final int limit;
        private final Navigation navigation;
        private int clicks;
        private String initial;

        Control(RobotBody body, BlockPos pos, String property,String desired,int limit) {
            this.body=body; this.pos=pos; this.property=property; this.desired=desired; this.limit=limit;
            navigation=new Navigation(body,pos,Navigation.Mode.TOUCH,null);
        }

        public Receipt tick() {
            var actor=body.player();
            var world=actor.level();
            var state=WorldAccess.state(world,pos);
            if (state==null) return failure("TARGET_UNAVAILABLE");
            boolean button=property.equals("powered");
            boolean valid=switch(property) {
                case "powered" -> state.getBlock() instanceof ButtonBlock;
                case "delay" -> state.getBlock() instanceof RepeaterBlock;
                default -> state.getBlock() instanceof ComparatorBlock;
            };
            if (!valid) return failure("UNEXPECTED_CONTROL_BLOCK");
            String current=WorldAccess.properties(state).get(property);
            if (initial==null) initial=current;
            if (desired.equals(current)) {
                if (button && clicks==0) return Receipt.blocked("BUTTON_ALREADY_POWERED",evidence(current));
                return Receipt.verified(evidence(current));
            }
            var arrived=navigation.tick();
            if (arrived==null || !arrived.state().equals("verified")) return arrived;
            if (actor.containerMenu!=actor.inventoryMenu) return failure("MENU_BUSY");
            if (!world.mayInteract(actor,pos)) return failure("ACTION_DENIED");
            if (!button && !actor.getAbilities().mayBuild) return failure("ACTION_DENIED");
            boolean sneaking=actor.isShiftKeyDown();
            try {
                actor.setShiftKeyDown(false);
                var interaction=RobotBody.use(actor,navigation.contact(),InteractionHand.MAIN_HAND);
                clicks++;
                var after=WorldAccess.state(world,pos);
                if (after==null || after.getBlock()!=state.getBlock()) return failure("EFFECT_UNCONFIRMED");
                String actual=WorldAccess.properties(after).get(property);
                if (!interaction.consumesAction() || actual.equals(current)) return Receipt.blocked("EFFECT_UNCONFIRMED",evidence(actual));
                if (actual.equals(desired)) return Receipt.verified(evidence(actual));
                return clicks>=limit ? Receipt.partial("SETTING_NOT_REACHED",evidence(actual)) : null;
            } finally {
                actor.setShiftKeyDown(sneaking);
            }
        }
        private Map<String,Object> evidence(String actual) {
            return Map.of("position",WorldAccess.coords(pos),"property",property,"initial",initial,"actual",actual,
                    "clicks",clicks,"changed",clicks>0 && !initial.equals(actual));
        }
        private Receipt failure(String code) {
            return clicks==0 ? Receipt.blocked(code) : Receipt.partial(code,progress());
        }
        @Override public Object progress() { return Map.of("position",WorldAccess.coords(pos),"clicks",clicks,"desired",desired); }
        @Override public void cancel() { navigation.cancel(); }
    }
}
