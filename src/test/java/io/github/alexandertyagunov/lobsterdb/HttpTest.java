package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.EMPTY_RESULT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.JSON_HEAD;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Action;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Answers that are broken, slow or without an end, and calls that somebody stops. */
final class HttpTest {
    private static final Class<LobsterException.Connection> CONNECTION = LobsterException.Connection.class;
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;

    private HttpTest() {}

    private record Broken(String answer, Class<? extends LobsterException> kind) {}

    private static Broken wrong(String from, String to) {
        String good = json(EMPTY_RESULT);
        isTrue("the answer has " + from, good.contains(from));
        return new Broken(good.replace(from, to), PROTOCOL);
    }

    @Test
    static void sdk12_BrokenAnswers() throws Exception {
        // Each of these is good but for one thing, so only the check for that thing can refuse it.
        String good = EMPTY_RESULT;
        String deep = "{\"x\":" + "[".repeat(5000) + "]".repeat(5000) + "," + good.substring(1);
        String exact = "Content-Length: " + good.length() + "\r\n";
        Map<String, Broken> table = new LinkedHashMap<>();
        table.put("cut body", new Broken(JSON_HEAD + "Content-Length: 500\r\n\r\n" + good, CONNECTION));
        table.put("cut chunks", new Broken(JSON_HEAD + "Transfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(good.length()) + "\r\n" + good + "\r\n", CONNECTION));
        table.put("wrong end of a chunk", new Broken(JSON_HEAD + "Transfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(good.length()) + "\r\n" + good + "XX0\r\n\r\n", CONNECTION));
        table.put("no length", new Broken(JSON_HEAD + "\r\n" + good, PROTOCOL));
        table.put("no answer", new Broken("", CONNECTION));
        table.put("not HTTP", new Broken("hello " + VALUE + "\r\n\r\n", CONNECTION));
        table.put("HTTP/1.0", new Broken(json(good).replace("HTTP/1.1", "HTTP/1.0"), CONNECTION));
        table.put("cut head", new Broken("HTTP/1.1 200 OK\r\nContent-", CONNECTION));
        table.put("only LF", new Broken(json(good).replace("\r\n", "\n"), CONNECTION));
        table.put("only CR", new Broken(json(good).replace("reason\r\n", "reason\r"), CONNECTION));
        table.put("folded header", new Broken(JSON_HEAD + "X: a\r\n b\r\n" + exact + "\r\n" + good, CONNECTION));
        table.put("space before the colon",
                new Broken(JSON_HEAD + "X : a\r\n" + exact + "\r\n" + good, CONNECTION));
        table.put("two lengths", new Broken(JSON_HEAD + exact + "Content-Length: 1\r\n\r\n" + good, CONNECTION));
        table.put("the same length twice", new Broken(JSON_HEAD + exact + exact + "\r\n" + good, CONNECTION));
        table.put("length and chunks", new Broken(JSON_HEAD + exact + "Transfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(good.length()) + "\r\n" + good + "\r\n0\r\n\r\n", CONNECTION));
        table.put("other coding", new Broken(JSON_HEAD + "Transfer-Encoding: gzip, chunked\r\n\r\n", CONNECTION));
        table.put("negative length", new Broken(JSON_HEAD + "Content-Length: -1\r\n\r\n" + good, CONNECTION));
        table.put("sign", new Broken(JSON_HEAD + "Content-Length: +" + good.length() + "\r\n\r\n" + good, CONNECTION));
        table.put("too long", new Broken(JSON_HEAD + "Content-Length: 99999999999\r\n\r\n", PROTOCOL));
        table.put("large head", new Broken(JSON_HEAD + "X: " + "a".repeat(1 << 20) + "\r\n\r\n", CONNECTION));
        table.put("many early answers",
                new Broken("HTTP/1.1 103 Early Hints\r\n\r\n".repeat(20) + json(good), CONNECTION));
        table.put("other type", wrong("application/json", "text/html"));
        table.put("no type", wrong("Content-Type", "Other"));
        table.put("no version", wrong("Lobster-Api-Version", "Other"));
        table.put("other version", wrong("Version: 1", "Version: 2"));
        table.put("two versions", wrong("Content-Type", "Lobster-Api-Version: 1\r\nContent-Type"));
        table.put("compressed", wrong("Content-Type", "Content-Encoding: gzip\r\nContent-Type"));
        table.put("no content", new Broken("HTTP/1.1 204 No Content\r\n\r\n", PROTOCOL));
        table.put("new protocol", new Broken("HTTP/1.1 101 Switching Protocols\r\nUpgrade: x\r\n\r\n", PROTOCOL));
        for (String body : List.of(VALUE, good + "{}", deep, "{}", "null", "{\"x\":\"\u00ff\"," + good.substring(1),
                good.replace("\"rows\":0", "\"rows\":3"), good.replace(",\"truncated\":false", ""),
                "{\"columns\":[]," + good.substring(1))) {
            table.put(body.substring(0, Math.min(80, body.length())), new Broken(json(body), PROTOCOL));
        }
        for (Map.Entry<String, Broken> row : table.entrySet()) {
            FakeServer.Handler handler = (request, out) -> !write(out, row.getValue().answer);
            try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
                fails(row.getValue().kind, row.getKey(), () -> client.query(VALUE));
                fails(UNKNOWN, row.getKey(), () -> client.write(INSERT));
            }
        }
        for (String answer : List.of(json(good), "HTTP/1.1 103 Early Hints\r\nX: y\r\n\r\n" + json(good),
                JSON_HEAD + "Transfer-Encoding: Chunked\r\n\r\n1\r\n{\r\n"
                        + Integer.toHexString(good.length() - 1) + ";x=y\r\n" + good.substring(1)
                        + "\r\n0\r\nA: b\r\n\r\n")) {
            try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
                client.query("a");
                client.query("a");
                equal("one connection for two calls", 1, fake.connections.get());
            }
        }
    }

    @Test
    static void sdk12_EndlessAnswers() throws Exception {
        AtomicLong sent = new AtomicLong();
        String chunk = "10000\r\n" + "a".repeat(0x10000) + "\r\n";
        for (String head : List.of(JSON_HEAD, "HTTP/1.1 400 Bad\r\nLobster-Api-Version: 1\r\n")) {
            boolean isError = head.contains("400");
            FakeServer.Handler handler = (request, out) -> {
                write(out, head + "Transfer-Encoding: chunked\r\n\r\n");
                for (sent.set(0); ; sent.addAndGet(chunk.length())) {
                    write(out, chunk);
                }
            };
            try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
                Class<? extends LobsterException> want = isError ? LobsterException.Request.class : PROTOCOL;
                fails(want, head, () -> client.query("a"));
            }
            // The kernel holds some more than the client read.
            isTrue("the client read " + sent.get() + " bytes", sent.get() < (isError ? 16 << 20 : 40 << 20));
        }
    }

    /** Servers that send a part of an answer and then nothing. The connection must close each time. */
    @Test
    static void sdk12_ConnectionStaysOpen() throws Exception {
        String length = "Content-Length: 1000\r\n\r\n";
        String error = "HTTP/1.1 400 Bad\r\nLobster-Api-Version: 1\r\n";
        for (String answer : List.of("", "HTTP/1.1 101 Switching Protocols\r\nUpgrade: x\r\n\r\n",
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: x\r\n\r\nabc", "HTTP/1.1 103 Early Hints\r\n\r\n",
                JSON_HEAD + length + "{", JSON_HEAD + "Transfer-Encoding: chunked\r\n\r\n100\r\n{",
                "HTTP/1.1 302 Found\r\nLocation: /\r\n" + length + "a", "HTTP/1.1 201 Created\r\n" + length + "a",
                error + length + "a", error + "Transfer-Encoding: chunked\r\n\r\n100\r\na", error + "\r\na")) {
            try (FakeServer fake = FakeServer.sending(answer)) {
                for (boolean isWrite : new boolean[] {false, true}) {
                    for (boolean isStopped : new boolean[] {false, true}) {
                        Duration limit = Duration.ofMillis(isStopped ? 20_000 : 300);
                        try (Client client = Client.builder(fake.address(), TOKEN).timeout(limit).build()) {
                            Action call = () -> {
                                if (isWrite) {
                                    client.write(INSERT);
                                } else {
                                    client.query("a");
                                }
                            };
                            long start = System.nanoTime();
                            Throwable got = isStopped ? stopped(call, 300) : failure(call);
                            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                            isTrue(answer + " gave " + got + " after " + took, took < 2000
                                    && got instanceof LobsterException
                                    && (!isWrite || got.getClass() == UNKNOWN));
                            isTrue("the connection is open: " + answer, fake.ended.tryAcquire(2, TimeUnit.SECONDS));
                        }
                    }
                }
            }
        }
    }

    private static Throwable failure(Action call) {
        try {
            call.run();
            return null;
        } catch (Exception e) {
            return e;
        }
    }

    /** Runs a call in its own thread, interrupts it, and returns the error. The thread must stay interrupted. */
    private static Throwable stopped(Action call, long after) throws InterruptedException {
        AtomicReference<Throwable> got = new AtomicReference<>();
        AtomicReference<Boolean> isInterrupted = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            got.set(failure(call));
            isInterrupted.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        Thread.sleep(after);
        boolean wasRunning = thread.isAlive();
        thread.interrupt();
        thread.join(5000);
        isTrue("the call did not end", !thread.isAlive());
        isTrue("the thread lost its interruption", !wasRunning || isInterrupted.get());
        return got.get();
    }

    @Test
    static void sdk12_OneByteAtATime() throws Exception {
        FakeServer.Handler handler = (request, out) -> {
            write(out, JSON_HEAD + "Content-Length: 1000\r\n\r\n");
            while (true) {
                write(out, " ");
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        };
        try (FakeServer fake = new FakeServer(handler);
                Client client = Client.builder(fake.address(), TOKEN).timeout(Duration.ofMillis(300)).build()) {
            fails(LobsterException.Timeout.class, "read", () -> client.query("a"));
            fails(UNKNOWN, "write", () -> client.write(INSERT));
        }
    }

    /** The server does not read the request, so the client waits in a write. */
    @Test
    static void sdk12_ServerThatDoesNotRead() throws Exception {
        try (ServerSocket listener = FakeServer.listen("127.0.0.1", 0);
                Client client = Client.builder("http://127.0.0.1:" + listener.getLocalPort(), TOKEN)
                        .timeout(Duration.ofMillis(500)).build()) {
            long start = System.nanoTime();
            fails(UNKNOWN, "upload", () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[20 << 20])));
            isTrue("it took too long", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3));
        }
    }

    @Test
    static void sdk12_Limits() {
        for (Duration wrong : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofDays(2))) {
            Client.Builder builder = Client.builder("https://db.example.com", TOKEN);
            fails(LobsterException.Config.class, "timeout", () -> builder.timeout(wrong));
            fails(LobsterException.Config.class, "connect timeout", () -> builder.connectTimeout(wrong));
        }
    }

