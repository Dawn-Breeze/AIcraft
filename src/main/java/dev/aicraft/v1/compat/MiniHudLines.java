package dev.aicraft.v1.compat;

import dev.aicraft.v1.client.MiniLink;
import java.util.List;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;

/** Keep the cached list untouched, including when MiniHUD sorts it or reuses it across frames. */
@Pseudo
@Mixin(targets="fi.dy.masa.minihud.event.RenderHandler",remap=false)
abstract class MiniHudLines {
    @ModifyArg(method="onExtractGuiOverlayPost",index=10,require=0,at=@At(value="INVOKE",
            target="Lfi/dy/masa/malilib/render/RenderUtils;renderText(Lfi/dy/masa/malilib/render/GuiContext;IIDIILfi/dy/masa/malilib/config/HudAlignment;ZZZLjava/util/List;)I"))
    private List<String> aicraft$append(List<String> original){return MiniLink.append(original);}
}
