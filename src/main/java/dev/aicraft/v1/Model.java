package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.loader.api.FabricLoader;

final class Model {
    static final String ID = "deepseek-flash";
    private static final String GO_MODEL = "deepseek-v4.1-flash";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    record Config(boolean go,String model,String thinking,String effort,boolean jsonMode,int contextTokens) {
        Config(boolean go,String model,String thinking,String effort,boolean jsonMode){
            this(go,model,thinking,effort,jsonMode,defaultWindow(model));
        }
        Config {
            if(contextTokens<8192||contextTokens>2097152)throw new IllegalArgumentException("上下文请输入 8192～2097152 之间的整数");
        }
    }
    private static int defaultWindow(String model){
        return GO_MODEL.equals(model)||ID.equals(model)?131072:32768;
    }
    private static Path configFile() { return FabricLoader.getInstance().getConfigDir().resolve("aicraft-model.json"); }
    private static Config defaults(boolean go) { return new Config(go,go?GO_MODEL:ID,"off","high",true); }
    private static String provider(boolean go) { return go ? "opencode-go" : "deepseek"; }
    private static com.google.gson.JsonObject settings() throws java.io.IOException {
        Path path=configFile();
        return Files.isRegularFile(path) ? JsonParser.parseString(Files.readString(path)).getAsJsonObject() : new com.google.gson.JsonObject();
    }
    private static Config config() {
        try {
            var settings=settings();
            String provider=settings.has("provider")?Tools.string(settings,"provider",24):"deepseek";
            if(!Set.of("deepseek","opencode-go").contains(provider)) throw new IllegalArgumentException("UNKNOWN_MODEL_PROVIDER");
            return readConfig(settings,provider.equals("opencode-go"));
        } catch(java.io.IOException ex) { throw new IllegalStateException("MODEL_CONFIG_UNREADABLE",ex); }
    }
    private static Config readConfig(com.google.gson.JsonObject settings,boolean go) {
            String model=settings.has("model") ? Tools.string(settings,"model",128) : go?GO_MODEL:ID;
            if(go && model.startsWith("opencode-go/")) model=model.substring("opencode-go/".length());
            String thinking=settings.has("thinking")?Tools.string(settings,"thinking",8):"off";
            String effort=settings.has("effort")?Tools.string(settings,"effort",8):"high";
            if(!Set.of("off","auto","on").contains(thinking) || !Set.of("low","high","max").contains(effort))
                throw new IllegalArgumentException("INVALID_MODEL_THINKING_CONFIGURATION");
            boolean jsonMode=settings.has("jsonMode")?Tools.bool(settings,"jsonMode"):!go || model.equals(GO_MODEL);
            return new Config(go,model,thinking,effort,jsonMode,settings.has("contextTokens")?settings.get("contextTokens").getAsInt():defaultWindow(model));
    }
    static Config currentConfig() { return config(); }
    static Config profile(boolean go) {
        var current=config();
        if(current.go==go) return current;
        try {
            var profiles=settings().getAsJsonObject("profiles");
            var saved=profiles==null ? null : profiles.getAsJsonObject(provider(go));
            return saved==null ? defaults(go) : readConfig(saved,go);
        } catch(java.io.IOException ex) { throw new IllegalStateException("MODEL_CONFIG_UNREADABLE",ex); }
    }
    static void saveSettings(Config selected,String model,String credential) throws java.io.IOException {
        if(!model.matches("[A-Za-z0-9._/-]{1,128}")) throw new IllegalArgumentException("请输入有效的模型 ID。");
        if(!credential.isEmpty() && !credential.matches("[A-Za-z0-9._-]{8,256}"))
            throw new IllegalArgumentException("密钥需为 8 到 256 位字母、数字或 . _ -。");
        var previous=config();
        var settings=settings();
        var profiles=settings.getAsJsonObject("profiles");
        if(profiles==null) { profiles=new com.google.gson.JsonObject(); settings.add("profiles",profiles); }
        profiles.add(provider(previous.go),fields(previous,previous.model));
        var next=fields(selected,model);
        profiles.add(provider(selected.go),next);
        next.entrySet().forEach(e->settings.add(e.getKey(),e.getValue()));
        if(!credential.isEmpty()) atomicWrite(keyFile(selected),credential+System.lineSeparator());
        atomicWrite(configFile(),settings.toString());
    }
    private static com.google.gson.JsonObject fields(Config cfg,String model) {
        var result=new com.google.gson.JsonObject();
        result.addProperty("provider",provider(cfg.go));
        result.addProperty("model",model);
        result.addProperty("thinking",cfg.thinking);
        result.addProperty("effort",cfg.effort);
        result.addProperty("jsonMode",cfg.jsonMode);
        result.addProperty("contextTokens",cfg.contextTokens);
        return result;
    }
    private static void atomicWrite(Path file,String value) throws java.io.IOException {
        Files.createDirectories(file.getParent());
        var tmp=Files.createTempFile(file.getParent(),"aicraft-",".tmp");
        try {
            Files.writeString(tmp,value);
            Files.move(tmp,file,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static String keyVariable() { return config().go ? "OPENCODE_API_KEY":"DEEPSEEK_API_KEY"; }
    static String label() { var c=config(); return (c.go?"OpenCode Go":"DeepSeek")+" · "+c.model; }
    static String environmentKey() { return environmentKey(config()); }
    static String environmentKey(Config cfg) {
        String supplied = System.getenv(cfg.go?"OPENCODE_API_KEY":"DEEPSEEK_API_KEY");
        return supplied == null ? "" : supplied.strip();
    }

    static Path keyFile() { return keyFile(config()); }
    static Path keyFile(Config cfg) { return FabricLoader.getInstance().getConfigDir().resolve(cfg.go?"aicraft-opencode.key":"aicraft.key"); }

    static String key() { return key(config()); }
    private static String key(Config cfg) {
        String supplied = environmentKey(cfg);
        if (!supplied.isEmpty()) return supplied;
        var file = keyFile(cfg);
        try { return Files.isRegularFile(file) ? Files.readString(file).strip() : ""; }
        catch (java.io.IOException e) { throw new IllegalStateException("MODEL_KEY_UNREADABLE", e); }
    }

    static final class Incomplete extends IllegalStateException {
        final Map<String,Object> usage;
        Incomplete(String reason,Map<String,Object> usage){
            super("MODEL_INCOMPLETE_"+reason);this.usage=usage;
        }
    }
    record Reply(String content,Map<String,Object> usage) {}
    record Request(CompletableFuture<Reply> result,Map<String,Object> metadata) {}
    interface Planner {
        boolean available();
        Request request(List<Map<String,String>> messages,String task,String complexity,boolean shorterRetry);
    }
    static final Planner LIVE_PLANNER=new Planner() {
        @Override public boolean available() { return !key().isBlank(); }
        @Override public Request request(List<Map<String,String>> messages,String task,String complexity,boolean shorterRetry) {
            return Model.request(messages,task,complexity,shorterRetry);
        }
    };

    static Request request(List<Map<String, String>> messages,String session,String complexity,boolean shorterRetry) {
        var cfg=config();
        boolean deep=cfg.thinking.equals("on") || cfg.thinking.equals("auto") && !complexity.isEmpty()
                && !complexity.equals("blocked_world_operation") && !shorterRetry;
        int requested=deep?(shorterRetry?12288:8192):shorterRetry?6144:4096;
        return request(cfg,messages,session,complexity,deep,
                Math.min(requested,cfg.contextTokens()/3),deep?120:40);
    }

    static CompletableFuture<String> routeMessage(List<Map<String,String>> messages,String session) {
        return request(config(),messages,session,"message_routing",false,384,8).result().thenApply(Reply::content);
    }

    private static Request request(Config cfg,List<Map<String,String>> messages,String session,
                                   String complexity,boolean deep,int tokens,int timeout) {
        var payload=new LinkedHashMap<String,Object>();
        payload.put("model",cfg.model);
        payload.put("messages",messages);
        payload.put("stream",false);
        payload.put("max_tokens",tokens);
        if(cfg.jsonMode) payload.put("response_format",Map.of("type","json_object"));
        if(!cfg.go) payload.put("thinking",Map.of("type",deep?"enabled":"disabled"));
        if(deep) payload.put("reasoning_effort",cfg.effort);
        else if(cfg.go && cfg.model.equals(GO_MODEL)) payload.put("reasoning_effort","none");
        var builder=HttpRequest.newBuilder(URI.create(cfg.go ?
                    "https://opencode.ai/inference/go/openai/v1/chat/completions":"https://api.deepseek.com/chat/completions"))
                .timeout(Duration.ofSeconds(timeout)).header("Authorization","Bearer "+key(cfg))
                .header("Content-Type","application/json; charset=utf-8").header("User-Agent","AICraft/5.3.12");
        if(cfg.go) builder.header("x-opencode-session",session);
        var request=builder.POST(HttpRequest.BodyPublishers.ofString(AICraft.JSON.toJson(payload))).build();
        var result=HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("HTTP_" + response.statusCode());
            var document = JsonParser.parseString(response.body()).getAsJsonObject();
            var choice = document.getAsJsonArray("choices").get(0).getAsJsonObject();
            if (!"stop".equals(choice.get("finish_reason").getAsString()))
                throw new Incomplete(choice.get("finish_reason").getAsString(),
                        usage(document,choice.get("message") instanceof JsonObject partial?partial:new JsonObject()));
            var message = choice.getAsJsonObject("message");
            String content=Tools.string(message, "content", 30_000);
            if(content.startsWith("```json") && content.endsWith("```")) content=content.substring(7,content.length()-3).strip();
            return new Reply(content,usage(document,message));
        });
        return new Request(result,Map.of("provider",provider(cfg.go),"model",cfg.model,
                "thinkingMode",cfg.thinking,"thinkingRequested",deep,"effort",deep?cfg.effort:"off",
                "complexity",complexity,"jsonMode",cfg.jsonMode,"maxTokens",tokens));
    }

    private static Map<String,Object> usage(JsonObject response,JsonObject message) {
        var result = new LinkedHashMap<String,Object>();
        if (response.get("usage") instanceof JsonObject counts) {
            addTokenCount(result,counts,"prompt_tokens","inputTokens");
            if(counts.get("prompt_tokens_details") instanceof JsonObject details)
                addTokenCount(result,details,"cached_tokens","cacheReadTokens");
            addTokenCount(result,counts,"prompt_cache_hit_tokens","cacheReadTokens");
            addTokenCount(result,counts,"prompt_cache_miss_tokens","cacheMissTokens");
            addTokenCount(result,counts,"cache_read_input_tokens","cacheReadTokens");
            addTokenCount(result,counts,"cache_creation_input_tokens","cacheWriteTokens");
            addTokenCount(result,counts,"completion_tokens","outputTokens");
            if (counts.get("completion_tokens_details") instanceof JsonObject details)
                addTokenCount(result,details,"reasoning_tokens","reasoningTokens");
        }
        boolean reasoning = message.get("reasoning_content") instanceof JsonPrimitive content
                && content.isString() && !content.getAsString().isBlank();
        result.put("reasoningReturned",reasoning || result.get("reasoningTokens") instanceof Number count && count.longValue() > 0);
        return Map.copyOf(result);
    }

    private static void addTokenCount(Map<String,Object> usage,JsonObject counts,String source,String output) {
        if (counts.get(source) instanceof JsonPrimitive count && count.isNumber()) usage.put(output,count.getAsLong());
    }
}
