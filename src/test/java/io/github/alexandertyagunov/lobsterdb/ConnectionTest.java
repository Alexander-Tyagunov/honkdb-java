package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.answer;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Supplier;

/** Answers that no request asked for, and defects after a write was sent. */
final class ConnectionTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;

    private static final Transport.Answer EMPTY = new Transport.Answer(null, new byte[0], false, null);

    private ConnectionTest() {}

    /** An answer to a query or to a write. The column of a result tells which request it is for. */
    private static String answerFor(String check, String name, boolean isWrite) {
        String header = check.isEmpty() ? "" : FakeServer.CHECK + ": " + check + "\r\n";
        return answer(200, "application/json", header, isWrite ? FakeServer.SAVED : "{\"columns\":[\"" + name
                + "\"],\"types\":[\"int\"],\"rows\":[],\"stats\":{\"rows\":0,\"truncated\":false}}");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Sends an answer that no request asked for, in a way that the case names. */
    private static FakeServer.Handler unrequestedAnswers(String time, String lateCheck) {
        return (request, echo) -> {
            OutputStream out = FakeServer.raw(echo);
            String check = request.header("lobster-request-check");
            boolean isFirst = request.text().contains("first");
            boolean isWrite = request.target().equals("/v1/write");
            // On the connection of the first request, each other request has a value that this test did not see before.
            String late = answerFor(switch (lateCheck) {
                case "earlier" -> isFirst ? check : firstCheck;
                case "other" -> CheckTest.other(check);
                default -> "";
            }, "late", isWrite);
            String good = answerFor(check, isFirst ? "first" : "second", isWrite);
            switch (isFirst ? time : "second " + time) {
                case "one piece" -> write(out, good + late);
                case "delayed" -> {
                    write(out, good);
                    sleep(50);
                    write(out, late);
                }
                case "second joined" -> {
                    write(out, isLateHere(out) ? late + good : good);
                }
                case "second in two pieces" -> {
                    if (isLateHere(out)) {
                        write(out, late);
                        sleep(100);
                    }
                    write(out, good);
                }
                default -> write(out, good);
            }
            if (isFirst) {
                first = out;
                firstCheck = check;
            }
            return true;
        };
    }

    /** The connection of the first request. The tests that use it run in one thread. */
    private static OutputStream first;
    private static String firstCheck = "";

    private static boolean isLateHere(OutputStream out) {
        // A socket gives the same stream each time.
        return out == first;
    }

    @Test
    static void sdk13_UnrequestedAnswers() throws Exception {
        checkUnrequestedAnswers(() -> {
            try {
                return FakeServer.listen("127.0.0.1", 0);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }, "http", "");
        TlsTest.Keys keys = new TlsTest.Keys().authority("trusted")
                .server("good", "trusted", "CN=x", "san=ip:127.0.0.1", "-1d");
        checkUnrequestedAnswers(() -> {
            try {
                return keys.listen("good");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }, "https", keys.certificate("trusted"));
    }

    private static void checkUnrequestedAnswers(Supplier<ServerSocket> listener, String scheme, String roots)
            throws Exception {
        for (String time : List.of("one piece", "delayed", "joined", "in two pieces")) {
            for (String lateCheck : List.of("earlier", "other", "no")) {
                for (boolean isWrite : new boolean[] {false, true}) {
                    check(listener.get(), scheme, roots, time, lateCheck, isWrite, true);
                }
            }
            check(listener.get(), scheme, roots, time, "earlier", false, false);
        }
    }

    private static void check(ServerSocket listener, String scheme, String roots, String time, String lateCheck,
            boolean isWrite, boolean keepsConnections) throws Exception {
        String name = scheme + ", " + time + ", " + lateCheck + " value, write " + isWrite
                + ", keeps " + keepsConnections;
        try (FakeServer fake = new FakeServer(listener, unrequestedAnswers(time, lateCheck))) {
            Client.Builder builder = Client.builder(scheme + "://127.0.0.1:" + fake.port(), TOKEN);
            if (!roots.isEmpty()) {
                builder.rootCertificates(roots.getBytes(StandardCharsets.UTF_8));
            }
            builder.reuseConnections(keepsConnections);
            try (Client client = builder.build()) {
                equal(name, List.of("first"), client.query("first").columns());
                sleep(120);
                boolean isInTheCall = time.equals("joined") || time.equals("in two pieces");
                if (isWrite && isInTheCall) {
                    fails(UNKNOWN, name, () -> client.write(INSERT));
                    equal(name + ": requests", 2, fake.requests.get());
                } else if (isWrite) {
                    equal(name, List.of(OptionalLong.of(1)), client.write(INSERT).insertedIds());
                } else {
                    equal(name, List.of("second"), client.query("second").columns());
                }
                equal(name + ": connections", isWrite && isInTheCall ? 1 : 2, fake.connections.get());
            }
        }
    }

    /** Answers with the status 200 that are not what the client waits for, after a write was sent. */
    @Test
    static void sdk13_WrongAnswersToAWrite() throws Exception {
        String deep = "[".repeat(100_000) + "]".repeat(100_000);
        List<String> answers = new ArrayList<>(List.of(
                json(FakeServer.SAVED).replace("application/json", "text/html"),
                json(FakeServer.SAVED).replace("Content-Type", "Other"), json(""), json("null"), json("[]"), json("1"),
                json("{}"), json("{\"committed\":true"), json(deep), json("{\"committed\":true,\"x\":" + deep + "}")));
        for (String member : List.of("\"committed\":1", "\"committed\":null", "\"committed\":\"true\"",
                "\"committed\":false", "\"committed\":true,\"change\":\"" + VALUE + "\"",
                "\"committed\":true,\"change\":1.5", "\"committed\":true,\"change\":-1",
                "\"committed\":true,\"change\":1e99", "\"committed\":true,\"change\":99999999999999999999",
                "\"committed\":true,\"change\":{}", "\"committed\":true,\"change\":true",
                "\"committed\":true,\"committed\":true", "\"Committed\":true", "\"committed\":true,\"Committed\":false",
                "\"committed\":true,\"CHANGE\":1")) {
            answers.add(json("{\"inserted_ids\":[\"1\"]," + member + "}"));
        }
        for (String answer : answers) {
            check(answer, true);
        }
        // These members are only in the answer to a write.
        for (String member : List.of("\"inserted_ids\":1", "\"inserted_ids\":[1]", "\"inserted_ids\":[\"x\"]",
                "\"inserted_ids\":[\"99999999999999999999\"]", "\"inserted_ids\":[null]", "\"x\":1",
                "\"inserted_ids\":[\"-1\"]", "\"inserted_ids\":[\"0\"]",
                "\"inserted_ids\":[\"1\"],\"Inserted_ids\":[\"2\"]",
                "\"Inserted_ids\":[\"1\"]",
                "\"inserted_ids\":[\"1\"],\"defaults\":7", "\"inserted_ids\":[\"1\"],\"defaults\":[1]",
                "\"inserted_ids\":[\"1\"],\"types\":[]")) {
            check(json("{\"committed\":true," + member + "}"), false);
        }
    }

    private static void check(String answer, boolean isAlsoForUploads) throws Exception {
        String name = answer.substring(answer.indexOf("\r\n\r\n"), Math.min(answer.length(), 400)).strip();
        try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
            fails(UNKNOWN, "write: " + name, () -> client.write(INSERT));
            if (isAlsoForUploads) {
                fails(UNKNOWN, "upload: " + name, () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[1])));
            }
            equal("requests", isAlsoForUploads ? 2 : 1, fake.requests.get());
        }
    }

    /** A helper that repeats after a timeout or a broken connection must not find one in the error of a write. */
    @Test
    static void sdk13_NothingToRepeatInAnUnknownOutcome() throws Exception {
        equal("parent", LobsterException.class, UNKNOWN.getSuperclass());
        equal("parent of all", RuntimeException.class, LobsterException.class.getSuperclass());
        FakeServer.Handler silent = (request, out) -> {
            sleep(1500);
            return false;
        };
        for (Tests.Call call : List.<Tests.Call>of(client -> client.write(INSERT),
                client -> client.uploadFile(PLACE, new NewFile("a", "", new byte[1])))) {
            try (FakeServer fake = new FakeServer(silent);
                    Client client = Client.builder(fake.address(), TOKEN).timeout(Duration.ofMillis(200)).build()) {
                // fails also checks that there is no cause and no suppressed error.
                var error = fails(UNKNOWN, "timeout", () -> call.run(client));
                isTrue("the text names the timeout", error.getMessage().contains("in time"));
            }
            try (FakeServer fake = new FakeServer((request, out) -> false);
                    Client client = new Client(fake.address(), TOKEN)) {
                var error = fails(UNKNOWN, "closed connection", () -> call.run(client));
                isTrue("the text names the connection", error.getMessage().contains("the connection broke"));
            }
            try (FakeServer fake = new FakeServer(silent); Client client = new Client(fake.address(), TOKEN)) {
                Thread caller = Thread.currentThread();
                Thread other = new Thread(() -> {
                    sleep(200);
                    caller.interrupt();
                });
                other.start();
                var error = fails(UNKNOWN, "interruption", () -> call.run(client));
                // This also clears the flag, so the next test in this thread does not see it.
                isTrue("the thread stays interrupted", Thread.interrupted());
                isTrue("the text names it", error.getMessage().contains("interrupted"));
                other.join();
                equal("requests", 1, fake.requests.get());
            }
        }
    }

    private static int endless(int depth) {
        return endless(depth + 1) + 1;
    }

    /** No answer of a server is known to cause these, so the test makes them itself. */
    @Test
    static void sdk13_DefectsAfterAWrite() {
        for (Supplier<Integer> defect : List.<Supplier<Integer>>of(
                () -> {
                    throw new IllegalStateException(VALUE);
                },
                () -> Integer.parseInt(VALUE), () -> Math.addExact(Integer.MAX_VALUE, 1),
                () -> new int[0][1].length + List.of(1).get(2), () -> endless(0),
                () -> {
                    throw new NoClassDefFoundError(VALUE);
                })) {
            for (String operation : List.of("write", "upload")) {
                var error = fails(UNKNOWN, operation, () -> Client.written(operation, EMPTY, answer -> defect.get()));
                equal("operation", operation, error.operation());
                fails(UNKNOWN, operation, () -> guarded(operation, false, defect));
            }
            fails(PROTOCOL, "read", () -> Client.read("query", new byte[0], defect));
            fails(PROTOCOL, "read", () -> guarded("query", true, defect));
        }
        OutOfMemoryError full = new OutOfMemoryError("test");
        Supplier<Integer> noMemory = () -> {
            throw full;
        };
        for (Tests.Action call : List.<Tests.Action>of(
                () -> Client.written("write", EMPTY, answer -> noMemory.get()),
                () -> guarded("upload", false, noMemory))) {
            try {
                call.run();
            } catch (OutOfMemoryError e) {
                isTrue("the same error", e == full);
                continue;
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            throw new AssertionError("the error was hidden");
        }
    }

    /** The part of a call from the first byte of the request to the last one of the answer. */
    private static void guarded(String operation, boolean isRead, Supplier<Integer> defect) {
        var call = new Transport.Call(
                operation, "POST", "/", new byte[0], "", "", "", "", 1, false, isRead, false, false);
        var outcome = Transport.guarded(call, () -> {
            throw new AssertionError(defect.get());
        });
        throw ((Transport.Failure) outcome).error();
    }
}
