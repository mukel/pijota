package org.pijota.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ProcessRunner {
    private static final Logger log = LoggerFactory.getLogger(ProcessRunner.class);
    private static final Duration KILL_GRACE = Duration.ofMillis(300);
    private static final Duration GOBBLER_JOIN = Duration.ofMinutes(5);
    /** The platform's bit bucket, for a captured child that has nothing to read. */
    private static final File NULL_DEVICE = new File(Platform.isWindows() ? "NUL" : "/dev/null");

    private final List<String> command;
    private Path workDir;
    private Duration timeout = Duration.ofMinutes(5);
    private boolean noTimeout;
    private Supplier<String> stdinFeeder;
    private Consumer<String> stdoutLineHandler;
    private Consumer<String> stdoutChunkHandler;
    private boolean captureStdout = true;
    private boolean captureStderr = true;
    private boolean inheritIO;
    private int maxOutputBytes = 100 * 1024;
    private Consumer<Process> onStart;
    private boolean redirectErrorStream;
    private boolean discardStderr;
    private Map<String, String> environment = Map.of();
    private CompletableFuture<Void> detachSignal;

    /** The program name only (never the args); safe to log without leaking secrets passed on the command line. */
    private String program() {
        return command.isEmpty() ? "?" : command.get(0);
    }

    private ProcessRunner(List<String> command) {
        this.command = List.copyOf(command);
    }

    public static ProcessRunner command(String... args) {
        return new ProcessRunner(List.of(args));
    }

    public static ProcessRunner command(List<String> args) {
        return new ProcessRunner(args);
    }

    /**
     * True when the throwable is the "executable not on PATH" failure {@link ProcessBuilder#start()} raises for a
     * missing binary (JVM: {@code Cannot run program "x": error=2, No such file or directory}). Lets callers turn the
     * raw, locale-tinged JVM message into an actionable "x not found, install it" message, and distinguish a missing
     * tool from a tool that ran and exited non-zero.
     */
    public static boolean isCommandNotFound(Throwable e) {
        if (!(e instanceof IOException))
            return false;
        String message = e.getMessage();
        return message != null && (message.contains("Cannot run program") || message.contains("error=2")
                                        || message.contains("No such file or directory"));
    }

    public ProcessRunner workDir(Path dir) {
        this.workDir = dir;
        return this;
    }

    public ProcessRunner timeout(long duration, TimeUnit unit) {
        this.timeout = Duration.ofMillis(unit.toMillis(duration));
        return this;
    }

    public ProcessRunner timeout(Duration duration) {
        this.timeout = duration;
        return this;
    }

    public ProcessRunner noTimeout() {
        this.noTimeout = true;
        return this;
    }

    public ProcessRunner maxOutputBytes(int bytes) {
        this.maxOutputBytes = bytes;
        return this;
    }

    public ProcessRunner onStart(Consumer<Process> handler) {
        this.onStart = handler;
        return this;
    }

    /**
     * A second wake-up source for the wait in {@link #run()}: completing {@code signal} while the process is alive
     * makes {@code run()} return immediately with a {@link Result#detached()} result carrying the output captured so
     * far, WITHOUT killing the process or joining its output pumps. The capture reader is a daemon that keeps draining
     * to EOF, so an {@link #onStdoutChunk} handler keeps receiving output after the detach; process stdin is closed (a
     * background process must never block on a tty read). Observe the eventual exit via {@code process.onExit()}.
     */
    public ProcessRunner detachSignal(CompletableFuture<Void> signal) {
        this.detachSignal = signal;
        return this;
    }

    public ProcessRunner feedStdin(String text) {
        this.stdinFeeder = () -> text;
        return this;
    }

    public ProcessRunner feedStdin(Supplier<String> feeder) {
        this.stdinFeeder = feeder;
        return this;
    }

    public ProcessRunner consumeStdoutLines(Consumer<String> handler) {
        this.stdoutLineHandler = handler;
        this.captureStdout = false;
        return this;
    }

    public ProcessRunner onStdoutChunk(Consumer<String> handler) {
        this.stdoutChunkHandler = handler;
        return this;
    }

    public ProcessRunner captureStdout(boolean capture) {
        this.captureStdout = capture;
        return this;
    }

    /**
     * Whether the child's stderr is drained and kept. On by default, which is why passing {@code true} is a no-op --
     * three callers did, and read as though they were switching something on. {@link #discardStderr} is the off switch
     * with a name.
     */
    public ProcessRunner captureStderr(boolean capture) {
        this.captureStderr = capture;
        return this;
    }

    public ProcessRunner inheritIO() {
        this.inheritIO = true;
        this.captureStdout = false;
        this.captureStderr = false;
        return this;
    }

    public ProcessRunner redirectErrorStream(boolean enable) {
        this.redirectErrorStream = enable;
        if (enable)
            this.captureStderr = false;
        return this;
    }

    public ProcessRunner discardStderr() {
        this.discardStderr = true;
        this.captureStderr = false;
        return this;
    }

    public ProcessRunner environment(Map<String, String> env) {
        var clean = new LinkedHashMap<String, String>();
        if (env != null) {
            for (var entry : env.entrySet()) {
                if (entry.getKey() != null)
                    clean.put(entry.getKey(), entry.getValue());
            }
        }
        this.environment = Collections.unmodifiableMap(clean);
        return this;
    }

    // -- execution modes --

    public Result run() throws IOException {
        validate();
        Process process = startProcess();
        setOnStart(process);

        var stdoutCapture = new CaptureBuffer(maxOutputBytes);
        var stderrCapture = new CaptureBuffer(maxOutputBytes);
        var stdoutThreadRef = new AtomicReference<Thread>();
        var stderrThreadRef = new AtomicReference<Thread>();
        var discardThreadRef = new AtomicReference<Thread>();
        var aborted = new AtomicBoolean(false);

        Thread stdinThread = null;
        if (stdinFeeder != null) {
            stdinThread = startStdinFeeder(process, aborted);
        }

        if (stdoutLineHandler != null) {
            stdoutThreadRef.set(startStdoutLineReader(process, aborted));
        } else if (captureStdout) {
            stdoutThreadRef.set(startCaptureReader(process.getInputStream(), stdoutCapture, stdoutChunkHandler));
        } else {
            closeQuietly(process.getInputStream());
        }

        if (captureStderr) {
            stderrThreadRef.set(startCaptureReader(process.getErrorStream(), stderrCapture, null));
        } else if (discardStderr) {
            discardThreadRef.set(startDiscardReader(process.getErrorStream()));
        } else {
            closeQuietly(process.getErrorStream());
        }

        // wait for process
        boolean finished = false;
        boolean timedOut = false;
        boolean detached = false;
        try {
            if (noTimeout) {
                waitForExitOrDetach(process, null);
            } else {
                waitForExitOrDetach(process, timeout);
            }
            detached = process.isAlive() && detachSignal != null && detachSignal.isDone();
            finished = !process.isAlive();
            if (!finished && !detached && !noTimeout && !aborted.get()) {
                timedOut = true;
                log.warn("process '{}' timed out after {}, killing it", program(), timeout);
                killTree(process);
                finished = process.waitFor(KILL_GRACE.toMillis(), TimeUnit.MILLISECONDS);
                if (!finished)
                    process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            aborted.set(true);
            killTree(process);
            Thread.currentThread().interrupt();
        } finally {
            if (detached) {
                // Hand-off, not teardown: the process lives on and the daemon capture reader keeps draining to EOF;
                // only stdin is retired (a background process must never block on a tty read).
                if (stdinThread != null)
                    stdinThread.interrupt();
                closeQuietly(process.getOutputStream());
            } else {
                aborted.set(true);
                if (stdinThread != null)
                    stdinThread.interrupt();
                joinThread(stdoutThreadRef.get(), GOBBLER_JOIN);
                joinThread(stderrThreadRef.get(), GOBBLER_JOIN);
                joinThread(discardThreadRef.get(), GOBBLER_JOIN);
                closeQuietly(process.getOutputStream());
                if (process.isAlive()) {
                    killTree(process);
                    process.destroyForcibly();
                }
            }
        }

        int exitCode = process.isAlive() ? -1 : process.exitValue();
        return new Result(exitCode, stdoutCapture.text(), stderrCapture.text(), timedOut,
                                        stdoutCapture.truncated() || stderrCapture.truncated(), detached);
    }

    /**
     * Blocks until the process exits, the (optional) detach signal fires, or the (optional) timeout elapses, whichever
     * comes first. The caller inspects process liveness / signal state to tell the outcomes apart.
     */
    private void waitForExitOrDetach(Process process, Duration timeout) throws InterruptedException {
        if (detachSignal == null) {
            if (timeout == null)
                process.waitFor();
            else
                process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return;
        }
        var either = CompletableFuture.anyOf(process.onExit(), detachSignal);
        try {
            if (timeout == null)
                either.get();
            else
                either.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // timeout path: the caller sees a live, undetached process and applies the kill protocol
        } catch (ExecutionException e) {
            // a failed onExit/signal future still means "stop waiting"; liveness checks decide what happened
        }
    }

    /** Runs an interactive process that takes over the terminal (editor, pager). Returns exit code. */
    public int runInteractive() throws IOException {
        validate();
        inheritIO = true;
        Process process = startProcess();
        setOnStart(process);
        try {
            int exitCode = process.waitFor();
            return exitCode;
        } catch (InterruptedException e) {
            killTree(process);
            Thread.currentThread().interrupt();
            return -1;
        } finally {
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getOutputStream());
            if (process.isAlive()) {
                killTree(process);
                process.destroyForcibly();
            }
        }
    }

    /** Runs the process and returns its stdout, discarding stderr. */
    public String runCapture() throws IOException {
        discardStderr();
        return run().stdout();
    }

    // -- process tree killing (ProcessHandle-based, bullet-proof) --

    public static void killTree(Process process) {
        if (process == null)
            return;
        var handles = new ArrayList<ProcessHandle>();
        process.descendants().forEach(handles::add);
        handles.sort(Comparator.comparingLong(ProcessHandle::pid).reversed());
        for (var h : handles)
            destroy(h);
        destroy(process.toHandle());
        waitForExit(process.toHandle(), KILL_GRACE);
        for (var h : handles)
            destroyForcibly(h);
        destroyForcibly(process.toHandle());
    }

    public static void abortIfAlive(Process process) {
        if (process != null && process.isAlive())
            killTree(process);
    }

    private static void destroy(ProcessHandle h) {
        try {
            if (h.isAlive())
                h.destroy();
        } catch (Exception ignored) {}
    }

    private static void destroyForcibly(ProcessHandle h) {
        try {
            if (h.isAlive())
                h.destroyForcibly();
        } catch (Exception ignored) {}
    }

    private static void waitForExit(ProcessHandle h, Duration timeout) {
        try {
            h.onExit().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {}
    }

    // -- internal helpers --

    private Process startProcess() throws IOException {
        var builder = new ProcessBuilder(command);
        if (workDir != null)
            builder.directory(workDir.toFile());
        if (!environment.isEmpty()) {
            var env = builder.environment();
            for (var entry : environment.entrySet()) {
                if (entry.getValue() == null)
                    env.remove(entry.getKey());
                else
                    env.put(entry.getKey(), entry.getValue());
            }
        }
        if (inheritIO) {
            builder.inheritIO();
        } else {
            if (redirectErrorStream) {
                builder.redirectErrorStream(true);
            }
            // A captured child with nothing feeding it gets the null device, not a pipe. A pipe nobody writes to and
            // nobody closes never reaches EOF, so anything that reads stdin blocks on it forever: `!zsh`, `!nvim` and
            // a bash call that happens to read a line hung the whole frontend until it was interrupted by hand. With
            // /dev/null the read returns EOF at once and the program exits saying so.
            if (stdinFeeder == null)
                builder.redirectInput(ProcessBuilder.Redirect.from(NULL_DEVICE));
        }
        return builder.start();
    }

    private void setOnStart(Process p) {
        if (onStart != null) {
            try {
                onStart.accept(p);
            } catch (Exception ignored) {}
        }
    }

    private Thread startStdinFeeder(Process process, AtomicBoolean aborted) {
        return Thread.ofPlatform().daemon().name("pijota-stdin-feeder").start(() -> {
            try (var out = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8)) {
                if (stdinFeeder != null && !aborted.get()) {
                    out.write(stdinFeeder.get());
                    out.flush();
                }
            } catch (IOException e) {
                // usually benign: the process closed stdin / exited before reading all input (broken pipe)
                log.debug("stdin feeder stopped: {}", e.getMessage());
            }
        });
    }

    private Thread startStdoutLineReader(Process process, AtomicBoolean aborted) {
        return Thread.ofVirtual().name("pijota-stdout-lines").start(() -> {
            try (var reader = new BufferedReader(
                                            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    try {
                        stdoutLineHandler.accept(line);
                    } catch (Exception e) {
                        // a buggy handler must not abort streaming, but the dropped line shouldn't vanish silently
                        log.debug("stdout line handler threw, dropping a line: {}", e.toString());
                    }
                }
            } catch (IOException e) {
                log.debug("stdout reader stopped: {}", e.getMessage());
            }
        });
    }

    private Thread startCaptureReader(InputStream stream, CaptureBuffer capture, Consumer<String> chunkHandler) {
        return Thread.ofPlatform().daemon().name("pijota-stream-capture").start(() -> {
            try (stream) {
                byte[] buf = new byte[8192];
                // One decoder for the whole stream: a read can end inside a multi-byte character, and decoding each
                // read alone turned both halves into U+FFFD. The decoder holds the partial bytes for the next read.
                var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
                                                .onUnmappableCharacter(CodingErrorAction.REPLACE);
                var bytes = ByteBuffer.allocate(buf.length * 2);
                var chars = CharBuffer.allocate(buf.length * 2);
                int read;
                while ((read = stream.read(buf)) != -1) {
                    capture.write(buf, read);
                    if (chunkHandler != null) {
                        bytes.put(buf, 0, read).flip();
                        decoder.decode(bytes, chars, false);
                        bytes.compact();
                        String chunk = chars.flip().toString();
                        chars.clear();
                        try {
                            if (!chunk.isEmpty())
                                chunkHandler.accept(chunk);
                        } catch (Exception e) {
                            log.debug("stdout chunk handler threw, dropping a chunk: {}", e.toString());
                        }
                    }
                }
            } catch (IOException ignored) {}
        });
    }

    private Thread startDiscardReader(InputStream stream) {
        return Thread.ofPlatform().daemon().name("pijota-stream-discard").start(() -> {
            try (stream) {
                byte[] buf = new byte[8192];
                while (stream.read(buf) != -1) {}
            } catch (IOException ignored) {}
        });
    }

    private void validate() {
        if (command.isEmpty())
            throw new IllegalArgumentException("command is required");
        for (String arg : command) {
            if (arg == null)
                throw new IllegalArgumentException("command contains null argument");
        }
        if (!noTimeout && (timeout.isZero() || timeout.isNegative()))
            throw new IllegalArgumentException("positive timeout is required");
    }

    private static void joinThread(Thread t, Duration timeout) {
        if (t == null)
            return;
        try {
            t.join(timeout.toMillis());
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            if (c != null)
                c.close();
        } catch (IOException ignored) {}
    }

    // -- result --

    public record Result(int exitCode, String stdout, String stderr, boolean timedOut, boolean outputTruncated,
                                    boolean detached) {
        /** Pre-detach shape: a completed (or timed-out) run. */
        public Result(int exitCode, String stdout, String stderr, boolean timedOut, boolean outputTruncated) {
            this(exitCode, stdout, stderr, timedOut, outputTruncated, false);
        }

        public boolean success() {
            return exitCode == 0 && !timedOut;
        }
    }

    // -- capture buffer (thread-safe, bounded) --

    /**
     * Holds at most {@code maxBytes} of a stream: its first half and its last half. The start of a command's output
     * says what ran and the end says how it ended -- the failing test, the compiler error, the exit cause -- so a cap
     * that kept only the start dropped exactly the part worth reading.
     */
    private static final class CaptureBuffer {
        private final ByteArrayOutputStream head = new ByteArrayOutputStream();
        private final int headBytes;
        private final byte[] tail; // a ring once full; tailStart is its oldest byte
        private int tailStart;
        private int tailLength;
        private long dropped;

        CaptureBuffer(int maxBytes) {
            int max = Math.max(4096, maxBytes);
            this.headBytes = max / 2;
            this.tail = new byte[max - headBytes];
        }

        synchronized void write(byte[] buf, int len) {
            int toHead = Math.min(len, headBytes - head.size());
            head.write(buf, 0, toHead);
            for (int i = toHead; i < len; i++) {
                if (tailLength < tail.length) {
                    tail[(tailStart + tailLength++) % tail.length] = buf[i];
                } else { // full: the oldest byte makes way
                    tail[tailStart] = buf[i];
                    tailStart = (tailStart + 1) % tail.length;
                    dropped++;
                }
            }
        }

        synchronized String text() {
            var last = new byte[tailLength];
            for (int i = 0; i < tailLength; i++)
                last[i] = tail[(tailStart + i) % tail.length];
            if (dropped == 0) { // nothing lost: one decode, so a character split across the halves stays whole
                var all = new ByteArrayOutputStream(head.size() + last.length);
                all.writeBytes(head.toByteArray());
                all.writeBytes(last);
                return all.toString(StandardCharsets.UTF_8);
            }
            return head.toString(StandardCharsets.UTF_8) + "\n\n[... "
                                            + Util.formatSize((int) Math.min(dropped, Integer.MAX_VALUE))
                                            + " of output omitted ...]\n\n" + new String(last, StandardCharsets.UTF_8);
        }

        boolean truncated() {
            return dropped > 0;
        }
    }
}
