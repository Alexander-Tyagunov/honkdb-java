package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Loads.LoadOptions;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Query;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class ExportTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.Server> SERVER = LobsterException.Server.class;
    private static final Class<LobsterException.Timeout> TIMEOUT = LobsterException.Timeout.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final String HEAD =
            "HTTP/1.1 200 OK\r\nLobster-Api-Version: 1\r\nContent-Type: application/x-ndjson\r\n";
    private static final String FIRST = "{\"columns\":[\"id\",\"total\"],\"types\":[\"int\",\"decimal\"]}\n";
    private static final String ROWS = "[\"9007199254740993\",\"1.50\"]\n[\"2\",null]\n";
    private static final String END = "{\"end\":true,\"rows\":2}\n";
    private static final String GOOD = FIRST + ROWS + END;
    private static final int PLACES = 64;

    private ExportTest() {}

    private static String chunked(String... parts) {
        StringBuilder text = new StringBuilder(HEAD + "Transfer-Encoding: chunked\r\n\r\n");
        for (String part : parts) {
            text.append(Integer.toHexString(part.length())).append("\r\n").append(part).append("\r\n");
        }
        return text.toString();
    }

    private static String whole(String text) {
        return chunked(text) + "0\r\n\r\n";
    }

    private static List<List<Object>> rows(Client client) {
        List<List<Object>> rows = new ArrayList<>();
        try (Export export = client.export("a")) {
            for (var row = export.next(); row.isPresent(); row = export.next()) {
                rows.add(row.get());
            }
        } finally {
            equal("free places", PLACES, client.transport.connections.places.availablePermits());
        }
        return rows;
    }

    @Test
    static void rows() throws Exception {
        AtomicReference<String> next = new AtomicReference<>(whole(GOOD));
        try (FakeServer fake = new FakeServer((request, out) -> {
            equal("request", "POST /v1/export {\"query\":\"a\"}",
                    request.method() + " " + request.target() + " " + request.text());
            return write(out, next.get());
        }); Client client = new Client(fake.address(), TOKEN)) {
            List<List<Object>> want =
                    List.of(List.of(9007199254740993L, new BigDecimal("1.50")), Arrays.asList(2L, null));
            equal("rows", want, rows(client));
            equal("rows", want, rows(client));
            equal("one connection after a normal end", 1, fake.connections.get());
            Export export = client.export("a");
            equal("columns", List.of("id", "total"), export.columns());
            equal("types", List.of("int", "decimal"), export.types());
            while (export.next().isPresent()) {
                isTrue("a place is in use", client.transport.connections.places.availablePermits() == PLACES - 1);
            }
            fails(REQUEST, "after the end", export::next);
            export.close();
            fails(REQUEST, "maxRows", () -> client.export(new Query("a", Map.of(), 1, "")));

            String failed = "{\"error\":{\"code\":\"invalid_query\",\"message\":\"" + VALUE + "\"}}\n";
            for (String[] wrong : new String[][] {
                    {"few rows", FIRST + ROWS + "{\"end\":true,\"rows\":3}\n"},
                    {"many rows", FIRST + ROWS + "{\"end\":true,\"rows\":1}\n"},
                    {"no end line", FIRST + ROWS}, {"an open last line", GOOD.stripTrailing()},
                    {"no number", FIRST + ROWS + "{\"end\":true}\n"},
                    {"not the end", FIRST + ROWS + "{\"end\":false,\"rows\":2}\n"},
                    {"a row after the end", GOOD + "[\"3\",null]\n"}, {"a line break after the end", GOOD + "\n"},
                    {"an empty line", FIRST + "\n" + ROWS + END}, {"a short row", FIRST + "[\"1\"]\n" + END},
                    {"a long row", FIRST + "[\"1\",null,null]\n" + END}, {"no JSON", FIRST + "[\"1\",null\n" + END},
                    {"a wrong value", FIRST + "[\"a\",null]\n" + END}, {"no head", ROWS + END},
                    {"other types", "{\"columns\":[\"id\"],\"types\":[]}\n" + END}}) {
                next.set(whole(wrong[1]));
                equal(wrong[0], "", fails(PROTOCOL, wrong[0], () -> rows(client)).code());
            }
            next.set(whole(FIRST + "[\"1\",\"" + "1".repeat(9 << 20) + "\"]\n"));
            equal("a large row", "answer_too_large", fails(PROTOCOL, "a large row", () -> rows(client)).code());
            for (String text : List.of(FIRST + ROWS + failed, FIRST + failed)) {
                next.set(whole(text));
                LobsterException error = fails(SERVER, "an error line", () -> rows(client));
                equal("the error", List.of("invalid_query", 0, VALUE),
                        List.of(error.code(), error.status(), error.serverMessage()));
            }
            next.set(HEAD + "Connection: close\r\n\r\n" + GOOD);
            fails(PROTOCOL, "neither chunks nor a length", () -> rows(client));
        }
    }

    /** An export that ends after any byte but the last is an error, in a body with chunks and in one with a length. */
    @Test
    static void cut() throws Exception {
        AtomicReference<String> next = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> !write(out, next.get()));
                Client client = new Client(fake.address(), TOKEN)) {
            for (String all : List.of(chunked(FIRST, ROWS, END) + "0\r\n\r\n",
                    HEAD + "Content-Length: " + GOOD.length() + "\r\n\r\n" + GOOD)) {
                next.set(all);
                equal("rows", 2, rows(client).size());
                // Before the first line is complete, the client tries again, with a pause.
                for (int end = all.indexOf(FIRST) + FIRST.length(); end < all.length(); end++) {
                    next.set(all.substring(0, end));
                    fails(LobsterException.Connection.class, "after " + end + " bytes", () -> rows(client));
                }
            }
        }
    }

    @Test
    static void tries() throws Exception {
        AtomicInteger tries = new AtomicInteger();
        try (FakeServer fake = new FakeServer((request, out) -> tries.incrementAndGet() == 1
                ? !write(out, chunked(FIRST.substring(0, 9))) : write(out, whole(GOOD)));
                Client client = new Client(fake.address(), TOKEN)) {
            equal("rows", 2, rows(client).size());
            equal("tries", 2, tries.get());
        }
        try (FakeServer fake = new FakeServer((request, out) -> !write(out, chunked(FIRST + ROWS)));
                Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Connection.class, "cut after rows", () -> rows(client));
            equal("tries after a row", 1, fake.requests.get());
        }
    }

    /** Sends rows until the client closes the connection. */
    private static FakeServer endless(long pause) throws IOException {
        return new FakeServer((request, out) -> {
            write(out, chunked(FIRST));
            while (true) {
                pause(pause);
                write(out, "b\r\n[\"1\",null]\n\r\n");
            }
        });
    }

    private static void pause(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IOException();
        }
    }

    @Test
    static void stopsAndTimes() throws Exception {
        try (FakeServer fake = endless(0); Client client = new Client(fake.address(), TOKEN)) {
            Export export = client.export("a");
            equal("row", 1L, export.next().orElseThrow().get(0));
            export.close();
            export.close();
            isTrue("the connection is closed", fake.ended.tryAcquire(5, TimeUnit.SECONDS));
            equal("free places", PLACES, client.transport.connections.places.availablePermits());
            fails(REQUEST, "after close", export::next);

            Thread.currentThread().interrupt();
            fails(TIMEOUT, "an interruption before", () -> rows(client));
            isTrue("the interruption stays", Thread.interrupted());
            try (Export other = client.export("a")) {
                other.next();
                Thread.currentThread().interrupt();
                fails(TIMEOUT, "an interruption", () -> {
                    while (other.next().isPresent()) {
                        Thread.onSpinWait();
                    }
                });
                isTrue("the interruption stays", Thread.interrupted());
            }
        }
        try (FakeServer fake = endless(20); Client client = new Client(fake.address(), TOKEN)) {
            client.transport.exportLimit = Duration.ofMillis(300).toNanos();
            fails(TIMEOUT, "the time of the export", () -> rows(client));
            isTrue("the connection is closed", fake.ended.tryAcquire(5, TimeUnit.SECONDS));

            // A program that forgets the export gets the place back.
            Export forgotten = client.export("a");
            isTrue("the connection is closed", fake.ended.tryAcquire(5, TimeUnit.SECONDS));
            for (int i = 0; i < 100 && client.transport.connections.places.availablePermits() < PLACES; i++) {
                Thread.sleep(20);
            }
            equal("free places", PLACES, client.transport.connections.places.availablePermits());
            fails(TIMEOUT, "a forgotten export", () -> {
                while (forgotten.next().isPresent()) {
                    Thread.onSpinWait();
                }
            });
        }
    }

    /** The time limit of a call is not the one of an export, and the server can send it one byte at a time. */
    @Test
    static void slow() throws Exception {
        try (FakeServer fake = new FakeServer((request, out) -> {
            String all = chunked(FIRST, ROWS, END) + "0\r\n\r\n";
            int body = all.indexOf("\r\n\r\n") + 4;
            write(out, all.substring(0, body));
            for (int i = body; i < all.length(); i++) {
                write(out, all.substring(i, i + 1));
                pause(1);
            }
            return true;
        }); Client client = Client.builder(fake.address(), TOKEN).timeout(Duration.ofMillis(100)).build()) {
            equal("rows", 2, rows(client).size());
        }
    }

    @Test
    static void memory() throws Exception {
        int count = 200_000;
        String row = "[\"1\",\"" + "7".repeat(1000) + "\"]\n";
        try (FakeServer fake = new FakeServer((request, out) -> {
            String first = "{\"columns\":[\"id\",\"text\"],\"types\":[\"int\",\"string\"]}\n";
            String last = "{\"end\":true,\"rows\":" + count + "}\n";
            long length = first.length() + (long) count * row.length() + last.length();
            write(out, HEAD + "Content-Length: " + length + "\r\n\r\n" + first);
            OutputStream raw = FakeServer.raw(out);
            byte[] many = row.repeat(100).getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < count / 100; i++) {
                raw.write(many);
            }
            return write(raw, last);
        }); Client client = new Client(fake.address(), TOKEN); Export export = client.export("a")) {
            int rows = 0;
            long most = 0;
            for (var next = export.next(); next.isPresent(); next = export.next()) {
                if (++rows % 50_000 == 0) {
                    System.gc();
                    most = Math.max(most, Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
                }
            }
            equal("rows", count, rows);
            isTrue("the client keeps " + (most >> 20) + " MiB", most < 100L << 20);
        }
    }

    @Test
    static void server_Export() throws Exception {
        try (RealServer server = new RealServer(); Client client = server.client("write")) {
            int count = 50_000;
            List<Change> changes = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                changes.add(Change.insert("notes", Map.of("n", i)).ref("n" + i));
            }
            equal("ids", count, client.load(changes, new LoadOptions().create(Map.of("collection", "notes",
                    "fields", List.of(Map.of("name", "n", "type", "int"))))).refs().orElseThrow().size());
            try (Export export = client.export("notes | sort id | select n")) {
                for (long i = 0; i < count; i++) {
                    equal("row", Optional.of(List.of(i)), export.next());
                }
                equal("the end", Optional.empty(), export.next());
            }
            // The slot of the token is free again after a loop that stops.
            for (int i = 0; i < 3; i++) {
                try (Export export = client.export("notes")) {
                    export.next();
                }
            }
            equal("code", "unknown_name", fails(REQUEST, "unknown", () -> client.export("nothing")).code());
        }
    }
}
