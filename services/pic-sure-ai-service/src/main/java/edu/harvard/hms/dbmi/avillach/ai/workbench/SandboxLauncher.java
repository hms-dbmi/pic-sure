package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Starts the sandbox container and hands back its stdin and stdout. A seam beside {@link RuntimeCommands}, which is for one-shot commands:
 * the sandbox is one command that stays up for the whole session.
 */
@FunctionalInterface
public interface SandboxLauncher {

    /**
     * @param runtimeArgs the arguments after the runtime binary ({@link SandboxSpec#runArgs})
     * @param maxLineBytes the longest line {@link BridgeChannel#readLine} returns
     */
    BridgeChannel start(List<String> runtimeArgs, int maxLineBytes) throws IOException;

    /** The real thing: {@code <binary> <args>} through {@link ProcessBuilder}, with stderr discarded (it can hold session data). */
    static SandboxLauncher cli(String binary) {
        return (args, maxLineBytes) -> {
            List<String> command = new ArrayList<>();
            command.add(binary);
            command.addAll(args);
            Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            return new ProcessChannel(process, maxLineBytes);
        };
    }

    final class ProcessChannel implements BridgeChannel {

        private final Process process;
        private final int maxLineBytes;
        private final InputStream in;
        private final OutputStream out;

        ProcessChannel(Process process, int maxLineBytes) {
            this.process = process;
            this.maxLineBytes = maxLineBytes;
            this.in = new BufferedInputStream(process.getInputStream());
            this.out = process.getOutputStream();
        }

        @Override
        public synchronized void send(String line) throws IOException {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    return line.toString(StandardCharsets.UTF_8);
                }
                if (line.size() >= maxLineBytes) {
                    throw new LineTooLongException();
                }
                line.write(b);
            }
            return null;
        }

        @Override
        public void closeInput() {
            try {
                out.close();
            } catch (IOException ignored) {
                // The process is gone or going; nothing more to release.
            }
        }

        @Override
        public void destroy() {
            process.destroyForcibly();
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }
    }
}
