package io.github.alexandertyagunov.honkdb;

import io.github.alexandertyagunov.honkdb.JsonReader.Wrong;
import io.github.alexandertyagunov.honkdb.Memory.SavedNote;
import io.github.alexandertyagunov.honkdb.Types.AddedField;
import io.github.alexandertyagunov.honkdb.Types.Backup;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.Defaults;
import io.github.alexandertyagunov.honkdb.Types.DryRunResult;
import io.github.alexandertyagunov.honkdb.Types.History;
import io.github.alexandertyagunov.honkdb.Types.HistoryEntry;
import io.github.alexandertyagunov.honkdb.Types.Json;
import io.github.alexandertyagunov.honkdb.Types.RecordChange;
import io.github.alexandertyagunov.honkdb.Types.Renamed;
import io.github.alexandertyagunov.honkdb.Types.Result;
import io.github.alexandertyagunov.honkdb.Types.RoleAccess;
import io.github.alexandertyagunov.honkdb.Types.SecondLink;
import io.github.alexandertyagunov.honkdb.Types.ServerInfo;
import io.github.alexandertyagunov.honkdb.Types.State;
import io.github.alexandertyagunov.honkdb.Types.Stats;
import io.github.alexandertyagunov.honkdb.Types.WriteResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    static final int MAX_VALUES = 4_000_000;
    private static final int MAX_FIELDS = 1_000_000;
    static final int MAX_ENTRIES = 10_000;

    /** The names that this client reads in an answer. */
    static final Set<String> NAMES = Set.of(
            "about", "access", "added_fields", "after", "also", "at", "auto", "before", "breaks", "by", "caller",
            "can_remember", "change", "changed", "changes", "checks", "choices", "cites", "code", "collection",
            "collections", "column", "columns", "committed", "computed", "condition", "content", "count", "created",
            "cut", "database_role", "days", "default", "default_expression", "defaults", "defaults_complete", "deleted",
            "dry_run", "elapsed_us", "empty", "end", "error", "examples", "expression", "field", "fields", "file",
            "filled", "fits", "from", "from_others", "hint", "history", "id", "idempotency", "indexed", "inserted",
            "inserted_ids", "is_filtered", "level", "limits", "links", "links_changed", "load_bytes", "memory",
            "message", "more", "name", "next", "note", "notes", "older_versions", "outside", "parts", "pinned", "plan",
            "position", "reason", "record", "records", "refs", "refs_complete", "renamed", "request_bytes", "required",
            "reuse_risk", "role", "roles_changed", "roles_not_changed", "rows", "rules", "rules_changed", "scanned",
            "schema", "schema_changes", "schema_kept", "score", "second_links", "seconds", "sha256", "size", "source",
            "space", "start", "states", "stats", "steps", "stops_at", "target", "text", "to", "topic", "triggers",
            "truncated", "type", "types", "undoes", "unique", "unique_together", "until", "updated", "use", "value",
            "values", "version", "visible_to_roles", "writable_by_roles", "zone");

    /** What the reader must know about the changes of a request. */
    record Asked(int changes, int notes, int content, boolean addsFields, boolean renames) {
        static Asked by(List<Change> changes) {
            Set<String> operations = new HashSet<>();
            changes.forEach(change -> operations.add(change.operation));
            int notes = (int) changes.stream().filter(change -> change.operation.equals(Notes.REMEMBER)).count();
            int content = (int) changes.stream()
                    .filter(change -> Contents.OPERATIONS.contains(change.operation)).count();
            return new Asked(changes.size(), notes, content, operations.contains(Change.ADD_FIELDS),
                    operations.contains(Change.RENAME_FIELD) || operations.contains(Change.RENAME_COLLECTION));
        }
    }

    private Answers() {}

    static void object(byte[] body, Function<JsonReader, Consumer<String>> member) {
        JsonReader.read(body, JsonReader.MAX_ANSWER_DEPTH, in -> {
            in.members(NAMES, member.apply(in));
            return null;
        });
    }

    static <T> T needed(T value) {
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
        List<Function<JsonReader, Object>> readers = readers(read.types);
        List<List<Object>> rows = needed(read.rows).array((int) stats.rows(), in -> row(in, readers));
        if (rows.size() != stats.rows()) {
            throw new Wrong();
        }
        return new Result(read.columns, read.types, rows, stats, requestId);
    }

    /** One reader for each column. */
    static List<Function<JsonReader, Object>> readers(List<String> types) {
        List<Function<JsonReader, Object>> readers = new ArrayList<>(types.size());
        for (String type : types) {
            // A query can return a parameter of the caller, and this can be a 0 with the type of a link.
            readers.add(type.startsWith("link ") ? JsonReader::idOrZero : Values.reader(type));
        }
        return readers;
    }

    /** Reads the first line of an export: the columns and their types. */
    static List<List<String>> head(byte[] line) {
        var read = new Object() {
            List<String> columns;
            List<String> types;
        };
        object(line, in -> name -> {
            switch (name) {
                case "columns" -> read.columns = in.array("columns", MAX_COLUMNS, JsonReader::string);
                case "types" -> read.types = in.array("columns", MAX_COLUMNS, JsonReader::string);
                default -> in.skip();
            }
        });
        if (needed(read.columns).size() != needed(read.types).size()) {
            throw new Wrong();
        }
        return List.of(List.copyOf(read.columns), List.copyOf(read.types));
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

    static List<Object> row(JsonReader in, List<Function<JsonReader, Object>> readers) {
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
    static WriteResult written(byte[] body, Asked asked, boolean isReplayed, String requestId) {
        var read = new Object() {
            boolean isCommitted;
            List<OptionalLong> ids;
            long change;
            final Records records = new Records();
            JsonReader defaults;
            boolean isComplete = true;
            Json triggers;
            List<AddedField> fields;
            List<SecondLink> links;
            List<Renamed> renamed;
            boolean isSchemaKept;
            String note = "";
            List<SavedNote> notes;
            List<Map<String, Object>> content;
            final Map<String, Json> other = new LinkedHashMap<>();
        };
        object(body, in -> name -> {
            switch (name) {
                case "committed" -> read.isCommitted = in.bool();
                case "inserted_ids" -> read.ids = in.array(asked.changes, one -> newId(one, isReplayed));
                case "change" -> read.change = in.count();
                case "types" -> read.records.types(in);
                case "defaults" -> read.defaults = in.later();
                case "defaults_complete" -> read.isComplete = in.bool();
                case "triggers" -> read.triggers = in.json();
                case "added_fields" -> read.fields = read.records.list(in, read.records::addedField);
                case "second_links" -> read.links = read.records.list(in, Answers::secondLink);
                case "renamed" -> read.renamed = read.records.list(in, read.records::renamed);
                case "schema_kept" -> read.isSchemaKept = in.bool();
                case "note" -> read.note = in.string();
                case "notes" -> read.notes = in.array(asked.notes, one -> Notes.saved(one, false));
                case "content" -> read.content = Contents.results(in, asked);
                default -> read.other.put(name, in.json());
            }
        });
        if (!read.isCommitted || isReplayed && read.defaults != null) {
            throw new Wrong();
        }
        List<Defaults> defaults =
                read.defaults == null ? List.of() : read.defaults.array(asked.changes, read.records::defaults);
        boolean isTold = areFieldsTold(asked, read.fields);
        return new WriteResult(
                needed(read.ids), read.change, defaults, !read.isComplete, read.triggers,
                told(isTold, read.fields), told(isTold, read.links),
                told(read.renamed != null || !asked.renames && !isReplayed, read.renamed),
                read.isSchemaKept || !isReplayed ? Optional.of(read.isSchemaKept) : Optional.empty(), sent(read.note),
                Notes.told(read.notes, asked.notes, isReplayed), Contents.told(read.content, asked),
                Collections.unmodifiableMap(read.other),
                isReplayed, requestId);
    }

    /**
     * After an add_fields, an answer without added_fields tells nothing about the new fields. So it does not tell
     * either that there are no second links.
     */
    private static boolean areFieldsTold(Asked asked, List<AddedField> fields) {
        return !asked.addsFields || fields != null;
    }

    /** Returns a list of an answer. The server leaves out an empty one. */
    private static <T> Optional<List<T>> told(boolean isTold, List<T> list) {
        return isTold ? Optional.of(list == null ? List.of() : list) : Optional.empty();
    }

    static Optional<String> sent(String text) {
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    /**
     * Reads how long the server keeps a key, or zero when it keeps none. It looks at no other member of the answer,
     * because another form of one must not stop a write.
     */
    static Duration keyLife(byte[] body) {
        var read = new Object() {
            Duration life = Duration.ZERO;
        };
        object(body, in -> name -> {
            if (name.equals("idempotency")) {
                read.life = keyLife(in);
            } else {
                in.skip();
            }
        });
        return read.life;
    }

    private static Duration keyLife(JsonReader in) {
        if (in.isNull()) {
            return Duration.ZERO;
        }
        long[] seconds = {0};
        in.members(NAMES, name -> {
            if (name.equals("seconds")) {
                seconds[0] = in.count();
            } else {
                in.skip();
            }
        });
        if (seconds[0] <= 0) {
            throw new Wrong();
        }
        // More than each real value, and far from the limit of the calculation with nanoseconds.
        return Duration.ofSeconds(Math.min(seconds[0], TimeUnit.DAYS.toSeconds(365)));
    }

    /** Reads what the server tells about itself. The version is empty when the answer has none. */
    static ServerInfo info(byte[] body, String requestId) {
        var read = new Object() {
            String version = "";
            List<String> changes = List.of();
            Duration life = Duration.ZERO;
            boolean hasMemory;
            long requestBytes;
            long loadBytes;
        };
        object(body, in -> outer -> {
            switch (outer) {
                case "version" -> read.version = in.text();
                case "schema_changes" ->
                        read.changes = in.array("schema changes", MAX_ENTRIES, JsonReader::string);
                case "idempotency" -> read.life = keyLife(in);
                case "memory" -> read.hasMemory = in.bool();
                case "limits" -> in.members(NAMES, name -> {
                    switch (name) {
                        case "request_bytes" -> read.requestBytes = in.count();
                        case "load_bytes" -> read.loadBytes = in.count();
                        default -> in.skip();
                    }
                });
                default -> in.skip();
            }
        });
        if (read.changes.contains("")) {
            throw new Wrong();
        }
        return new ServerInfo(read.version, read.changes, read.life, read.hasMemory, read.requestBytes,
                read.loadBytes, requestId);
    }

    private static SecondLink secondLink(JsonReader in) {
        String[] texts = {"", "", "", ""};
        in.members(NAMES, name -> {
            switch (name) {
                case "collection" -> texts[0] = in.string();
                case "field" -> texts[1] = in.string();
                case "target" -> texts[2] = in.string();
                case "use" -> texts[3] = in.string();
                default -> in.skip();
            }
        });
        if (List.of(texts).contains("")) {
            throw new Wrong();
        }
        return new SecondLink(texts[0], texts[1], texts[2], texts[3]);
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
                case "types", "records", "triggers", "added_fields", "second_links", "renamed", "roles_changed",
                        "notes", "content" -> in.pass();
                case "more" -> {
                    if (!in.isNull()) {
                        JsonReader.integer(in.number());
                    }
                }
                default -> in.skip();
            }
        });
        return !is[0] && is[1];
    }

    static DryRunResult dryRun(byte[] body, Asked asked, String requestId) {
        var read = new Object() {
            final Records records = new Records();
            JsonReader changes;
            long more;
            Json triggers;
            List<AddedField> fields;
            List<SecondLink> links;
            List<Renamed> renamed;
            List<String> roles;
            String outside = "";
            String olderVersions = "";
            String reuseRisk = "";
            List<SavedNote> notes;
            List<Map<String, Object>> content;
            boolean isSchemaKept;
            final Map<String, Json> other = new LinkedHashMap<>();
        };
        object(body, in -> name -> {
            switch (name) {
                case "types" -> read.records.types(in);
                case "records" -> read.changes = in.later();
                case "more" -> read.more = in.count();
                case "triggers" -> read.triggers = in.json();
                case "added_fields" -> read.fields = read.records.list(in, read.records::addedField);
                case "second_links" -> read.links = read.records.list(in, Answers::secondLink);
                case "renamed" -> read.renamed = read.records.list(in, read.records::renamed);
                case "roles_changed" -> read.roles = read.records.list(in, JsonReader::string);
                case "outside" -> read.outside = in.string();
                case "older_versions" -> read.olderVersions = in.string();
                case "reuse_risk" -> read.reuseRisk = in.string();
                case "schema_kept" -> read.isSchemaKept = in.bool();
                case "notes" -> read.notes = in.array(asked.notes, one -> Notes.saved(one, true));
                case "content" -> read.content = Contents.results(in, asked);
                case "committed", "dry_run" -> in.bool();
                default -> read.other.put(name, in.json());
            }
        });
        List<RecordChange> changes =
                needed(read.changes).array("records", MAX_ENTRIES, in -> read.records.change(in, true));
        boolean isTold = areFieldsTold(asked, read.fields);
        return new DryRunResult(
                changes, read.more, read.triggers, told(isTold, read.fields), told(isTold, read.links),
                told(read.renamed != null || !asked.renames, read.renamed), Optional.ofNullable(read.roles),
                sent(read.outside), sent(read.olderVersions), sent(read.reuseRisk), read.isSchemaKept,
                Notes.told(read.notes, asked.notes, false), Contents.told(read.content, asked),
                Collections.unmodifiableMap(read.other), requestId);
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

        /** Reads a list whose items count as field values. */
        <T> List<T> list(JsonReader in, Function<JsonReader, T> item) {
            List<T> items = new ArrayList<>();
            in.items(() -> {
                take();
                items.add(item.apply(in));
            });
            return items;
        }

        AddedField addedField(JsonReader in) {
            var read = new Object() {
                String collection = "";
                String field = "";
                Long filled;
                RoleAccess visible = RoleAccess.NOT_TOLD;
                RoleAccess writable = RoleAccess.NOT_TOLD;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "collection" -> read.collection = in.string();
                    case "field" -> read.field = in.string();
                    case "filled" -> read.filled = in.isNull() ? null : in.count();
                    case "visible_to_roles" -> read.visible = roles(in);
                    case "writable_by_roles" -> read.writable = roles(in);
                    default -> in.skip();
                }
            });
            if (read.collection.isEmpty() || read.field.isEmpty()) {
                throw new Wrong();
            }
            return new AddedField(read.collection, read.field, needed(read.filled), read.visible, read.writable);
        }

        Renamed renamed(JsonReader in) {
            var read = new Object() {
                String collection = "";
                Optional<String> field;
                String to = "";
                long rules = -1;
                long links = -1;
                List<String> names;
                List<String> notChanged;
            };
            in.members(NAMES, name -> {
                switch (name) {
                    case "collection" -> read.collection = in.string();
                    case "field" -> read.field = in.isNull() ? Optional.empty() : Optional.of(in.string());
                    case "to" -> read.to = in.string();
                    case "rules_changed" -> read.rules = in.count();
                    case "links_changed" -> read.links = in.count();
                    case "rules" -> read.names = list(in, JsonReader::string);
                    case "roles_not_changed" -> read.notChanged = list(in, JsonReader::string);
                    default -> in.skip();
                }
            });
            if (read.collection.isEmpty() || read.to.isEmpty() || needed(read.field).equals(Optional.of(""))
                    || read.rules < 0 || read.links < 0) {
                throw new Wrong();
            }
            return new Renamed(read.collection, read.field, read.to, read.rules, read.links,
                    Optional.ofNullable(read.names), Optional.ofNullable(read.notChanged));
        }

        /** A list has the names. A token without the role admin gets only true or false. */
        private RoleAccess roles(JsonReader in) {
            if (!in.isArray()) {
                return new RoleAccess(Optional.of(in.bool()), Optional.empty());
            }
            List<String> names = list(in, JsonReader::string);
            return new RoleAccess(Optional.of(!names.isEmpty()), Optional.of(names));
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
                List<String> renamed;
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
                    case "renamed" -> read.renamed = list(in, JsonReader::string);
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
                    read.isSchema, Optional.ofNullable(read.renamed), read.before, read.after);
        }
    }
}
