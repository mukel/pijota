package org.pijota.tui;

import org.jline.terminal.Terminal;

import java.io.IOException;

/**
 * Turns bytes from the terminal into keys.
 *
 * <p>
 * An arrow key is an escape sequence, and a lone Escape is only distinguishable from the start of one by waiting to see
 * whether more bytes follow, so reads are timed rather than blocking.
 */
public final class InputDecoder {
    private InputDecoder() {}

    @FunctionalInterface
    interface Input {
        /** Read one byte. Returns -1 on EOF. */
        int read() throws IOException;

        /** Read one byte with timeout. Returns -1 on timeout/EOF. */
        default int read(int timeout) throws IOException {
            return read();
        }
    }

    /**
     * One byte of lookahead. Double-Esc has to peek at the next byte to know whether a second Esc follows, and without
     * somewhere to put a non-Esc byte back that peek would eat a real key: {@code ESC ESC [ A} used to lose the arrow.
     * Scoped to a single readKey call, which is the only place lookahead is needed.
     */
    private static final class Pushback implements Input {
        private final Input delegate;
        private static final int NONE = Integer.MIN_VALUE;
        private int pending = NONE;

        Pushback(Input delegate) {
            this.delegate = delegate;
        }

        void unread(int ch) {
            pending = ch;
        }

        @Override
        public int read() throws IOException {
            return pending != NONE ? take() : delegate.read();
        }

        @Override
        public int read(int timeout) throws IOException {
            return pending != NONE ? take() : delegate.read(timeout);
        }

        private int take() {
            int ch = pending;
            pending = NONE;
            return ch;
        }
    }

    private static Input input(Terminal terminal) {
        return new Input() {
            @Override
            public int read() throws IOException {
                return terminal.reader().read();
            }

            @Override
            public int read(int timeout) throws IOException {
                return terminal.reader().read(timeout);
            }
        };
    }

    public static Key readKey(Terminal terminal) throws IOException {
        return readKey(input(terminal));
    }

    public static Key readPaste(Terminal terminal) throws IOException {
        return readPaste(input(terminal));
    }

    static Key readKey(Input in) throws IOException {
        return readKey(new Pushback(in));
    }

    private static Key readKey(Pushback in) throws IOException {
        int ch = in.read();
        if (ch == 27)
            return readEscape(in);
        Key control = controlKey(ch);
        if (control != null)
            return control;
        if (ch >= 32)
            return new Key.Char((char) ch);
        return Key.Special.UNKNOWN;
    }

    /**
     * A C0 control byte (or EOF) to its key. Shared with the Kitty CSI-u path: with the protocol enabled a terminal
     * sends {@code CSI 99;5u} instead of the byte 3 for Ctrl+C, so that path converts the letter back to its control
     * byte and lands here rather than restating every binding. Returns null when {@code ch} is not a control byte.
     */
    private static Key controlKey(int ch) {
        return switch (ch) {
            case -1, 4 -> Key.Special.CTRL_D;
            case 1 -> Key.Special.CTRL_A;
            case 2 -> Key.Special.CTRL_B; // pressed twice: move the running tool to the background
            case 3 -> Key.Special.CTRL_C;
            case 5 -> Key.Special.CTRL_E;
            case 7 -> Key.Special.CTRL_G;
            case 11 -> Key.Special.CTRL_K;
            case 12 -> Key.Special.CTRL_L;
            case 15 -> Key.Special.CTRL_O; // expand/collapse the status bar
            case 16 -> Key.Special.CTRL_P;
            case 18 -> Key.Special.CTRL_R;
            case 20 -> Key.Special.CTRL_T; // fzf path completion (raw path, no @)
            case 21 -> Key.Special.CTRL_U;
            case 22 -> Key.Special.CTRL_V;
            case 23 -> Key.Special.CTRL_W;
            case 25 -> Key.Special.CTRL_Y;
            case 24 -> Key.Special.CTRL_X;
            case 26 -> Key.Special.CTRL_Z; // job-control suspend (raw mode swallows the kernel's SIGTSTP)
            case 31 -> Key.Special.CTRL_UNDERSCORE; // Ctrl+_ / Ctrl+/ · readline/zsh undo
            case 9 -> Key.Special.TAB;
            case 10 -> Key.Special.NEWLINE;
            case 13 -> Key.Special.ENTER;
            case 127, 8 -> Key.Special.BACKSPACE;
            default -> null;
        };
    }

