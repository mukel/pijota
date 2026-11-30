package org.pijota.tools;

import org.pijota.llm.ToolSchema;
import org.pijota.util.ErrorUtil;
import org.pijota.util.Util;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Searches the web for what the model's training data cannot know. */
public class WebsearchTool implements Tool {

    private static final Logger log = LoggerFactory.getLogger(WebsearchTool.class);
    private static final int DEFAULT_NUM_RESULTS = 8;
    private final HttpClient http;

    public WebsearchTool() {
        this(WebTools.defaultClient());
    }

    WebsearchTool(HttpClient http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "websearch";
    }

    @Override
    public String glyph() {
        return ToolGlyphs.NETWORK;
    }

    @Override
    public boolean defaultEnabled() {
        return true;
    }

    @Override
    public String description() {
        return "Search the web for current information beyond the knowledge cutoff. Returns titles, URLs, and "
                                        + "snippets; optional numResults (default 8); large results may be summarized.";
    }

    @Override
    public Map<String, Object> schema() {
        return ToolSchema.object().str("query", "Websearch query", true)
                                        .integer("numResults", "Number of search results to return (default: 8)")
                                        .build();
    }

    @Override
    public CompletableFuture<ToolResult> execute(String toolCallId, Args args, String cwd) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String query = args.getString("query");
                if (query == null || query.isBlank())
                    return ToolResult.error("No query provided");