    @Test
    static void sdk13_WritesAreSentOnce() throws Exception {
        String busy = "HTTP/1.1 503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n";
        for (String last : List.of("", busy, "HTTP/1.1 200 OK\r\n", json("{\"committed\":false}"))) {
            FakeServer.Handler handler = (request, out) -> {
                boolean isHealth = request.target().equals("/healthz");
                write(out, isHealth ? FakeServer.text("ok") : last);
                return isHealth;
            };
            try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
                for (Action call : List.<Action>of(() -> client.write(INSERT), client::backup,
                        () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[3])))) {
                    client.health();
                    fake.requests.set(0);
                    fails(UNKNOWN, last, call);
                    Thread.sleep(20);
                    equal("sent after " + last, 1, fake.requests.get());
                }
            }
        }
    }

    @Test
    static void sdk13_ReadsAreRepeatedAtMostTwice() throws Exception {
        try (FakeServer fake = FakeServer.sending("HTTP/1.1 503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n");
                Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Busy.class, "describe", client::describe);
            equal("describe", 3, fake.requests.getAndSet(0));
            fails(LobsterException.Busy.class, "dry run", () -> client.dryRun(INSERT));
            isTrue("ready", !client.ready());
            equal("dry run and ready", 2, fake.requests.get());
        }
    }

    @Test
    static void sdk13_RetryAfter() throws Exception {
        for (String seconds : List.of("60000", "1")) {
            String busy = "HTTP/1.1 503 Busy\r\nRetry-After: " + seconds + "\r\nContent-Length: 0\r\n\r\n";
            try (FakeServer fake = FakeServer.sending(busy);
                    Client client = Client.builder(fake.address(), TOKEN).timeout(Duration.ofMillis(900)).build()) {
                long start = System.nanoTime();
                fails(LobsterException.Busy.class, seconds, client::describe);
                isTrue("it waited", System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(800));
                equal("requests", 1, fake.requests.get());
            }
            try (FakeServer fake = FakeServer.sending(busy); Client client = new Client(fake.address(), TOKEN)) {
                Throwable got = stopped(client::describe, 200);
                isTrue("stopped: " + got, got instanceof LobsterException.Busy);
                equal("requests before the interruption", 1, fake.requests.get());
            }
        }
    }

    /** A wrong value of the server must not hold the caller for long. */
    @Test
    static void sdk13_LongestWait() {
        Map<String, Long> table = Map.of("0", 0L, "5", 5000L, "10", 10_000L, "11", 10_000L, "99999", 10_000L);
        table.forEach((seconds, want) -> equal(seconds, want,
                Transport.retryAfter(new Wire.Head(503, Map.of("retry-after", List.of(seconds))))));
    }

    @Test
    static void sdk11_LinesOfAHead() {
        for (String line : List.of("A: b\r\nC: d", "A: b\n", "A: b\r", "A: \u0000", "A: \u00fc", "A: \u007f")) {
            fails(LobsterException.Request.class, "line", () -> Wire.bytes(List.of("GET / HTTP/1.1", line)));
        }
        equal("head", "A: b\r\n\r\n", new String(Wire.bytes(List.of("A: b")), StandardCharsets.US_ASCII));
    }

    @Test
    static void sdk13_NoServer() throws Exception {
        ServerSocket listener = FakeServer.listen("127.0.0.1", 0);
        listener.close();
        try (Client client = new Client("http://127.0.0.1:" + listener.getLocalPort(), TOKEN)) {
            // Nothing was sent, so the outcome is clear.
            fails(CONNECTION, "write", () -> client.write(INSERT));
        }
    }

    @Test
    static void sdk13_StoppedBeforeSending() throws Exception {
        try (FakeServer fake = FakeServer.sending(json(FakeServer.SAVED));
                Client client = new Client(fake.address(), TOKEN)) {
            client.write(INSERT);
            AtomicReference<Throwable> wrong = new AtomicReference<>();
            Thread thread = new Thread(() -> {
                Thread.currentThread().interrupt();
                for (int i = 0; i < 3000 && wrong.get() == null; i++) {
                    Throwable got = failure(() -> client.write(INSERT));
                    if (!(got instanceof LobsterException.Timeout) || !Thread.currentThread().isInterrupted()) {
                        wrong.set(got == null ? new AssertionError("a stopped write was sent") : got);
                    }
                }
            });
            thread.start();
            thread.join();
            equal("error", null, wrong.get());
            equal("requests", 1, fake.requests.get());
        }
    }

    @Test
    static void sdk13_DryRunThatWasSaved() throws Exception {
        try (FakeServer fake = FakeServer.sending(json(FakeServer.SAVED));
                Client client = new Client(fake.address(), TOKEN)) {
            fails(UNKNOWN, "dry run", () -> client.dryRun(INSERT));
        }
    }

    @Test
    static void idleConnections() throws Exception {
        try (FakeServer fake = FakeServer.sending(FakeServer.text("ok"))) {
            Client client = new Client(fake.address(), TOKEN);
            client.describe();
            Thread.sleep(1200);
            client.describe();
            equal("the connection is used again", 1, fake.connections.get());
            isTrue("an idle connection closes itself", fake.ended.tryAcquire(12, TimeUnit.SECONDS));
            client.describe();
            client.close();
            isTrue("close", fake.ended.tryAcquire(2, TimeUnit.SECONDS));
            fails(LobsterException.Request.class, "closed client", client::describe);
        }
    }
}
