package org.pijota.acp;

import org.pijota.llm.ThinkingLevel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AcpFrontendTest {

    /**
     * Every thinking level is a mode the client can pick, so {@code currentModeId} always names one of them. A
     * hand-written list of five left out xhigh and max, and {@code --thinking max} reported a mode that was not
     * offered.
     */
    @Test
    void everyThinkingLevelIsOfferedAsAMode() {
        assertEquals(ThinkingLevel.names(), AcpFrontend.THINKING_MODES.stream().map(AcpMessages.Mode::id).toList());
    }
}
