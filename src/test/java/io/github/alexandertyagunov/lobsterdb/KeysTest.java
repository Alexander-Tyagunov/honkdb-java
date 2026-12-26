package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Timeout;
import io.github.alexandertyagunov.lobsterdb.LobsterException.UnknownOutcome;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import io.github.alexandertyagunov.lobsterdb.WriteKeys.Moment;
import io.github.alexandertyagunov.lobsterdb.WriteKeys.Support;
import java.io.IOException;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Writes with keys, and a server that loses answers. */
final class KeysTest {
    static final String WITH_KEYS = "{\"idempotency\":{\"seconds\":3600}}";
    static final String WITHOUT_KEYS = "{\"idempotency\":null}";
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final Map<Integer, Class<? extends LobsterException>> KINDS = Map.of(
            302, LobsterException.Protocol.class, 400, LobsterException.Request.class,
            401, LobsterException.Auth.class, 429, LobsterException.Busy.class,
            500, LobsterException.Server.class, 503, LobsterException.Busy.class);

    private KeysTest() {}

    /** One write that the server got. The connection is the stream of its answers. */
    private record Got(String key, String check, String body, String token, Object connection) {}

    /**
     * Saves the changes of a key one time, as LobsterDB does. The steps tell what happens to each answer to a write.
     * After the last one, each answer arrives.
     */
    private static final class KeyServer implements AutoCloseable {
        /** The answer about keys: a body, a status, or "lost". */
        volatile String info;
        volatile Runnable onInfo = () -> {};
        volatile Runnable onWrite = () -> {};
        final AtomicInteger infos = new AtomicInteger();
        final AtomicInteger saved = new AtomicInteger();
        final List<Got> writes = Collections.synchronizedList(new ArrayList<>());
        private final List<String> steps;
        private final Set<String> keys = new HashSet<>();
        private final FakeServer fake = FakeServer.withInfo(this::answers);

        KeyServer(String info, String... steps) throws IOException {
            this.info = info;
            this.steps = List.of(steps);
        }

        Client client() {
            return client(true);
        }

        Client client(boolean usesKeys) {
            return Client.builder(fake.address(), TOKEN).writeKeys(usesKeys).build();
        }

        private boolean answers(FakeServer.Request request, OutputStream out) throws IOException {
            if (request.target().equals("/v1/query")) {
                return write(out, json("{\"columns\":[\"id\",\"stock\"],\"types\":[\"int\",\"int\"],"
                        + "\"rows\":[[\"7\",\"5\"]],\"stats\":{\"rows\":1,\"truncated\":false}}"));
            }
            if (request.target().equals("/v1/info")) {
                String now = info;
                infos.incrementAndGet();
                onInfo.run();
                if (now.equals("lost")) {
                    return false;
                }
                return write(out, now.startsWith("{") || now.startsWith("[") ? json(now) : error(now + " other"));
            }
            return written(request, out);
        }

        private static String error(String statusAndCode) {
            String[] parts = statusAndCode.split(" ");
            return answer(Integer.parseInt(parts[0]), "application/json",
                    "Retry-After: 0\r\nLocation: /v1/other\r\n", "{\"error\":{\"code\":\"" + parts[1] + "\"}}");
        }

        private synchronized boolean written(FakeServer.Request request, OutputStream out) throws IOException {
            equal("the address", "/v1/write", request.target());
            String step = writes.size() < steps.size() ? steps.get(writes.size()) : "";
            String key = request.header("idempotency-key");
            writes.add(new Got(key, request.header("lobster-request-check"), request.text(),
                    request.header("authorization"), out));
            onWrite.run();
            if (step.equals("not saved")) {
                return false;
            }
            if (step.startsWith("error ")) {
                return write(out, error(step.substring(6)));
            }
            boolean isReplayed = !key.isEmpty() && !keys.add(key);
            if (!isReplayed) {
                saved.incrementAndGet();
            }
            if (step.startsWith("unproven ")) {
                // A proxy makes this answer after the server saved.
                return write(FakeServer.raw(out), error(step.substring(9) + " not_unique"));
            }
            String text = answer(200, "application/json", isReplayed ? "Lobster-Replayed: yes\r\n" : "",
                    "{\"committed\":true,\"inserted_ids\":[\"1\"],\"change\":7}");
            return switch (step) {
                case "lost" -> false;
                case "cut" -> !write(out, text.substring(0, text.length() - 5));
                case "extra" -> write(out, text + "HTTP/1.1 200 OK\r\n\r\n");
                default -> write(out, text);
            };
        }

