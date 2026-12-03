package org.pijota.tools;

import org.pijota.llm.ToolSchema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * Searches deferred tools (such as deferred MCP tools) and activates matching ones into the live {@link ToolRegistry}
 * so their full schemas only enter the context when needed. Hidden from the manifest whenever no deferred tools exist.
 */
public final class ToolSearchTool implements Tool {
    public static final String NAME = "tool_search";
    private static final int DEFAULT_LIMIT = 8;
    private static final int MAX_LIMIT = 20;
    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;

    private static final Pattern CAMEL_LOWER_UPPER = Pattern.compile("([a-z0-9])([A-Z])");
    private static final Pattern CAMEL_ACRONYM = Pattern.compile("([A-Z]+)([A-Z][a-z])");
    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Set<String> STOP_WORDS = Set.of("a", "an", "and", "are", "as", "at", "be", "by", "for", "from",
                                    "in", "is", "it", "of", "on", "or", "that", "the", "this", "to", "with");

    private final ToolRegistry registry;

    public ToolSearchTool(ToolRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        // pi's wording, fixed so it does not change as servers connect (the cached prefix stays stable).
        return "# Tool discovery\n\nSearches over deferred tool names and descriptions and makes the matching tools "
                                        + "callable from the next step.\n\nSome of the tools, such as tools of MCP servers, "
                                        + "may not have been provided to you upfront, and you should use this tool (`tool_search`) "
                                        + "to search for the required tools. For MCP tool discovery, always use `tool_search`.";
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().str("query",
                                        "Keywords describing the capability or tool you need (or \"*\" to list available deferred tools)",
                                        true).integer("limit", "Maximum matching tools to load (default 8, max 20)")
                                        .build();
    }

    @Override
    public String glyph() {
        return ToolGlyphs.INSPECT;
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String sessionCwd) {
        String query = args.getString("query", "").strip();
        int limit = Math.max(1, Math.min(MAX_LIMIT, args.getInt("limit", DEFAULT_LIMIT)));
        List<Tool> candidates = registry.deferredTools();
        if (candidates.isEmpty())
            return CompletableFuture.completedFuture(ToolResult.success("No deferred tools waiting to be loaded."));

        List<Tool> matches = query.isEmpty() || "*".equals(query)
                                        ? candidates.subList(0, Math.min(limit, candidates.size()))
                                        : rank(query, candidates, limit);
        if (matches.isEmpty())
            return CompletableFuture.completedFuture(
                                            ToolResult.success("No matching deferred tools found for: " + query));

        var sb = new StringBuilder("Loaded ").append(matches.size()).append(" tool(s) for the next turn:\n");
        for (Tool tool : matches) {
            registry.activateDeferred(tool.name());
            sb.append("- ").append(tool.name()).append(": ").append(tool.description()).append('\n');
        }
        return CompletableFuture.completedFuture(ToolResult.success(sb.toString().stripTrailing()));
    }

    static List<Tool> rank(String query, List<Tool> candidates, int limit) {
        List<String> queryTokens = tokenize(query).stream().distinct().toList();
        if (queryTokens.isEmpty())
            return List.of();

        int n = candidates.size();
        List<List<String>> docs = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();
        double totalLen = 0;

        for (Tool tool : candidates) {
            List<String> tokens = documentTokens(tool);
            docs.add(tokens);
            totalLen += tokens.size();
            for (String unique : Set.copyOf(tokens))
                df.merge(unique, 1, Integer::sum);
        }
        double avgLen = totalLen > 0 ? totalLen / n : 1.0;

        record Scored(Tool tool, double score, int index) {
        }
        var scored = new ArrayList<Scored>();
        for (int i = 0; i < n; i++) {
            List<String> doc = docs.get(i);
            if (doc.isEmpty())
                continue;
            Map<String, Integer> tf = new HashMap<>();
            for (String token : doc)
                tf.merge(token, 1, Integer::sum);
            double score = 0;
            for (String q : queryTokens) {
                int termFreq = tf.getOrDefault(q, 0);
                if (termFreq == 0)
                    continue;
                int docFreq = df.getOrDefault(q, 0);
                double idf = Math.log(1.0 + (n - docFreq + 0.5) / (docFreq + 0.5));
                double denom = termFreq + BM25_K1 * (1.0 - BM25_B + BM25_B * (doc.size() / avgLen));
                score += idf * ((termFreq * (BM25_K1 + 1.0)) / denom);
            }
            if (score > 0)
                scored.add(new Scored(candidates.get(i), score, i));
        }

        scored.sort((a, b) -> {
            int cmp = Double.compare(b.score(), a.score());
            return cmp != 0 ? cmp : Integer.compare(a.index(), b.index());
        });
        return scored.stream().limit(limit).map(Scored::tool).toList();
    }

    private static List<String> documentTokens(Tool tool) {
        var tokens = new ArrayList<String>();
        List<String> nameTokens = tokenize(tool.name());
        tokens.addAll(nameTokens);
        tokens.addAll(nameTokens); // weight tool name tokens 2x over description/schema prose
        tokens.addAll(tokenize(tool.description()));
        var sb = new StringBuilder();
        schemaText(tool.schema(), sb, Collections.newSetFromMap(new IdentityHashMap<>()));
        tokens.addAll(tokenize(sb.toString()));
        return tokens;
    }

    private static void schemaText(Object node, StringBuilder out, Set<Object> seen) {
        if (!(node instanceof Map<?, ?> map) || !seen.add(node))
            return;
        if (map.get("description") instanceof String desc)
            out.append(' ').append(desc);
        if (map.get("properties") instanceof Map<?, ?> props) {
            for (var entry : props.entrySet()) {
                if (entry.getKey() instanceof String key)
                    out.append(' ').append(key);
                schemaText(entry.getValue(), out, seen);
            }
        }
        schemaText(map.get("items"), out, seen);
        for (String key : List.of("anyOf", "oneOf", "allOf")) {
            if (map.get(key) instanceof List<?> variants)
                for (Object v : variants)
                    schemaText(v, out, seen);
        }
    }

    static List<String> tokenize(String text) {
        if (text == null || text.isBlank())
            return List.of();
        String split = CAMEL_LOWER_UPPER.matcher(text).replaceAll("$1 $2");
        split = NON_ALNUM.matcher(CAMEL_ACRONYM.matcher(split).replaceAll("$1 $2").toLowerCase(Locale.ROOT))
                                        .replaceAll(" ");
        var out = new ArrayList<String>();
        for (String word : split.split(" ")) {
            if (word.isEmpty() || STOP_WORDS.contains(word))
                continue;
            out.add(stem(word));
        }
        return out;
    }

    private static String stem(String term) {
        if (term.length() > 4 && term.endsWith("ies"))
            return term.substring(0, term.length() - 3) + "y";
        if (term.length() > 4 && (term.endsWith("ches") || term.endsWith("shes") || term.endsWith("sses")
                                        || term.endsWith("xes") || term.endsWith("zes")))
            return term.substring(0, term.length() - 2);
        if (term.length() > 3 && term.endsWith("s") && !term.endsWith("ss"))
            return term.substring(0, term.length() - 1);
        return term;
    }
}
