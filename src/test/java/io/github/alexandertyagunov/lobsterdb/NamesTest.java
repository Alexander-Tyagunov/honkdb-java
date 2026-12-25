package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.ContractTest.PLACE;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.ID;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.Types.State;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

/** Names that an answer has twice, records without an id, and the requests that the client repeats. */
final class NamesTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.UnknownOutcome> UNKNOWN = LobsterException.UnknownOutcome.class;
    private static final String STATS = "\"stats\":{\"rows\":0,\"truncated\":false}";
    private static final String START = "{\"columns\":[],\"types\":[],\"rows\":[],";
    private static final String TWICE = "{\"a\":1,\"a\":2}";
    private static final String ENTRY = "\"change\":1,\"at\":\"2026-12-24T04:33:42Z\",\"records\":1";

    private NamesTest() {}

    private static String result(String type, String value) {
        return "{\"columns\":[\"a\"],\"types\":[\"" + type + "\"],\"rows\":[[" + value
                + "]],\"stats\":{\"rows\":1,\"truncated\":false}}";
    }

    private static void code(String want, LobsterException error) {
        equal("the code of " + error.getMessage(), want, error.code());
    }

    @Test
    static void sdk14_RepeatedNamesInAResult() throws Exception {
        Map<String, String> twice = new LinkedHashMap<>();
        twice.put("known name", START + STATS + ",\"rows\":[]}");
        twice.put("unknown name", START + STATS + ",\"new\":1,\"new\":1}");
        twice.put("escaped name", START + STATS + ",\"new\":1,\"\\u006eew\":1}");
        twice.put("escaped known", START + STATS + ",\"\\u0072ows\":[]}");
        twice.put("in stats", START + "\"stats\":{\"rows\":0,\"truncated\":false,\"rows\":0}}");
        twice.put("unknown in stats", START + "\"stats\":{\"rows\":0,\"truncated\":false,\"new\":0,\"new\":0}}");
        twice.put("in an unknown one", START + STATS + ",\"new\":[{\"a\":{\"b\":1,\"b\":2}}]}");
        twice.put("in another member", START + STATS + ",\"records\":[" + TWICE + "]}");
        twice.put("in a wrong value", START + "\"stats\":{\"plan\":" + TWICE + ",\"rows\":0,\"truncated\":false}}");
        twice.put("in a file", result("file", "{\"name\":\"a\",\"name\":\"b\",\"size\":1}"));
        twice.put("deep in a file", result("file", "{\"name\":\"a\",\"size\":1,\"new\":" + TWICE + "}"));
        twice.put("in a new type", result("new", TWICE));
        twice.put("in a string", result("string", TWICE));
        twice.put("in a row", result("int", "1").replace("[[1]]", "[" + TWICE + "]"));
        Map<String, String> good = new LinkedHashMap<>();
        good.put("new names", START + STATS + ",\"new\":{\"a\":[{\"b\":1},{\"b\":1}]},\"New\":1}");
        good.put("twice in a json", result("json", "{\"b\":1,\"\\u0062\":2,\"c\":[{\"d\":1,\"D\":2,\"d\":3}]}"));
        good.put("new type", result("new", "{\"b\":1}"));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i <= 10_000; i++) {
            many.append(",\"n").append(i).append("\":0");
        }
        List<String> tooMany = List.of(START + STATS + many + "}",
                START + STATS + ",\"new\":{" + many.substring(1) + "}}");
        AtomicReference<String> answer = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(answer.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            twice.forEach((name, text) -> {
                answer.set(text);
                code("repeated_name", fails(PROTOCOL, name, () -> client.query("a")));
            });
            good.forEach((name, text) -> {
                answer.set(text);
                client.query("a");
            });
            answer.set(START + STATS + ",\"Rows\":[]}");
            code("", fails(PROTOCOL, "another reason", () -> client.query("a")));
            for (String text : tooMany) {
                answer.set(text);
                code("answer_too_large", fails(PROTOCOL, "too many names", () -> client.query("a")));
            }
        }
    }

    /** A value of the type json in each answer that can have one. */
    @Test
    static void sdk14_JsonKeepsRepeatedNames() throws Exception {
        Json value = new Json("{\"b\":1, \"b\":{\"c\":[1.50,1.50],\"c\":null}}");
        String types = "\"types\":{\"t\":{\"j\":\"json\"}}";
        String record = "{\"j\":" + value.text() + "}";
        String change = "{\"collection\":\"t\",\"id\":\"1\",\"before\":" + record + ",\"after\":" + record + "}";
        AtomicReference<String> answer = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(answer.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            answer.set("{\"committed\":true,\"inserted_ids\":[\"1\"]," + types
                    + ",\"defaults\":[{\"collection\":\"t\",\"id\":\"1\",\"record\":" + record + "}]}");
            equal("write", value, client.write(INSERT).defaults().get(0).record().get("j"));
            answer.set("{\"committed\":false,\"dry_run\":true,\"more\":0," + types + ",\"records\":[" + change + "]}");
            equal("dry run", value, client.dryRun(INSERT).records().get(0).after().record().get("j"));
            answer.set("{" + ENTRY + ",\"more\":0," + types + ",\"states\":[" + change + "]}");
            equal("history of a change", value,
                    client.history(HistoryRequest.ofChange(1)).records().get(0).before().record().get("j"));
            answer.set("{\"more\":0," + types + ",\"changes\":[{" + ENTRY + ",\"before\":null,\"after\":" + record
                    + "}]}");
            equal("history of a record", value,
                    client.history(HistoryRequest.ofRecord("t", 1)).changes().get(0).after().record().get("j"));
        }
    }

    @Test
    static void sdk14_RepeatedNamesInOtherAnswers() throws Exception {
        AtomicReference<String> answer = new AtomicReference<>();
        String saved = "{\"committed\":true,\"inserted_ids\":[\"1\"],";
        String dry = "{\"committed\":false,\"dry_run\":true,\"more\":0,";
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(answer.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            for (String text : List.of(saved + "\"committed\":true}", saved + "\"triggers\":[" + TWICE + "]}",
                    saved + "\"types\":{\"t\":{\"a\":\"int\",\"a\":\"int\"}}}",
                    saved + "\"types\":{\"t\":{},\"t\":{}}}",
                    saved + "\"defaults\":[{\"collection\":\"t\",\"id\":\"1\",\"id\":\"1\",\"record\":{}}]}",
                    saved + "\"defaults\":[{\"collection\":\"t\",\"id\":\"1\",\"record\":" + TWICE + "}]}")) {
                answer.set(text);
                code("repeated_name", fails(UNKNOWN, text, () -> client.write(INSERT)));
            }
            answer.set("{\"committed\":true,\"change\":1,\"change\":1}");
            code("repeated_name", fails(UNKNOWN, "upload",
                    () -> client.uploadFile(PLACE, new NewFile("a", "", new byte[1]))));
            answer.set("{\"file\":\"a\",\"file\":\"a\",\"records\":1}");
            code("repeated_name", fails(UNKNOWN, "backup", client::backup));
            for (String text : List.of(dry + "\"records\":[],\"triggers\":[" + TWICE + "]}",
                    dry + "\"records\":[{\"collection\":\"t\",\"id\":\"1\",\"before\":null,\"after\":" + TWICE + "}]}",
                    dry + "\"records\":[{\"collection\":\"t\",\"id\":\"1\",\"id\":\"1\",\"before\":null,"
                            + "\"after\":null}]}")) {
                answer.set(text);
                code("repeated_name", fails(PROTOCOL, text, () -> client.dryRun(INSERT)));
            }
            for (String text : List.of("{\"more\":0,\"changes\":[],\"states\":[" + TWICE + "]}",
                    "{\"more\":0,\"changes\":[" + TWICE + "]}",
                    "{\"more\":0,\"changes\":[{" + ENTRY + ",\"states\":" + TWICE + "}]}")) {
                answer.set(text);
                code("repeated_name", fails(PROTOCOL, text, () -> client.history(HistoryRequest.latest(1))));
            }
            for (String text : List.of("{" + ENTRY + ",\"more\":0,\"states\":[],\"changes\":[" + TWICE + "]}",
                    "{" + ENTRY + ",\"more\":0,\"states\":[" + TWICE + "]}")) {
                answer.set(text);
                code("repeated_name", fails(PROTOCOL, text, () -> client.history(HistoryRequest.ofChange(1))));
            }
        }
    }

    @Test
    static void sdk14_RepeatedNamesInAnError() throws Exception {
        for (int status : List.of(400, 409, 503)) {
            for (String body : List.of("{\"error\":{\"code\":\"internal\",\"code\":\"not_unique\"}}",
                    "{\"error\":{\"code\":\"internal\",\"\\u0063ode\":\"not_unique\"}}",
                    "{\"error\":{\"code\":\"not_unique\",\"new\":" + TWICE + "}}",
                    "{\"error\":{\"code\":\"not_unique\"},\"error\":{\"code\":\"internal\"}}",
                    "{\"error\":{\"code\":\"not_unique\"},\"new\":[" + TWICE + "]}",
                    // These two names are different, but another program could take the second one for the code.
                    "{\"error\":{\"code\":\"internal\",\"Code\":\"not_unique\"}}")) {
                boolean isTwice = !body.contains("Code");
                String headers = "Lobster-Request-Id: " + ID + "\r\nRetry-After: 0\r\n";
                try (FakeServer fake = FakeServer.sending(FakeServer.answer(status, "application/json", headers, body));
                        Client client = Client.builder(fake.address(), TOKEN).reuseConnections(false).build()) {
                    code(isTwice ? "repeated_name" : "", fails(UNKNOWN, body, () -> client.write(INSERT)));
                    if (isTwice) {
                        fake.requests.set(0);
                        LobsterException error = fails(PROTOCOL, body, client::describe);
                        equal("facts", status + " repeated_name " + ID,
                                error.status() + " " + error.code() + " " + error.requestId());
                        equal("requests", 1, fake.requests.get());
                    }
                }
            }
        }
    }

    /** Each status that is not 200, with and without the header. */
    @Test
    static void sdk13_WhenAReadIsRepeated() throws Exception {
        String now = "Retry-After: 0\r\n";
        Map<String, Integer> table = new LinkedHashMap<>();
        for (int status : List.of(429, 503)) {
            table.put(status + " " + now, 3);
            for (String wrong : List.of("", "Retry-After: \r\n", "Retry-After: -1\r\n", "Retry-After: soon\r\n",
                    now + now, "Retry-After: Thu, 24 Dec 2026 00:00:00 GMT\r\n")) {
                table.put(status + " " + wrong, 1);
            }
        }
        for (int status : List.of(400, 408, 409, 500, 502, 504, 507)) {
            table.put(status + " " + now, 1);
            table.put(status + " ", 1);
        }
        for (Map.Entry<String, Integer> row : table.entrySet()) {
            String[] parts = row.getKey().split(" ", 2);
            String answer = "HTTP/1.1 " + parts[0] + " Some reason\r\n" + parts[1] + "Content-Length: 0\r\n\r\n";
            try (FakeServer fake = FakeServer.sending(answer); Client client = new Client(fake.address(), TOKEN)) {
                try {
                    client.describe();
                    throw new AssertionError(row.getKey() + ": there is no error");
                } catch (LobsterException e) {
                    equal(row.getKey(), row.getValue(), fake.requests.get());
                }
            }
        }
        try (FakeServer fake = new FakeServer((request, out) -> false);
                Client client = new Client(fake.address(), TOKEN)) {
            fails(LobsterException.Connection.class, "broken connection", client::describe);
            equal("requests after a broken connection", 3, fake.requests.get());
        }
    }

    @Test
    static void dryRunWithoutAnId() throws Exception {
        AtomicReference<String> answer = new AtomicReference<>();
        String dry = "{\"committed\":false,\"dry_run\":true,\"more\":0,\"types\":{},\"records\":[";
        String added = "{\"collection\":\"a\",\"before\":null,\"after\":{}}";
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(answer.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            answer.set(dry + added + ",{\"collection\":\"a\",\"id\":\"7\",\"before\":{},\"after\":null}]}");
            var records = client.dryRun(INSERT).records();
            equal("ids", List.of(OptionalLong.empty(), OptionalLong.of(7)),
                    List.of(records.get(0).id(), records.get(1).id()));
            isTrue("the new record", records.get(0).before().equals(State.NONE)
                    && records.get(0).toString().equals("RecordChange(new)"));
            for (String wrong : List.of("{\"collection\":\"a\",\"before\":{},\"after\":{}}",
                    "{\"collection\":\"a\",\"before\":\"purged\",\"after\":{}}",
                    "{\"collection\":\"a\",\"id\":null,\"before\":null,\"after\":{}}",
                    "{\"collection\":\"a\",\"id\":\"0\",\"before\":null,\"after\":{}}")) {
                answer.set(dry + wrong + "]}");
                fails(PROTOCOL, wrong, () -> client.dryRun(INSERT));
            }
            answer.set("{" + ENTRY + ",\"more\":0,\"states\":[" + added + "]}");
            fails(PROTOCOL, "history", () -> client.history(HistoryRequest.ofChange(1)));
        }
    }
}
