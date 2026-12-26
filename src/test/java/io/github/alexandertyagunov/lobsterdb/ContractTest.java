package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.JSON_HEAD;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.ID;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.FakeServer.Request;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Appointment;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Defaults;
import io.github.alexandertyagunov.lobsterdb.Types.DryRunResult;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.History;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryEntry;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.Param;
import io.github.alexandertyagunov.lobsterdb.Types.Query;
import io.github.alexandertyagunov.lobsterdb.Types.RecordChange;
import io.github.alexandertyagunov.lobsterdb.Types.State;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

/** The tests in this file follow docs/api/README.md. */
final class ContractTest {
    static final List<Change> INSERT = List.of(Change.insert("notes", Map.of("text", VALUE)));
    static final FilePlace PLACE = new FilePlace("c", 1, "f");

    private ContractTest() {}

    private enum Marks { BOTH, HEADER, CODE, NONE }

    private record Outcome(
            int status, Marks marks, String code, Class<? extends LobsterException> write,
            Class<? extends LobsterException> read) {}

    /** The table of "When to send a request again". */
    @Test
    static void sdk13_OutcomeOfAWrite() throws Exception {
        var auth = LobsterException.Auth.class;
        var busy = LobsterException.Busy.class;
        var protocol = LobsterException.Protocol.class;
        var request = LobsterException.Request.class;
        var server = LobsterException.Server.class;
        var timeout = LobsterException.Timeout.class;
        var unknown = LobsterException.UnknownOutcome.class;
        List<Outcome> table = List.of(
                new Outcome(400, Marks.BOTH, "invalid_query", request, request),
                new Outcome(401, Marks.BOTH, "unauthorized", auth, auth),
                new Outcome(403, Marks.BOTH, "not_allowed", auth, auth),
                new Outcome(404, Marks.BOTH, "record_not_found", request, request),
                new Outcome(408, Marks.BOTH, "request_timeout", timeout, timeout),
                new Outcome(409, Marks.BOTH, "not_unique", request, request),
                new Outcome(409, Marks.BOTH, "key_reused", request, request),
                new Outcome(400, Marks.BOTH, "same_name", request, request),
                new Outcome(409, Marks.BOTH, "note_exists", LobsterException.NoteExists.class,
                        LobsterException.NoteExists.class),
                new Outcome(400, Marks.BOTH, "note_exists", request, request),
                new Outcome(403, Marks.BOTH, "owner_only", auth, auth),
                new Outcome(409, Marks.BOTH, "name_retired", request, request),
                new Outcome(422, Marks.BOTH, "too_many_renames", request, request),
                // No try had a key.
                new Outcome(409, Marks.BOTH, "saved_answer_unavailable", unknown, request),
                new Outcome(400, Marks.BOTH, "internal", unknown, request),
                new Outcome(503, Marks.BOTH, "internal", unknown, busy),
                new Outcome(507, Marks.BOTH, "internal", unknown, server),
                new Outcome(400, Marks.BOTH, "some_later_code", unknown, request),
                new Outcome(403, Marks.BOTH, "some_later_code", unknown, auth),
                new Outcome(408, Marks.BOTH, "some_later_code", unknown, timeout),
                new Outcome(409, Marks.BOTH, "some_later_code", unknown, request),
                new Outcome(429, Marks.BOTH, "some_later_code", unknown, busy),
                new Outcome(503, Marks.BOTH, "some_later_code", unknown, busy),
                new Outcome(507, Marks.BOTH, "some_later_code", unknown, server),
                new Outcome(413, Marks.BOTH, "request_too_large", request, request),
                new Outcome(421, Marks.BOTH, "wrong_host", request, request),
                new Outcome(422, Marks.BOTH, "query_timeout", request, request),
                new Outcome(422, Marks.BOTH, "write_too_large", request, request),
                new Outcome(429, Marks.BOTH, "rate_limited", busy, busy),
                new Outcome(500, Marks.BOTH, "internal", unknown, server),
                new Outcome(502, Marks.BOTH, "some_later_code", unknown, server),
                new Outcome(503, Marks.BOTH, "busy", busy, busy),
                new Outcome(507, Marks.BOTH, "disk_full", server, server),
                new Outcome(200, Marks.CODE, "busy", unknown, protocol),
                new Outcome(302, Marks.BOTH, "busy", unknown, protocol),
                new Outcome(400, Marks.NONE, "", unknown, request),
                new Outcome(400, Marks.CODE, "invalid_query", unknown, request),
                new Outcome(408, Marks.NONE, "", unknown, timeout),
                new Outcome(414, Marks.NONE, "", unknown, request),
                new Outcome(431, Marks.NONE, "", unknown, request),
                new Outcome(502, Marks.NONE, "", unknown, server),
                new Outcome(503, Marks.NONE, "", unknown, busy),
                new Outcome(503, Marks.HEADER, "", unknown, busy),
                new Outcome(503, Marks.CODE, "busy", unknown, busy),
                new Outcome(504, Marks.NONE, "", unknown, server),
                new Outcome(507, Marks.HEADER, "", unknown, server));
        for (Outcome row : table) {
            boolean hasHeader = row.marks == Marks.BOTH || row.marks == Marks.HEADER;
            boolean hasCode = row.marks == Marks.BOTH || row.marks == Marks.CODE;
            String body = hasCode
                    ? "{\"error\":{\"code\":\"" + row.code + "\",\"message\":\"" + VALUE + "\"}}" : "";
            String answer = "HTTP/1.1 " + row.status + " Some reason\r\n"
                    + (hasHeader ? "Lobster-Api-Version: 1\r\n" : "")
                    + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
            try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
                fails(row.write, row + " write", () -> client.write(INSERT));
                fails(row.write, row + " upload",
                        () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[1])));
                fails(row.write, row + " backup", client::backup);
                equal(row + ": three writes", 3, fake.requests.get());
                fails(row.read, row + " dry run", () -> client.dryRun(INSERT));
                equal(row + ": the dry run", 4, fake.requests.get());
                LobsterException error = fails(row.read, row + " read", client::describe);
                equal(row + ": code", row.marks == Marks.BOTH && row.status >= 400 ? row.code : "", error.code());
            }
        }
    }

    @Test
    static void sdk07_CodeOfAnError() throws Exception {
        for (String code : List.of(VALUE, "a b", "A", "a\\n", "a".repeat(41), "")) {
            String answer = FakeServer.answer(400, "application/json", "Lobster-Request-Id: " + code + "\r\n",
                    "{\"error\":{\"code\":\"" + code + "\"}}");
            try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
                var error = fails(LobsterException.Request.class, code, client::describe);
                equal("code and request ID of " + code, "", error.code() + error.requestId());
            }
        }
    }

    @Test
    static void sdk10_Params() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        FakeServer.Handler handler = (request, out) -> {
            got.set(request.text());
            return write(out, json(FakeServer.EMPTY_RESULT));
        };
        BigDecimal price = new BigDecimal("99.50");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("a", "x\" | drop $a");
        params.put("b", 9007199254740993L);
        params.put("c", true);
        params.put("d", null);
        params.put("e", 1.5);
        params.put("f", price);
        params.put("g", LocalDate.of(2026, 1, 31));
        params.put("h", Instant.parse("2026-01-02T03:04:05Z"));
        params.put("i", new Appointment(LocalDateTime.of(2027, 5, 3, 9, 0), "Europe/Paris"));
        params.put("j", Param.money("EUR", price));
        params.put("k", Param.link("customers", 981));
        params.put("l", Param.choice("new"));
        params.put("m", Arrays.asList("a", price, null));
        params.put("n", List.of());
        String want = """
                {"query":"t | where a = $a","params":{"a":"x\\" | drop $a","b":9007199254740993,"c":true,"d":null,\
                "e":{"type":"float","value":1.5},"f":{"type":"decimal","value":"99.5"},\
                "g":{"type":"date","value":"2026-01-31"},"h":{"type":"timestamp","value":"2026-01-02T03:04:05Z"},\
                "i":{"type":"appointment","value":"2027-05-03T09:00:00[Europe/Paris]"},\
                "j":{"type":"money EUR","value":"99.5"},"k":{"type":"link customers","value":"981"},\
                "l":{"type":"choice","value":"new"},"m":["a",{"type":"decimal","value":"99.5"},null],"n":[]},\
                "max_rows":5,"zone":"Europe/Berlin"}""";
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i <= 1000; i++) {
            many.put("p" + i, i);
        }
        Map<String, Map<String, ?>> wrong = new LinkedHashMap<>();
        wrong.put("JSON", Map.of("a", new Json("1")));
        wrong.put("record", Map.of("a", Map.of("b", VALUE)));
        wrong.put("file", Map.of("a", new NewFile("a", "", new byte[0])));
        wrong.put("other class", Map.of("a", new StringBuilder(VALUE)));
        wrong.put("list in a list", Map.of("a", List.of(List.of(1))));
        wrong.put("sign", Map.of("$a", 1));
        wrong.put("no name", Map.of("", 1));
        wrong.put("half of a pair", Map.of("a", "\ud800"));
        wrong.put("choice", Map.of("a", Param.choice("\udc00")));
        wrong.put("many", many);
        wrong.put("long list", Map.of("a", Collections.nCopies(10_001, 1)));
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            client.query(new Query("t | where a = $a", params, 5, "Europe/Berlin"));
            equal("the request", want, got.getAndSet(null));
            wrong.forEach((name, map) ->
                    fails(LobsterException.Request.class, name, () -> client.query("t", map)));
            for (String currency : List.of("eur", "EURO", "", "EU\n")) {
                fails(LobsterException.Request.class, currency, () -> Param.money(currency, price));
            }
            fails(LobsterException.Request.class, "collection", () -> Param.link("", 1));
            fails(LobsterException.Request.class, "id", () -> Param.link("c", 0));
            equal("a wrong parameter was sent", null, got.get());
        }
    }

    @Test
    static void sdk11_HeadersOfAnUpload() throws Exception {
        AtomicReference<Request> got = new AtomicReference<>();
        FakeServer.Handler handler = (request, out) -> {
            got.set(request);
            return write(out, json("{\"committed\":true,\"change\":12}"));
        };
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            byte[] content = {0, 1, (byte) 0xff};
            NewFile file = new NewFile("M\u00e4rz 2026+%2F~.pdf", "application/pdf", content);
            equal("change", 12L, client.uploadFile(new FilePlace("bills", 7, "scan"), file));
            equal("name", "M%C3%A4rz%202026%2B%252F~.pdf", got.get().header("lobster-file-name"));
            equal("type", "application/pdf", got.get().header("content-type"));
            equal("target", "/v1/file?collection=bills&id=7&field=scan", got.get().target());
            isTrue("content", Arrays.equals(content, got.get().body()));
            client.uploadFile(PLACE, new NewFile("a", "", content));
            equal("no type", "application/octet-stream", got.getAndSet(null).header("content-type"));
            for (String type : List.of("text", "a/b\r\nX: y", "a/b\u00fc", "/", "a".repeat(300) + "/b")) {
                fails(LobsterException.Request.class, "type",
                        () -> client.uploadFile(PLACE, new NewFile("a", type, content)));
            }
            equal("a wrong type was sent", null, got.get());
        }
    }

    private static final String TYPES = "\"types\":{\"orders\":{\"total\":\"money EUR\","
            + "\"customer\":\"link customers\",\"scan\":\"file\",\"n\":\"int\",\"day\":\"date\"}}";

    @Test
    static void typesOfRecords() throws Exception {
        String record = "{\"id\":\"9\",\"total\":\"24.50\",\"customer\":\"981\",\"n\":\"9007199254740993\","
                + "\"day\":\"2026-12-24\",\"new\":[1]}";
        Map<String, Object> want = Map.of("id", 9L, "total", new BigDecimal("24.50"), "customer", 981L,
                "n", 9007199254740993L, "day", LocalDate.of(2026, 12, 24), "new", new Json("[1]"));
        AtomicReference<String> answer = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(ID, answer.get())));
                Client client = Client.builder(fake.address(), TOKEN).reuseConnections(false).build()) {
            answer.set("{\"committed\":true,\"inserted_ids\":[\"9\"],\"change\":41,\"defaults\":[{\"record\":" + record
                    + ",\"collection\":\"orders\",\"id\":\"9\"}],\"defaults_complete\":false," + TYPES + "}");
            equal("write",
                    new WriteResult(List.of(OptionalLong.of(9)), 41, List.of(new Defaults("orders", 9, want)), true,
                            null, Optional.of(List.of()), Optional.of(List.of()), Optional.of(List.of()),
                            Optional.of(false), Optional.empty(), Optional.of(List.of()), Map.of(), false, ID),
                    client.write(INSERT));

            List<RecordChange> changes = List.of(
                    new RecordChange("orders", OptionalLong.of(9), State.NONE, new State(want, false)),
                    new RecordChange("orders", OptionalLong.of(8), new State(null, true),
                            new State(Collections.singletonMap("total", null), false)));
            String records = "[{\"collection\":\"orders\",\"id\":\"9\",\"before\":null,\"after\":" + record + "},"
                    + "{\"before\":\"purged\",\"after\":{\"total\":null},\"collection\":\"orders\",\"id\":\"8\"}]";
            answer.set("{\"committed\":false,\"dry_run\":true,\"more\":2,\"records\":" + records + "," + TYPES + "}");
            equal("dry run",
                    new DryRunResult(
                            changes, 2, null, Optional.of(List.of()), Optional.of(List.of()), Optional.of(List.of()),
                            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false,
                            Optional.of(List.of()), Map.of(), ID),
                    client.dryRun(INSERT));

            String entry = "\"change\":41,\"at\":\"2026-12-24T04:33:42.5Z\",\"by\":\"web\","
                    + "\"reason\":\"r\",\"records\":1";
            Instant at = Instant.parse("2026-12-24T04:33:42.5Z");
            answer.set("{\"more\":2," + entry + ",\"states\":" + records + "," + TYPES + "}");
            HistoryEntry first = new HistoryEntry(41, at, "web", "r", 0, 1, false, Optional.empty(), State.NONE,
                    State.NONE);
            equal("history of a change", new History(List.of(first), changes, 2, ID),
                    client.history(HistoryRequest.ofChange(41)));

            answer.set("{\"more\":0,\"changes\":[{" + entry + ",\"undoes\":40,\"before\":null,\"after\":" + record
                    + "}]," + TYPES + "}");
            HistoryEntry second =
                    new HistoryEntry(41, at, "web", "r", 40, 1, false, Optional.empty(), State.NONE,
                            new State(want, false));
            equal("history of a record", new History(List.of(second), List.of(), 0, ID),
                    client.history(HistoryRequest.ofRecord("orders", 9)));

            answer.set("{\"more\":0,\"changes\":[{" + entry + ",\"schema\":true}]}");
            isTrue("schema", client.history(HistoryRequest.latest(5)).changes().get(0).isSchema());

            for (String wrong : List.of("{\"total\":24.5}", "{\"n\":1}", "{\"id\":1}", "{\"id\":\"-9\"}",
                    "{\"customer\":\"-1\"}",
                    "{\"day\":\"x\"}",
                    "{\"a\":1,\"a\":2}",
                    "{\"scan\":{\"size\":1}}", "{\"scan\":{\"name\":\"\",\"size\":1}}",
                    "{\"scan\":{\"name\":\"a\",\"size\":-1}}", "[]", "\"other\"")) {
                answer.set("{\"committed\":false,\"dry_run\":true,\"more\":0," + TYPES + ",\"records\":[{"
                        + "\"collection\":\"orders\",\"id\":\"9\",\"before\":null,\"after\":" + wrong + "}]}");
                fails(LobsterException.Protocol.class, wrong, () -> client.dryRun(INSERT));
                answer.set("{\"committed\":true,\"inserted_ids\":[\"9\"]," + TYPES
                        + ",\"defaults\":[{\"collection\":\"orders\",\"id\":\"9\",\"record\":" + wrong + "}]}");
                fails(LobsterException.UnknownOutcome.class, wrong, () -> client.write(INSERT));
            }
        }
    }

    @Test
    static void requestsOfEachCall() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        String saved = json("{\"committed\":true,\"inserted_ids\":[],\"file\":\"a\",\"records\":1}");
        FakeServer.Handler handler = (request, out) -> {
            got.set(request.method() + " " + request.target() + " " + request.header("authorization") + " "
                    + request.text());
            boolean isText = request.method().equals("GET");
            return write(out, isText ? FakeServer.text("ok") : saved);
        };
        String token = " Bearer " + TOKEN + " ";
        try (FakeServer fake = new FakeServer(handler); Client client = new Client(fake.address(), TOKEN)) {
            equal("describe", "ok", client.describe());
            equal("describe", "GET /v1/describe" + token, got.get());
            client.health();
            equal("health has no token", "GET /healthz  ", got.get());
            isTrue("ready", client.ready());
            equal("ready has no token", "GET /readyz  ", got.get());
            client.backup();
            equal("backup", "POST /v1/backup" + token, got.get());
            client.write(List.of(Change.undo(4)), "why");
            equal("write", "POST /v1/write" + token
                    + "{\"changes\":[{\"op\":\"undo\",\"change\":4}],\"reason\":\"why\"}", got.get());
            fails(LobsterException.Protocol.class, "history", () -> client.history(HistoryRequest.latest(3)));
            equal("history", "POST /v1/history" + token + "{\"limit\":3}", got.get());
        }
    }

    @Test
    static void largeRequestsAreNotSent() throws Exception {
        try (FakeServer fake = FakeServer.sending(JSON_HEAD); Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Request.class, "query", () -> client.query("a".repeat(4 << 20)));
            fails(LobsterException.Request.class, "file",
                    () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[(25 << 20) + 1])));
            equal("requests", 0, fake.requests.get());
        }
    }
}
