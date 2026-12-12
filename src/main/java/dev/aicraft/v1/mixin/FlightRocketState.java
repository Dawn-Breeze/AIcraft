package dev.aicraft.v1.mixin;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(FireworkRocketEntity.class)
public interface FlightRocketState {
    @Accessor("attachedToEntity") LivingEntity aicraft$attachedTo();
    @Accessor("life") int aicraft$life();
    @Accessor("lifetime") int aicraft$lifetime();
}
