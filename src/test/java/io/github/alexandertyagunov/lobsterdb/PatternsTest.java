package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.Patterns.PatternColumn;
import io.github.alexandertyagunov.lobsterdb.Patterns.PatternExample;
import io.github.alexandertyagunov.lobsterdb.Patterns.PatternFit;
import io.github.alexandertyagunov.lobsterdb.Patterns.PatternPart;
import io.github.alexandertyagunov.lobsterdb.Patterns.PatternRequest;
import io.github.alexandertyagunov.lobsterdb.Patterns.PatternResult;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

final class PatternsTest {
    private static final Class<LobsterException.Protocol> PROTOCOL = LobsterException.Protocol.class;
    private static final Class<LobsterException.Request> REQUEST = LobsterException.Request.class;
    private static final PatternRequest PATTERN = new PatternRequest("\u00e9");

    private PatternsTest() {}

    @Test
    static void requests() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (FakeServer fake = new FakeServer((request, out) -> {
            got.set(request.target() + " " + request.text());
            return write(out, json("{\"parts\":[],\"values\":[]}"));
        }); Client client = new Client(fake.address(), TOKEN)) {
            equal("the field", Optional.empty(), client.tryPattern(new PatternRequest("\\d")).column());
            equal("sent", "/v1/pattern {\"pattern\":\"\\\\d\",\"values\":[]}", got.getAndSet(null));
            for (String name : Arrays.asList(null, "", " ")) {
                fails(REQUEST, "a collection", () -> PATTERN.field(name, "a"));
                fails(REQUEST, "a field", () -> PATTERN.field("a", name));
            }
            fails(REQUEST, "no pattern", () -> new PatternRequest(null));
            fails(REQUEST, "no texts", () -> PATTERN.values(null));
            fails(REQUEST, "no text", () -> PATTERN.values(Arrays.asList("a", null)));
            fails(REQUEST, "half a character", () -> client.tryPattern(PATTERN.values(List.of("\ud800"))));
            equal("a wrong request was sent", null, got.get());
        }
    }

    @Test
    static void answers() throws Exception {
        String part = "{\"start\":0,\"end\":2,\"level\":1,\"text\":\"b\",\"new\":1}";
        String values = "{\"fits\":true},{\"fits\":false},{\"fits\":false,\"stops_at\":4}";
        String column = "{\"fits\":1,\"breaks\":2,\"empty\":3,\"examples\":[{\"id\":\"5\",\"value\":\"c\",\"cut\":true,"
                + "\"fits\":false,\"stops_at\":300}],\"condition\":\"d\"}";
        String good = "{\"parts\":[" + part + "],\"values\":[" + values + "],\"column\":" + column + "}";
        AtomicReference<String> next = new AtomicReference<>(good);
        PatternRequest texts = PATTERN.values(List.of("a", "b", "\u00e9\u00e9"));
        PatternRequest all = texts.field("a", "b");
        OptionalLong none = OptionalLong.empty();
        try (FakeServer fake = new FakeServer((request, out) -> write(out, json(next.get())));
                Client client = new Client(fake.address(), TOKEN)) {
            PatternResult got = client.tryPattern(all);
            PatternExample example = new PatternExample(5, "c", true, false, OptionalLong.of(300));
            isTrue("the result", got.equals(new PatternResult(List.of(new PatternPart(0, 2, 1, "b")),
                    List.of(new PatternFit(true, none), new PatternFit(false, none),
                            new PatternFit(false, OptionalLong.of(4))),
                    Optional.of(new PatternColumn(1, 2, 3, List.of(example), "d")), got.requestId())));
            fails(PROTOCOL, "a field without a question", () -> client.tryPattern(texts));
            for (String[] change : new String[][] {{",\"column\":" + column, ""}, {column, "null"}, {part, "1"},
                    {"\"parts\":[" + part + "],", ""}, {"\"start\":0", "\"start\":-1"}, {"\"start\":0", "\"start\":3"},
                    {"\"end\":2", "\"end\":3"}, {"\"level\":1,", ""}, {"\"text\":\"b\"", "\"text\":null"},
                    {values, "{\"fits\":true}"}, {values, values + ",{\"fits\":true}"}, {"{\"fits\":true}", "{}"},
                    {"{\"fits\":true}", "{\"fits\":true,\"stops_at\":0}"}, {"\"stops_at\":4", "\"stops_at\":5"},
                    {"\"stops_at\":4", "\"stops_at\":-1"}, {"\"stops_at\":4", "\"stops_at\":null"},
                    {"\"stops_at\":4", "\"stops_at\":\"4\""}, {"\"stops_at\":4", "\"Stops_at\":4"},
                    {"\"breaks\":2,", ""}, {"\"empty\":3", "\"empty\":-3"}, {"\"id\":\"5\"", "\"id\":\"0\""},
                    {"\"cut\":true,", ""}, {"\"value\":\"c\",", ""}, {",\"condition\":\"d\"", ""},
                    {"\"examples\":[", "\"more\":["}}) {
                next.set(good.replace(change[0], change[1]));
                isTrue(change[0] + " is not in the answer", !next.get().equals(good));
                fails(PROTOCOL, change[1] + " and not " + change[0], () -> client.tryPattern(all));
            }
        }
    }
}