                int numResults = Math.max(1, args.getInt("numResults", DEFAULT_NUM_RESULTS));
                // Each backend in turn until one answers: DuckDuckGo is a scraped page, and a key can be out of
                // credit, so one failing is no reason the search should.
                var failures = new ArrayList<String>();
                for (String backend : backends()) {
                    try {
                        return buildResult(search(backend, query, numResults), query);
                    } catch (Exception e) {
                        log.warn("websearch via {} failed: {}", backend, ErrorUtil.message(e));
                        failures.add(backend + ": " + ErrorUtil.message(e));
                    }
                }
                return ToolResult.error("Search error: " + String.join("; ", failures));
            } catch (Exception e) {
                return ToolResult.error("Search error: " + e.getMessage());
            }
        });
    }

    /**
     * The backends to try, in order: the one chosen ({@code PIJOTA_WEBSEARCH_PROVIDER}, or opencode's name for it,
     * which pijota read first), then each one whose key is set, then DuckDuckGo, which needs none. Setting EXA_API_KEY
     * used to do nothing unless the backend was also chosen by name.
     */
    static List<String> backends(Function<String, String> env) {
        var order = new LinkedHashSet<String>();
        for (String name : new String[] {"PIJOTA_WEBSEARCH_PROVIDER", "OPENCODE_WEBSEARCH_PROVIDER"}) {
            String chosen = env.apply(name);
            chosen = chosen == null ? "" : chosen.strip().toLowerCase(Locale.ROOT);
            if (BACKENDS.contains(chosen))
                order.add(chosen);
        }
        if (hasText(env.apply("EXA_API_KEY")))
            order.add("exa");
        if (hasText(env.apply("PARALLEL_API_KEY")))
            order.add("parallel");
        order.add("ddg");
        return List.copyOf(order);
    }

    List<String> backends() {
        return backends(System::getenv);
    }

    private static final List<String> BACKENDS = List.of("exa", "parallel", "ddg");

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    List<SearchResult> search(String backend, String query, int numResults) throws Exception {
        return switch (backend) {
            case "exa" -> exaSearch(query, numResults);
            case "parallel" -> parallelSearch(query, numResults);
            default -> ddgSearch(query, numResults);
        };
    }

    static Tool.ToolResult buildResult(List<SearchResult> results, String query) throws IOException {
        if (results.isEmpty())
            return Tool.ToolResult.success("No search results found for: " + query);
        String output = formatResults(results);
        if (output.length() > ToolOutputStore.DEFAULT_MAX_CHARS) {
            var truncated = ToolOutputStore.bound(output, ToolOutputStore.DEFAULT_MAX_CHARS, "pijota-websearch-");
            return Tool.ToolResult.success(truncated.text(), truncated.details());
        }
        return Tool.ToolResult.success(output);
    }

    static String formatResults(List<SearchResult> results) {
        var sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            var r = results.get(i);
            sb.append(i + 1).append(". **").append(r.title()).append("**\n");
            sb.append("   URL: ").append(r.url()).append('\n');
            sb.append("   ").append(r.snippet()).append("\n\n");
        }
        return sb.toString().stripTrailing();
    }

    List<SearchResult> ddgSearch(String query, int numResults) throws Exception {
        String url = "https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", WebTools.BROWSER_UA)
                                        .timeout(Duration.ofSeconds(15)).GET().build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return parseDdgResults(response.body(), numResults);
    }

    static List<SearchResult> parseDdgResults(String html, int numResults) {
        var results = new ArrayList<SearchResult>();
        var resultBlockPattern = Pattern.compile(
                                        "<a[^>]*class\\s*=\\s*['\"]result__a['\"][^>]*href\\s*=\\s*['\"]([^'\"]+)['\"][^>]*>\\s*(.*?)\\s*</a>",
                                        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        var snippetPattern = Pattern.compile("<a[^>]*class\\s*=\\s*['\"]result__snippet['\"][^>]*>(.*?)</a>",
                                        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

        var matcher = resultBlockPattern.matcher(html);
        while (matcher.find() && results.size() < numResults) {
            String rawUrl = matcher.group(1);
            String title = stripHtml(matcher.group(2)).strip();
            String snippet = "";
            var snippetMatcher = snippetPattern.matcher(html.substring(matcher.end()));
            if (snippetMatcher.find()) {
                snippet = stripHtml(snippetMatcher.group(1)).strip();
            }
            if (!title.isBlank()) {
                results.add(new SearchResult(title, cleanUrl(rawUrl), snippet));
            }
        }

        return results;
    }

    List<SearchResult> exaSearch(String query, int numResults) throws Exception {
        String key = System.getenv("EXA_API_KEY");
        if (!hasText(key))
            throw new IllegalStateException("EXA_API_KEY is not set");

        String body = String.format("""
                                        {"query":"%s","numResults":%d,"type":"auto","contents":{"text":true}}""",
                                        query.replace("\\", "\\\\").replace("\"", "\\\""), numResults);

        HttpURLConnection conn = (HttpURLConnection) URI.create("https://api.exa.ai/search").toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("x-api-key", key);
        conn.setRequestProperty("User-Agent", WebTools.BROWSER_UA);
        conn.setDoOutput(true);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(25_000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        try {
            String response = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            if (code != 200)
                return ddgSearch(query, numResults);

            return parseExaResults(response);
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {}
            conn.disconnect();
        }
    }

    static List<SearchResult> parseExaResults(String json) throws Exception {
        JsonNode root = Util.MAPPER.readTree(json);
        var results = new ArrayList<SearchResult>();
        for (JsonNode item : root.path("results")) {
            results.add(new SearchResult(item.path("title").asText(""), item.path("url").asText(""),
                                            item.path("text").asText("")));
        }
        return results;
    }

    List<SearchResult> parallelSearch(String query, int numResults) throws Exception {
        String key = System.getenv("PARALLEL_API_KEY");
        if (!hasText(key))
            throw new IllegalStateException("PARALLEL_API_KEY is not set");

        String body = String.format("""
                                        {"objective":"%s","search_queries":["%s"]}""",
                                        query.replace("\\", "\\\\").replace("\"", "\\\""),
                                        query.replace("\\", "\\\\").replace("\"", "\\\""));

        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.parallel.ai/api/v1/web_search"))
                                        .header("Content-Type", "application/json")
                                        .header("Authorization", "Bearer " + key).header("User-Agent", "opencode")
                                        .timeout(Duration.ofSeconds(25)).POST(HttpRequest.BodyPublishers.ofString(body))
                                        .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200)
            return ddgSearch(query, numResults);

        return parseParallelResults(response.body());
    }

    static List<SearchResult> parseParallelResults(String json) throws Exception {
        JsonNode root = Util.MAPPER.readTree(json);
        var results = new ArrayList<SearchResult>();
        for (JsonNode item : root.path("results")) {
            results.add(new SearchResult(item.path("title").asText(""), item.path("url").asText(""),
                                            item.path("content").asText(item.path("snippet").asText(""))));
        }
        return results;
    }

    static String stripHtml(String html) {
        return WebTools.decodeEntities(html.replaceAll("(?is)<[^>]+>", ""));
    }

    static String cleanUrl(String url) {
        if (url.startsWith("//"))
            return "https:" + url;
        if (url.startsWith("/"))
            return "";
        return url;
    }

    record SearchResult(String title, String url, String snippet) {
    }
}
