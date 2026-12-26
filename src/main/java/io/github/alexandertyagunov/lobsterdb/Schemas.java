package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.Answers.NAMES;
import static io.github.alexandertyagunov.lobsterdb.Answers.needed;
import static io.github.alexandertyagunov.lobsterdb.Answers.sent;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * The structure of a database, from {@link Client#schema}. Names, expressions and defaults can be private, so no text
 * of an object shows them.
 */
public final class Schemas {
    /** Each part needs more memory than its bytes, so one limit is for all lists together. */
    private static final int MAX_PARTS = 1_000_000;

    private Schemas() {}

    /**
     * The database, as far as the token can see it. A name that is not here can still be taken.
     *
     * @param version changes when another part of the schema changes, except for a count
     * @param zone the time zone of the database
     * @param history empty when the database keeps none, and when isHistoryTold is false
     * @param isHistoryTold false for a token with a role of the database
     * @param caller the token of this client
     * @param requestId finds the call in the log of the server
     */
    public record Schema(
            String version, String zone, Optional<SchemaHistory> history, boolean isHistoryTold, SchemaCaller caller,
            List<SchemaCollection> collections, String requestId) {
        @Override
        public String toString() {
            return "Schema(" + collections.size() + " collections)";
        }
    }

    /**
     * How long the database keeps the history.
     *
     * @param days empty when it keeps the history for ever
     */
    public record SchemaHistory(OptionalLong days) {}

    /**
     * A token.
     *
     * @param role "read", "write" or "admin"
     * @param databaseRole empty for a token without one
     * @param canRemember true when the token can use {@link Client#remember} and {@link Client#forget}
     */
    public record SchemaCaller(String name, String role, Optional<String> databaseRole, boolean canRemember) {
        @Override
        public String toString() {
            return "SchemaCaller";
        }
    }

    /**
     * One collection.
     *
     * @param access "read" or "write". Take each other text as no right to write
     * @param isMemory true for the collection with the notes of {@link Client#remember}
     * @param isFiltered true when the token sees only some of the records. Then count is empty
     * @param uniqueTogether lists of fields whose values together are only in one record
     */
    public record SchemaCollection(
            String name, String access, boolean isMemory, boolean isFiltered, OptionalLong count,
            List<SchemaField> fields, List<SchemaComputed> computed, List<SchemaCheck> checks,
            List<List<String>> uniqueTogether) {
        @Override
        public String toString() {
            return "SchemaCollection(" + fields.size() + " fields)";
        }
    }

    /**
     * A field of a collection.
     *
     * @param type such as "string", "money EUR" or "link customers"
     * @param choices empty for each other type than "choice"
     * @param defaultValue the JSON of the server. For a date it can be the text "today()"
     */
    public record SchemaField(
            String name, String type, List<String> choices, boolean indexed, boolean required, boolean unique,
            Optional<Json> defaultValue, Optional<String> defaultExpression, Optional<String> auto) {
        @Override
        public String toString() {
            return "SchemaField";
        }
    }

    /** A field that the server calculates. */
    public record SchemaComputed(String name, String type, String expression) {
        @Override
        public String toString() {
            return "SchemaComputed";
        }
    }

    /** A rule for each record of a collection. */
    public record SchemaCheck(String condition, Optional<String> message) {
        @Override
        public String toString() {
            return "SchemaCheck";
        }
    }

    static Schema read(byte[] body, String requestId) {
        return new Reader().schema(body, requestId);
    }

    private static final class Reader {
        private int left = MAX_PARTS;

        private <T> List<T> list(JsonReader in, Function<JsonReader, T> item) {
            List<T> items = new ArrayList<>();
            in.items(() -> {
                if (--left < 0) {
                    throw Wrong.tooMany("parts of the schema", MAX_PARTS);
                }
                items.add(item.apply(in));
            });
            return items;
        }

        Schema schema(byte[] body, String requestId) {
            var read = new Object() {
                String version;
                String zone;
                Optional<SchemaHistory> history = Optional.empty();
                boolean isHistoryTold;
                SchemaCaller caller;
                List<SchemaCollection> collections;
            };
            Answers.object(body, in -> name -> {
                switch (name) {
                    case "version" -> read.version = in.string();
                    case "zone" -> read.zone = in.string();
                    case "history" -> {
                        read.isHistoryTold = true;
                        read.history = in.isNull() ? Optional.empty() : Optional.of(history(in));
                    }
                    case "caller" -> read.caller = caller(in);
                    case "collections" -> read.collections = list(in, this::collection);
                    default -> in.skip();
                }
            });
            return new Schema(needed(read.version), needed(read.zone), read.history, read.isHistoryTold,
                    needed(read.caller), needed(read.collections), requestId);
        }

        private static OptionalLong numberOrNull(JsonReader in) {
            return in.isNull() ? OptionalLong.empty() : OptionalLong.of(in.count());
        }

        private static SchemaHistory history(JsonReader in) {
            OptionalLong[] days = {null};
            in.members(NAMES, name -> {
                if (name.equals("days")) {
                    days[0] = numberOrNull(in);
                } else {
                    in.skip();
                }
            });
            return new SchemaHistory(needed(days[0]));
        }

        private static SchemaCaller caller(JsonReader in) {
            var read = new Object() {
                String name;
                String role;
                Optional<String> databaseRole;
                boolean canRemember;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "name" -> read.name = in.string();
                    case "role" -> read.role = in.string();
                    case "database_role" ->
                            read.databaseRole = in.isNull() ? Optional.empty() : Optional.of(in.string());
                    case "can_remember" -> read.canRemember = in.bool();
                    default -> in.skip();
                }
            });
            return new SchemaCaller(
                    needed(read.name), needed(read.role), needed(read.databaseRole), read.canRemember);
        }

        private SchemaCollection collection(JsonReader in) {
            var read = new Object() {
                String name;
                String access;
                boolean isMemory;
                Boolean isFiltered;
                OptionalLong count;
                List<SchemaField> fields;
                List<SchemaComputed> computed;
                List<SchemaCheck> checks = List.of();
                List<List<String>> together = List.of();
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "name" -> read.name = in.string();
                    case "access" -> read.access = in.string();
                    case "memory" -> read.isMemory = in.bool();
                    case "is_filtered" -> read.isFiltered = in.bool();
                    case "count" -> read.count = numberOrNull(in);
                    case "fields" -> read.fields = list(in, this::field);
                    case "computed" -> read.computed = list(in, Reader::computed);
                    case "checks" -> read.checks = list(in, Reader::check);
                    case "unique_together" -> read.together = list(in, one -> list(one, JsonReader::string));
                    default -> in.skip();
                }
            });
            return new SchemaCollection(needed(read.name), needed(read.access), read.isMemory,
                    needed(read.isFiltered), needed(read.count), needed(read.fields), needed(read.computed),
                    read.checks, read.together);
        }

        private SchemaField field(JsonReader in) {
            var read = new Object() {
                String name;
                String type;
                List<String> choices = List.of();
                Boolean indexed;
                Boolean required;
                Boolean unique;
                Json defaultValue;
                String expression = "";
                String auto = "";
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "name" -> read.name = in.string();
                    case "type" -> read.type = in.string();
                    case "choices" -> read.choices = list(in, JsonReader::string);
                    case "indexed" -> read.indexed = in.bool();
                    case "required" -> read.required = in.bool();
                    case "unique" -> read.unique = in.bool();
                    case "default" -> read.defaultValue = in.json();
                    case "default_expression" -> read.expression = in.text();
                    case "auto" -> read.auto = in.text();
                    default -> in.skip();
                }
            });
            return new SchemaField(needed(read.name), needed(read.type), read.choices, needed(read.indexed),
                    needed(read.required), needed(read.unique), Optional.ofNullable(read.defaultValue),
                    sent(read.expression), sent(read.auto));
        }

        private static SchemaComputed computed(JsonReader in) {
            var read = new Object() {
                String name;
                String type;
                String expression;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "name" -> read.name = in.string();
                    case "type" -> read.type = in.string();
                    case "expression" -> read.expression = in.string();
                    default -> in.skip();
                }
            });
            return new SchemaComputed(needed(read.name), needed(read.type), needed(read.expression));
        }

        private static SchemaCheck check(JsonReader in) {
            var read = new Object() {
                String condition;
                String message = "";
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "condition" -> read.condition = in.string();
                    case "message" -> read.message = in.text();
                    default -> in.skip();
                }
            });
            return new SchemaCheck(needed(read.condition), sent(read.message));
        }
    }
}
