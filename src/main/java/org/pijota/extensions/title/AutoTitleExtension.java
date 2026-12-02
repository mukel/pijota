package org.pijota.extensions.title;

import org.pijota.agent.PijotaSession;
import org.pijota.extensions.Extension;
import org.pijota.extensions.ExtensionAPI;
import org.pijota.extensions.ExtensionEvent;
import org.pijota.extensions.ExtensionRuntime;
import org.pijota.llm.ThinkingLevel;
import org.pijota.messages.Message;
import org.pijota.util.Util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Generates a short session title asynchronously after the first completed turn when the session is still untitled.
 */
public final class AutoTitleExtension implements Extension {
    private static final Logger log = LoggerFactory.getLogger(AutoTitleExtension.class);
    private static final int MAX_SOURCE_CHARS = 2_000;
    private static final int MAX_TITLE_CHARS = 80;
    private static final long TIMEOUT_SECONDS = 10;
    private static final Pattern LEADING_MARKER = Pattern.compile("^([#*>-]|\\d+\\.)+\\s*");
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[.:]+$");

    private static final String SYSTEM_PROMPT = "Generate a concise, specific title (3 to 6 words, title case) "
                                    + "summarizing this coding session. Reply with only the title, no quotes, "
                                    + "no markdown formatting, and no trailing punctuation.";

    private final PijotaSession session;
    private final Set<Path> attempted = ConcurrentHashMap.newKeySet();
    private ExtensionAPI api;

    public AutoTitleExtension(PijotaSession session) {
        this.session = session;
    }

    @Override
    public String name() {
        return "auto-title";
    }

    @Override
    public String description() {
        return "Auto-generate a title for untitled sessions after the first turn";
    }

    @Override
    public void init(ExtensionAPI api) {
        this.api = api;
    }

    @Override
    public void onReady(ExtensionRuntime runtime) {
        if (api == null || runtime == null)
            return;
        api.on(ExtensionEvent.AgentEnd.class, ignored -> maybeGenerateTitle(runtime));
    }

    CompletableFuture<String> maybeGenerateTitle(ExtensionRuntime runtime) {
        Path file = session.sessionFile();
        if (file == null || session.cachedSessionName() != null)
            return CompletableFuture.completedFuture(null);

        List<Message> messages = session.messages();
        String firstUser = null;
        boolean hasAssistant = false;
        for (Message m : messages) {
            if (firstUser == null && m instanceof Message.User u)
                firstUser = u.content();
            else if (m instanceof Message.Assistant a && a.content() != null && !a.content().isBlank())
                hasAssistant = true;
        }
        if (firstUser == null || !hasAssistant)
            return CompletableFuture.completedFuture(null);

        String excerpt = Util.stripSystemReminders(firstUser).strip();
        if (excerpt.isEmpty())
            return CompletableFuture.completedFuture(null);
        if (excerpt.length() > MAX_SOURCE_CHARS)
            excerpt = excerpt.substring(0, MAX_SOURCE_CHARS);

        if (!attempted.add(file))
            return CompletableFuture.completedFuture(null);

        String prompt = "<message>\n" + excerpt + "\n</message>\n\nReply with only the title.";
        return CompletableFuture.supplyAsync(() -> generate(runtime, file, prompt),
                                        r -> Thread.ofVirtual().name("pijota-auto-title").start(r));
    }

    private String generate(ExtensionRuntime runtime, Path file, String prompt) {
        try {
            var msgs = List.<Message>of(new Message.System(SYSTEM_PROMPT),
                                            new Message.User(UUID.randomUUID(), Instant.now(), prompt, List.of()));
            var result = runtime.llm().streamMessages(msgs, List.of(), (t, c) -> {}, ThinkingLevel.OFF)
                                            .orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).join();
            String title = cleanTitle(result.content());
            if (title == null)
                return null;
            // Never overwrite a manual /name set while the title request was in flight, or write into a switched
            // session.
            if (!file.equals(session.sessionFile()) || session.cachedSessionName() != null)
                return null;
            session.setSessionName(title);
            runtime.refresh();
            return title;
        } catch (Exception e) {
            log.debug("auto-title skipped: {}", e.getMessage());
            return null;
        }
    }

    static String cleanTitle(String raw) {
        if (raw == null || raw.isBlank())
            return null;
        String first = raw.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
        first = LEADING_MARKER.matcher(first).replaceFirst("");
        first = TRAILING_PUNCT.matcher(first).replaceFirst("").strip();
        if (first.length() >= 2 && ((first.startsWith("\"") && first.endsWith("\""))
                                        || (first.startsWith("'") && first.endsWith("'"))
                                        || (first.startsWith("`") && first.endsWith("`")))) {
            first = first.substring(1, first.length() - 1).strip();
        }
        first = TRAILING_PUNCT.matcher(first).replaceFirst("").strip();
        if (first.length() > MAX_TITLE_CHARS)
            first = first.substring(0, MAX_TITLE_CHARS).strip();
        return PijotaSession.sanitizeName(first);
    }
}
