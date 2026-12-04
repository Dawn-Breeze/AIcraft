package dev.aicraft.v1;

import java.io.IOException;
import java.nio.file.Files;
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
    private EditBox model;
    private Model.Config selected;
    private String draftModel;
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
        int y = height / 2 - 62;
        if (selected==null) selected=Model.currentConfig();
        var file = Model.keyFile(selected);
        var legacy = file.resolveSibling("localbot.key");
        boolean environment = !Model.environmentKey(selected).isEmpty();
        boolean configured = Files.isRegularFile(file);
        source = environment ? "密钥来自 "+(selected.go()?"OPENCODE_API_KEY":"DEEPSEEK_API_KEY")
                : configured ? "密钥来自 "+file.getFileName() : "当前尚未配置密钥";

        addRenderableWidget(Button.builder(Component.literal(selected.go()?"提供商 · OpenCode Go":"提供商 · DeepSeek"),button -> {
            selected=Model.profile(!selected.go());
            draftModel=null;
            key.setValue("");
            rebuildWidgets();
        }).bounds(x,y,fieldWidth,20).build());
        model=addRenderableWidget(new EditBox(font,x,y+24,fieldWidth,20,Component.literal("模型 ID")));
        model.setMaxLength(128);
        model.setValue(draftModel==null?selected.model():draftModel);
        model.setResponder(value->draftModel=value);
        addRenderableWidget(Button.builder(thinkingLabel(),button -> {
            String next=switch(selected.thinking()) {
                case "off" -> "auto";
                case "auto" -> "on";
                default -> "off";
            };
            selected=new Model.Config(selected.go(),selected.model(),next,selected.effort(),selected.jsonMode());
            button.setMessage(thinkingLabel());
        }).bounds(x,y+48,fieldWidth,20).build());

        key = addRenderableWidget(new EditBox(font, x, y+72, fieldWidth, 20, Component.literal("模型 API 密钥")) {
            @Override protected MutableComponent createNarrationMessage() { return Component.literal("模型 API 密钥"); }
        });
        key.setMaxLength(270);
        key.setHint(Component.literal(configured ? "粘贴新密钥以替换当前配置" : "粘贴当前提供商的 API 密钥"));
        key.addFormatter((text, offset) -> Component.literal("*".repeat(text.length())).getVisualOrderText());
        key.setEditable(!environment);
        addRenderableWidget(Button.builder(Component.literal("保存并使用"), button -> save(key.getValue()))
                .bounds(x, y + 96, fieldWidth, 20).build());

        if (!selected.go() && !environment && !configured && Files.isRegularFile(legacy)) {
            addRenderableWidget(Button.builder(Component.literal("沿用旧版密钥"), button -> {
                try {
                    save(Files.readString(legacy));
                } catch (IOException error) {
                    hint = "无法读取旧版密钥，请粘贴当前提供商的 API 密钥。";
                }
            }).bounds(x, y + 120, fieldWidth, 20).build());
        }
        hint=environment?"已使用环境变量，可直接保存提供商和模型。":"留空密钥可沿用该提供商的已有密钥。";
    }
    private Component thinkingLabel() {
        return Component.literal("深度思考 · "+switch(selected.thinking()) {
            case "auto" -> "自动（复杂任务）";
            case "on" -> "开";
            default -> "关";
        });
    }

    private void save(String text) {
        try {
            Model.saveSettings(selected,model.getValue().strip(),text.strip());
            onClose();
        } catch (IOException error) {
            hint = "保存失败，请检查实例 config 目录的写入权限。";
        } catch (IllegalArgumentException error) {
            hint = error.getMessage();
        }
    }

    @Override public void removed() {
        if (key != null) key.setValue("");
        super.removed();
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        int y = height / 2 - 62;
        graphics.centeredText(font, title, width / 2, y - 34, 0xFFFFFFFF);
        graphics.centeredText(font, source, width / 2, y - 17, 0xFFCCCCCC);
        graphics.centeredText(font, hint, width / 2, y + 144, 0xFFDDDDDD);
    }
}
