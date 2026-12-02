package org.pijota.extensions.examples;

import org.pijota.extensions.Extension;
import org.pijota.extensions.ExtensionAPI;
import org.pijota.modes.SlashCommand;
import org.pijota.util.Emojis;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Replaces the boring "Thinking..." status text with whimsical random phrases pulled from a curated list. Rotates every
 * 2 seconds during thinking. Toggle with {@code /whimsical}.
 */
public final class WhimsicalExtension implements Extension {

    private static final String[] PHRASES = {"pondering the orb", "consulting the spirits", "doing mental gymnastics",
            "summoning the answer", "staring into the abyss", "asking the magic conch", "rearranging neurons",
            "whispering to the machines", "searching the archives", "having a eureka moment", "connecting the dots",
            "consulting my notes", "doing a little dance", "making the donuts", "engaging brain cell",
            "the hamsters are running", "assembling thoughts", "reading the fine print", "checking my privilege",
            "powering up the crystal ball", "downloading wisdom", "performing arcane rituals", "untangling spaghetti",
            "feeding the algorithm", "one moment, human",};

    private static final long ROTATE_INTERVAL_MS = 2000;

    private volatile boolean enabled = true;
    private volatile String currentPhrase = randomPhrase();
    private volatile long lastRotatedMs;

    @Override
    public String name() {
        return "whimsical";
    }

    @Override
    public String description() {
        return "Replaces boring status text with whimsical random phrases";
    }

    @Override
    public void init(ExtensionAPI api) {
        var runtime = api.runtime();
        api.registerSlashCommand(new SlashCommand("whimsical", "Toggle whimsical status phrases", List.of(),
                                        ignored -> {
                                            enabled = !enabled;
                                            if (enabled)
                                                currentPhrase = randomPhrase();
                                            runtime.setStatus("whimsical status phrases " + (enabled ? "on" : "off"));
                                        }));

        // Show only while a turn is in flight. Deriving from isIdle() (not TurnStart/TurnEnd bookkeeping) means the
        // phrase clears on *every* terminal path: success, abort, and a failed turn (which fires Error, not TurnEnd,
        // and used to leave the phrase stuck on screen after an error).
        api.registerStatusLines(() -> {
            if (!enabled || runtime.isIdle())
                return List.of();
            maybeRotate();
            return List.of(displayPhrase());
        });

        api.registerThinkingHeaderText(() -> enabled && !runtime.isIdle() ? displayPhrase() + Emojis.ELLIPSIS : null);
    }

    private void maybeRotate() {
        long now = System.currentTimeMillis();
        if (now - lastRotatedMs >= ROTATE_INTERVAL_MS) {
            currentPhrase = randomPhrase();
            lastRotatedMs = now;
        }
    }

    private String displayPhrase() {
        return Emojis.SPARKLES + " " + currentPhrase;
    }

    static String randomPhrase() {
        return PHRASES[ThreadLocalRandom.current().nextInt(PHRASES.length)];
    }
}
