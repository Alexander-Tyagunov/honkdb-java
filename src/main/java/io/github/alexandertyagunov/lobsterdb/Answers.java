package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Types.Backup;
import io.github.alexandertyagunov.lobsterdb.Types.Defaults;
import io.github.alexandertyagunov.lobsterdb.Types.DryRunResult;
import io.github.alexandertyagunov.lobsterdb.Types.History;
import io.github.alexandertyagunov.lobsterdb.Types.HistoryEntry;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import io.github.alexandertyagunov.lobsterdb.Types.RecordChange;
import io.github.alexandertyagunov.lobsterdb.Types.Result;
import io.github.alexandertyagunov.lobsterdb.Types.State;
import io.github.alexandertyagunov.lobsterdb.Types.Stats;
import io.github.alexandertyagunov.lobsterdb.Types.WriteResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/** Reads the answers of the API. Each method throws {@link Wrong} for a text that is not one. */
final class Answers {
    private static final int MAX_ROWS = 100_000;
    private static final int MAX_COLUMNS = 10_000;
    /** An answer of 17 MiB could have many more empty values, and each one needs much more memory than text. */
    private static final int MAX_VALUES = 4_000_000;
    private static final int MAX_FIELDS = 1_000_000;
    private static final int MAX_ENTRIES = 10_000;

    /** The names that this client reads in an answer. */
    static final Set<String> NAMES = Set.of(
            "after", "at", "before", "by", "change", "changes", "code", "collection", "columns", "committed",
            "defaults", "defaults_complete", "dry_run", "elapsed_us", "end", "error", "file", "hint", "id",
            "inserted_ids", "message", "more", "name", "plan", "position", "reason", "record", "records", "rows",
            "scanned", "schema", "size", "start", "states", "stats", "triggers", "truncated", "type", "types",
            "undoes");
    /** The names in the answer about keys. */
    private static final Set<String> KEY_NAMES = Set.of("idempotency", "seconds");

    private Answers() {}

    private static void object(byte[] body, Function<JsonReader, Consumer<String>> member) {
        JsonReader.read(body, JsonReader.MAX_ANSWER_DEPTH, in -> {
            in.members(NAMES, member.apply(in));
            return null;
        });
    }

    private static <T> T needed(T value) {
        if (value == null) {
            throw new Wrong();
        }
        return value;
    }

    static Result result(byte[] body, String requestId) {
        var read = new Object() {
            List<String> columns;
            List<String> types;
            JsonReader rows;
            Stats stats;
        };
        object(body, in -> name -> {
            switch (name) {
                case "columns" -> read.columns = in.array("columns", MAX_COLUMNS, JsonReader::string);
                case "types" -> read.types = in.array("columns", MAX_COLUMNS, JsonReader::string);
                case "rows" -> read.rows = in.later();
                case "stats" -> read.stats = stats(in);
                default -> in.skip();
            }
        });
        int width = needed(read.columns).size();
        Stats stats = needed(read.stats);
        if (needed(read.types).size() != width) {
            throw new Wrong();
        } else if (stats.rows() > MAX_ROWS) {
            throw Wrong.tooMany("rows", MAX_ROWS);
        } else if (stats.rows() * width > MAX_VALUES) {
            throw Wrong.tooMany("values", MAX_VALUES);
        }
        List<Function<JsonReader, Object>> readers = new ArrayList<>(width);
        for (String type : read.types) {
            // A query can return a parameter of the caller, and this can be a 0 with the type of a link.
            readers.add(type.startsWith("link ") ? JsonReader::idOrZero : Values.reader(type));
        }
        List<List<Object>> rows = needed(read.rows).array((int) stats.rows(), in -> row(in, readers));
        if (rows.size() != stats.rows()) {
            throw new Wrong();
        }
        return new Result(read.columns, read.types, rows, stats, requestId);
    }

    /** The JSON of each value in the only row, for a result that {@link #result} has read. */
    static List<Json> textsOfRow(byte[] body) {
        List<Json> texts = new ArrayList<>();
        object(body, in -> name -> {
            if (name.equals("rows")) {
                in.items(() -> in.items(() -> texts.add(in.json())));
            } else {
                in.skip();
            }
        });
        return texts;
    }

    private static List<Object> row(JsonReader in, List<Function<JsonReader, Object>> readers) {
        List<Object> row = new ArrayList<>(readers.size());
        in.items(() -> {
            if (row.size() == readers.size()) {
                throw new Wrong();
            }
            row.add(in.isNull() ? null : readers.get(row.size()).apply(in));
        });
        if (row.size() != readers.size()) {
            throw new Wrong();
        }
        return row;
    }