    /** The Alt-chords, shared by the legacy {@code ESC <key>} form and the Kitty {@code CSI <key>;3u} form. */
    private static Key altKey(int ch) {
        return switch (ch) {
            case 13, 10 -> Key.Special.ALT_ENTER;
            case 'b', 'B' -> Key.Special.CTRL_LEFT;
            case 'f', 'F' -> Key.Special.CTRL_RIGHT;
            case 'd', 'D' -> Key.Special.ALT_D;
            case 'y', 'Y' -> Key.Special.ALT_Y;
            case '_' -> Key.Special.ALT_UNDERSCORE;
            // Alt+Backspace deletes the previous word in readline/zsh; Ghostty and Terminal.app users expect it.
            case 127, 8 -> Key.Special.CTRL_W;
            // Legacy Ctrl+Alt+<letter>: the terminal sends ESC then the letter's C0 control byte, so it arrives here
            // as an Alt chord whose "letter" is 1..26.
            default -> ch >= 1 && ch <= 26 ? ctrlAltKey(ch - 1 + 'a') : null;
        };
    }

    /**
     * The Ctrl+Alt chords, shared by the legacy {@code ESC <C0>} form and the Kitty {@code CSI <key>;8u} form. Only the
     * letters something actually binds are here; the rest decode to UNKNOWN rather than being silently swallowed as
     * text. This is the keyspace left for extensions -- every plain Ctrl+letter the decoder produces is already claimed
     * by the editor or the global map.
     */
    static Key ctrlAltKey(int letter) {
        return switch (Character.toLowerCase(letter)) {
            case 'g' -> Key.Special.CTRL_ALT_G;
            case 'p' -> Key.Special.CTRL_ALT_P;
            default -> null;
        };
    }

    // Bracketed-paste bytes arrive back-to-back; a gap this long means the burst is over or the ESC[201~ terminator was
    // lost. Reading with a timeout (never blocking) keeps a buggy/hostile terminal from wedging the input thread, and
    // the char cap bounds memory against a giant paste. On an incomplete paste we return the best-effort content rather
    // than discard it. A missing terminator is a terminal quirk, not intent to drop the pasted text.
    private static final int PASTE_READ_TIMEOUT_MS = 500;
    private static final int MAX_PASTE_CHARS = 4_000_000;

    static Key readPaste(Input in) throws IOException {
        var sb = new StringBuilder();
        int pending = -1; // an ESC read while collecting another sequence: it may start the terminator
        while (sb.length() < MAX_PASTE_CHARS) {
            int ch = pending >= 0 ? pending : in.read(PASTE_READ_TIMEOUT_MS);
            pending = -1;
            if (ch < 0) // timeout or EOF: the terminator never arrived; stop rather than block forever
                break;
            if (ch != 27) {
                sb.append((char) ch);
                continue;
            }
            // Maybe the ESC[201~ terminator. Any other escape belongs to what was pasted: copied terminal output is
            // full of colour codes. It used to end the paste, and every byte after it was then run as a keystroke --
            // a pasted CR submitted half a prompt, a BEL opened the editor. A CSI sequence is a terminal command, not
            // text, so it is dropped whole; after any other ESC the bytes are text, and pasted() drops the controls.
            var csi = new StringBuilder();
            int c = in.read(PASTE_READ_TIMEOUT_MS);
            if (c == '[') {
                while ((c = in.read(PASTE_READ_TIMEOUT_MS)) >= 0 && c != 27 && csi.length() < 16) {
                    csi.append((char) c);
                    if (c >= 0x40 && c <= 0x7e) // CSI final byte
                        break;
                }
                if ("201~".equals(csi.toString()))
                    return new Key.Paste(pasted(sb));
            } else if (c >= 0 && c != 27) {
                sb.append((char) c);
            }
            if (c == 27)
                pending = c;
        }
        return new Key.Paste(pasted(sb));
    }