        /** Compares the number of questions about keys, of writes and of saved changes. */
        void want(String name, int infos, int writes, int saved) {
            equal(name + ": questions, writes, saved", List.of(infos, writes, saved),
                    List.of(this.infos.get(), this.writes.size(), this.saved.get()));
        }

        /** Compares the tries of one write. Only the check value and the connection are new. */
        void isOneWrite(List<Got> tries) {
            Set<String> checks = new HashSet<>();
            Set<Object> connections = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            Got first = tries.get(0);
            for (Got one : tries) {
                isTrue("the form of the key", one.key.matches("[A-Za-z0-9_-]{22}"));
                equal("the key, the body and the token", List.of(first.key, first.body, "Bearer " + TOKEN),
                        List.of(one.key, one.body, one.token));
                checks.add(one.check);
                connections.add(one.connection);
            }
            equal("check values and connections", List.of(tries.size(), tries.size()),
                    List.of(checks.size(), connections.size()));
        }

        @Override
        public void close() throws IOException {
            fake.close();
        }
    }

    /** The error of a write that can be saved. It has nothing of a later try. */
    private static void isOpen(String name, Tests.Action action) {
        UnknownOutcome error = fails(UnknownOutcome.class, name, action);
        equal(name + ": the status of a later try", 0, error.status());
    }

    private static void isNotSent(String name, LobsterException error) {
        isTrue(name + ": " + error, error.getMessage().contains("nothing was sent"));
    }

    @Test
    static void sdk13_LostAnswers() throws Exception {
        for (String step : List.of("lost", "not saved", "cut", "unproven 200", "unproven 307", "unproven 400",
                "unproven 409", "unproven 500", "unproven 503")) {
            int saved = step.equals("not saved") ? 0 : 1;
            try (KeyServer server = new KeyServer(WITH_KEYS, step); Client client = server.client(false)) {
                isOpen("off, " + step, () -> client.write(INSERT));
                server.want("off, " + step, 0, 1, saved);
                equal("a key without the option", "", server.writes.get(0).key);
            }
            for (int losses = 1; losses <= 3; losses++) {
                String name = losses + " times " + step;
                String[] steps = Collections.nCopies(losses, step).toArray(String[]::new);
                try (KeyServer server = new KeyServer(WITH_KEYS, steps); Client client = server.client()) {
                    if (losses == 3) {
                        isOpen(name, () -> client.write(INSERT));
                        server.want(name, 3, 3, saved);
                    } else {
                        WriteResult result = client.write(INSERT);
                        equal(name, List.of(saved == 1, 7L), List.of(result.replayed(), result.change()));
                        server.want(name, 1 + losses, 1 + losses, 1);
                    }
                    server.isOneWrite(server.writes);
                }
            }
        }
    }

    /** After a clear answer, the client sends no write again. */
    @Test
    static void sdk13_ClearAnswers() throws Exception {
        Map<String, Class<? extends LobsterException>> kinds = Map.ofEntries(
                Map.entry("error 400 invalid_input", LobsterException.Request.class),
                Map.entry("error 409 key_reused", LobsterException.Request.class),
                Map.entry("error 409 not_unique", LobsterException.Request.class),
                Map.entry("error 409 record_changed", LobsterException.RecordChanged.class),
                Map.entry("error 401 unauthorized", LobsterException.Auth.class),
                Map.entry("error 403 not_allowed", LobsterException.Auth.class),
                Map.entry("error 429 busy", LobsterException.Busy.class),
                Map.entry("error 503 busy", LobsterException.Busy.class),
                Map.entry("error 507 disk_full", LobsterException.Server.class),
                Map.entry("error 500 internal", UnknownOutcome.class), Map.entry("error 502 -", UnknownOutcome.class),
                Map.entry("error 409 some_later_code", UnknownOutcome.class),
                Map.entry("error 503 some_later_code", UnknownOutcome.class),
                Map.entry("error 307 other", UnknownOutcome.class), Map.entry("extra", UnknownOutcome.class));
        for (var row : kinds.entrySet()) {
            String step = row.getKey();
            try (KeyServer server = new KeyServer(WITH_KEYS, step); Client client = server.client()) {
                fails(row.getValue(), step, () -> client.write(INSERT));
                server.want(step, 1, 1, step.equals("extra") ? 1 : 0);
            }
            if (step.equals("extra")) {
                continue; // The later try has its own connection, so extra bytes cannot come from another request.
            }
            // After a lost answer, each of them is unknown, and has no code of the later try.
            try (KeyServer server = new KeyServer(WITH_KEYS, "lost", step); Client client = server.client()) {
                isOpen("lost, " + step, () -> client.write(INSERT));
                server.want("lost, " + step, 2, 2, 1);
            }
        }
    }

