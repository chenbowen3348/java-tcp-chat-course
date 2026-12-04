package edu.course.chat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

final class ChatHarness {
    static final String HOST = "127.0.0.1";
    static final int TIMEOUT_MILLIS = 5_000;

    private ChatHarness() {
    }

    static Child start(String entryPoint, String... arguments) throws IOException {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String[] command = new String[5 + arguments.length];
        command[0] = Path.of(System.getProperty("java.home"), "bin", executable).toString();
        command[1] = "-Dfile.encoding=UTF-8";
        command[2] = "-cp";
        command[3] = System.getProperty("java.class.path");
        command[4] = "edu.course.chat." + entryPoint;
        System.arraycopy(arguments, 0, command, 5, arguments.length);
        return new Child(new ProcessBuilder(Arrays.asList(command)).redirectErrorStream(true).start());
    }

    static Child server() throws Exception {
        Child child = start("ServerMain", HOST, "0");
        try {
            String ready = child.awaitLine(line -> line.startsWith("LISTENING\t" + HOST + "\t"));
            child.port = Integer.parseInt(ready.substring(ready.lastIndexOf('\t') + 1));
            return child;
        } catch (Exception | AssertionError error) {
            child.close();
            throw error;
        }
    }

    static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("Expected <" + expected + "> but received <" + actual + ">");
        }
    }

    static final class Child implements AutoCloseable {
        private static final String END_OF_OUTPUT = new String("END_OF_OUTPUT");
        private final Process process;
        private final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<>();
        private int port;

        private Child(Process process) {
            this.process = process;
            Thread.startVirtualThread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        output.add(line);
                    }
                } catch (IOException error) {
                    output.add("Cannot read child output: " + error);
                } finally {
                    output.add(END_OF_OUTPUT);
                }
            });
        }

        int port() {
            return port;
        }

        void enter(String line) throws IOException {
            OutputStream stdin = process.getOutputStream();
            stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }

        String awaitLine(Predicate<String> condition) throws InterruptedException {
            long until = System.nanoTime() + Duration.ofMillis(TIMEOUT_MILLIS).toNanos();
            StringBuilder seen = new StringBuilder();
            while (System.nanoTime() < until) {
                String line = output.poll(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (line == null || line == END_OF_OUTPUT) {
                    break;
                }
                if (condition.test(line)) {
                    return line;
                }
                seen.append(line).append('\n');
            }
            throw new AssertionError("Expected process output. Observed:\n" + seen);
        }

        void expectCleanExit() throws InterruptedException {
            equal(true, process.waitFor(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
            equal(0, process.exitValue());
        }

        @Override
        public void close() {
            process.destroy();
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException error) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    static final class Peer implements AutoCloseable {
        private final Socket socket;
        private final BufferedReader input;
        private final OutputStream output;

        Peer(int port) throws IOException {
            socket = new Socket();
            try {
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(HOST, port), TIMEOUT_MILLIS);
                socket.setSoTimeout(TIMEOUT_MILLIS);
                input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                output = socket.getOutputStream();
            } catch (IOException error) {
                socket.close();
                throw error;
            }
        }

        static Peer admitted(int port) throws IOException {
            Peer peer = new Peer(port);
            try {
                peer.expect("READY");
                return peer;
            } catch (IOException | AssertionError error) {
                peer.close();
                throw error;
            }
        }

        void send(String command) throws IOException {
            write((command + "\n").getBytes(StandardCharsets.UTF_8));
        }

        void write(byte[] bytes) throws IOException {
            output.write(bytes);
            output.flush();
        }

        String read() throws IOException {
            return input.readLine();
        }

        void expect(String expected) throws IOException {
            equal(expected, read());
        }

        void exchange(String request, String expected) throws IOException {
            send(request);
            expect(expected);
        }

        void login(String name) throws IOException {
            exchange("LOGIN\t" + name, "OK\tLOGIN\t" + name);
        }

        void join(String room) throws IOException {
            exchange("JOIN\t" + room, "OK\tJOIN\t" + room);
        }

        void quit() throws IOException {
            exchange("QUIT", "BYE");
            expect(null);
        }

        void expectQuiet() throws IOException {
            socket.setSoTimeout(350);
            try {
                throw new AssertionError("Unexpected frame or disconnect: " + read());
            } catch (SocketTimeoutException expected) {
                // The socket remained open with no inbound frame.
            } finally {
                socket.setSoTimeout(TIMEOUT_MILLIS);
            }
        }

        void reset() throws IOException {
            socket.setSoLinger(true, 0);
            close();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
