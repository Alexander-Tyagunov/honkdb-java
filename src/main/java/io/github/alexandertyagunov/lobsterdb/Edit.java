package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Facts;
import io.github.alexandertyagunov.lobsterdb.LobsterException.ServerText;
import io.github.alexandertyagunov.lobsterdb.Transport.Answer;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.EditFunction;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.Query;
import io.github.alexandertyagunov.lobsterdb.Types.Result;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import io.github.alexandertyagunov.lobsterdb.WriteKeys.Moment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** One call of {@link Client#edit}: it reads, calls the function, writes, and starts again after a change. */
final class Edit {
    private static final int MAX_RUNS = 5;
    /** The longest time before the second run. It doubles for each later one. */
    private static final long FIRST_WAIT = TimeUnit.MILLISECONDS.toNanos(20);
    /** The limit of the server for the bytes of a name. */
    private static final int MAX_NAME = 100;
    /** The types whose values the server compares. */
    private static final Set<String> KINDS = Set.of("int", "link", "float", "decimal", "money", "bool", "string",
            "choice", "date", "timestamp", "appointment");
    /** These are constants or operators in a query, in upper and lower case. */
    private static final Set<String> VALUE_WORDS = Set.of("not", "true", "false", "null");
    /** A query cannot start with these words of SQL. */
    private static final Set<String> SQL = Set.of("select", "from");

    private final Client client;
    private final String collection;
    private final long id;
    private final List<String> fields;
    private final Query query;
    private final long end;
    private final Moment start;

    /** What a run read. Each expected value is the JSON of the answer, so it goes back without a change. */
    private record Old(RecordView record, Map<String, Object> expected) {
        @Override
        public String toString() {
            return "Old";
        }
    }

    Edit(Client client, String collection, long id, List<String> fields) {
        this.client = client;
        this.collection = collection;
        this.id = id;
        // The function could change the list of the caller.
        this.fields = new ArrayList<>(fields);
        query = query(collection, id, this.fields);
        start = client.keys.clock.get();
        end = System.nanoTime() + client.transport.callLimit;
    }

    <E extends Exception> Optional<WriteResult> run(EditFunction<E> change, String reason) throws E {
        for (int run = 1; ; run++) {
            Old old = read();
            Map<String, ?> returned = change.apply(old.record);
            if (returned == null || returned.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> values = new LinkedHashMap<>(returned);
            if (!new HashSet<>(fields).containsAll(values.keySet())) {
                throw refuse("the function returned a field that is not in the list of this edit");
            }
            checkTime();
            // Each run is a new write with a new body, so it also has a new key.
            List<Change> changes = List.of(Change.update(collection, id, values).expecting(old.expected));
            try {
                return Optional.of(client.write(changes, reason, left(), start));
            } catch (LobsterException.RecordChanged e) {
                // This class is only for a complete answer that nothing was saved.
                if (run == MAX_RUNS) {
                    throw e;
                }
            } catch (LobsterException e) {
                throw e.withNothingSaved();
            }
            pause(ThreadLocalRandom.current().nextLong(FIRST_WAIT << (run - 1)));
        }
    }

    private long left() {
        return Math.max(0, end - System.nanoTime());
    }

    /** Throws an error when the time is over or the thread is interrupted, and no write is open. */
    private void checkTime() {
        boolean isInterrupted = Thread.currentThread().isInterrupted();
        if (isInterrupted || left() == 0) {
            throw new LobsterException.Timeout(Facts.of("edit"),
                    isInterrupted ? "the thread was interrupted" : "the time is over").withNothingSaved();
        }
    }

    private void pause(long nanos) {
        try {
            TimeUnit.NANOSECONDS.sleep(Math.min(nanos, left()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        checkTime();
    }

    private Old read() {
        Answer answer;
        try {
            answer = client.ask(query, left());
        } catch (LobsterException e) {
            throw e.withNothingSaved();
        }
        Result result = Client.read(
                "query", answer.body(), () -> Answers.result(answer.body(), answer.requestId()));
        List<String> columns = new ArrayList<>(List.of("id"));
        columns.addAll(fields);
        if (!result.columns().equals(columns) || result.rows().size() > 1 || result.stats().truncated()
                || result.rows().size() == 1 && !Objects.equals(result.rows().get(0).get(0), id)) {
            throw doesNotFit();
        }
        if (result.rows().isEmpty()) {
            throw new LobsterException.Request(
                    new Facts("query", 0, "record_not_found", result.requestId(), ServerText.NONE),
                    "the record does not exist, or the token cannot read it");
        }
        Map<String, RecordView.Value> record = new HashMap<>();
        for (int i = 0; i < fields.size(); i++) {
            String kind = result.types().get(i + 1).split(" ", 2)[0];
            if (!KINDS.contains(kind)) {
                throw refuse("an edit cannot have a field of the type file or json, or of a type that this version "
                        + "does not know");
            }
            Object value = result.rows().get(0).get(i + 1);
            if (kind.equals("link") && Objects.equals(value, 0L)) {
                // No record has the id 0.
                throw doesNotFit();
            }
            record.put(fields.get(i), new RecordView.Value(kind, value));
        }
        List<Json> texts = Client.read("query", answer.body(), () -> Answers.textsOfRow(answer.body()));
        Map<String, Object> expected = new LinkedHashMap<>();
        for (int i = 0; i < fields.size(); i++) {
            expected.put(fields.get(i), texts.get(i + 1));
        }
        return new Old(new RecordView(record), expected);
    }

    private static LobsterException doesNotFit() {
        return new LobsterException.Protocol(Facts.of("query"), "the answer does not fit the edit");
    }

    /** Puts names into the text of a query, so it accepts only those that cannot be anything else there. */
    static Query query(String collection, long id, List<String> fields) {
        if (!isCollectionName(collection)) {
            throw refuse("the name of the collection is not valid for an edit");
        }
        if (id <= 0) {
            throw refuse("the number of a record or a change must be more than 0");
        }
        if (fields.isEmpty()) {
            throw refuse("an edit needs at least one field");
        }
        if (!fields.stream().allMatch(Edit::isFieldName)) {
            throw refuse("the name of a field is not valid for an edit");
        }
        if (new HashSet<>(fields).size() < fields.size()) {
            throw refuse("a field is in the list twice");
        }
        return new Query(collection + " | where id = $id | select id, " + String.join(", ", fields), Map.of("id", id));
    }

    /** Accepts only a text that the server reads as one name, or refuses. It decides about letters outside ASCII. */
    private static boolean isName(String text) {
        return text != null && !text.isEmpty() && text.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME
                && !(text.charAt(0) >= '0' && text.charAt(0) <= '9') && text.codePoints().allMatch(Edit::isInName);
    }

    private static boolean isInName(int c) {
        if (c < 0x80) {
            return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
        }
        // One half of a pair would become a question mark in the request.
        return !Character.isSpaceChar(c) && !Character.isISOControl(c) && Character.getType(c) != Character.SURROGATE;
    }

    static boolean isFieldName(String text) {
        return isName(text) && !text.equals("id") && !VALUE_WORDS.contains(text.toLowerCase(Locale.ROOT));
    }

    static boolean isCollectionName(String text) {
        return isName(text) && !SQL.contains(text.toLowerCase(Locale.ROOT));
    }
}