    /** Another form of a member that is not about keys does not stop a write. Only info refuses it. */
    @Test
    static void otherMembersOfTheInfo() throws Exception {
        for (String members : List.of("\"schema_changes\":null", "\"schema_changes\":\"add_fields\"",
                "\"schema_changes\":[1,\"\"]", "\"schema_changes\":{\"a\":[]}", "\"version\":7", "\"version\":null",
                "\"version\":\"\"", "\"version\":{\"a\":1}", "\"name\":[1]", "\"new\":{\"seconds\":0}")) {
            for (boolean hasKeys : new boolean[] {true, false}) {
                String info = "{" + members + ",\"idempotency\":"
                        + (hasKeys ? "{\"seconds\":3600,\"new\":[1]}" : "null") + "}";
                try (KeyServer server = new KeyServer(info); Client client = server.client()) {
                    client.write(INSERT);
                    client.write(INSERT);
                    equal(info + ": a write has a key", hasKeys, !server.writes.get(0).key.isEmpty());
                    server.want(info, 1, 2, 2);
                    fails(LobsterException.Protocol.class, info, client::info);
                }
            }
        }
    }

    @Test
    static void support() throws Exception {
        for (String info : List.of(WITHOUT_KEYS, "{}", "{\"name\":\"lobsterdb\"}", "403", "404")) {
            try (KeyServer server = new KeyServer(info, "", "lost"); Client client = server.client()) {
                client.write(INSERT);
                isOpen(info, () -> client.write(INSERT));
                server.want(info, 1, 2, 2);
                equal(info, "", server.writes.get(0).key + server.writes.get(1).key);
            }
        }
        for (String info : List.of("302", "400", "401", "429", "500", "503", "lost", "[]", "{\"idempotency\":true}",
                "{\"idempotency\":{}}", "{\"idempotency\":{\"seconds\":0}}", "{\"idempotency\":{\"seconds\":-1}}",
                "{\"idempotency\":{\"seconds\":\"3600\"}}", "{\"idempotency\":null," + WITH_KEYS.substring(1))) {
            Class<? extends LobsterException> kind = info.equals("lost") ? LobsterException.Connection.class
                    : info.length() == 3 ? KINDS.get(Integer.parseInt(info)) : LobsterException.Protocol.class;
            try (KeyServer server = new KeyServer(info); Client client = server.client()) {
                isNotSent(info, fails(kind, info, () -> client.write(INSERT)));
                equal(info + ": writes", 0, server.writes.size());
                // The client does not keep a failure.
                server.info = WITH_KEYS;
                isTrue("replayed", !client.write(INSERT).replayed());
                equal(info + ": saved", 1, server.saved.get());
            }
        }
    }

    /** The server behind the address can change between two tries. */
    @Test
    static void supportEnds() throws Exception {
        for (String info : List.of(WITHOUT_KEYS, "403", "404", "500", "lost", "{\"idempotency\":{\"seconds\":0}}")) {
            try (KeyServer server = new KeyServer(WITH_KEYS, "lost"); Client client = server.client()) {
                server.onWrite = () -> server.info = info;
                isOpen(info, () -> client.write(INSERT));
                equal(info, List.of(1, 1), List.of(server.writes.size(), server.saved.get()));
            }
        }
        // An older server refuses the header. The next write asks again and has no key.
        try (KeyServer server = new KeyServer(WITH_KEYS, "error 400 invalid_request");
                Client client = server.client()) {
            fails(LobsterException.Request.class, "older server", () -> client.write(INSERT));
            server.info = WITHOUT_KEYS;
            client.write(INSERT);
            equal("the next key", "", server.writes.get(1).key);
            server.want("older server", 2, 2, 1);
        }
    }

    /** Clocks that a test moves. */
    private static final class TestClock {
        private long steady;
        private long wall;