    /**
     * Pasted text as prompt text: line breaks become LF and tabs stay, but every other control character is dropped.
     * They are commands to the terminal, not characters: drawn back in the prompt they would recolour it or move the
     * cursor, and they have no width the layout could account for.
     */
    static String pasted(CharSequence raw) {
        String text = raw.toString().replace("\r\n", "\n").replace('\r', '\n');
        var out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '\t' || !Character.isISOControl(ch))
                out.append(ch);
        }
        return out.toString();
    }

    /**
     * Decodes one escape sequence, then checks whether a second Esc follows so double-Esc keeps working. Under the
     * Kitty protocol Esc arrives as {@code ESC [ 27 u} rather than a bare byte, so the check has to decode the follower
     * rather than test for a byte; going through the same path handles both encodings.
     */
    private static Key readEscape(Pushback in) throws IOException {
        Key key = readEscapeOnce(in);
        if (key != Key.Special.ESC)
            return key;
        int peek = in.read(DOUBLE_ESC_PEEK_MS);
        if (peek < 0)
            return Key.Special.ESC;
        if (peek != 27) {
            in.unread(peek);
            return Key.Special.ESC;
        }
        Key second = readEscape(in); // the peeked Esc introduces the next sequence
        return second == Key.Special.ESC ? Key.Special.DOUBLE_ESC : second;
    }

    /**
     * How long a lone Esc waits for the rest of a sequence. Locally the bytes of a key arrive together; over SSH a
     * network hiccup can split them, and a split Alt+Enter read as Esc (interrupting the turn) and then Enter
     * (submitting). The cost is Esc reacting that much later, so only where the split is possible.
     */
    private static final int LONE_ESC_WAIT_MS = System.getenv("SSH_CONNECTION") != null
                                    || System.getenv("SSH_TTY") != null ? 100 : 20;
    /** Brief peek for buffered double-Esc bytes; real double-presses go through AppendOnlyTui's DoublePressGate. */
    private static final int DOUBLE_ESC_PEEK_MS = 1;
    /** Bytes inside a sequence that has begun: by then more is certainly coming. */
    private static final int SEQUENCE_BYTE_WAIT_MS = 50;

    private static Key readEscapeOnce(Pushback in) throws IOException {
        int next = in.read(LONE_ESC_WAIT_MS);
        if (next < 0)
            return Key.Special.ESC;
        if (next == 27) { // another escape sequence starts here; readEscape decides what it means
            in.unread(next);
            return Key.Special.ESC;
        }
        Key alt = altKey(next);
        if (alt != null)
            return alt;
        if (next != '[')
            return Key.Special.UNKNOWN;

        var seq = new StringBuilder();
        while (true) {
            int c = in.read(SEQUENCE_BYTE_WAIT_MS);
            if (c == -1)
                break;
            seq.append((char) c);
            if (c >= 0x40 && c <= 0x7e)
                break;
        }
        String csi = seq.toString();
        if (csi.endsWith("u"))
            return kittyKey(csi);
        return switch (csi) {
            case "A" -> Key.Special.UP;
            case "1;3A", "3A" -> Key.Special.ALT_UP;
            case "B" -> Key.Special.DOWN;
            case "C" -> Key.Special.RIGHT;
            case "D" -> Key.Special.LEFT;
            case "1;5C", "5C" -> Key.Special.CTRL_RIGHT;
            case "1;5D", "5D" -> Key.Special.CTRL_LEFT;
            case "1;6P", "16P" -> Key.Special.CTRL_SHIFT_P;
            case "H", "1~" -> Key.Special.HOME;
            case "F", "4~" -> Key.Special.END;
            case "5~" -> Key.Special.PG_UP;
            case "6~" -> Key.Special.PG_DOWN;
            case "3~" -> Key.Special.DELETE;
            case "Z" -> Key.Special.SHIFT_TAB;
            case "200~" -> Key.Special.PASTE_START;
            default -> Key.Special.UNKNOWN;
        };
    }

    // The Kitty protocol reports keys with no character of their own -- the numpad, F13 and up, media keys -- as codes
    // from the Private Use Area. Taken as characters, they typed junk into the prompt: numpad Enter inserted U+E046.
    private static final int KITTY_PRIVATE_FIRST = 57344, KITTY_PRIVATE_LAST = 63743;
    private static final int KP_0 = 57399;

    /** The numpad's arrows and paging keys as the keys they stand for, or null. */
    private static Key keypadNavigation(int codepoint) {
        return switch (codepoint) {
            case 57417 -> Key.Special.LEFT;
            case 57418 -> Key.Special.RIGHT;
            case 57419 -> Key.Special.UP;
            case 57420 -> Key.Special.DOWN;
            case 57421 -> Key.Special.PG_UP;
            case 57422 -> Key.Special.PG_DOWN;
            case 57423 -> Key.Special.HOME;
            case 57424 -> Key.Special.END;
            case 57426 -> Key.Special.DELETE;
            default -> null;
        };
    }

    /** The numpad's digits, operators and Enter as the codes of the main keys, so modifiers apply as usual; else -1. */
    private static int keypadCharacter(int codepoint) {
        if (codepoint >= KP_0 && codepoint <= KP_0 + 9)
            return '0' + codepoint - KP_0;
        String table = "./*-+\r=,"; // KP_DECIMAL (57409) through KP_SEPARATOR (57416), in code order
        int index = codepoint - (KP_0 + 10);
        return index >= 0 && index < table.length() ? table.charAt(index) : -1;
    }

    /**
     * A Kitty {@code CSI <codepoint>[;<modifiers>[:<event>]]u} key. Modifiers are a 1-based bitmask: 1 none, +1 shift,
     * +2 alt, +4 ctrl. Rather than restate every binding, a modified key is folded back onto the encoding the legacy
     * path already understands: Ctrl+letter becomes its C0 control byte, Alt+key goes through the Alt-chord table.
     */
    private static Key kittyKey(String csi) {
        String[] parts = csi.substring(0, csi.length() - 1).split(";");
        if (parts.length == 0)
            return Key.Special.UNKNOWN;
        int codepoint = parseInt(parts[0]);
        // The modifier field can carry an event type after a colon (press/repeat/release); only the mask matters here.
        int mask = parts.length > 1 ? parseInt(parts[1].split(":")[0]) - 1 : 0;
        if (codepoint < 0 || mask < 0)
            return Key.Special.UNKNOWN;
        mask &= ~(64 | 128); // Caps Lock and Num Lock arrive as modifiers; neither changes what the key means
        if (codepoint >= KITTY_PRIVATE_FIRST && codepoint <= KITTY_PRIVATE_LAST) {
            Key nav = keypadNavigation(codepoint);
            if (nav != null)
                return nav;
            codepoint = keypadCharacter(codepoint);
            if (codepoint < 0) // F13 and up, media keys, lone modifiers: keys the prompt has no use for
                return Key.Special.UNKNOWN;
        }
        boolean shift = (mask & 1) != 0, alt = (mask & 2) != 0, ctrl = (mask & 4) != 0;

        if (codepoint == 27 && !shift && !alt && !ctrl)
            return Key.Special.ESC;
        if (ctrl && !alt) {
            if (codepoint >= 'a' && codepoint <= 'z')
                return orUnknown(controlKey(codepoint - 'a' + 1));
            if (codepoint == '_' || codepoint == '/') // both send Ctrl+_ · readline/zsh undo
                return Key.Special.CTRL_UNDERSCORE;
            if (codepoint == 127 || codepoint == 8)
                return Key.Special.CTRL_W; // Ctrl+Backspace deletes the previous word
        }
        if (ctrl && alt && codepoint >= 'a' && codepoint <= 'z')
            return orUnknown(ctrlAltKey(codepoint));
        if (alt && !ctrl)
            return orUnknown(altKey(codepoint));
        if (shift && !alt && !ctrl) {
            if (codepoint == 13)
                return Key.Special.NEWLINE; // Shift+Enter: a newline in the prompt, not a submit
            if (codepoint == 9)
                return Key.Special.SHIFT_TAB;
        }
        if (mask != 0)
            return Key.Special.UNKNOWN;
        // Unmodified: Enter/Tab/Backspace still arrive as C0 bytes under flag 1, but a terminal is free to send them
        // (and plain printables) in CSI-u form, so accept both rather than drop the keystroke.
        Key control = controlKey(codepoint);
        if (control != null)
            return control;
        return codepoint >= 32 && codepoint <= Character.MAX_VALUE
                                        ? new Key.Char((char) codepoint)
                                        : Key.Special.UNKNOWN;
    }

    private static Key orUnknown(Key key) {
        return key == null ? Key.Special.UNKNOWN : key;
    }

    private static int parseInt(String s) {
        try {
            return s.isEmpty() ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

}
