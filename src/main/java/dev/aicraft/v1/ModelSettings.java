package dev.aicraft.v1;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

@Environment(EnvType.CLIENT)
final class ModelSettings extends Screen {
    private EditBox key;
    private String source;
    private String hint = "填写后点击「保存并使用」";

    private ModelSettings() { super(Component.literal("AICraft 模型设置")); }

    static void open() {
        var client = Minecraft.getInstance();
        client.execute(() -> client.gui.setScreen(new ModelSettings()));
    }

    @Override protected void init() {
        int fieldWidth = Math.min(280, width - 24);
        int x = (width - fieldWidth) / 2;
        int y = height / 2 - 31;
        var file = Model.keyFile();
        var legacy = file.resolveSibling("localbot.key");
        boolean environment = !Model.environmentKey().isEmpty();
        boolean configured = Files.isRegularFile(file);
        source = environment ? "当前来源：环境变量 DEEPSEEK_API_KEY" : configured ? "当前来源：config/aicraft.key" : "当前尚未配置密钥";

        key = addRenderableWidget(new EditBox(font, x, y, fieldWidth, 20, Component.literal("DeepSeek API 密钥")) {
            @Override protected MutableComponent createNarrationMessage() { return Component.literal("DeepSeek API 密钥"); }
        });
        key.setMaxLength(270);
        key.setHint(Component.literal(configured ? "粘贴新密钥以替换当前配置" : "粘贴 DeepSeek API 密钥"));
        key.addFormatter((text, offset) -> Component.literal("*".repeat(text.length())).getVisualOrderText());
        key.setEditable(!environment);
        var save = addRenderableWidget(Button.builder(Component.literal("保存并使用"), button -> save(key.getValue()))
                .bounds(x, y + 27, fieldWidth, 20).build());
        save.active = !environment;

        if (!environment && !configured && Files.isRegularFile(legacy)) {
            addRenderableWidget(Button.builder(Component.literal("沿用旧版密钥"), button -> {
                try {
                    save(Files.readString(legacy));
                } catch (IOException error) {
                    hint = "无法读取旧版密钥，请粘贴 DeepSeek API 密钥。";
                }
            }).bounds(x, y + 51, fieldWidth, 20).build());
        }
        if (environment) hint = "要使用窗口保存的新密钥，请先移除环境变量后重启游戏。";
        else setInitialFocus(key);
    }

    private void save(String text) {
        String credential = text.strip();
        if (!credential.matches("[A-Za-z0-9._-]{8,256}")) {
            hint = "请输入 8 到 256 位字母、数字或 . _ -。";
            return;
        }
        var file = Model.keyFile();
        try {
            Files.createDirectories(file.getParent());
            var temp = Files.createTempFile(file.getParent(), "aicraft-key-", ".tmp");
            try {
                Files.writeString(temp, credential + System.lineSeparator());
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            onClose();
        } catch (IOException error) {
            hint = "保存失败，请检查实例 config 目录的写入权限。";
        }
    }

    @Override public void removed() {
        if (key != null) key.setValue("");
        super.removed();
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int y = height / 2 - 31;
        graphics.centeredText(font, title, width / 2, y - 34, 0xFFFFFFFF);
        graphics.centeredText(font, "DeepSeek · " + Model.ID + "　" + source, width / 2, y - 17, 0xFFCCCCCC);
        graphics.centeredText(font, hint, width / 2, y + 80, 0xFFDDDDDD);
    }
}