        static TestClock in(Client client) {
            TestClock clock = new TestClock();
            client.keys.clock = clock::now;
            return clock;
        }

        synchronized void move(long steadyMore, long wallMore) {
            steady += steadyMore;
            wall += wallMore;
        }

        private synchronized Moment now() {
            Moment now = Moment.now();
            return new Moment(now.steady() + steady, now.wall() + wall);
        }
    }

    /** How far the two clocks move, and if the client then sends the write. */
    private record Move(String name, String info, long steady, long wall, boolean isSent) {
        Move(String name, long steady, long wall, boolean isSent) {
            this(name, WITH_KEYS, steady, wall, isSent);
        }
    }

    @Test
    static void sdk13_ClocksBeforeAnotherTry() throws Exception {
        for (Move move : List.of(new Move("in the limit of the call", 30 * SECOND, 30 * SECOND, true),
                new Move("only the steady clock", 41 * SECOND, 0, false),
                new Move("only the clock of the computer", 0, 41 * SECOND, false),
                new Move("the clock of the computer went back", 0, -MINUTE, false),
                new Move("back, and the steady clock went on", 30 * SECOND, -60 * MINUTE, false),
                // The server keeps a key for a shorter time than two calls.
                new Move("less than half", WITH_KEYS.replace("3600", "70"), 30 * SECOND, 30 * SECOND, true),
                new Move("more than half, steady clock", WITH_KEYS.replace("3600", "50"), 30 * SECOND, 0, false),
                new Move("more than half, computer", WITH_KEYS.replace("3600", "50"), 0, 30 * SECOND, false))) {
            for (boolean isInTheWrite : new boolean[] {true, false}) {
                String name = move.name + (isInTheWrite ? ", in the write" : ", in the later question");
                try (KeyServer server = new KeyServer(move.info, "lost"); Client client = server.client()) {
                    TestClock clock = TestClock.in(client);
                    server.onWrite = () -> {
                        if (isInTheWrite && server.writes.size() == 1) {
                            clock.move(move.steady, move.wall);
                        }
                    };
                    server.onInfo = () -> {
                        if (!isInTheWrite && server.infos.get() == 2) {
                            clock.move(move.steady, move.wall);
                        }
                    };
                    if (move.isSent) {
                        isTrue(name, client.write(INSERT).replayed());
                    } else {
                        isOpen(name, () -> client.write(INSERT));
                    }
                    server.want(name, 2, move.isSent ? 2 : 1, 1);
                }
            }
        }
    }

    @Test
    static void sdk13_ClocksBeforeTheFirstTry() throws Exception {
        for (Move move : List.of(new Move("in time", 30 * SECOND, 30 * SECOND, true),
                new Move("only the steady clock", 41 * SECOND, 0, false),
                new Move("only the clock of the computer", 0, 41 * SECOND, false),
                new Move("the clock of the computer went back", 0, -60 * MINUTE, true),
                new Move("back, and the steady clock went on", 41 * SECOND, -60 * MINUTE, false))) {
            for (boolean isEdit : new boolean[] {false, true}) {
                String name = move.name + (isEdit ? ", in an edit" : ", in the question");
                try (KeyServer server = new KeyServer(WITH_KEYS); Client client = server.client()) {
                    TestClock clock = TestClock.in(client);
                    // The function of an edit runs before the write. Its time counts from the start of the edit.
                    Tests.Action action = () -> client.edit("products", 7, List.of("stock"), record -> {
                        clock.move(move.steady, move.wall);
                        return Map.of("stock", 4);
                    });
                    if (!isEdit) {
                        server.onInfo = () -> clock.move(move.steady, move.wall);
                        action = () -> client.write(INSERT);
                    }
                    if (move.isSent) {
                        action.run();
                        server.want(name, 1, 1, 1);
                    } else {
                        isNotSent(name, fails(Timeout.class, name, action));
                        server.want(name, isEdit ? 0 : 1, 0, 0);
                    }
                }
            }
        }
    }

