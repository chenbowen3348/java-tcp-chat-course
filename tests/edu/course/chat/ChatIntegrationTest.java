package edu.course.chat;

import static edu.course.chat.ChatHarness.HOST;
import static edu.course.chat.ChatHarness.equal;
import static edu.course.chat.ChatHarness.server;
import static edu.course.chat.ChatHarness.start;

import edu.course.chat.ChatHarness.Child;
import edu.course.chat.ChatHarness.Peer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class ChatIntegrationTest {
    private record Case(String id, String title, PortTest test) {
    }

    @FunctionalInterface
    private interface PortTest {
        void run(int port) throws Exception;
    }

    private ChatIntegrationTest() {
    }

    public static void main(String[] args) throws Exception {
        List<Case> cases = List.of(
                new Case("A01", "startup, authentication and default lobby", ChatIntegrationTest::login),
                new Case("A02", "concurrent duplicate login and name reuse", ChatIntegrationTest::duplicate),
                new Case("A03", "Chinese message and room isolation", ChatIntegrationTest::isolation),
                new Case("A04", "sorted room list and collection of empty rooms", ChatIntegrationTest::rooms),
                new Case("A05", "business errors and exact message boundary", ChatIntegrationTest::requestErrors),
                new Case("A06", "split UTF-8, coalesced commands, CRLF and exact frame limit",
                        ChatIntegrationTest::framing),
                new Case("A07", "oversized frame and malformed UTF-8 close the session",
                        ChatIntegrationTest::malformed),
                new Case("A08", "64 admitted connections and capacity recovers", ChatIntegrationTest::capacity),
                new Case("A09", "interactive ClientMain workflow", ChatIntegrationTest::clientCli),
                new Case("R01", "eight simultaneous room senders reach every member",
                        ChatIntegrationTest::concurrentBroadcast),
                new Case("R02", "reset removes membership and permits reconnect", ChatIntegrationTest::reset));
        System.out.printf("Java %s | %s %s | %s%n", Runtime.version(), System.getProperty("os.name"),
                System.getProperty("os.version"), System.getProperty("os.arch"));
        System.out.println("Real TCP on " + HOST + ", ServerMain child JVM, ephemeral ports");
        for (Case testCase : cases) {
            try (Child process = server()) {
                testCase.test().run(process.port());
                System.out.printf("PASS %s %s%n", testCase.id(), testCase.title());
            } catch (Exception | AssertionError error) {
                System.err.printf("FAIL %s %s%n", testCase.id(), testCase.title());
                throw error;
            }
        }
        System.out.printf("PASS %d/%d integration scenarios%n", cases.size(), cases.size());
    }

    private static void login(int port) throws IOException {
        try (Peer peer = Peer.admitted(port)) {
            peer.exchange("LIST", "ERR\tLOGIN_REQUIRED");
            peer.exchange("JOIN\troom", "ERR\tLOGIN_REQUIRED");
            peer.exchange("SAY\tpre-login", "ERR\tLOGIN_REQUIRED");
            peer.login("Alice");
            peer.exchange("LOGIN\tOther", "ERR\tALREADY_LOGGED_IN");
            peer.exchange("SAY\tfirst", "MSG\tlobby\tAlice\tfirst");
            peer.quit();
        }
    }

    private static void duplicate(int port) throws Exception {
        try (Peer first = Peer.admitted(port); Peer second = Peer.admitted(port)) {
            List<String> responses = together(List.of(
                    () -> sendAndRead(first, "LOGIN\tSame"),
                    () -> sendAndRead(second, "LOGIN\tSame")));
            equal(List.of("ERR\tNAME_TAKEN", "OK\tLOGIN\tSame"), responses.stream().sorted().toList());
            boolean firstWon = responses.getFirst().startsWith("OK");
            Peer winner = firstWon ? first : second;
            Peer other = firstWon ? second : first;
            winner.quit();
            awaitResponse(other, "LOGIN\tSame", "OK\tLOGIN\tSame", "ERR\tNAME_TAKEN");
            other.quit();
        }
    }

    private static void isolation(int port) throws IOException {
        try (Peer alice = Peer.admitted(port); Peer bob = Peer.admitted(port); Peer carol = Peer.admitted(port)) {
            alice.login("Alice");
            bob.login("Bob");
            carol.login("Carol");
            alice.join("study");
            bob.join("study");
            String body = "同学们好，网络编程实验开始！";
            System.out.println("DEMO Alice joined study, Bob joined study, Carol remained in lobby");
            alice.send("SAY\t" + body);
            System.out.println("DEMO Alice -> " + printable("SAY\t" + body));
            String frame = "MSG\tstudy\tAlice\t" + body;
            String aliceFrame = alice.read();
            String bobFrame = bob.read();
            equal(frame, aliceFrame);
            equal(frame, bobFrame);
            System.out.println("DEMO Alice <- " + printable(aliceFrame));
            System.out.println("DEMO Bob   <- " + printable(bobFrame));
            carol.expectQuiet();
            System.out.println("DEMO Carol <- no frame during 350 ms observation");
            carol.exchange("SAY\tlobby-only", "MSG\tlobby\tCarol\tlobby-only");
            alice.expectQuiet();
            bob.expectQuiet();
        }
    }

    private static void rooms(int port) throws IOException {
        try (Peer first = Peer.admitted(port); Peer second = Peer.admitted(port)) {
            first.login("First");
            second.login("Second");
            first.join("zeta");
            second.join("alpha");
            second.exchange("LIST", "ROOMS\talpha,lobby,zeta");
            first.join("alpha");
            second.exchange("LIST", "ROOMS\talpha,lobby");
            first.join("lobby");
            second.exchange("LIST", "ROOMS\talpha,lobby");
            second.join("lobby");
            first.exchange("LIST", "ROOMS\tlobby");
        }
    }

    private static void requestErrors(int port) throws IOException {
        try (Peer peer = Peer.admitted(port)) {
            peer.exchange("LOGIN\twith space", "ERR\tINVALID_NAME");
            peer.exchange("LOGIN\t" + "x".repeat(25), "ERR\tINVALID_NAME");
            peer.login("x".repeat(24));
            peer.exchange("JOIN\t?bad", "ERR\tINVALID_ROOM");
            peer.exchange("SAY", "ERR\tBAD_COMMAND");
            peer.exchange("LIST\textra", "ERR\tBAD_COMMAND");
            peer.exchange("BOGUS\tdata", "ERR\tBAD_COMMAND");
            peer.exchange("SAY\tignored\tfield", "ERR\tINVALID_MESSAGE");
            peer.exchange("SAY\tcontrol\u0007", "ERR\tINVALID_MESSAGE");
            peer.exchange("SAY\t \u3000", "ERR\tINVALID_MESSAGE");
            String boundary = "🌿".repeat(500);
            peer.exchange("SAY\t" + boundary, "MSG\tlobby\t" + "x".repeat(24) + "\t" + boundary);
            peer.exchange("SAY\t" + boundary + "🌿", "ERR\tINVALID_MESSAGE");
            peer.exchange("LIST", "ROOMS\tlobby");
        }
    }

    private static void framing(int port) throws IOException {
        try (Peer peer = Peer.admitted(port)) {
            String body = "跨写入的中文";
            byte[] frame = ("SAY\t" + body + "\r\nLIST\n").getBytes(StandardCharsets.UTF_8);
            peer.write("LOGIN\tFraming\r\nJOIN\twire\n".getBytes(StandardCharsets.UTF_8));
            peer.expect("OK\tLOGIN\tFraming");
            peer.expect("OK\tJOIN\twire");
            peer.write(java.util.Arrays.copyOfRange(frame, 0, 5));
            peer.write(java.util.Arrays.copyOfRange(frame, 5, 6));
            peer.write(java.util.Arrays.copyOfRange(frame, 6, frame.length));
            peer.expect("MSG\twire\tFraming\t" + body);
            peer.expect("ROOMS\tlobby,wire");
            peer.write(("X".repeat(4096) + "\r\n").getBytes(StandardCharsets.UTF_8));
            peer.expect("ERR\tBAD_COMMAND");
            peer.exchange("LIST", "ROOMS\tlobby,wire");
        }
    }

    private static void malformed(int port) throws IOException {
        try (Peer peer = Peer.admitted(port)) {
            peer.write(("X".repeat(4097) + "\n").getBytes(StandardCharsets.UTF_8));
            peer.expect("ERR\tLINE_TOO_LONG");
            peer.expect(null);
        }
        try (Peer peer = Peer.admitted(port)) {
            peer.write(new byte[] {'L', 'O', 'G', 'I', 'N', '\t', (byte) 0xc3, 0x28, '\n'});
            peer.expect("ERR\tINVALID_UTF8");
            peer.expect(null);
        }
    }

    private static void capacity(int port) throws Exception {
        List<Peer> existing = new ArrayList<>();
        try {
            for (int i = 0; i < 64; i++) {
                existing.add(Peer.admitted(port));
            }
            try (Peer extra = new Peer(port)) {
                extra.expect("ERR\tSERVER_FULL");
                extra.expect(null);
            }
            existing.removeLast().close();
            for (int attempt = 0; attempt < 50; attempt++) {
                try (Peer replacement = new Peer(port)) {
                    String firstFrame = replacement.read();
                    if ("READY".equals(firstFrame)) {
                        replacement.login("Replacement");
                        replacement.quit();
                        return;
                    }
                    equal("ERR\tSERVER_FULL", firstFrame);
                    replacement.expect(null);
                }
                Thread.sleep(Duration.ofMillis(20));
            }
            throw new AssertionError("Capacity did not recover after one connection disconnected");
        } finally {
            for (Peer peer : existing) {
                peer.close();
            }
        }
    }

    private static void clientCli(int port) throws Exception {
        try (Peer observer = Peer.admitted(port); Child cli = start("ClientMain", HOST, Integer.toString(port))) {
            observer.login("Observer");
            observer.join("cli");
            cli.awaitLine(line -> line.startsWith("Connected."));
            cli.enter("/login VerifierCli");
            cli.enter("/rooms");
            cli.awaitLine(line -> line.toLowerCase(java.util.Locale.ROOT).contains("cli,lobby")
                    || line.toLowerCase(java.util.Locale.ROOT).contains("cli, lobby"));
            cli.enter("/join cli");
            cli.enter("cli-smoke-message");
            observer.expect("MSG\tcli\tVerifierCli\tcli-smoke-message");
            cli.awaitLine(line -> line.contains("VerifierCli") && line.contains("cli-smoke-message"));
            cli.enter("/quit");
            cli.awaitLine(line -> line.equals("Goodbye."));
            cli.expectCleanExit();
        }
    }

    private static void concurrentBroadcast(int port) throws Exception {
        List<Peer> peers = new ArrayList<>();
        try {
            List<Callable<String>> writers = new ArrayList<>();
            Set<String> expected = new HashSet<>();
            for (int i = 0; i < 8; i++) {
                Peer peer = Peer.admitted(port);
                peers.add(peer);
                String name = "Writer" + i;
                peer.login(name);
                peer.join("shared");
                writers.add(() -> {
                    peer.send("SAY\tpayload-" + name);
                    return name;
                });
                expected.add("MSG\tshared\t" + name + "\tpayload-" + name);
            }
            together(writers);
            for (Peer peer : peers) {
                Set<String> received = new HashSet<>();
                for (int count = 0; count < expected.size(); count++) {
                    String frame = peer.read();
                    if (!received.add(frame)) {
                        throw new AssertionError("Duplicate broadcast: " + frame);
                    }
                }
                equal(expected, received);
                peer.exchange("LIST", "ROOMS\tlobby,shared");
            }
        } finally {
            for (Peer peer : peers) {
                peer.close();
            }
        }
    }

    private static void reset(int port) throws Exception {
        try (Peer original = Peer.admitted(port); Peer observer = Peer.admitted(port)) {
            original.login("Reused");
            original.join("temporary");
            observer.login("Observer");
            observer.exchange("LIST", "ROOMS\tlobby,temporary");
            original.reset();
            awaitResponse(observer, "LIST", "ROOMS\tlobby", "ROOMS\tlobby,temporary");
            try (Peer replacement = Peer.admitted(port)) {
                replacement.login("Reused");
                replacement.exchange("SAY\treconnected", "MSG\tlobby\tReused\treconnected");
                observer.expect("MSG\tlobby\tReused\treconnected");
            }
        }
    }

    private static String sendAndRead(Peer peer, String line) throws IOException {
        peer.send(line);
        return peer.read();
    }

    private static void awaitResponse(Peer peer, String command, String desired, String untilCleanup)
            throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            String response = sendAndRead(peer, command);
            if (desired.equals(response)) {
                return;
            }
            equal(untilCleanup, response);
            Thread.sleep(Duration.ofMillis(20));
        }
        throw new AssertionError("Cleanup was not observable for " + command);
    }

    private static <T> List<T> together(List<Callable<T>> jobs) throws Exception {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        List<T> outcomes = new ArrayList<>();
        CountDownLatch ready = new CountDownLatch(jobs.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            var futures = jobs.stream().map(job -> executor.submit(() -> {
                ready.countDown();
                start.await();
                return job.call();
            })).toList();
            equal(true, ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) {
                outcomes.add(future.get(5, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            executor.shutdownNow();
        }
    }

    private static String printable(String frame) {
        return frame.replace("\t", " | ");
    }
}
