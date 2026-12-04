package edu.course.chat;

import static edu.course.chat.ChatHarness.equal;
import static edu.course.chat.ChatHarness.server;

import edu.course.chat.ChatHarness.Child;
import edu.course.chat.ChatHarness.Peer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ChatBenchmark {
    private static final int WARMUP = 50;
    private static final int MEASURED = 200;
    private static final int BETWEEN_SENDS_MILLIS = 5;
    private static final int WAIT_SECONDS = 15;

    private record Result(long[] rtts, int deliveries, long elapsedNanos) {
    }

    private record ReceiverResult(int deliveries, long lastArrivalNanos) {
    }

    private ChatBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        System.out.printf("Java %s | %s %s | %s%n", Runtime.version(), System.getProperty("os.name"),
                System.getProperty("os.version"), System.getProperty("os.arch"));
        System.out.printf("TCP 127.0.0.1, separate server JVM, %d warm-up + %d measured messages per client%n",
                WARMUP, MEASURED);
        System.out.printf("Same lobby; 32-byte ASCII body; one send in flight per client; %d ms pause after each echo.%n",
                BETWEEN_SENDS_MILLIS);
        System.out.println("RTT = client timestamp before write to receipt of its own MSG frame.");
        System.out.println("All receivers verify the sequence and payload of every sender.");
        System.out.println("P95 = nearest rank; rate includes pacing and ends at the last delivery.");
        System.out.println("clients  sent  own_echoes  deliveries  median_ms  p95_ms   max_ms    elapsed_s  msgs_per_s");
        for (int clients : new int[] {1, 8}) {
            Result result = measure(clients);
            long[] sorted = result.rtts();
            Arrays.sort(sorted);
            double median = (sorted[(sorted.length - 1) / 2] + sorted[sorted.length / 2]) / 2_000_000.0;
            double p95 = sorted[(int) Math.ceil(0.95 * sorted.length) - 1] / 1_000_000.0;
            double max = sorted[sorted.length - 1] / 1_000_000.0;
            double elapsed = result.elapsedNanos() / 1_000_000_000.0;
            System.out.printf(Locale.ROOT,
                    "%7d %5d %11d %11d %10.3f %8.3f %8.3f %12.4f %11.1f%n",
                    clients, clients * MEASURED, sorted.length, result.deliveries(), median, p95, max,
                    elapsed, sorted.length / elapsed);
        }
    }

    private static Result measure(int clients) throws Exception {
        try (Child process = server()) {
            List<Peer> peers = new ArrayList<>();
            try {
                for (int index = 0; index < clients; index++) {
                    Peer peer = Peer.admitted(process.port());
                    peers.add(peer);
                    peer.login("Bench" + index);
                }
                runPhase(peers, WARMUP);
                return runPhase(peers, MEASURED);
            } finally {
                for (Peer peer : peers) {
                    peer.close();
                }
            }
        }
    }

    private static Result runPhase(List<Peer> peers, int rounds) throws Exception {
        int clients = peers.size();
        String[] payloads = new String[rounds];
        for (int round = 0; round < rounds; round++) {
            payloads[round] = String.format(Locale.ROOT, "benchmark-%04d-abcdefghijklmnopq", round);
        }
        CountDownLatch ready = new CountDownLatch(clients * 2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(clients * 2);
        List<Future<long[]>> senders = new ArrayList<>();
        List<Future<ReceiverResult>> receivers = new ArrayList<>();
        try {
            for (int index = 0; index < clients; index++) {
                int participant = index;
                Peer peer = peers.get(index);
                ArrayBlockingQueue<Long> ownEchoes = new ArrayBlockingQueue<>(1);
                receivers.add(workers.submit(() -> {
                    ready.countDown();
                    start.await();
                    return receiveAll(peer, participant, clients, payloads, ownEchoes);
                }));
                senders.add(workers.submit(() -> {
                    ready.countDown();
                    start.await();
                    return sendAll(peer, payloads, ownEchoes);
                }));
            }
            equal(true, ready.await(WAIT_SECONDS, TimeUnit.SECONDS));
            long startNanos = System.nanoTime();
            start.countDown();
            long[] rtts = new long[clients * rounds];
            for (int index = 0; index < clients; index++) {
                long[] samples = senders.get(index).get(WAIT_SECONDS, TimeUnit.SECONDS);
                System.arraycopy(samples, 0, rtts, index * rounds, rounds);
            }
            int deliveries = 0;
            long lastArrivalNanos = startNanos;
            for (Future<ReceiverResult> receiver : receivers) {
                ReceiverResult result = receiver.get(WAIT_SECONDS, TimeUnit.SECONDS);
                deliveries += result.deliveries();
                lastArrivalNanos = Math.max(lastArrivalNanos, result.lastArrivalNanos());
            }
            equal(clients * clients * rounds, deliveries);
            return new Result(rtts, deliveries, lastArrivalNanos - startNanos);
        } catch (ExecutionException | TimeoutException error) {
            for (Future<ReceiverResult> receiver : receivers) {
                if (receiver.state() == Future.State.FAILED) {
                    error.addSuppressed(receiver.exceptionNow());
                }
            }
            throw error;
        } finally {
            workers.shutdownNow();
        }
    }

    private static long[] sendAll(Peer peer, String[] payloads, ArrayBlockingQueue<Long> ownEchoes)
            throws Exception {
        long[] samples = new long[payloads.length];
        for (int round = 0; round < payloads.length; round++) {
            String request = "SAY\t" + payloads[round];
            long sent = System.nanoTime();
            peer.send(request);
            Long echoed = ownEchoes.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            if (echoed == null) {
                throw new AssertionError("Own echo missing in round " + round);
            }
            samples[round] = echoed - sent;
            if (round + 1 < payloads.length) {
                Thread.sleep(BETWEEN_SENDS_MILLIS);
            }
        }
        return samples;
    }

    private static ReceiverResult receiveAll(Peer peer, int participant, int clients, String[] payloads,
                                             ArrayBlockingQueue<Long> ownEchoes) throws Exception {
        int[] nextRound = new int[clients];
        int expected = clients * payloads.length;
        long arrival = 0;
        for (int received = 0; received < expected; received++) {
            String frame = peer.read();
            arrival = System.nanoTime();
            if (frame == null || !frame.startsWith("MSG\tlobby\tBench")) {
                throw new AssertionError("Unexpected broadcast: " + frame);
            }
            String[] fields = frame.split("\t", 4);
            int source = Integer.parseInt(fields[2].substring("Bench".length()));
            if (source < 0 || source >= clients || nextRound[source] >= payloads.length) {
                throw new AssertionError("Unknown or repeated sender: " + frame);
            }
            equal(payloads[nextRound[source]++], fields[3]);
            if (source == participant && !ownEchoes.offer(arrival)) {
                throw new AssertionError("Multiple outstanding own echoes");
            }
        }
        return new ReceiverResult(expected, arrival);
    }
}
