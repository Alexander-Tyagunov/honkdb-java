package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.ID;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Schemas.Schema;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaCaller;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaCheck;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaCollection;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaComputed;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaField;
import io.github.alexandertyagunov.lobsterdb.Schemas.SchemaHistory;
import io.github.alexandertyagunov.lobsterdb.ServerTest.RealServer;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;

final class SchemasTest {
    private static final String SCHEMA = """
            {"version":"5f","zone":"Europe/Berlin","history":{"days":90},
            "caller":{"name":"website","role":"write","database_role":null},
            "collections":[{"name":"bills","access":"write","is_filtered":false,"count":1200,
            "fields":[{"name":"status","type":"choice","choices":["draft","paid"],"indexed":true,"required":true,
            "unique":false,"default":"draft"}],
            "computed":[{"name":"late","type":"bool","expression":"status = 1"}],"checks":[{"condition":"total >= 0"}],
            "unique_together":[["customer","month"]]}]}""".replace("\n", "");

    private SchemasTest() {}

    private record Good(String name, String from, String to, Predicate<Schema> isRight) {}

    static String replaceOnce(String text, String from, String to) {
        equal(from + " in the answer", 2, text.split(Pattern.quote(from), -1).length);
        return text.replace(from, to);
    }

    @Test
    static void answers() throws Exception {
        AtomicReference<String> next = new AtomicReference<>(SCHEMA);
        try (FakeServer fake = new FakeServer((request, out) -> {
            equal("request", "GET /v1/schema", request.method() + " " + request.target());
            return write(out, json(next.get()));
        }); Client client = new Client(fake.address(), TOKEN)) {
            equal("the schema", new Schema("5f", "Europe/Berlin",
                    Optional.of(new SchemaHistory(OptionalLong.of(90))), true,
                    new SchemaCaller("website", "write", Optional.empty(), false),
                    List.of(new SchemaCollection("bills", "write", false, false, OptionalLong.of(1200),
                            List.of(new SchemaField("status", "choice", List.of("draft", "paid"), true, true, false,
                                    Optional.of(new Json("\"draft\"")), Optional.empty(), Optional.empty())),
                            List.of(new SchemaComputed("late", "bool", "status = 1")),
                            List.of(new SchemaCheck("total >= 0", Optional.empty())),
                            List.of(List.of("customer", "month")))), ""), client.schema());
            for (Good test : List.of(
                    new Good("history not told", "\"history\":{\"days\":90},", "",
                            got -> got.history().isEmpty() && !got.isHistoryTold()),
                    new Good("no history", "{\"days\":90}", "null",
                            got -> got.history().isEmpty() && got.isHistoryTold()),
                    new Good("all history", "90", "null", got -> got.history().orElseThrow().days().isEmpty()),
                    new Good("default null", "\"default\":\"draft\"", "\"default\":null",
                            got -> field(got).defaultValue().orElseThrow().text().equals("null")),
                    new Good("no default", ",\"default\":\"draft\"", "", got -> field(got).defaultValue().isEmpty()),
                    new Good("filtered", "\"is_filtered\":false,\"count\":1200", "\"is_filtered\":true,\"count\":null",
                            got -> got.collections().get(0).isFiltered()
                                    && got.collections().get(0).count().isEmpty()),
                    new Good("new access", "\"access\":\"write\"", "\"access\":\"new\"",
                            got -> got.collections().get(0).access().equals("new")),
                    new Good("role of the database", "\"database_role\":null",
                            "\"database_role\":\"shop\",\"can_remember\":true",
                            got -> got.caller().equals(
                                    new SchemaCaller("website", "write", Optional.of("shop"), true))),
                    new Good("new member", "\"zone\"", "\"new\":[{\"a\":1}],\"zone\"", got -> true),
                    new Good("no optional lists",
                            ",\"checks\":[{\"condition\":\"total >= 0\"}],"
                                    + "\"unique_together\":[[\"customer\",\"month\"]]",
                            "",
                            got -> got.collections().get(0).checks().isEmpty()
                                    && got.collections().get(0).uniqueTogether().isEmpty()))) {
                next.set(replaceOnce(SCHEMA, test.from, test.to));
                isTrue(test.name, test.isRight.test(client.schema()));
            }
            for (String missing : List.of("\"version\":\"5f\",", "\"zone\":\"Europe/Berlin\",", "\"days\":90",
                    "\"name\":\"website\",", "\"role\":\"write\",", ",\"database_role\":null", "\"name\":\"bills\",",
                    "\"access\":\"write\",", "\"is_filtered\":false,", "\"count\":1200,", "\"name\":\"status\",",
                    "\"type\":\"choice\",", "\"indexed\":true,", "\"required\":true,", "\"unique\":false,",
                    "\"name\":\"late\",", "\"type\":\"bool\",", ",\"expression\":\"status = 1\"",
                    "\"condition\":\"total >= 0\"",
                    "\"computed\":[{\"name\":\"late\",\"type\":\"bool\",\"expression\":\"status = 1\"}],")) {
                next.set(replaceOnce(SCHEMA, missing, ""));
                fails(LobsterException.Protocol.class, "without " + missing, client::schema);
            }
            for (String[] change : new String[][] {{"90", "-1"}, {"1200", "\"1200\""},
                    {"\"indexed\":true", "\"indexed\":null"}, {"[\"draft\",\"paid\"]", "[\"draft\",1]"},
                    {"[[\"customer\",\"month\"]]", "[\"customer\"]"}, {"\"collections\":[", "\"collections\":[null,"},
                    {"\"zone\":", "\"zone\":\"a\",\"zone\":"}, {"\"access\":", "\"Access\":"}}) {
                next.set(replaceOnce(SCHEMA, change[0], change[1]));
                fails(LobsterException.Protocol.class, change[1], client::schema);
            }
            next.set(SCHEMA);
        }
    }

    private static SchemaField field(Schema schema) {
        return schema.collections().get(0).fields().get(0);
    }

    @Test
    static void server_Schema() throws Exception {
        try (RealServer server = new RealServer(true); Client client = server.client("admin")) {
            Schema got = client.schema();
            isTrue("the caller", got.isHistoryTold() && got.caller().role().equals("admin")
                    && !got.collections().isEmpty() && got.requestId().length() == ID.length());
            for (SchemaCollection one : got.collections()) {
                isTrue(one.name(), one.count().isPresent() && !one.fields().isEmpty() && one.access().equals("write"));
            }
        }
    }
}