    private static Stats stats(JsonReader in) {
        var read = new Object() {
            String plan = "";
            long rows = -1;
            long scanned;
            Boolean isTruncated;
            long elapsed;
        };
        in.members(NAMES, name -> {
            switch (name) {
                case "plan" -> read.plan = in.text();
                case "rows" -> read.rows = in.count();
                case "scanned" -> read.scanned = in.count();
                case "truncated" -> read.isTruncated = in.bool();
                case "elapsed_us" -> read.elapsed = in.count();
                default -> in.skip();
            }
        });
        if (read.rows < 0) {
            throw new Wrong();
        }
        // Not Duration.of with microseconds: a large number would overflow.
        Duration elapsed = Duration.ofSeconds(read.elapsed / 1_000_000, read.elapsed % 1_000_000 * 1000);
        return new Stats(read.plan, read.rows, read.scanned, needed(read.isTruncated), elapsed);
    }

    /**
     * Reads the answer to a write.
     *
     * @param isReplayed the server repeats the answer to an earlier write with the same key
     */
    static WriteResult written(byte[] body, int changes, boolean isReplayed, String requestId) {
        var read = new Object() {
            boolean isCommitted;
            List<OptionalLong> ids;
            long change;
            final Records records = new Records();
            JsonReader defaults;
            boolean isComplete = true;
            Json triggers;
        };
        object(body, in -> name -> {
            switch (name) {
                case "committed" -> read.isCommitted = in.bool();
                case "inserted_ids" -> read.ids = in.array(changes, one -> newId(one, isReplayed));
                case "change" -> read.change = in.count();
                case "types" -> read.records.types(in);
                case "defaults" -> read.defaults = in.later();
                case "defaults_complete" -> read.isComplete = in.bool();
                case "triggers" -> read.triggers = in.json();
                default -> in.skip();
            }
        });
        if (!read.isCommitted || isReplayed && read.defaults != null) {
            throw new Wrong();
        }
        List<Defaults> defaults =
                read.defaults == null ? List.of() : read.defaults.array(changes, read.records::defaults);
        return new WriteResult(
                needed(read.ids), read.change, defaults, !read.isComplete, read.triggers, isReplayed, requestId);
    }

    /** Reads how long the server keeps the key of a write, in nanoseconds. It is 0 when the server has no keys. */
    static long keyLife(byte[] body) {
        // More than each real value, and far from the limit of the calculation.
        long most = TimeUnit.DAYS.toSeconds(365);
        long[] seconds = {0};
        JsonReader.read(body, JsonReader.MAX_ANSWER_DEPTH, in -> {
            in.members(KEY_NAMES, outer -> {
                if (!outer.equals("idempotency")) {
                    in.skip();
                } else if (!in.isNull()) {
                    in.members(KEY_NAMES, name -> {
                        if (name.equals("seconds")) {
                            seconds[0] = in.count();
                        } else {
                            in.skip();
                        }
                    });
                    if (seconds[0] <= 0) {
                        throw new Wrong();
                    }
                }
            });
            return null;
        });
        return TimeUnit.SECONDS.toNanos(Math.min(seconds[0], most));
    }

    /** Reads the id of a new record. Only in a repeated answer, 0 stands for an id that the server does not tell. */
    private static OptionalLong newId(JsonReader in, boolean isReplayed) {
        long id = isReplayed ? in.idOrZero() : in.id();
        return id == 0 ? OptionalLong.empty() : OptionalLong.of(id);
    }

    /** What a dry run says about itself. Everything else can be wrong without a change of the database. */
    static boolean isDryRun(byte[] body) {
        boolean[] is = {true, false};
        object(body, in -> name -> {
            switch (name) {
                case "committed" -> is[0] = in.bool();
                case "dry_run" -> is[1] = in.bool();
                case "records" -> in.pass();
                default -> in.skip();
            }
        });
        return !is[0] && is[1];
    }

    static DryRunResult dryRun(byte[] body, String requestId) {
        var read = new Object() {
            final Records records = new Records();
            JsonReader changes;
            long more;
            Json triggers;
        };
        object(body, in -> name -> {
            switch (name) {
                case "types" -> read.records.types(in);
                case "records" -> read.changes = in.later();
                case "more" -> read.more = in.count();
                case "triggers" -> read.triggers = in.json();
                default -> in.skip();
            }
        });
        List<RecordChange> changes =
                needed(read.changes).array("records", MAX_ENTRIES, in -> read.records.change(in, true));
        return new DryRunResult(changes, read.more, read.triggers, requestId);
    }

    /** Reads a history. The collection is that of a request for one record. */
    static History history(byte[] body, String collection, boolean isOneChange, String requestId) {
        var read = new Object() {
            final Records records = new Records();
            JsonReader changes;
            JsonReader states;
            long more;
        };
        object(body, in -> name -> {
            switch (name) {
                case "types" -> read.records.types(in);
                case "changes" -> read.changes = in.later();
                case "states" -> read.states = in.later();
                case "more" -> read.more = in.count();
                default -> in.skip();
            }
        });
        if (isOneChange) {
            HistoryEntry entry = JsonReader.read(
                    body, JsonReader.MAX_ANSWER_DEPTH, in -> read.records.entry(in, collection, true));
            List<RecordChange> states =
                    needed(read.states).array("records", MAX_ENTRIES, in -> read.records.change(in, false));
            return new History(List.of(entry), states, read.more, requestId);
        }
        if (read.states != null) {
            read.states.skip();
        }
        List<HistoryEntry> changes = needed(read.changes).array(
                "history entries", MAX_ENTRIES, in -> read.records.entry(in, collection, false));
        return new History(changes, List.of(), read.more, requestId);
    }

