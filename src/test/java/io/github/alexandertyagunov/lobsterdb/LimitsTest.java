package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryRequest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Answers of the right form that are over one limit of the client. */
final class LimitsTest {
    private static final String ENTRY = "\"change\":1,\"at\":\"2026-12-24T04:33:42Z\",\"records\":1";
    private static final String RECORD = "{\"collection\":\"t\",\"id\":\"1\",\"before\":null,\"after\":{}}";
    private static final String DRY = "{\"committed\":false,\"dry_run\":true,\"more\":0,";
    private static final String SAVED = "{\"committed\":true,\"inserted_ids\":[\"1\"],";
    private static final String ADVICE = ". Ask for fewer rows, fields or entries";

    private LimitsTest() {}

    private record Row(String name, String answer, Consumer<Client> call, String want) {}

    private static String times(String text, int count) {
        return count == 0 ? "" : text + ("," + text).repeat(count - 1);
    }

    private static String table(int columns, int rows) {
        return "{\"columns\":[" + times("\"a\"", columns) + "],\"types\":[" + times("\"int\"", columns)
                + "],\"rows\":[],\"stats\":{\"rows\":" + rows + ",\"truncated\":false}}";
    }

    private static String members(String start, int count, String value) {
        return IntStream.range(0, count).mapToObj(i -> "\"" + start + i + "\":" + value)
                .collect(Collectors.joining(",", "{", "}"));
    }

    private static LobsterException fail(String name, Client client, Consumer<Client> call) {
        try {
            call.accept(client);
        } catch (LobsterException e) {
            return e;
        }
        throw new AssertionError(name + ": no error");
    }

    @Test
    static void sdk13_AnswersOverALimit() throws Exception {
        Consumer<Client> query = client -> client.query("a");
        Consumer<Client> history = client -> client.history(HistoryRequest.latest(1));
        Consumer<Client> change = client -> client.history(HistoryRequest.ofChange(1));
        Consumer<Client> dryRun = client -> client.dryRun(INSERT);
        Consumer<Client> write = client -> client.write(INSERT);
        String object = members("", 10_001, "0");
        String fields = "\"types\":" + members("c", 101, members("", 10_000, "\"\""));
        String tooManyFields = "field values for this client (limit 1,000,000)";
        String tooManyNames = "names in an object for this client (limit 10,000)";
        List<Row> rows = List.of(
                new Row("rows", table(0, 100_001), query, "rows for this client (limit 100,000)" + ADVICE),
                new Row("values", table(41, 100_000), query, "values for this client (limit 4,000,000)" + ADVICE),
                new Row("columns", table(10_001, 0), query, "columns for this client (limit 10,000)" + ADVICE),
                new Row("names", "{\"new\":" + object + "," + table(0, 0).substring(1), query, tooManyNames + ADVICE),
                new Row("entries", "{\"more\":0,\"changes\":[" + times("{" + ENTRY + "}", 10_001) + "]}", history,
                        "history entries for this client (limit 10,000)" + ADVICE),
                new Row("records of a change", "{" + ENTRY + ",\"more\":0,\"states\":[" + times(RECORD, 10_001) + "]}",
                        change, "records for this client (limit 10,000)" + ADVICE),
                new Row("records of a dry run", DRY + "\"records\":[" + times(RECORD, 10_001) + "]}", dryRun,
                        "records for this client (limit 10,000)" + ADVICE),
                new Row("fields of a history", "{\"more\":0,\"changes\":[]," + fields + "}", history,
                        tooManyFields + ADVICE),
                new Row("fields of a dry run", DRY + "\"records\":[]," + fields + "}", dryRun, tooManyFields + ADVICE),
                new Row("fields of a write", SAVED + fields + "}", write, tooManyFields),
                new Row("roles of a dry run", DRY + "\"records\":[],\"added_fields\":[{\"collection\":\"a\","
                        + "\"field\":\"b\",\"filled\":0,\"visible_to_roles\":[" + times("\"r\"", 1_000_001) + "]}]}",
                        dryRun, tooManyFields + ADVICE),
                new Row("schema changes", "{\"version\":\"1\",\"schema_changes\":[" + times("\"a\"", 10_001) + "]}",
                        Client::info, "schema changes for this client (limit 10,000)"),
                // Nothing shows that this was a dry run, so the program must look at the data and not ask for less.
                new Row("names in a dry run after a write", DRY + "\"new\":" + object + "}", dryRun, tooManyNames),
                new Row("names after a write", SAVED + "\"triggers\":" + object + "}", write, tooManyNames));
        AtomicReference<String> answer = new AtomicReference<>();
        FakeServer.Handler handler = (request, out) -> FakeServer.write(out, FakeServer.json(answer.get()));
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = new Client(fake.address(), TOKEN)) {
            for (Row row : rows) {
                answer.set(row.answer);
                check(row.name, fail(row.name, client, row.call), row.name.endsWith(" write"),
                        "the answer has too many " + row.want);
            }
            // These are not answers over a limit: the rows and ids do not fit the rest, or there are too many levels.
            String nested = "[".repeat(131) + "]".repeat(131);
            Map<String, Consumer<Client>> other = Map.of(
                    table(0, 1).replace("\"rows\":[]", "\"rows\":[[],[]]"), query,
                    "{\"new\":" + nested + "," + table(0, 0).substring(1), query,
                    "{\"committed\":true,\"inserted_ids\":[\"1\",\"2\"]}", write);
            other.forEach((text, call) -> {
                answer.set(text);
                equal("the code", "", fail("another reason", client, call).code());
            });
            answer.set(" ".repeat((17 << 20) + 1));
            String tooLarge = "the answer is too large for this client (limit 17 MiB)";
            check("17 MiB and a byte", fail("size", client, query), false, tooLarge);
            check("the same for a write", fail("size", client, write), true, tooLarge);
        }
    }

    private static void check(String name, LobsterException error, boolean isWrite, String text) {
        equal(name, isWrite ? LobsterException.UnknownOutcome.class : LobsterException.Protocol.class,
                error.getClass());
        equal(name, "answer_too_large", error.code());
        isTrue(name + ": " + error.getMessage(), error.getMessage().endsWith(text));
    }

    @Test
    static void onlyTheVersionOfTheSchemaDiffers() {
        String first = "{\"version\":\"5f2c\",\"zone\":\"UTC\",\"collections\":[]}";
        String another = first.replace("5f2c", "9e3f");
        isTrue("the version of the schema counts", isSame("/v1/schema", first, another));
        isTrue("the version of another answer does not count", !isSame("/v1/info", first, another));
        for (String text : List.of(first.replace("UTC", "GMT"), first.replace("[]", "[{\"name\":\"secrets\"}]"),
                first.replace("\"version\":\"5f2c\",", ""), first.replace("5f2c", ""))) {
            isTrue(text + " is the same", !isSame("/v1/schema", first, text));
        }
    }

    private static boolean isSame(String path, String a, String b) {
        Map<String, Object> one = Map.of("path", path);
        return Cases.withoutVersion(one, new Cases.Got(200, Map.of(), a))
                .equals(Cases.withoutVersion(one, new Cases.Got(200, Map.of(), b)));
    }
}
