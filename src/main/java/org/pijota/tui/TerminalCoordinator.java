package org.pijota.tui;

import org.pijota.theme.AnsiTheme;

import org.jline.terminal.Terminal;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class TerminalCoordinator implements AutoCloseable {
    private sealed interface UiOp {
        record Append(List<StyledLine> lines) implements UiOp {
        }
        record Prompt(PromptSnapshot snapshot) implements UiOp {
        }
        record Tail(String tail) implements UiOp {
        }
        /** A sequence that draws nothing (OSC 52), written after the batch's frame so it never splits one. */
        record Control(String sequence) implements UiOp {
        }
        record Forget() implements UiOp {
        }

        record Stop() implements UiOp {
        }
    }

    private final Terminal terminal;
    private final PromptLayout layout;
    private final TerminalFrameRenderer frameRenderer;
    private volatile AnsiTheme theme;
    private final BlockingQueue<UiOp> queue = new LinkedBlockingQueue<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread writerThread;
    private PromptSnapshot prompt = new PromptSnapshot(List.of(""), 0, 0, List.of());
    // Spacing policy, enforced at the single point every scrollback line passes through: never two consecutive
    // fully-empty lines. Blocks may each claim their blank line of air without coordinating with their neighbours.
    // Starts true so the session never opens with a blank. Only literally-empty text counts. Styled padding (e.g.
    // code-block backgrounds) is content.
    private boolean lastLineWasEmpty = true;

    public TerminalCoordinator(Terminal terminal, AnsiTheme theme, PromptLayout layout) {
        this.terminal = terminal;
        this.theme = theme;
        this.layout = layout;
        this.frameRenderer = new TerminalFrameRenderer(layout);
    }

    public void start(PromptSnapshot initialPrompt) {
        prompt = initialPrompt;
        running.set(true);
        writerThread = Thread.ofPlatform().name("pijota-tui-writer").start(this::writerLoop);
        redrawPrompt(initialPrompt);
    }

    public void appendLines(List<StyledLine> lines) {
        if (!lines.isEmpty())
            queue.offer(new UiOp.Append(lines));
    }

    /**
     * How long the window must keep one size before a frame is drawn. A frame is counted for the width read when it is
     * composed; if the window changes again before the terminal has drawn it, the rows land at a width they were not
     * counted for, and the next walk back to the frame top (see {@link PromptLayout#eraseCurrent}) is off: a stale
     * frame left behind, or a row of conversation overwritten. Dragging a window edge resizes it every few
     * milliseconds, so frames wait for the drag to pause. 75 ms reads as instant once it does.
     */
    private static final long SETTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(35);
    private volatile long resizedAt = System.nanoTime() - SETTLE_NANOS;

    /** The window changed size: hold frames until it settles. */
    public void resized() {
        resizedAt = System.nanoTime();
    }

    /** Something else wrote to the screen (a shell-out, a stopped job): the next frame rewrites every row. */
    public void forgetScreen() {
        queue.offer(new UiOp.Forget());
    }

    public void redrawPrompt(PromptSnapshot snapshot) {
        queue.offer(new UiOp.Prompt(snapshot));
    }

    /** Writes a sequence that draws nothing (OSC 52), in order with the frames around it. */
    public void sendControl(String sequence) {
        queue.offer(new UiOp.Control(sequence));
    }

    /** Requests an in-place repaint of just the live streaming-tail row (falls back to a full frame when needed). */
    public void updateStreamTail(String tail) {
        queue.offer(new UiOp.Tail(tail == null ? "" : tail));
    }

    public void setTheme(AnsiTheme newTheme) {
        this.theme = newTheme;
    }

    @Override
    public void close() {
        if (!running.getAndSet(false))
            return;
        queue.offer(new UiOp.Stop());
        try {
            if (writerThread != null)
                writerThread.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            terminal.writer().print(frameRenderer.closeFrame(width(), height()));
            terminal.writer().flush();
        } catch (Exception e) {
            restore();
        }
    }

    private void writerLoop() {
        try {
            var batch = new ArrayList<UiOp>();
            while (running.get() || !queue.isEmpty()) {
                UiOp first = queue.take();
                if (first instanceof UiOp.Stop)
                    return;
                batch.clear();
                batch.add(first);
                for (long wait; (wait = resizedAt + SETTLE_NANOS - System.nanoTime()) > 0;)
                    TimeUnit.NANOSECONDS.sleep(wait);
                queue.drainTo(batch);
                try {
                    processBatch(batch);
                } catch (Exception e) {
                    restore();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void processBatch(List<UiOp> ops) {
        int width = width();
        int height = height();

        // Coalesce the whole batch into ONE frame: erase the prompt once, append every committed line in order, then
        // redraw the prompt once (including the live streaming preview). Rendering each append as its own frame would
        // briefly leave the prompt region erased between frames, visible flicker when ops interleave during streaming.
        // The flicker-free write-then-trim protocol makes one full frame per throttled update cheap (~3ms measured), so
        // streaming repaints reuse it rather than a separate single-row in-place path.
        PromptSnapshot finalSnapshot = prompt;
        var lines = new ArrayList<StyledLine>();
        var controls = new StringBuilder();
        for (var op : ops) {
            switch (op) {
                case UiOp.Append append -> {
                    for (var line : append.lines()) {
                        boolean empty = line.text().isEmpty();
                        if (empty && lastLineWasEmpty)
                            continue;
                        lines.add(line);
                        lastLineWasEmpty = empty;
                    }
                    // A carried streamTail described text now committed; drop it unless a later Prompt/Tail in this
                    // batch supplies a fresh preview.
                    if (finalSnapshot.streamTail() != null)
                        finalSnapshot = finalSnapshot.withStreamTail(null);
                }
                case UiOp.Prompt p -> finalSnapshot = p.snapshot();
                case UiOp.Tail t -> finalSnapshot = finalSnapshot.withStreamTail(t.tail());
                case UiOp.Control c -> controls.append(c.sequence());
                case UiOp.Forget f -> layout.forgetDrawnRows();
                default -> {}
            }
        }
        prompt = finalSnapshot;
        emitFrame(width, height, finalSnapshot, lines, true, true);
        int widthNow = width();
        if (widthNow != width)
            layout.clipTo(widthNow); // resized while the frame was on its way
        if (!controls.isEmpty()) {
            terminal.writer().print(controls);
            terminal.writer().flush();
        }
    }

    private void emitFrame(int width, int height, PromptSnapshot snapshot, List<StyledLine> lines, boolean erase,
                                    boolean showPrompt) {
        terminal.writer().print(frameRenderer.renderFrame(width, height, snapshot, lines, erase, showPrompt, theme));
        terminal.writer().flush();
    }

    private int width() {
        return Math.max(20, terminal.getWidth());
    }

    private int height() {
        return Math.max(4, terminal.getHeight());
    }

    private void restore() {
        try {
            terminal.writer().print("\033[0m" + TerminalFrameRenderer.AUTOWRAP_ON + TerminalFrameRenderer.SHOW_CURSOR
                                            + "\r\n");
            terminal.writer().flush();
        } catch (Exception ignored) {}
    }

}
