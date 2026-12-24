package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.CHECK;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.ID;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;

/** The header Lobster-Request-Check, which shows that an answer is for its request. */
final class CheckTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;

    /** The header lines that an answer has in place of the right one. */
    private static final Map<String, UnaryOperator<String>> WRONG = Map.of(
            "missing", check -> "",
            "empty", check -> line(""),
            "different", check -> line(other(check)),
            "twice", check -> line(check) + line(check),
            "two values", check -> line(check) + line(other(check)),
            "a list", check -> line(check + ", " + check),
            "large letters", check -> line("A" + check.substring(1)),
            "too long", check -> line(check + "0"),
            "cut", check -> line(check.substring(1)));

    private CheckTest() {}

    private static String line(String value) {
        return CHECK + ": " + value + "\r\n";
    }

    /** A value of the right form that belongs to another request. */
    static String other(String check) {
        return (check.startsWith("a") ? "b" : "a") + check.substring(1);
    }

    /** Sends a wrong value, or an error with a wrong value, with the requests that isWrong selects. */
    private static FakeServer server(
            int status, UnaryOperator<String> wrong, IntPredicate isWrong, Queue<String> checks) throws Exception {
        return new FakeServer((request, echo) -> {
            String check = request.header("lobster-request-check");
            checks.add(check);
            int number = checks.size();
            boolean isBad = isWrong.test(number);
            String headers = (isBad ? wrong.apply(check) : line(check)) + "Lobster-Request-Id: " + ID + "\r\n";
            String text;
            if (request.target().equals("/healthz")) {
                text = answer(200, "text/plain", headers, "ok");
            } else if (isBad && status != 200) {
                text = answer(status, "application/json", headers + "Retry-After: 0\r\n",
                        "{\"error\":{\"code\":\"not_unique\",\"message\":\"" + VALUE + "\"}}");
            } else if (request.target().equals("/v1/query")) {
                text = answer(200, "application/json", headers, "{\"columns\":[\"n" + number
                        + "\"],\"types\":[\"int\"],\"rows\":[],\"stats\":{\"rows\":0,\"truncated\":false}}");
            } else {
                text = answer(200, "application/json", headers, FakeServer.SAVED);
            }
            return write(FakeServer.raw(echo), text);
        });
    }

    private static void isWrongCheck(String name, LobsterException error) {
        equal(name + ": code", "request_check_failed", error.code());
        equal(name + ": status", 0, error.status());
        equal(name + ": ID", "", error.requestId());
        equal(name + ": text of the server", "", error.serverMessage());
        isTrue(name + ": what the server needs", error.getMessage().contains(Transport.CHECK));
    }

    @Test
    static void sdk13_RequestCheck() throws Exception {
        for (Map.Entry<String, UnaryOperator<String>> wrong : WRONG.entrySet()) {
            for (int status : List.of(200, 401, 409, 500, 503)) {
                String name = wrong.getKey() + ", " + status;
                for (Tests.Call call : List.<Tests.Call>of(client -> client.write(INSERT), Client::backup,
                        client -> client.uploadFile(PLACE, new NewFile("a", "", new byte[1])),
                        client -> client.dryRun(INSERT))) {
                    Queue<String> checks = new ConcurrentLinkedQueue<>();
                    try (FakeServer fake = server(status, wrong.getValue(), n -> n > 1, checks);
                            Client client = new Client(fake.address(), TOKEN)) {
                        client.health();
                        LobsterException error;
                        try {
                            call.run(client);
                            throw new AssertionError(name + ": there is no error");
                        } catch (LobsterException e) {
                            error = e;
                        }
                        Class<?> want = error.operation().equals("dry run") ? PROTOCOL : UNKNOWN;
                        equal(name + ", " + error.operation(), want, error.getClass());
                        Tests.noMarks(name, error);
                        isWrongCheck(name, error);
                        equal(name + ": requests", 2, checks.size());
                    }
                }
                Queue<String> checks = new ConcurrentLinkedQueue<>();
                try (FakeServer fake = server(status, wrong.getValue(), n -> n > 1, checks);
                        Client client = new Client(fake.address(), TOKEN)) {
                    client.health();
                    isWrongCheck(name, fails(PROTOCOL, name, () -> client.query("a")));
                    equal(name + ": requests", 3, checks.size());
                    equal(name + ": connections", 2, fake.connections.get());
                }
                checks.clear();
                try (FakeServer fake = server(status, wrong.getValue(), n -> n == 2, checks);
                        Client client = new Client(fake.address(), TOKEN)) {
                    client.health();
                    equal(name, List.of("n3"), client.query("a").columns());
                    equal(name + ": connections", 2, fake.connections.get());
                }
            }
        }
    }

    /** Looks at each request of a client, also at the repeated ones. */
    @Test
    static void sdk13_RequestCheckIsNew() throws Exception {
        Queue<String> checks = new ConcurrentLinkedQueue<>();
        try (FakeServer fake = server(503, CheckTest::line, n -> n % 3 != 0, checks);
                Client client = new Client(fake.address(), TOKEN)) {
            for (int i = 0; i < 3; i++) {
                client.query("a");
            }
        }
        checks.forEach(check -> isTrue("the form of " + check, check.matches("[0-9a-f]{32}")));
        equal("different values", 9, Set.copyOf(checks).size());
        equal("requests", 9, checks.size());
    }

    /** The repeated read must not get a connection that another call gave back in the meantime. */
    @Test
    static void sdk13_NewConnectionForARepeatedRead() throws Exception {
        try (FakeServer fake = FakeServer.sending(FakeServer.json(FakeServer.EMPTY_RESULT));
                Client client = new Client(fake.address(), TOKEN)) {
            client.query("a");
            client.query("a");
            equal("connections", 1, fake.connections.get());
            Connections connections = client.transport.connections;
            try (Watch watch = connections.watch(5_000_000_000L)) {
                Wire wire = connections.take(watch, true);
                connections.give(wire, watch);
            }
            // The server counts a connection a moment after the client has it.
            for (int i = 0; i < 100 && fake.connections.get() < 2; i++) {
                Thread.sleep(10);
            }
            equal("connections", 2, fake.connections.get());
        }
    }

    /** After a wrong answer, no call uses a connection from before it. */
    @Test
    static void sdk13_OldConnectionsAfterAWrongAnswer() throws Exception {
        Queue<String> checks = new ConcurrentLinkedQueue<>();
        try (FakeServer fake = server(200, check -> "", n -> n == 3, checks);
                Client client = new Client(fake.address(), TOKEN)) {
            Connections connections = client.transport.connections;
            try (Watch one = connections.watch(5_000_000_000L); Watch two = connections.watch(5_000_000_000L)) {
                Wire first = connections.take(one, true);
                Wire second = connections.take(two, true);
                for (Wire wire : List.of(first, second)) {
                    wire.send(Wire.bytes(List.of("GET /healthz HTTP/1.1", CHECK + ": " + "0".repeat(32))), new byte[0]);
                }
                isOk(first);
                isOk(second);
                connections.give(first, one);
                connections.give(second, two);
            }
            equal("connections", 2, fake.connections.get());
            fails(UNKNOWN, "write", () -> client.write(INSERT));
            client.query("a");
            equal("connections", 3, fake.connections.get());
        }
    }

    private static void isOk(Wire wire) throws Exception {
        equal("answer", "ok", new String(wire.body(wire.head(), 10), StandardCharsets.UTF_8));
    }

    /**
     * Checks when the client asks a second time: r is a right answer, b a broken connection, w a wrong value and s a
     * busy server. For ready, a busy server is an answer.
     */
    @Test
    static void sdk13_HealthAndReady() throws Exception {
        for (String test : List.of("ready r true 1", "ready br true 2", "ready bbr true 3", "ready bbbr Connection 3",
                "ready wr true 2", "ready wwr Protocol 2", "ready sr false 1", "ready bsr false 2",
                "health br true 2", "health wr true 2", "health wwr Protocol 2", "health sr true 2",
                "health sssr Busy 3")) {
            String[] parts = test.split(" ");
            Queue<String> checks = new ConcurrentLinkedQueue<>();
            FakeServer.Handler handler = (request, echo) -> {
                String check = request.header("lobster-request-check");
                checks.add(check);
                char kind = parts[1].charAt(Math.min(checks.size(), parts[1].length()) - 1);
                if (kind == 'b') {
                    return false;
                }
                String headers = line(kind == 'w' ? other(check) : check);
                return write(FakeServer.raw(echo), kind != 's' ? answer(200, "text/plain", headers, "ok")
                        : answer(503, "application/json", headers + "Retry-After: 0\r\n",
                                "{\"error\":{\"code\":\"busy\",\"message\":\"a\"}}"));
            };
            try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
                String got = "true";
                try {
                    if (parts[0].equals("ready")) {
                        got = String.valueOf(client.ready());
                    } else {
                        client.health();
                    }
                } catch (LobsterException e) {
                    got = e.getClass().getSimpleName();
                }
                equal(test, parts[2], got);
                equal(test + ": requests", Integer.valueOf(parts[3]), checks.size());
            }
        }
    }

    @Test
    static void sdk13_NoRandomValue() throws Exception {
        try (FakeServer fake = FakeServer.sending(FakeServer.json(FakeServer.SAVED));
                Client client = new Client(fake.address(), TOKEN)) {
            client.transport.random = new SecureRandom() {
                private static final long serialVersionUID = 1;

                @Override
                public void nextBytes(byte[] bytes) {
                    throw new IllegalStateException(VALUE);
                }
            };
            var error = fails(LobsterException.Config.class, "write", () -> client.write(INSERT));
            isTrue("the text", error.getMessage().contains("nothing was sent"));
            equal("requests", 0, fake.requests.get());
        }
    }
}
