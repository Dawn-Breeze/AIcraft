package dev.aicraft.v1;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import net.fabricmc.loader.api.FabricLoader;

/** Read-only, versioned snapshot. All fetching and HTML processing happens outside the game. */
final class WikiArchive {
    static final String GAME_VERSION = "26.3";
    static final String FILE_NAME = "aicraft-wiki-26.3.json";
    private static final String BUNDLED_FILE = "/aicraft/" + FILE_NAME + ".gz";
    private static final long MAX_BYTES = 48L * 1024 * 1024;
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[a-z0-9][a-z0-9._-]*");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}._-]+");
    private static final Set<String> STOP_WORDS = Set.of("the", "and", "how", "for", "with", "can", "use", "what");

    private record Pack(int schema, String gameVersion, String edition, String cutoff, String license,
                        String licenseUrl, String attribution, String versionNote, List<Page> pages) {}
    private record Page(String id, String title, String language, String source, String revisionUrl, long revision,
                        String timestamp, List<String> aliases, List<Section> sections) {}
    private record Section(String title, String anchor, String text) {}
    private record IndexedPage(Page page, List<String> names, List<String> headings, List<String> text) {}
    private record Match(IndexedPage page, int section, int score) {}

    private final Path path;
    private final Pack pack;
    private final Map<String, IndexedPage> pages = new HashMap<>();
    private final String error;

    static CompletableFuture<WikiArchive> preload() { return Installed.ARCHIVE; }
    static WikiArchive installed() { return preload().join(); }
    private static final class Installed {
        static final CompletableFuture<WikiArchive> ARCHIVE = CompletableFuture.supplyAsync(
                () -> new WikiArchive(FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME)));
    }

    WikiArchive(Path path) {
        this.path = path;
        Pack loaded = null;
        String problem = null;
        try {
            if (!Files.isRegularFile(path)) {
                try (var resource = WikiArchive.class.getResourceAsStream(BUNDLED_FILE)) {
                    if (resource == null) problem = "WIKI_PACK_MISSING";
                    else try (var input = new InputStreamReader(new GZIPInputStream(resource), StandardCharsets.UTF_8)) {
                        loaded = AICraft.JSON.fromJson(input, Pack.class);
                    }
                }
            } else if (Files.size(path) > MAX_BYTES) {
                problem = "WIKI_PACK_TOO_LARGE";
            } else {
                try (var input = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    loaded = AICraft.JSON.fromJson(input, Pack.class);
                }
            }
            if (problem == null) {
                if (loaded == null || loaded.schema() != 1 || !GAME_VERSION.equals(loaded.gameVersion())
                        || !"java".equals(loaded.edition()) || loaded.pages() == null || loaded.pages().isEmpty()) {
                    problem = "WIKI_PACK_INCOMPATIBLE";
                } else {
                    for (var page : loaded.pages()) index(page);
                }
            }
        } catch (IOException | RuntimeException badPack) {
            problem = "WIKI_PACK_INVALID";
            AICraft.LOG.warn("Cannot read offline Wiki pack {}", path, badPack);
        }
        if (problem != null) {
            pages.clear();
            loaded = null;
        }
        pack = loaded;
        error = problem;
    }

    private void index(Page page) {
        if (page.sections().isEmpty()) return;
        var names = new ArrayList<String>();
        names.add(normalize(page.title()));
        for (String alias : page.aliases()) names.add(normalize(alias));
        pages.put(page.id(), new IndexedPage(page, List.copyOf(names),
                page.sections().stream().map(s -> normalize(s.title())).toList(),
                page.sections().stream().map(s -> normalize(s.text())).toList()));
    }

    Map<String, Object> search(String query, String language, int limit) {
        if (error != null) return failure(error);
        var normalized = normalize(query);
        var terms = terms(normalized);
        boolean chinese = HAN.matcher(normalized).find();
        var ranked = new ArrayList<Match>();
        for (var page : pages.values()) {
            if (language != null && !language.equals(page.page().language())) continue;
            int nameScore = 0;
            for (String name : page.names()) {
                if (name.equals(normalized)) nameScore = Math.max(240, nameScore);
                else if (name.length() > 1 && containsPhrase(normalized, name)) {
                    nameScore = Math.max(100 + Math.min(60, name.length() * 3), nameScore);
                } else {
                    nameScore = Math.max(weight(name, terms, 15), nameScore);
                }
            }
            int sectionScore = 0;
            int bestSection = 0;
            for (int i = 0; i < page.headings().size(); i++) {
                String heading = page.headings().get(i), text = page.text().get(i);
                int score = weight(heading, terms, 10) + weight(text, terms, 3);
                if (normalized.length() > 1) {
                    if (containsPhrase(heading, normalized)) score += 60;
                    if (containsPhrase(text, normalized)) score += 18;
                }
                if (score > sectionScore) {
                    bestSection = i;
                    sectionScore = score;
                }
            }
            int score = nameScore + sectionScore;
            if (score < 6) continue;
            if (page.page().language().equals(chinese ? "zh" : "en")) score += 20;
            ranked.add(new Match(page, bestSection, score));
        }
        ranked.sort(Comparator.comparingInt(Match::score).reversed().thenComparing(m -> m.page().page().id()));
        var hits = ranked.stream().limit(limit).map(match -> {
            var page = match.page().page();
            var section = page.sections().get(match.section());
            var hit = new LinkedHashMap<String, Object>();
            hit.put("id", page.id());
            hit.put("title", page.title());
            hit.put("language", page.language());
            hit.put("section", "s" + match.section());
            hit.put("heading", section.title());
            hit.put("summary", clip(section.text(), 0, boundedEnd(section.text(), 0, 180)));
            hit.put("source", page.source());
            return hit;
        }).toList();
        return Map.of("gameVersion", GAME_VERSION, "cutoff", pack.cutoff(), "query", query,
                "matched", ranked.size(), "results", hits);
    }

    Map<String, Object> consult(String query, String language) {
        var search = search(query, language, 3);
        if (!(search.get("results") instanceof List<?> hits)) return search;
        if (hits.isEmpty()) return Map.of("status", "NO_MATCH", "query", query, "gameVersion", GAME_VERSION);
        var first = (Map<?, ?>) hits.getFirst();
        var section = read(first.get("id").toString(), first.get("section").toString(), 0, 900);
        return Map.of("query", query, "section", section, "matches", hits.stream()
                .map(hit -> (Map<?, ?>) hit)
                .map(hit -> Map.of("id", hit.get("id"), "section", hit.get("section"), "heading", hit.get("heading"),
                        "title", hit.get("title"))).toList());
    }

    List<Map<String, String>> suggest(String text) {
        var normalized = normalize(text);
        String language = HAN.matcher(normalized).find() ? "zh" : "en";
        return pages.values().stream()
                .map(indexed -> new Match(indexed, 0, indexed.names().stream()
                        .filter(name -> name.length() > 1 && containsPhrase(normalized, name))
                        .mapToInt(String::length).max().orElse(0)))
                .filter(match -> match.score() > 0)
                .sorted(Comparator.comparingInt(Match::score).reversed()
                        .thenComparing(match -> !language.equals(match.page().page().language()))
                        .thenComparing(match -> match.page().page().id()))
                .limit(3)
                .map(match -> Map.of("id", match.page().page().id(), "title", match.page().page().title()))
                .toList();
    }

    Map<String, Object> read(String id, String sectionId, int offset, int maxChars) {
        if (error != null) return failure(error);
        var indexed = pages.get(id);
        if (indexed == null) return failure("WIKI_PAGE_NOT_FOUND");
        var page = indexed.page();
        var sections = page.sections();
        if (sectionId == null) {
            if (offset > sections.size()) return failure("WIKI_OFFSET_OUT_OF_RANGE");
            int end = Math.min(offset + 18, sections.size());
            var index = new ArrayList<Map<String, String>>();
            for (int i = offset; i < end; i++) {
                index.add(Map.of("section", "s" + i, "heading", sections.get(i).title()));
            }
            var out = provenance(page);
            out.put("sections", index);
            if (end < sections.size()) out.put("nextOffset", end);
            return out;
        }
        String requested=sectionId;
        try { sectionId=URLDecoder.decode(sectionId.replace("+","%2B"),StandardCharsets.UTF_8); }
        catch (IllegalArgumentException ignored) { /* Try the original section value below. */ }
        for (int i = 0; i < sections.size(); i++) {
            var section = sections.get(i);
            if (!sectionId.equals("s" + i) && !sectionId.equals(section.anchor())
                    && !requested.equals(section.anchor()) && !sectionId.equalsIgnoreCase(section.title())) continue;
            String text = section.text();
            if (offset > text.length()) return failure("WIKI_OFFSET_OUT_OF_RANGE");
            if (offset > 0 && offset < text.length() && Character.isLowSurrogate(text.charAt(offset))) {
                return failure("WIKI_OFFSET_SPLITS_CHARACTER");
            }
            int end = boundedEnd(text, offset, maxChars);
            var out = provenance(page);
            out.put("section", "s" + i);
            out.put("heading", section.title());
            out.put("text", clip(text, offset, end));
            if (end < text.length()) out.put("nextOffset", end);
            return out;
        }
        return failure("WIKI_SECTION_NOT_FOUND");
    }

    private Map<String, Object> provenance(Page page) {
        var data = new LinkedHashMap<String, Object>();
        data.put("id", page.id());
        data.put("title", page.title());
        data.put("language", page.language());
        data.put("gameVersion", GAME_VERSION);
        data.put("cutoff", pack.cutoff());
        data.put("source", page.source());
        if (page.revision()>0) {
            data.put("revision", page.revision());
            if (page.timestamp()!=null && !page.timestamp().isBlank()) data.put("revisionTimestamp",page.timestamp());
            data.put("revisionUrl", page.revisionUrl());
            data.put("license", pack.license());
            data.put("licenseUrl", pack.licenseUrl());
            data.put("attribution", pack.attribution());
        }
        if (pack.versionNote()!=null) data.put("versionNote",pack.versionNote());
        return data;
    }

    private Map<String, Object> failure(String code) {
        return Map.of("gameVersion", GAME_VERSION, "status", code, "pack", path.getFileName().toString());
    }

    private static String normalize(String text) {
        return SEPARATOR.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT))
                .replaceAll(" ").strip();
    }

    private static List<String> terms(String query) {
        var tokens = new java.util.LinkedHashSet<String>();
        var matcher = WORD.matcher(query);
        while (matcher.find() && tokens.size() < 20) {
            String term = matcher.group();
            if (Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN) {
                if (term.length() <= 2) tokens.add(term);
                else for (int i = 0; i < term.length() - 1 && tokens.size() < 20; i++) {
                    tokens.add(term.substring(i, i + 2));
                }
            } else if (term.length() > 1 && !STOP_WORDS.contains(term)) {
                tokens.add(term);
            }
        }
        return List.copyOf(tokens);
    }

    private static int weight(String text, List<String> terms, int score) {
        int total = 0;
        for (String term : terms) {
            if (containsPhrase(text, term)) total += score;
        }
        return total;
    }

    private static boolean containsPhrase(String text, String phrase) {
        if (phrase.isEmpty()) return false;
        if (!asciiWord(phrase.charAt(0))) return text.contains(phrase);
        for (int at = text.indexOf(phrase); at >= 0; at = text.indexOf(phrase, at + 1)) {
            int end = at + phrase.length();
            if ((at == 0 || !asciiWord(text.charAt(at - 1))) && (end == text.length() || !asciiWord(text.charAt(end)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean asciiWord(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '-';
    }

    private static int boundedEnd(String text, int offset, int count) {
        int end = Math.min(offset + count, text.length());
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        return end;
    }

    private static String clip(String text, int start, int end) { return text.substring(start, end); }
}
