package dev.aicraft.v1.mixin;

import dev.aicraft.v1.BoundStorage;
import java.util.UUID;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockEntity.class)
abstract class StorageIdentity implements BoundStorage {
    @Unique private static final String AICRAFT_STORAGE_ID = "aicraft:storage_id";
    @Unique private String aicraft$storageId;

    @Override public String aicraft$getStorageId() { return aicraft$storageId; }

    @Override public String aicraft$bindStorage() {
        if (aicraft$storageId == null) {
            aicraft$storageId = UUID.randomUUID().toString();
            ((BlockEntity)(Object)this).setChanged();
        }
        return aicraft$storageId;
    }

    @Inject(method = "loadWithComponents", at = @At("TAIL"))
    private void aicraft$loadStorageId(ValueInput input, CallbackInfo ci) {
        aicraft$storageId = input.getString(AICRAFT_STORAGE_ID).orElse(null);
    }

    @Inject(method = "saveWithoutMetadata(Lnet/minecraft/world/level/storage/ValueOutput;)V", at = @At("TAIL"))
    private void aicraft$saveStorageId(ValueOutput output, CallbackInfo ci) {
        if (aicraft$storageId != null) output.putString(AICRAFT_STORAGE_ID, aicraft$storageId);
    }
}
