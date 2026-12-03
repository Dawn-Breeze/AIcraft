package dev.aicraft.v1;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.*;
import java.util.LinkedHashMap;
import java.util.Map;

/** One independently replaceable revision history per skill in this world. */
final class WorldSkillFiles {
    private final Path dir;
    private final Tools tools;
    private JsonObject catalog = new JsonObject();
    private Map<Path,java.nio.file.attribute.FileTime> times = Map.of();
    private long nextScan;
    private final Map<String,String> errors=new LinkedHashMap<>();

    WorldSkillFiles(Path world,Tools tools) {
        this.tools=tools;
        dir=world.resolve("skills");
        try {
            Files.createDirectories(dir);
            Path marker=dir.resolve(".imported-v1");
            if (!Files.exists(marker)) {
                Path legacy=world.resolve("skills.json");
                if (Files.exists(legacy)) {
                    var old=parse(legacy);
                    for (var entry:old.entrySet()) {
                        Path target=file(entry.getKey());
                        if (!Files.exists(target)) write(target,entry.getValue().getAsJsonObject());
                    }
                }
                Files.writeString(marker,"1");
            }
        } catch (IOException ex) { throw new IllegalStateException("SKILL_STORAGE_UNAVAILABLE",ex); }
        refresh(false);
    }
    private Path file(String id) {
        if (!id.matches("[a-z][a-z0-9_-]{0,47}")) throw new IllegalArgumentException("INVALID_SKILL_ID");
        return dir.resolve(id+".json");
    }
    private static JsonObject parse(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }
    private JsonObject loadRevisionHistory(Path path,String id) throws IOException {
        if (!path.equals(file(id))) throw new IllegalArgumentException("INVALID_FILENAME");
        var row=parse(path);
        var revisions=row.getAsJsonArray("versions");
        if (revisions==null || revisions.isEmpty()) throw new IllegalArgumentException("MISSING_VERSIONS "+id);
        Tools.integer(row.get("active"),"active",0,revisions.size());
        for (var raw:revisions) {
            var version=raw.getAsJsonObject();
            Tools.string(version,"description",280);
            SkillBook.object(version,"params");
            var steps=version.getAsJsonArray("steps");
            if (steps==null || steps.size()>12) throw new IllegalArgumentException("INVALID_STEPS "+id);
            if (steps.isEmpty() || version.has("guide")) Tools.string(version,"guide",5000);
            for (var step:steps) {
                var action=step.getAsJsonObject();
                String tool=Tools.string(action,"tool",64);
                tools.validateShape(tool,SkillBook.object(action,"args").keySet());
                if (action.has("expect")) {
                    var check=SkillBook.object(action,"expect");
                    Tools.string(check,"field",160);
                    if (!check.has("value")) throw new IllegalArgumentException("EXPECTED_CHECK_VALUE");
                }
            }
        }
        return row;
    }
    JsonObject refresh(boolean force) {
        if (!force && System.nanoTime()<nextScan) return catalog;
        nextScan=System.nanoTime()+1_000_000_000L;
        try (var stream=Files.newDirectoryStream(dir,"*.json")) {
            var current=new LinkedHashMap<Path,java.nio.file.attribute.FileTime>();
            for (Path path:stream) if (Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) current.put(path,Files.getLastModifiedTime(path));
            if (force || !current.equals(times)) {
                var next=new JsonObject();
                errors.clear();
                for (Path path:current.keySet()) {
                    String name=path.getFileName().toString();
                    String id=name.substring(0,name.length()-5);
                    try {
                        next.add(id,loadRevisionHistory(path,id));
                    } catch (IOException | RuntimeException invalid) {
                        errors.put(name,String.valueOf(invalid.getMessage()));
                        if (catalog.has(id)) next.add(id,catalog.get(id));
                    }
                }
                catalog=next;
                times=current;
            }
        } catch (IOException | RuntimeException ex) {
            if (force) throw new IllegalArgumentException("SKILL_RELOAD_FAILED",ex);
        }
        return catalog;
    }
    Map<String,String> errors() { return Map.copyOf(errors); }
    void put(String id,JsonObject row) {
        if (errors.containsKey(id+".json")) throw new IllegalArgumentException("REPAIR_INVALID_SKILL_FILE "+id);
        try { write(file(id),row); }
        catch (IOException ex) { throw new IllegalStateException("SKILL_CATALOG_WRITE_FAILED",ex); }
        refresh(true);
    }
    private void write(Path target,JsonObject value) throws IOException {
        Path tmp=Files.createTempFile(dir,".skill-",".pending");
        try {
            Files.writeString(tmp,value.toString());
            Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
}