    @Test
    static void keptAnswer() throws Exception {
        // How much older the answer gets on the two clocks, in minutes, and the number of questions after the write.
        long[][] rows = {{0, 0, 1}, {9, 9, 1}, {1, 0, 2}, {0, 10, 3}, {0, -1, 4}, {0, 0, 4}};
        try (KeyServer server = new KeyServer(WITH_KEYS); Client client = server.client()) {
            for (int i = 0; i < rows.length; i++) {
                Support old = client.keys.support;
                if (old != null) {
                    client.keys.support = new Support(old.life(), new Moment(
                            old.at().steady() - rows[i][0] * MINUTE, old.at().wall() - rows[i][1] * MINUTE));
                }
                client.write(INSERT);
                server.want("write " + (i + 1), (int) rows[i][2], i + 1, i + 1);
            }
            equal("keys", (long) rows.length, server.writes.stream().map(Got::key).distinct().count());
        }
    }

    /** Writes that start together ask one time. */
    @Test
    static void oneQuestion() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try (KeyServer server = new KeyServer("500"); Client client = server.client()) {
            server.onInfo = () -> sleep(300);
            for (boolean isFailure : new boolean[] {true, false}) {
                CountDownLatch start = new CountDownLatch(20);
                List<Future<LobsterException>> all = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    all.add(pool.submit(() -> {
                        start.countDown();
                        start.await();
                        if (isFailure) {
                            return fails(LobsterException.Server.class, "together", () -> client.write(INSERT));
                        }
                        client.write(INSERT);
                        return null;
                    }));
                }
                Set<LobsterException> errors = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                for (Future<LobsterException> one : all) {
                    errors.add(one.get());
                }
                equal("each thread has its own error", isFailure ? 20 : 1, errors.size());
                server.want("together", isFailure ? 1 : 2, isFailure ? 0 : 20, isFailure ? 0 : 20);
                server.info = WITH_KEYS;
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** When the caller that asks is interrupted, another one that waits asks again. */
    @Test
    static void interruptedQuestion() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        try (KeyServer server = new KeyServer(WITH_KEYS); Client client = server.client()) {
            server.onInfo = () -> {
                if (server.infos.get() == 1) {
                    asked.countDown();
                    sleep(500);
                }
            };
            CompletableFuture<LobsterException> first = new CompletableFuture<>();
            Thread caller = new Thread(() -> {
                try {
                    first.complete(fails(Timeout.class, "interrupted", () -> client.write(INSERT)));
                } catch (AssertionError e) {
                    first.completeExceptionally(e);
                }
            });
            caller.start();
            asked.await();
            CompletableFuture<WriteResult> second = CompletableFuture.supplyAsync(() -> client.write(INSERT));
            sleep(100);
            caller.interrupt();
            isNotSent("interrupted", first.get(5, TimeUnit.SECONDS));
            isTrue("replayed", !second.get(5, TimeUnit.SECONDS).replayed());
            server.want("interrupted", 2, 1, 1);
        }
    }

    /** A caller that is interrupted between two tries learns that the write can be saved. */
    @Test
    static void sdk13_InterruptedBetweenTries() throws Exception {
        try (KeyServer server = new KeyServer(WITH_KEYS, "lost"); Client client = server.client()) {
            Thread caller = Thread.currentThread();
            server.onWrite = caller::interrupt;
            isOpen("interrupted", () -> client.write(INSERT));
            isTrue("the thread stays interrupted", Thread.interrupted());
            // The interruption comes before the server saves, so this waits for the end of the write there.
            synchronized (server) {
                equal("writes and saved", List.of(1, 1), List.of(server.writes.size(), server.saved.get()));
            }
        }
    }

