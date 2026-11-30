package org.pijota.extensions.prompts;

import org.pijota.util.Frontmatter;
import org.pijota.util.PijotaHome;
import org.pijota.util.Util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Reads prompt templates from markdown, resolving the argument placeholders they declare. */
public final class PromptTemplateLoader {

    private PromptTemplateLoader() {}

    /** Non-recursive scan of *.md files in the prompts directory. */
    public static List<PromptTemplate> load(String cwd, List<String> explicitPaths) {
        return load(cwd, explicitPaths, true);
    }

    /** Non-recursive scan of prompt directories, optionally skipping project-local templates until trust is granted. */
    public static List<PromptTemplate> load(String cwd, List<String> explicitPaths, boolean includeProjectTemplates) {
        var templates = new LinkedHashMap<String, PromptTemplate>();
        discoverIn(templates, PijotaHome.resolve("prompts"));
        if (includeProjectTemplates)
            discoverIn(templates, Path.of(cwd, ".pijota", "prompts"));
        for (String pathStr : explicitPaths) {
            Path p = Path.of(pathStr);
            if (!p.isAbsolute())
                p = Path.of(cwd).resolve(p);
            loadTemplate(p).ifPresent(t -> templates.putIfAbsent(t.name(), t));
        }
        return new ArrayList<>(templates.values());
    }

    // ${N:-default} / ${@:-default}, then ${@:N} / ${@:N:L}, then $ARGUMENTS / $@ / $1..$9
    private static final Pattern VARIABLE = Pattern.compile(
                                    "\\$\\{(\\d+|@|ARGUMENTS):-([^}]*)}|\\$\\{@:(\\d+)(?::(\\d+))?}|\\$(ARGUMENTS|@|[1-9])");

    /**
     * Replace shell-style variables: {@code $1..$9, $@, $ARGUMENTS}, defaults, {@code ${@:N}}, {@code ${@:N:L}}.
     *
     * <p>
     * In one pass, so an argument is inserted exactly as typed: replaced one kind after another, an argument holding
     * {@code $2} was substituted again, and the escaping meant for regex replacements doubled every {@code \} and
     * {@code $} in it ({@code C:\dir} arrived as {@code C:\\dir}).
     */
    public static String expand(String content, String[] args) {
        return VARIABLE.matcher(content).replaceAll(m -> Matcher.quoteReplacement(valueOf(m, args)));
    }

    private static String valueOf(MatchResult m, String[] args) {
        if (m.group(1) != null) { // with a default
            String value = argument(m.group(1), args);
            return value.isBlank() ? m.group(2) : value;
        }
        if (m.group(3) != null) { // a slice, 1-indexed
            int start = Math.max(0, Integer.parseInt(m.group(3)) - 1);
            int end = m.group(4) != null ? start + Integer.parseInt(m.group(4)) : args.length;
            return start >= args.length
                                            ? ""
                                            : String.join(" ", Arrays.copyOfRange(args, start,
                                                                            Math.min(end, args.length)));
        }
        String which = m.group(5);
        boolean missing = Character.isDigit(which.charAt(0)) && Integer.parseInt(which) > args.length;
        return missing ? m.group() : argument(which, args); // a positional nobody supplied stays as written
    }

    /** {@code @} or {@code ARGUMENTS} for all of them, else the 1-indexed one; "" past the end. */
    private static String argument(String which, String[] args) {
        if (which.equals("@") || which.equals("ARGUMENTS"))
            return String.join(" ", args);
        int index = Integer.parseInt(which) - 1;
        return index >= 0 && index < args.length && args[index] != null ? args[index] : "";
    }

    /**
     * Shell-style arguments, as pi's parseCommandArgs reads them. A quote opens only at the start of an argument or
     * right after {@code =} ({@code --focus="error handling"}): inside a word it is an apostrophe, and {@code doesn't}
     * opened a quoted string that swallowed the rest of the line. A quote never closed was a character after all, and a
     * backslash before the closing quote's character keeps it as text.
     */
    public static String[] parseArgs(String input) {
        if (input == null || input.isBlank())
            return new String[0];
        var args = new ArrayList<String>();
        var current = new StringBuilder();
        char quote = 0;
        int quoteStart = -1, lengthAtQuote = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < input.length() && input.charAt(i + 1) == quote) {
                    current.append(quote);
                    i++;
                } else if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if ((c == '\'' || c == '"') && (current.isEmpty() || current.charAt(current.length() - 1) == '=')) {
                quote = c;
                quoteStart = i;
                lengthAtQuote = current.length();
            } else if (Character.isWhitespace(c)) {
                if (!current.isEmpty())
                    args.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
            if (quote != 0 && i == input.length() - 1) { // never closed: re-read from the quote, as a character
                quote = 0;
                current.setLength(lengthAtQuote);
                current.append(input.charAt(quoteStart));
                i = quoteStart;
            }
        }
        if (!current.isEmpty())
            args.add(current.toString());
        return args.toArray(new String[0]);
    }

    public static String buildPrompt(List<PromptTemplate> templates) {
        if (templates.isEmpty())
            return "";
        var sb = new StringBuilder();
        sb.append("\n<available_prompt_templates>\n");
        sb.append("The following prompt templates are available. Expand them via /<name> <args>.\n");
        sb.append("Templates support $1, $2, ..., $@, $ARGUMENTS, ${@:N}, ${@:N:L} for argument substitution.\n\n");
        for (var t : templates) {
            sb.append("  <template>\n");
            sb.append("    <name>/").append(t.name()).append("</name>\n");
            sb.append("    <description>").append(t.description()).append("</description>\n");
            if (t.argumentHint() != null && !t.argumentHint().isBlank())
                sb.append("    <argument-hint>").append(t.argumentHint()).append("</argument-hint>\n");
            sb.append("  </template>\n");
        }
        sb.append("</available_prompt_templates>\n");
        return sb.toString();
    }

    // ---- internal discovery ----

    private static void discoverIn(Map<String, PromptTemplate> templates, Path dir) {
        if (!Files.isDirectory(dir))
            return;
        try (Stream<Path> stream = Files.list(dir)) {
            stream.sorted().forEach(p -> loadTemplate(p).ifPresent(t -> templates.putIfAbsent(t.name(), t)));
        } catch (IOException ignored) {}
    }

    private static Optional<PromptTemplate> loadTemplate(Path path) {
        try {
            if (!Files.isRegularFile(path))
                return Optional.empty();
            String fileName = path.getFileName().toString();
            if (!fileName.endsWith(".md"))
                return Optional.empty();
            String name = fileName.substring(0, fileName.length() - 3);
            if (name.isEmpty())
                return Optional.empty();

            String raw = Files.readString(path);
            var parsed = Frontmatter.parse(raw);
            String description = parsed.fields().getOrDefault("description", "");
            if (description.isBlank()) {
                // fall back to first non-empty line of body, truncated to 60 chars
                String firstLine = parsed.body().lines().filter(l -> !l.isBlank()).findFirst().orElse("");
                description = Util.ellipsize(firstLine, 60);
            }
            String argumentHint = parsed.fields().getOrDefault("argument-hint", "");
            if (argumentHint.isBlank())
                argumentHint = null;

            return Optional.of(new PromptTemplate(name, description, argumentHint, parsed.body(), path));
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
