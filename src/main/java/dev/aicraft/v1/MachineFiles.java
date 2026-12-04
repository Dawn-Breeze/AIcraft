package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

final class MachineFiles {
    private MachineFiles() {}

    static JsonObject read(Path file) {
        try {
            return Files.exists(file) ? JsonParser.parseString(Files.readString(file)).getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("无法读取机器文件 " + file.getFileName(), error);
        }
    }

    static void write(Path file, JsonObject value) {
        try {
            Files.createDirectories(file.getParent());
            Path pending = Files.createTempFile(file.getParent(), ".machine-", ".pending");
            try {
                Files.writeString(pending, AICraft.JSON.toJson(value));
                Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法保存机器文件 " + file.getFileName(), error);
        }
    }

    static String id(String id) {
        if (!id.matches("[a-z][a-z0-9_-]{0,47}")) throw new IllegalArgumentException("ID 只能使用小写字母、数字、下划线和短横线。");
        return id;
    }

    static ServerLevel level(MinecraftServer server, String dimension) {
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(dimension)));
    }
}