    /** Reads the answer to an upload, and returns the number of the change. */
    static long uploaded(byte[] body) {
        boolean[] isCommitted = {false};
        long[] change = {0};
        object(body, in -> name -> {
            switch (name) {
                case "committed" -> isCommitted[0] = in.bool();
                case "change" -> change[0] = in.count();
                default -> in.skip();
            }
        });
        if (!isCommitted[0]) {
            throw new Wrong();
        }
        return change[0];
    }

    static Backup backup(byte[] body, String requestId) {
        String[] file = {""};
        long[] records = {-1};
        object(body, in -> name -> {
            switch (name) {
                case "file" -> file[0] = in.string();
                case "records" -> records[0] = in.count();
                default -> in.skip();
            }
        });
        if (file[0].isEmpty() || records[0] < 0) {
            throw new Wrong();
        }
        return new Backup(file[0], records[0], requestId);
    }

    /** The records of one answer, with the types that the answer has. */
    private static final class Records {
        private final Map<String, Map<String, Function<JsonReader, Object>>> types = new HashMap<>();
        private int left = MAX_FIELDS;

        private void take() {
            if (--left < 0) {
                throw Wrong.tooMany("field values", MAX_FIELDS);
            }
        }

        void types(JsonReader in) {
            in.object(collection -> {
                take();
                Map<String, Function<JsonReader, Object>> fields = new HashMap<>();
                types.put(collection, fields);
                in.object(field -> {
                    take();
                    fields.put(field, Values.reader(in.string()));
                });
            });
        }

        private Map<String, Object> record(JsonReader in, String collection) {
            Map<String, Function<JsonReader, Object>> fields = types.getOrDefault(collection, Map.of());
            Map<String, Object> record = new LinkedHashMap<>();
            in.object(field -> {
                take();
                Function<JsonReader, Object> read = fields.get(field);
                if (read == null) {
                    read = field.equals("id") ? JsonReader::id : JsonReader::json;
                }
                record.put(field, in.isNull() ? null : read.apply(in));
            });
            return record;
        }

        private State state(JsonReader in, String collection) {
            if (in.isNull()) {
                return State.NONE;
            }
            if (in.isText()) {
                if (!in.string().equals("purged")) {
                    throw new Wrong();
                }
                return new State(null, true);
            }
            return new State(record(in, collection), false);
        }

        /** Without its id, a record is a new one in a dry run, for a role that must not know the next id. */
        RecordChange change(JsonReader in, boolean isDryRun) {
            var read = new Object() {
                String collection;
                Long id;
                JsonReader before;
                JsonReader after;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "collection" -> read.collection = in.string();
                    case "id" -> read.id = in.id();
                    case "before" -> read.before = in.later();
                    case "after" -> read.after = in.later();
                    default -> in.skip();
                }
            });
            String collection = needed(read.collection);
            State before = state(needed(read.before), collection);
            State after = state(needed(read.after), collection);
            if (read.id == null && isDryRun && before.equals(State.NONE)) {
                return new RecordChange(collection, OptionalLong.empty(), before, after);
            }
            return new RecordChange(collection, OptionalLong.of(needed(read.id)), before, after);
        }

        Defaults defaults(JsonReader in) {
            var read = new Object() {
                String collection;
                Long id;
                JsonReader record;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "collection" -> read.collection = in.string();
                    case "id" -> read.id = in.id();
                    case "record" -> read.record = in.later();
                    default -> in.skip();
                }
            });
            String collection = needed(read.collection);
            return new Defaults(collection, needed(read.id), record(needed(read.record), collection));
        }

        /** Reads a change. When the change is the whole answer, its records are in it too, for another reader. */
        HistoryEntry entry(JsonReader in, String collection, boolean isWhole) {
            var read = new Object() {
                long change;
                Instant at;
                String by = "";
                String reason = "";
                long undoes;
                long records;
                boolean isSchema;
                State before = State.NONE;
                State after = State.NONE;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "change" -> read.change = in.count();
                    case "at" -> read.at = Values.time(in.string(), Instant::parse);
                    case "by" -> read.by = in.text();
                    case "reason" -> read.reason = in.text();
                    case "undoes" -> read.undoes = in.count();
                    case "records" -> read.records = in.count();
                    case "schema" -> read.isSchema = in.bool();
                    case "before" -> read.before = state(in, collection);
                    case "after" -> read.after = state(in, collection);
                    default -> {
                        if (isWhole && name.equals("states")) {
                            in.pass();
                        } else {
                            in.skip();
                        }
                    }
                }
            });
            if (read.change == 0) {
                throw new Wrong();
            }
            return new HistoryEntry(read.change, needed(read.at), read.by, read.reason, read.undoes, read.records,
                    read.isSchema, read.before, read.after);
        }
    }
}
