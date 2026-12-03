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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ProcessRunner {
    private static final Logger log = LoggerFactory.getLogger(ProcessRunner.class);
    private static final Duration KILL_GRACE = Duration.ofMillis(300);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(25);
    private static final Duration GOBBLER_JOIN = Duration.ofMinutes(5);
    private static final Duration UNGROUPED_READER_JOIN = Duration.ofSeconds(2);
    /** The platform's bit bucket, for a captured child that has nothing to read. */
    private static final File NULL_DEVICE = new File(Platform.isWindows() ? "NUL" : "/dev/null");
    private static final Path SETSID_BIN = Platform.isWindows() ? null : Executables.find("setsid");
    private static final Path PERL_BIN = (SETSID_BIN == null && !Platform.isWindows())
                                    ? Executables.find("perl")
                                    : null;
    private static final Path KILL_BIN = Platform.isWindows() ? null : Executables.find("kill");

    private record TrackedProcess(ProcessHandle handle, boolean processGroup) {
    }

    /**
     * Every live process pijota started, so that none outlives a signal. Detached processes stay registered until they
     * actually exit; tracked process-group leaders ensure {@link #killTree} and {@link #signalTree} reach
     * grandchildren.
     */
    private static final Map<Long, TrackedProcess> LIVE = new ConcurrentHashMap<>();

    static {
        try {
            Runtime.getRuntime().addShutdownHook(
                                            new Thread(ProcessRunner::killLiveChildren, "pijota-children-shutdown"));
        } catch (IllegalStateException shuttingDown) {
            // First loaded by another shutdown hook (the supervisor's, stopping its worker): the JVM is already
            // exiting,
            // and nothing started from here on outlives it. Throwing made the class unloadable, and the
            // ExceptionInInitializerError was printed across the screen pj had just left.
        }
    }

    /**
     * Starts {@code builder} (optionally inside its own OS process group on Unix) and registers it with the shutdown
     * hook. For long-lived child launchers outside {@link #run()}.
     */
    public static Process startTracked(ProcessBuilder builder, boolean isolateGroup) throws IOException {
        Path workDir = builder.directory() != null ? builder.directory().toPath() : null;
        boolean pathOverridden = !Objects.equals(System.getenv("PATH"), builder.environment().get("PATH"));
        boolean grouped = isolateGroup && wrapForProcessGroup(builder, workDir, pathOverridden);
        Process p = builder.start();
        track(p, grouped);
        return p;
    }

    private static void track(Process process, boolean grouped) {
        var handle = process.toHandle();
        long pid = handle.pid();
        LIVE.put(pid, new TrackedProcess(handle, grouped));
        process.onExit().thenRun(() -> LIVE.remove(pid));
    }

    private static boolean isProcessGroup(long pid) {
        var tracked = LIVE.get(pid);
        return tracked != null && tracked.processGroup();
    }

    private record ShutdownTarget(ProcessHandle root, boolean processGroup, List<ProcessHandle> descendants) {
        boolean anyAlive() {
            if (root.isAlive())
                return true;
            for (var d : descendants)
                if (d.isAlive())
                    return true;
            return processGroup && signalProcessGroup(root.pid(), "0");
        }
    }

    /** Ends every process this JVM started that is still running. Called once, from the shutdown hook. */
    static void killLiveChildren() {
        var targets = new ArrayList<ShutdownTarget>();
        for (var tracked : LIVE.values()) {
            var root = tracked.handle();
            if (!root.isAlive() && !tracked.processGroup())
                continue;
            var descendants = new ArrayList<ProcessHandle>();
            try {
                root.descendants().forEach(descendants::add);
            } catch (RuntimeException ignored) {}
            descendants.sort(Comparator.comparingLong(ProcessHandle::pid).reversed());
            targets.add(new ShutdownTarget(root, tracked.processGroup(), descendants));
        }
        if (targets.isEmpty())
            return;

        for (var t : targets) {
            for (var d : t.descendants())
                destroy(d);
            destroy(t.root());
            if (t.processGroup())
                signalProcessGroup(t.root().pid(), "TERM");
        }

        if (!waitGrace(() -> targets.stream().noneMatch(ShutdownTarget::anyAlive))) {
            for (var t : targets) {
                for (var d : t.descendants())
                    destroyForcibly(d);
                destroyForcibly(t.root());
                if (t.processGroup())
                    signalProcessGroup(t.root().pid(), "KILL");
            }
        }
    }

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

    private record Started(Process process, boolean grouped) {
    }

    public Result run() throws IOException {
        validate();
        var started = startProcess(!inheritIO);
        Process process = started.process();
        boolean grouped = started.grouped();
        setOnStart(process);
        var fallbackWatch = grouped ? null : new UngroupedWatch(process);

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
                // First, before the readers are joined: a child the command walked away from shares the process group
                // and still holds the output pipes, so waiting for readers first would block for as long as the
                // abandoned child runs.
                if (grouped) {
                    reapProcessGroup(process.pid());
                    joinThread(stdoutThreadRef.get(), GOBBLER_JOIN);
                    joinThread(stderrThreadRef.get(), GOBBLER_JOIN);
                    joinThread(discardThreadRef.get(), GOBBLER_JOIN);
                } else {
                    if (fallbackWatch != null)
                        fallbackWatch.reap();
                    if (process.isAlive())
                        killTree(process);
                    joinUngroupedReaders(process, stdoutThreadRef.get(), stderrThreadRef.get(), discardThreadRef.get());
                }
                closeQuietly(process.getOutputStream());
                if (process.isAlive()) {
                    killTree(process);
                    process.destroyForcibly();
                }
            }
            if (fallbackWatch != null)
                fallbackWatch.close();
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
        Process process = startProcess(false).process();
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

    // -- process tree & process-group killing --

    /** Sends a graceful {@code SIGTERM} to the process, its descendants, and (if isolated) its OS process group. */
    public static void signalTree(Process process) {
        if (process == null)
            return;
        var self = process.toHandle();
        try {
            self.descendants().forEach(ProcessRunner::destroy);
        } catch (RuntimeException ignored) {}
        destroy(self);
        if (isProcessGroup(self.pid()))
            signalProcessGroup(self.pid(), "TERM");
    }

    public static void killTree(Process process) {
        if (process == null)
            return;
        var self = process.toHandle();
        long pid = self.pid();
        boolean grouped = isProcessGroup(pid);
        var handles = new ArrayList<ProcessHandle>();
        try {
            self.descendants().forEach(handles::add);
        } catch (RuntimeException ignored) {}
        handles.sort(Comparator.comparingLong(ProcessHandle::pid).reversed());
        for (var h : handles)
            destroy(h);
        destroy(self);
        if (grouped)
            signalProcessGroup(pid, "TERM");
        if (!waitGrace(() -> !self.isAlive() && handles.stream().noneMatch(ProcessHandle::isAlive)
                                        && (!grouped || !signalProcessGroup(pid, "0")))) {
            for (var h : handles)
                destroyForcibly(h);
            destroyForcibly(self);
            if (grouped)
                signalProcessGroup(pid, "KILL");
        }
        // The handle can read dead before the JDK's reaper has collected the child, leaving process.isAlive()
        // briefly true; wait for the reap so a caller checking right after killTree sees the truth.
        waitGrace(() -> !process.isAlive());
    }

    public static void abortIfAlive(Process process) {
        if (process != null && process.isAlive())
            killTree(process);
    }

    private static void reapProcessGroup(long pgid) {
        if (!signalProcessGroup(pgid, "TERM"))
            return;
        if (!waitGrace(() -> !signalProcessGroup(pgid, "0")))
            signalProcessGroup(pgid, "KILL");
    }

    private static boolean signalProcessGroup(long pgid, String signal) {
        if (Platform.isWindows() || pgid <= 1)
            return false;
        boolean wasInterrupted = Thread.interrupted();
        Process p = null;
        try {
            String killCmd = KILL_BIN != null ? KILL_BIN.toString() : "kill";
            p = new ProcessBuilder(killCmd, "-" + signal, "-" + pgid).redirectInput(NULL_DEVICE)
                                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (InterruptedException e) {
            wasInterrupted = true;
            if (p != null)
                p.destroyForcibly();
            return false;
        } catch (IOException e) {
            return false;
        } finally {
            if (wasInterrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static boolean waitGrace(BooleanSupplier allDead) {
        if (allDead.getAsBoolean())
            return true;
        boolean wasInterrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + KILL_GRACE.toNanos();
            while (System.nanoTime() < deadline) {
                if (allDead.getAsBoolean())
                    return true;
                try {
                    Thread.sleep(POLL_INTERVAL.toMillis());
                } catch (InterruptedException e) {
                    wasInterrupted = true;
                    break;
                }
            }
            return allDead.getAsBoolean();
        } finally {
            if (wasInterrupted)
                Thread.currentThread().interrupt();
        }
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

    // -- internal helpers --

    private Started startProcess(boolean isolateGroup) throws IOException {
        var builder = new ProcessBuilder(command);
        if (workDir != null)
            builder.directory(workDir.toFile());
        boolean pathOverridden = false;
        if (!environment.isEmpty()) {
            pathOverridden = environment.containsKey("PATH");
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
        boolean grouped = isolateGroup && wrapForProcessGroup(builder, workDir, pathOverridden);
        Process p = builder.start();
        track(p, grouped);
        return new Started(p, grouped);
    }

    private static boolean wrapForProcessGroup(ProcessBuilder builder, Path workDir, boolean pathOverridden) {
        if (Platform.isWindows() || (SETSID_BIN == null && PERL_BIN == null))
            return false;
        List<String> cmd = builder.command();
        if (cmd == null || cmd.isEmpty() || !executableExists(cmd.get(0), workDir, pathOverridden))
            return false;
        builder.command(SETSID_BIN != null ? wrapWithSetsid(SETSID_BIN, cmd) : wrapWithPerl(PERL_BIN, cmd));
        return true;
    }

    static List<String> wrapWithSetsid(Path setsidBin, List<String> cmd) {
        var wrapped = new ArrayList<String>(cmd.size() + 2);
        wrapped.add(setsidBin.toString());
        wrapped.add("--");
        wrapped.addAll(cmd);
        return wrapped;
    }

    static List<String> wrapWithPerl(Path perlBin, List<String> cmd) {
        var wrapped = new ArrayList<String>(cmd.size() + 6);
        wrapped.add(perlBin.toString());
        wrapped.add("-MPOSIX=setsid");
        wrapped.add("-e");
        // Indirect-object exec prevents Perl from invoking /bin/sh -c on a 1-arg command with metacharacters.
        wrapped.add("POSIX::setsid(); exec { $ARGV[0] } @ARGV or exit 127");
        wrapped.add("--");
        wrapped.addAll(cmd);
        return wrapped;
    }

    private static void joinUngroupedReaders(Process process, Thread stdoutT, Thread stderrT, Thread discardT) {
        joinThread(stdoutT, UNGROUPED_READER_JOIN);
        joinThread(stderrT, UNGROUPED_READER_JOIN);
        joinThread(discardT, UNGROUPED_READER_JOIN);
        if (isAlive(stdoutT) || isAlive(stderrT) || isAlive(discardT)) {
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            var brief = Duration.ofMillis(500);
            joinThread(stdoutT, brief);
            joinThread(stderrT, brief);
            joinThread(discardT, brief);
        }
    }

    private static boolean isAlive(Thread t) {
        return t != null && t.isAlive();
    }

    // shortcut: Windows lacks POSIX process groups in Java 21 without FFM/JNA; upgrade to Win32 Job Objects when
    // bumping to JDK 22+.
    private static final class UngroupedWatch implements AutoCloseable {
        private static final Duration TIGHT_WINDOW = Duration.ofMillis(400);
        private final Process root;
        private final Map<Long, ProcessHandle> seen = new ConcurrentHashMap<>();
        private final Thread sampler;

        UngroupedWatch(Process root) {
            this.root = root;
            this.sampler = Thread.ofVirtual().name("pijota-descendants").start(this::sample);
        }

        private void sample() {
            var rootHandle = root.toHandle();
            long start = System.nanoTime();
            while (root.isAlive()) {
                record(rootHandle);
                for (var h : List.copyOf(seen.values()))
                    if (h.isAlive())
                        record(h);
                long delayMs = (System.nanoTime() - start < TIGHT_WINDOW.toNanos()) ? 10L : 50L;
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
            record(rootHandle);
        }

        private void record(ProcessHandle parent) {
            try {
                parent.descendants().forEach(h -> seen.putIfAbsent(h.pid(), h));
            } catch (RuntimeException ignored) {}
        }

        void reap() {
            if (seen.isEmpty())
                return;
            for (var h : seen.values())
                destroy(h);
            waitGrace(() -> seen.values().stream().noneMatch(ProcessHandle::isAlive));
            for (var h : seen.values())
                destroyForcibly(h);
        }

        @Override
        public void close() {
            sampler.interrupt();
        }
    }

    private static boolean executableExists(String program, Path workDir, boolean pathOverridden) {
        if (program == null || program.isBlank() || pathOverridden)
            return false;
        if (program.indexOf('/') >= 0 || program.indexOf(File.separatorChar) >= 0) {
            Path p = Path.of(program);
            if (!p.isAbsolute() && workDir != null)
                p = workDir.resolve(p);
            return Files.isRegularFile(p) && Files.isExecutable(p);
        }
        return Executables.find(program) != null;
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
