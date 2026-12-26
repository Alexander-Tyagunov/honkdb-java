package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.LobsterException.refuse;

import io.github.alexandertyagunov.lobsterdb.JsonReader.Wrong;
import io.github.alexandertyagunov.lobsterdb.Types.Change;
import io.github.alexandertyagunov.lobsterdb.Types.Json;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The types of {@link Client#load}. The server says that labels and the new collection of a load are a draft.
 */
public final class Loads {
    /** The most that a server of any size takes. The limit of a server is in {@link Types.ServerInfo#loadBytes}. */
    private static final int MAX_LOAD = 256 << 20;

    private Loads() {}

    /** The optional parts of a load. Each method returns a new object. */
    public static final class LoadOptions {
        final Map<String, Object> head;

        /** Without a reason and a new collection. */
        public LoadOptions() {
            this(Map.of());
        }

        private LoadOptions(Map<String, Object> head) {
            this.head = head;
        }

        private LoadOptions with(String name, Object value) {
            Map<String, Object> all = new LinkedHashMap<>(head);
            all.put(name, value);
            return new LoadOptions(all);
        }

        /** Tells others in the history why the load was made. An empty text is no reason. */
        public LoadOptions reason(String reason) {
            return reason.isEmpty() ? this : with("reason", reason);
        }

        /**
         * Makes a new collection in the transaction of the load.
         *
         * @param definition the members of the operation "create_collection". An empty one is refused, because the
         *     records must not go into an old collection
         */
        public LoadOptions create(Map<String, ?> definition) {
            if (definition == null || definition.isEmpty()) {
                throw refuse("the definition of a new collection must not be empty. Without a new one, leave it out");
            }
            Map<String, Object> checked = Client.written(Change.operation("create_collection", definition));
            checked.remove("op");
            return with("create", checked);
        }

        @Override
        public String toString() {
            return "LoadOptions";
        }
    }

    /**
     * The answer to a load that is on the disk.
     *
     * @param change the number in the history, as in {@link Types.WriteResult}
     * @param refs the id of each label. A label that is missing here has a record that the token cannot read. An empty
     *     value means that the server did not tell the ids, as in a repeated answer. In both cases the load is saved.
     *     Do not send it again
     * @param other the members of the answer that this version does not read, by name
     * @param replayed true when an earlier try of this call saved the load, and its answer was lost
     * @param requestId finds the call in the log of the server
     */
    public record LoadResult(
            long change, long inserted, long updated, long deleted, Optional<Map<String, Long>> refs,
            Map<String, Json> other, boolean replayed, String requestId) {
        @Override
        public String toString() {
            return "LoadResult(" + inserted + " inserted, " + updated + " updated, " + deleted + " deleted)";
        }
    }

    /**
     * The answer of {@link Client#dryRunLoad}.
     *
     * @param rolesChanged the roles of the database that change with the new collection. Only a token with the role
     *     admin gets it
     * @param other the members of the answer that this version does not read, by name
     * @param requestId finds the call in the log of the server
     */
    public record LoadDryRun(
            long inserted, long updated, long deleted, Optional<List<String>> rolesChanged, Map<String, Json> other,
            String requestId) {
        @Override
        public String toString() {
            return "LoadDryRun(" + inserted + " inserts, " + updated + " updates, " + deleted + " deletes)";
        }
    }

    /** A load as bytes, and what the reader must know about it. */
    record Sent(byte[] body, long inserts, long updates, long deletes, Set<String> labels) {
        @Override
        public String toString() {
            return "Sent(" + body.length + " bytes)";
        }
    }

    /** Writes a line for the head, and one for each change. */
    static Sent prepare(List<Change> changes, LoadOptions options, boolean isDryRun) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Map<String, Object> head = new LinkedHashMap<>(options.head);
        if (isDryRun) {
            head.put("dry_run", true);
        }
        add(body, head);
        Map<String, Long> counts = new HashMap<>();
        Set<String> labels = new HashSet<>();
        int number = 0;
        for (Change change : changes) {
            number++;
            try {
                add(body, Client.written(change));
            } catch (LobsterException.Request e) {
                throw refuse("change " + number + ": " + e.getMessage());
            }
            counts.merge(change.operation, 1L, Long::sum);
            String label = Values.textOf(change.members.get(Change.REF));
            if (change.operation.equals("insert") && !label.isEmpty()) {
                labels.add(label);
            }
        }
        return new Sent(body.toByteArray(), counts.getOrDefault("insert", 0L), counts.getOrDefault("update", 0L),
                counts.getOrDefault("delete", 0L), labels);
    }

    private static void add(ByteArrayOutputStream body, Map<String, Object> value) {
        byte[] line = Values.write(value);
        // A Json of the program keeps its line breaks. They are only between its parts, because a text in JSON cannot
        // have one. In a load, the rest would be a change of its own.
        for (int i = 0; i < line.length; i++) {
            if (line[i] == '\n' || line[i] == '\r') {
                line[i] = ' ';
            }
        }
        if (line.length >= MAX_LOAD - body.size()) {
            throw refuse("a load can have at most 256 MiB");
        }
        body.write(line, 0, line.length);
        body.write('\n');
    }

    static LoadResult saved(byte[] body, Sent sent, boolean isReplayed, String requestId) {
        Answer read = new Answer(body, sent, isReplayed);
        if (!read.isCommitted || read.isDryRun) {
            throw new Wrong();
        }
        return new LoadResult(read.change, sent.inserts, sent.updates, sent.deletes, read.refs, read.other, isReplayed,
                requestId);
    }

    static LoadDryRun checked(byte[] body, Sent sent, String requestId) {
        Answer read = new Answer(body, sent, false);
        return new LoadDryRun(sent.inserts, sent.updates, sent.deletes, read.roles, read.other, requestId);
    }

    /** The members of an answer to a load. The server must have counted the changes that were sent. */
    private static final class Answer {
        private boolean isCommitted;
        private boolean isDryRun;
        private long change;
        private long inserted = -1;
        private long updated = -1;
        private long deleted = -1;
        private Optional<Map<String, Long>> refs;
        private Optional<List<String>> roles = Optional.empty();
        private Map<String, Json> other = new LinkedHashMap<>();

        Answer(byte[] body, Sent sent, boolean isReplayed) {
            boolean[] isUntold = {isReplayed};
            refs = sent.labels.isEmpty() ? Optional.of(Map.of()) : Optional.empty();
            Answers.object(body, in -> name -> {
                switch (name) {
                    case "committed" -> isCommitted = in.bool();
                    case "dry_run" -> isDryRun = in.bool();
                    case "change" -> change = in.count();
                    case "inserted" -> inserted = in.count();
                    case "updated" -> updated = in.count();
                    case "deleted" -> deleted = in.count();
                    case "refs" -> refs = Optional.of(ids(in, sent.labels));
                    case "refs_complete" -> isUntold[0] |= !in.bool();
                    case "roles_changed" ->
                            roles = Optional.of(in.array("roles", Answers.MAX_ENTRIES, JsonReader::string));
                    default -> other.put(name, in.json());
                }
            });
            if (isUntold[0] && !sent.labels.isEmpty()) {
                refs = Optional.empty();
            }
            other = Collections.unmodifiableMap(other);
            if (inserted != sent.inserts || updated != sent.updates || deleted != sent.deletes) {
                throw new Wrong();
            }
        }

        private static Map<String, Long> ids(JsonReader in, Set<String> labels) {
            Map<String, Long> ids = new HashMap<>();
            in.object(labels.size(), label -> {
                if (!labels.contains(label)) {
                    throw new Wrong();
                }
                ids.put(label, in.id());
            });
            return Collections.unmodifiableMap(ids);
        }
    }
}
