package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.EditServerTest.collection;
import static io.github.alexandertyagunov.lobsterdb.EditServerTest.one;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.RecordChanged;
import io.github.alexandertyagunov.lobsterdb.LobsterException.UnknownOutcome;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;

/** Writes with keys, the real server, and a proxy that loses its answers. */
final class KeysServerTest {
    private static final List<Change> NOTE = List.of(Change.insert("notes", Map.of("n", 1)));

    private KeysServerTest() {}

    /** Passes requests on to a server, and can lose the answer to a write after the server saved it. */
    private static final class LosingProxy implements AutoCloseable {
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger replayed = new AtomicInteger();
        private final RealServer server;
        private final IntUnaryOperator lose;
        private final FakeServer fake = FakeServer.withInfo(this::answers);

        /**
         * Starts a proxy.
         *
         * @param lose gets the number of the write, starting with 1. It returns 0 to pass the answer on, a status to
         *     answer with that and no check value, or -1 to close the connection
         */
        LosingProxy(RealServer server, IntUnaryOperator lose) throws IOException {
            this.server = server;
            this.lose = lose;
        }

        Client client(String token, boolean usesKeys) {
            return Client.builder(fake.address(), token).writeKeys(usesKeys).build();
        }

        private boolean answers(FakeServer.Request request, OutputStream out) throws IOException {
            StringBuilder head = new StringBuilder(request.method() + " " + request.target() + " HTTP/1.1\r\n");
            request.headers().forEach((name, value) -> {
                if (!name.equals("connection")) {
                    head.append(name).append(": ").append(value).append("\r\n");
                }
            });
            byte[] answer;
            try (Socket socket = new Socket("127.0.0.1", server.port)) {
                OutputStream to = socket.getOutputStream();
                to.write((head + "connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                to.write(request.body());
                to.flush();
                answer = socket.getInputStream().readAllBytes();
            }
            if (request.target().equals("/v1/write")) {
                String text = new String(answer, StandardCharsets.ISO_8859_1).toLowerCase(java.util.Locale.ROOT);
                if (text.contains("\r\nlobster-replayed: yes\r\n")) {
                    replayed.incrementAndGet();
                }
                int action = lose.applyAsInt(writes.incrementAndGet());
                if (action != 0) {
                    return action > 0 && FakeServer.write(
                            FakeServer.raw(out), "HTTP/1.1 " + action + " Other\r\nContent-Length: 0\r\n\r\n");
                }
            }
            FakeServer.raw(out).write(answer);
            out.flush();
            return false;
        }

        @Override
        public void close() throws IOException {
            fake.close();
        }
    }

    private static Client direct(RealServer server, String token) {
        return new Client("http://127.0.0.1:" + server.port, token);
    }

    /** The server saves the first try, and a proxy hides its answer. */
    @Test
    static void server_KeysAndALostAnswer() throws Exception {
        try (RealServer server = new RealServer()) {
            String token = server.token("write");
            try (Client direct = direct(server, token)) {
                direct.write(List.of(collection("notes", "n", "int")));
                long count = 0;
                for (int status : new int[] {-1, 200, 400, 409, 503}) {
                    for (boolean usesKeys : new boolean[] {false, true}) {
                        String name = "status " + status + ", keys " + usesKeys;
                        try (LosingProxy proxy = new LosingProxy(server, n -> n == 1 ? status : 0);
                                Client client = proxy.client(token, usesKeys)) {
                            count++;
                            if (usesKeys) {
                                WriteResult saved = client.write(NOTE);
                                equal(name, List.of(true, List.of(OptionalLong.of(count)), 2, 1), List.of(
                                        saved.replayed(), saved.insertedIds(), proxy.writes.get(),
                                        proxy.replayed.get()));
                            } else {
                                equal(name, 0, fails(UnknownOutcome.class, name, () -> client.write(NOTE)).status());
                            }
                            equal(name + ": records", count, one(direct, "notes | agg count()"));
                        }
                    }
                }
                try (LosingProxy proxy = new LosingProxy(server, n -> 0); Client client = proxy.client(token, true)) {
                    isTrue("nothing is lost, so the answer is new", !client.write(NOTE).replayed());
                }
            }
        }
    }

    /** The server stops after it saved and before the client has the answer. Another one opens the same file. */
    @Test
    static void server_KeysAndARestart() throws Exception {
        try (RealServer server = new RealServer()) {
            String token = server.token("write");
            try (Client direct = direct(server, token)) {
                direct.write(List.of(collection("notes", "n", "int")));
            }
            IntUnaryOperator restart = n -> {
                if (n > 1) {
                    return 0;
                }
                try {
                    server.restart();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return -1;
            };
            try (LosingProxy proxy = new LosingProxy(server, restart); Client client = proxy.client(token, true)) {
                isTrue("replayed", client.write(NOTE).replayed());
                equal("tries", 2, proxy.writes.get());
                try (Client later = direct(server, token)) {
                    equal("records", 1L, one(later, "notes | agg count()"));
                }
            }
        }
    }

    /** Two programs use one token, and the first answer to each write of them is lost. */
    @Test
    static void server_KeysOfTwoPrograms() throws Exception {
        int writes = 10;
        try (RealServer server = new RealServer()) {
            String token = server.token("write");
            try (Client direct = direct(server, token);
                    LosingProxy one = new LosingProxy(server, n -> -(n % 2));
                    LosingProxy two = new LosingProxy(server, n -> -(n % 2));
                    Client first = one.client(token, true); Client second = two.client(token, true)) {
                direct.write(List.of(collection("notes", "n", "int"), collection("counters", "n", "int"),
                        Change.insert("counters", Map.of("n", 0))));
                CompletableFuture<Void> other = CompletableFuture.runAsync(() -> saveAll(second, writes));
                saveAll(first, writes);
                other.get();
                equal("records", 2L * writes, one(direct, "notes | agg count()"));
                equal("counter", 2L * writes, one(direct, "counters | select n"));
            }
        }
    }

    private static void saveAll(Client client, int writes) {
        for (int i = 0; i < writes; i++) {
            isTrue("replayed", client.write(NOTE).replayed());
        }
        int tries = 0;
        for (int done = 0; done < writes; ) {
            isTrue(done + " edits after " + tries + " tries", tries++ < 20 * writes);
            try {
                client.edit("counters", 1, List.of("n"), record -> Map.of("n", record.getLong("n") + 1));
                done++;
            } catch (RecordChanged | UnknownOutcome e) {
                // The lost answer can be that of a refused write. The client cannot know this, so the result is
                // unknown, and the total shows that nothing was saved.
            }
        }
    }
}
