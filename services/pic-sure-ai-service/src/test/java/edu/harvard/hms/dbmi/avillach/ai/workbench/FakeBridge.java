package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/** A scriptable sandbox for tests: records what the runner sends and lets the test (or a handler) answer in bridge lines. */
class FakeBridge implements SandboxLauncher {

    private static final String EOF = new String("<eof>");

    final List<List<String>> started = new CopyOnWriteArrayList<>();
    final List<FakeChannel> channels = new CopyOnWriteArrayList<>();
    final FakeContainerRuntime runtime;
    /** Lines the bridge sends as soon as it starts. Default: a normal {@code ready}. */
    volatile List<String> onStart = List.of("{\"type\":\"ready\",\"kernels\":[]}");
    /** Called with each line the runner sends, on the sending thread; answer with {@link FakeChannel#emit}. */
    volatile Consumer<String> onReceive = line -> {
    };
    volatile Consumer<FakeChannel> onChannel = channel -> {
    };
    volatile IOException startFailure;
    /** Runs first in {@link #start}, before the container exists: where a test lands a close that races the start. */
    volatile Runnable beforeStart = () -> {
    };

    FakeBridge(FakeContainerRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public BridgeChannel start(List<String> runtimeArgs, int maxLineBytes) throws IOException {
        beforeStart.run();
        if (startFailure != null) {
            throw startFailure;
        }
        started.add(List.copyOf(runtimeArgs));
        FakeChannel channel = new FakeChannel(runtimeArgs.get(runtimeArgs.indexOf("--name") + 1));
        channels.add(channel);
        runtime.containers.add(channel.name);
        onChannel.accept(channel);
        onStart.forEach(channel::emit);
        return channel;
    }

    FakeChannel last() {
        return channels.getLast();
    }

    final class FakeChannel implements BridgeChannel {

        final String name;
        final BlockingQueue<Object> toRunner = new LinkedBlockingQueue<>();
        final List<String> sent = new CopyOnWriteArrayList<>();
        volatile boolean alive = true;
        volatile boolean inputClosed;

        FakeChannel(String name) {
            this.name = name;
        }

        /** The bridge says one line. */
        void emit(String line) {
            toRunner.add(line);
        }

        /** The bridge's stdout ends. */
        void eof() {
            toRunner.add(EOF);
        }

        /** The next read fails, as a line over the cap does. */
        void failNextRead(IOException e) {
            toRunner.add(e);
        }

        @Override
        public void send(String line) throws IOException {
            if (!alive) {
                throw new IOException("closed");
            }
            sent.add(line);
            onReceive.accept(line);
        }

        @Override
        public String readLine() throws IOException {
            try {
                Object next = toRunner.take();
                if (next == EOF) {
                    return null;
                }
                if (next instanceof IOException e) {
                    throw e;
                }
                return (String) next;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }

        @Override
        public void closeInput() {
            inputClosed = true;
        }

        @Override
        public void destroy() {
            alive = false;
            eof();
        }

        @Override
        public boolean isAlive() {
            return alive;
        }
    }
}
