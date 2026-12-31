package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the container runtime's CLI ({@code docker} or {@code podman}, which take the same arguments here). A seam so {@link ScratchStorage}
 * can be tested without a runtime.
 */
@FunctionalInterface
public interface RuntimeCommands {

    /** What a finished command printed and how it exited. Output is never logged: it can hold file names from a session. */
    record Result(int exitCode, String stdout) {
    }

    /**
     * @param args the arguments after the runtime binary
     * @param stdin bytes to feed the command, or null for none; closed when it has been copied
     */
    Result run(List<String> args, InputStream stdin) throws IOException, InterruptedException;

    /** How long one command may run when the caller does not say. Long enough for a large cohort file to be piped in. */
    Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    /** The real thing, with {@link #DEFAULT_TIMEOUT}. */
    static RuntimeCommands cli(String binary) {
        return cli(binary, DEFAULT_TIMEOUT);
    }

    /**
     * The real thing: {@code <binary> <args>} through {@link ProcessBuilder}. A command still running after {@code timeout} is killed and
     * the call fails with an {@link IOException}, so a stalled runtime socket cannot hold the caller's thread. A stdin that is stalled in
     * {@code read()} is released by closing it, so that works only for a stream whose {@code close()} unblocks a reader.
     */
    static RuntimeCommands cli(String binary, Duration timeout) {
        return cli(binary, timeout, Integer.MAX_VALUE);
    }

    /**
     * As {@link #cli(String, Duration)}, for a command whose output is not trusted to be short: one that prints more than
     * {@code maxStdoutBytes} is killed and the call fails with an {@link IOException}.
     */
    static RuntimeCommands cli(String binary, Duration timeout, int maxStdoutBytes) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("The command timeout must be positive.");
        }
        if (maxStdoutBytes < 1) {
            throw new IllegalArgumentException("The output cap must be positive.");
        }
        return (args, stdin) -> {
            List<String> command = new ArrayList<>();
            command.add(binary);
            command.addAll(args);
            try {
                Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                var timedOut = new AtomicBoolean();
                // Kills the command, and closes stdin so a source that is stalled in read() is released too. Interrupted once the
                // command is done.
                Thread watchdog = Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(timeout);
                    } catch (InterruptedException done) {
                        return;
                    }
                    timedOut.set(true);
                    process.destroyForcibly();
                    closeQuietly(stdin);
                });
                try {
                    // Drained while stdin is fed, or a command that prints before it has read everything fills the pipe and stalls.
                    var stdoutBytes = new FutureTask<>(() -> readCapped(process, maxStdoutBytes));
                    Thread.ofVirtual().start(stdoutBytes);
                    feed(stdin, process.getOutputStream());
                    String stdout = new String(await(stdoutBytes), StandardCharsets.UTF_8);
                    int exitCode = process.waitFor();
                    if (timedOut.get() && exitCode != 0) {
                        throw new IOException("The container runtime command timed out.");
                    }
                    return new Result(exitCode, stdout);
                } catch (IOException e) {
                    if (timedOut.get()) {
                        throw new IOException("The container runtime command timed out.", e);
                    }
                    throw e;
                } finally {
                    watchdog.interrupt();
                    process.destroyForcibly();
                }
            } finally {
                closeQuietly(stdin);
            }
        };
    }

    /** Kills the command at the cap: it may be blocked writing the rest, while this call is still feeding its stdin. */
    private static byte[] readCapped(Process process, int max) throws IOException {
        InputStream stdout = process.getInputStream();
        byte[] bytes = stdout.readNBytes(max);
        if (bytes.length == max && stdout.read() != -1) {
            process.destroyForcibly();
            throw new IOException("The container runtime command printed too much.");
        }
        return bytes;
    }

    private static byte[] await(FutureTask<byte[]> task) throws IOException, InterruptedException {
        try {
            return task.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Closing is only to release a blocked reader.
            }
        }
    }

    /** Copies stdin into the command. A failure reading stdin propagates: the command would otherwise see a short file as a whole one. */
    private static void feed(InputStream stdin, OutputStream out) throws IOException {
        boolean open = true;
        byte[] buffer = new byte[8192];
        try {
            int read;
            while (stdin != null && open && (read = stdin.read(buffer)) != -1) {
                try {
                    out.write(buffer, 0, read);
                } catch (IOException brokenPipe) {
                    // The command exited before reading everything; its exit code says why.
                    open = false;
                }
            }
        } finally {
            try {
                out.close();
            } catch (IOException brokenPipe) {
                // Same as above.
            }
        }
    }
}