    @Test
    static void edit() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        // The first run meets a changed record, and the answer of the second is lost.
        try (KeyServer server = new KeyServer(WITH_KEYS, "error 409 record_changed", "lost");
                Client client = server.client()) {
            WriteResult result = client.edit("products", 7, List.of("stock"), record -> {
                runs.incrementAndGet();
                return Map.of("stock", record.getLong("stock") - 1);
            }).get();
            equal("replayed, runs", List.of(true, 2), List.of(result.replayed(), runs.get()));
            server.want("edit", 2, 3, 1);
            isTrue("two runs have one key", !server.writes.get(0).key.equals(server.writes.get(1).key));
            server.isOneWrite(server.writes.subList(1, 3));
        }
    }

    @Test
    static void onlyForWrites() throws Exception {
        List<String> with = Collections.synchronizedList(new ArrayList<>());
        FakeServer.Handler handler = (request, out) -> {
            if (request.target().equals("/v1/info") || !request.header("idempotency-key").isEmpty()) {
                with.add(request.target());
            }
            return false;
        };
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(true).build()) {
            for (Tests.Call call : List.<Tests.Call>of(c -> c.dryRun(INSERT), Client::backup, c -> c.query("notes"),
                    c -> c.uploadFile(new FilePlace("notes", 1, "scan"), new NewFile("a.txt", "", new byte[1])))) {
                try {
                    call.run(client);
                } catch (LobsterException e) {
                    // The server answers nothing.
                }
            }
            equal("with a key or a question about keys", List.of(), with);
        }
    }

    @Test
    static void sdk09_KeysAreSecret() throws Exception {
        try (KeyServer server = new KeyServer(WITH_KEYS, "lost", "lost", "lost", "lost");
                Client client = server.client()) {
            UnknownOutcome error = fails(UnknownOutcome.class, "lost", () -> client.write(INSERT));
            WriteResult result = client.write(INSERT);
            String texts = Tests.trace(error) + result + client + client.keys + client.keys.support + client.transport;
            for (Got write : server.writes) {
                isTrue("a text has a key", !texts.contains(write.key));
            }
        }
    }

    /** Without a random value there is no write, also when an earlier try is open. */
    @Test
    static void sdk13_NoRandomKey() throws Exception {
        for (int good = 0; good < 4; good++) {
            int last = good;
            AtomicInteger count = new AtomicInteger();
            try (KeyServer server = new KeyServer(WITH_KEYS, "lost"); Client client = server.client()) {
                client.transport.random = new SecureRandom() {
                    private static final long serialVersionUID = 1;

                    @Override
                    public void nextBytes(byte[] bytes) {
                        if (count.getAndIncrement() >= last) {
                            throw new IllegalStateException(TOKEN);
                        }
                        super.nextBytes(bytes);
                    }
                };
                // The values are for the question, the key, the first try and the second question.
                if (good < 3) {
                    isNotSent("no value", fails(LobsterException.Config.class, "no value", () -> client.write(INSERT)));
                    equal("writes", 0, server.writes.size());
                } else {
                    isOpen("no second value", () -> client.write(INSERT));
                    equal("writes", 1, server.writes.size());
                }
            }
        }
    }

    @Test
    static void defaultOfTheOption() {
        try (Client client = new Client("https://db.example.com", TOKEN);
                Client on = Client.builder("https://db.example.com", TOKEN).writeKeys(true).build();
                Client off = Client.builder("https://db.example.com", TOKEN).writeKeys(false).build()) {
            equal("the option", List.of(WriteKeys.IS_DEFAULT, true, false),
                    List.of(client.keys.isOn, on.keys.isOn, off.keys.isOn));
        }
    }

    /** The code tells that an earlier try saved the write, so it ends the tries and is no other error. */
    @Test
    static void savedAnswerUnavailable() throws Exception {
        String saved = "error 409 " + Transport.SAVED_CODE;
        for (String[] steps : new String[][] {{saved}, {"lost", saved}, {"lost", "lost", saved}}) {
            try (KeyServer server = new KeyServer(WITH_KEYS, steps); Client client = server.client()) {
                var error = fails(LobsterException.SavedAnswerUnavailable.class, "saved", () -> client.write(INSERT));
                equal("the error", "write: status 409: " + Transport.SAVED_CODE
                        + ": the write is saved, but its answer cannot be shown. Do not send it again",
                        error.getMessage());
                server.want("saved", steps.length, steps.length, Math.min(steps.length - 1, 1));
            }
        }
        for (int status : new int[] {400, 403, 503}) {
            try (KeyServer server = new KeyServer(WITH_KEYS, "error " + status + " " + Transport.SAVED_CODE);
                    Client client = server.client()) {
                fails(UnknownOutcome.class, "status " + status, () -> client.write(INSERT));
            }
        }
        for (String info : List.of(WITH_KEYS, WITHOUT_KEYS)) {
            try (KeyServer server = new KeyServer(info, saved); Client client = server.client(info == WITHOUT_KEYS)) {
                fails(UnknownOutcome.class, "without a key", () -> client.write(INSERT));
            }
        }
        for (String step : List.of("400 same_name", "403 owner_only", "409 name_retired", "422 too_many_renames")) {
            try (KeyServer server = new KeyServer(WITH_KEYS, "lost", "error " + step);
                    Client client = server.client()) {
                fails(UnknownOutcome.class, step, () -> client.write(INSERT));
            }
        }
    }
}
