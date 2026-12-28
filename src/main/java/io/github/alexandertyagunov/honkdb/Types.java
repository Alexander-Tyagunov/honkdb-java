package io.github.alexandertyagunov.honkdb;

import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.SavedNote;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The data that a {@link Client} takes and returns. The names can change until the first release.
 *
 * <p>{@code toString} of a type with data gives only a summary, so a log does not get the data by accident.
 */
public final class Types {
    private Types() {}

    /**
     * A query with its limits.
     *
     * @param text a query in HonkQuery. Never put a value from a person into it
     * @param params the values for the names in the text: "status" is the name for $status. The server puts a
     *     value in its place after it has read the text, so a value cannot change the query. A value is null, a
     *     {@link Boolean}, an integer, a {@link Double}, a {@link String}, a {@link BigDecimal}, a
     *     {@link java.time.LocalDate}, an {@link Instant}, an {@link Appointment} or a {@link Param}. A
     *     {@link List} of them is for "in $name"
     * @param maxRows the most rows of the result. 0 means the default of the server
     * @param zone the time zone of this query, such as "Europe/Berlin". Empty means that of the database
     */
    public record Query(String text, Map<String, ?> params, int maxRows, String zone) {
        public Query {
            Objects.requireNonNull(text, "text");
            params = copy(params);
            Objects.requireNonNull(zone, "zone");
        }

        public Query(String text) {
            this(text, Map.of(), 0, "");
        }

        public Query(String text, Map<String, ?> params) {
            this(text, params, 0, "");
        }

        @Override
        public String toString() {
            return "Query(" + text.length() + " chars, " + params.size() + " params)";
        }
    }

    /** A value of a parameter whose type Java cannot tell. */
    public static final class Param {
        final String type;
        final Object value;

        private Param(String type, Object value) {
            this.type = type;
            this.value = value;
        }

        /** An amount in a currency such as "EUR", for a field of the type money. */
        public static Param money(String currency, BigDecimal amount) {
            if (!currency.matches("[A-Z]{3}")) {
                throw HonkException.refuse("a currency has three capital letters, such as EUR");
            }
            return new Param("money " + currency, Objects.requireNonNull(amount, "amount"));
        }

        /** A record of a collection, for a field that links to it. */
        public static Param link(String collection, long id) {
            if (!Values.isPlain(collection) || id <= 0) {
                throw HonkException.refuse("a link needs a collection and an id");
            }
            return new Param("link " + collection, Long.toString(id));
        }

        /** One of the choices of a field. A String works too, when the field tells the type. */
        public static Param choice(String name) {
            return new Param("choice", Objects.requireNonNull(name, "name"));
        }

        @Override
        public String toString() {
            return "Param";
        }
    }

    /**
     * The answer to a query.
     *
     * <p>A row has one value for each column. Null is null for each type:
     *
     * <ul>
     *   <li>int, link: {@link Long}
     *   <li>float: {@link Double}
     *   <li>decimal, money: {@link BigDecimal}
     *   <li>bool: {@link Boolean}
     *   <li>string, choice: {@link String}
     *   <li>date: {@link java.time.LocalDate}
     *   <li>timestamp: {@link Instant}
     *   <li>appointment: {@link Appointment}
     *   <li>file: {@link FileInfo}
     *   <li>json, and a type that this version does not know: {@link Json}
     * </ul>
     *
     * @param types the type of each column, such as "int" or "link customers"
     * @param requestId finds the call in the log of the server
     */
    public record Result(
            List<String> columns, List<String> types, List<List<Object>> rows, Stats stats, String requestId) {
        /**
         * Each row as a map from the name of its column.
         *
         * @throws HonkException.Request when two columns have the same name, because one would be lost
         */
        public List<Map<String, Object>> records() {
            if (columns.stream().distinct().count() != columns.size()) {
                throw HonkException.refuse("two columns of the result have the same name");
            }
            List<Map<String, Object>> records = new ArrayList<>(rows.size());
            for (List<Object> row : rows) {
                Map<String, Object> record = new LinkedHashMap<>();
                for (int i = 0; i < row.size(); i++) {
                    record.put(columns.get(i), row.get(i));
                }
                records.add(record);
            }
            return records;
        }

        @Override
        public String toString() {
            return "Result(" + columns.size() + " columns, " + rows.size() + " rows)";
        }
    }

    /**
     * How the server ran a query. The plan is empty, and scanned and elapsed are 0, for a token with a role of
     * the database, because they depend on records that the role hides.
     *
     * @param truncated true when the limit of rows removed rows from the result
     */
    public record Stats(String plan, long rows, long scanned, boolean truncated, Duration elapsed) {
        @Override
        public String toString() {
            return "Stats(" + rows + " rows, truncated: " + truncated + ")";
        }
    }

    /**
     * JSON as text. It is only checked when the client sends it. A value from the server can have a name twice in an
     * object, because the server keeps what a person wrote. Many JSON libraries then use only the last one.
     */
    public record Json(String text) {
        public Json {
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return "Json(" + text.length() + " chars)";
        }
    }

    /**
     * A local time with its own time zone.
     *
     * @param local what a clock on the wall shows
     * @param zone a name such as "Europe/Paris". It is a text, because Java perhaps does not know the zone
     */
    public record Appointment(LocalDateTime local, String zone) {
        public Appointment {
            Objects.requireNonNull(local, "local");
            Objects.requireNonNull(zone, "zone");
        }

        @Override
        public String toString() {
            return "Appointment";
        }
    }

    /**
     * One operation of a write.
     *
     * <p>A value of a record is null, a {@link Boolean}, an integer, a {@link Double}, a {@link String}, a
     * {@link BigDecimal}, a {@link java.time.LocalDate}, an {@link Instant}, an {@link Appointment}, a
     * {@link NewFile} or a {@link Json}. A double is not exact: use BigDecimal for decimal and money fields. An
     * Instant and an Appointment keep their microseconds.
     */
    public static final class Change {
        static final String ADD_FIELDS = "add_fields";
        static final String WRONG_FILL = "the values of filling need at least one field, and no null. Without values, "
                + "leave it out";
        static final String RENAME_FIELD = "rename_field";
        static final String RENAME_COLLECTION = "rename_collection";
        static final String REUSE_NAMES = "reuse_names";
        static final String NO_NAMES = "a list of names to use again needs at least one name. Without one, "
                + "leave it out";

        static final String REF = "ref";
        static final String NO_LABEL = "a label must be a text that is not empty. Without one, leave it out";

        final String operation;
        final Map<String, ?> members;

        private Change(String operation, Map<String, ?> members) {
            this.operation = Objects.requireNonNull(operation, "operation");
            this.members = copy(members);
        }

        /** Adds a record. */
        public static Change insert(String collection, Map<String, ?> record) {
            return new Change("insert", Map.of("collection", collection, "record", copy(record)));
        }

        /** Changes the given fields of a record. */
        public static Change update(String collection, long id, Map<String, ?> record) {
            return new Change("update", Map.of("collection", collection, "id", id, "record", copy(record)));
        }

        /** Removes a record. */
        public static Change delete(String collection, long id) {
            return new Change("delete", Map.of("collection", collection, "id", id));
        }

        /**
         * Returns this update or delete with the values that the program read before. When one of them is different
         * now, the server saves nothing of the write, and the error is {@link HonkException.RecordChanged}.
         *
         * @param values at least one field, and no json or computed one. null is for a field without a value. For a
         *     field of the type file, the value is the hash of the file, see {@link FileInfo#sha256}
         */
        public Change expecting(Map<String, ?> values) {
            if (!operation.equals("update") && !operation.equals("delete")) {
                throw HonkException.refuse("only an update or a delete can expect values");
            }
            if (values == null || values.isEmpty()) {
                throw HonkException.refuse("expecting needs at least one value");
            }
            return with("expected", copy(values));
        }

        /**
         * Adds fields to a collection that exists. Call {@link Client#dryRun} with the change first: {@link AddedField}
         * tells which roles of the database would get the fields.
         *
         * @param fields each one has the members of a field in "create_collection", such as name, type and required
         */
        public static Change addFields(String collection, List<? extends Map<String, ?>> fields) {
            List<Map<String, Object>> all = new ArrayList<>(fields.size());
            fields.forEach(field -> all.add(copy(field)));
            return new Change(ADD_FIELDS, Map.of("collection", collection, "fields", all));
        }

        /**
         * Returns this {@link #addFields} with values of new fields for all records that are there. Without it, they
         * have null.
         *
         * @param values at least one field, and no null. A field of the type json or file cannot have one
         */
        public Change filling(Map<String, ?> values) {
            if (Values.isWrongFill(values)) {
                throw HonkException.refuse(WRONG_FILL);
            }
            return withForFields("fill", copy(values));
        }

        /**
         * Returns this {@link #addFields} with the decision of a person. true means: each role of the database that can
         * use the collection can use its new fields too. Without true, the error is
         * {@link HonkException.RolesCanUse} when there is such a role. The client never sets this itself.
         */
        public Change rolesCanUse(boolean canUse) {
            return withForFields("roles_can_use", canUse);
        }

        private Change withForFields(String member, Object value) {
            if (!operation.equals(ADD_FIELDS)) {
                throw HonkException.refuse("only addFields can have filling or rolesCanUse");
            }
            return with(member, value);
        }

        private Change with(String member, Object value) {
            Map<String, Object> all = new LinkedHashMap<>(members);
            all.put(member, value);
            return new Change(operation, all);
        }

        /**
         * Gives a stored or computed field another name. Queries, imports and programs that use the old name fail
         * afterwards, so call {@link Client#dryRun} with the change first. After the first rename in a database,
         * earlier versions of HonkDB cannot open it. {@link #undo} does not take a rename back: send a second one.
         */
        public static Change renameField(String collection, String field, String to) {
            return new Change(RENAME_FIELD, Map.of("collection", collection, "field", field, "to", to));
        }

        /** Gives a collection another name. The rest is as in {@link #renameField}. */
        public static Change renameCollection(String collection, String to) {
            return new Change(RENAME_COLLECTION, Map.of("collection", collection, "to", to));
        }

        /**
         * Returns this change with old names that it can use again. It is for {@link #renameField},
         * {@link #renameCollection}, {@link #addFields}, and for "create_collection" and "set_computed" in an
         * {@link #operation}. It needs a token with the role admin. A program that still uses such a name then reads
         * and writes other data, so the owner of the database decides. The client never sets this itself.
         *
         * @param names at least one
         */
        public Change reuseNames(List<String> names) {
            if (!Values.hasNames(names)) {
                throw HonkException.refuse(NO_NAMES);
            }
            return with(REUSE_NAMES, List.copyOf(names));
        }

        /**
         * Returns this insert with a label for its new record, for {@link Client#load}. A later change of the same load
         * can link to the record with a {@link Ref}.
         *
         * @param label 1 to 64 of the characters A-Z, a-z, 0-9, _ and -
         */
        public Change ref(String label) {
            if (Values.isBlank(label)) {
                throw HonkException.refuse(NO_LABEL);
            }
            return with(REF, label);
        }

        /** Takes back an earlier change. */
        public static Change undo(long change) {
            return new Change("undo", Map.of("change", change));
        }

        /** Saves a note together with other changes. Use {@link Client#remember} for a note alone. */
        public static Change remember(NewNote note) {
            return new Change(Notes.REMEMBER, note.members);
        }

        /** Deletes a note, as {@link Client#forget}. */
        public static Change forget(long id, long version) {
            return new Change(Notes.FORGET, Map.of("id", id, "version", version));
        }

        /**
         * Any other operation of the server, such as "create_collection", with its members. A member can also
         * be a {@link List} or a {@link Map}. When the members have "expected", it needs at least one value, as in
         * {@link #expecting}. This is not so for "publish", "go_back" and "set_type", where "expected" is a version or
         * a hash, and null has a meaning.
         */
        public static Change operation(String operation, Map<String, ?> members) {
            return new Change(operation, members);
        }

        @Override
        public String toString() {
            return "Change";
        }
    }

    /** The value of a link to a new record of the same {@link Client#load}, with the label of {@link Change#ref}. */
    public record Ref(String label) {
        public Ref {
            if (Values.isBlank(label)) {
                throw HonkException.refuse(Change.NO_LABEL);
            }
        }

        @Override
        public String toString() {
            return "Ref";
        }
    }

    /**
     * The function of {@link Client#edit}. It only calculates, because it can run up to 5 times.
     *
     * @param <E> the checked exception that it can throw
     */
    @FunctionalInterface
    public interface EditFunction<E extends Exception> {
        /** Returns the new values of the fields that change. An empty map or null means that nothing changes. */
        Map<String, ?> apply(RecordView record) throws E;
    }

    /**
     * The answer to a write that is on the disk.
     *
     * @param insertedIds one entry for each new record, in the order of the changes. An entry is empty when the server
     *     does not tell the id. This is only so when replayed is true
     * @param change the number in the history. It is 0 when the database keeps none, when nothing changed, and
     *     for a token with a role of the database
     * @param defaults the values that the server added to new records
     * @param areDefaultsCut true when some defaults are missing here, because there are too many
     * @param triggers the triggers that ran, or null
     * @param addedFields the fields that {@link Change#addFields} added. Empty means that the answer does not have
     *     them, such as a repeated one. The fields are saved then too
     * @param secondLinks warnings about links. It is empty when addedFields is
     * @param renamed the new names of {@link Change#renameField} and {@link Change#renameCollection}. Empty means that
     *     the answer to them does not have it, or that the answer is a repeated one. The new names are saved then too
     * @param schemaKept true after an {@link Change#undo} of a change that also changed the schema: the records have
     *     their earlier values, and the schema stays as it is. It is empty in a repeated answer, which does not tell it
     * @param note after the operations "purge" and "remove_history", a text for the person who erases data, with the
     *     next steps: old copies and backups still have the data
     * @param notes one entry for each {@link Change#remember}, in their order. It is empty when replayed is true. Then
     *     the whole write is saved. Do not send it again. Read the notes with {@link Client#recall} if you need their
     *     ids
     * @param content one entry for each operation of the content of a website, such as "add_document" or "publish", in
     *     their order. "create_content" has none. The values are as in {@link Content}. It is empty when the server did
     *     not tell it, as in a repeated answer. Then the whole write is saved. Do not send it again
     * @param other the members of the answer that this version does not read, by name
     * @param replayed true when an earlier try of this call saved the changes, and its answer was lost. Then defaults
     *     is empty and triggers is null, also when the server added values or ran triggers. See
     *     {@link Client.Builder#writeKeys}
     * @param requestId finds the call in the log of the server. When replayed is true, it is that of the last try
     */
    public record WriteResult(
            List<OptionalLong> insertedIds, long change, List<Defaults> defaults, boolean areDefaultsCut, Json triggers,
            Optional<List<AddedField>> addedFields, Optional<List<SecondLink>> secondLinks,
            Optional<List<Renamed>> renamed, Optional<Boolean> schemaKept, Optional<String> note,
            Optional<List<SavedNote>> notes, Optional<List<Map<String, Object>>> content, Map<String, Json> other,
            boolean replayed, String requestId) {
        @Override
        public String toString() {
            return "WriteResult(change " + change + ", " + insertedIds.size() + " new records)";
        }
    }

    /**
     * The answer of {@link Client#content}. Its values are null, {@link String}, {@link Boolean}, {@link Long},
     * {@link Double}, {@link List} and {@link Map}. A whole number that a Long cannot hold is a
     * {@link java.math.BigInteger}.
     *
     * @param answer all members of the answer
     * @param next empty for a complete answer. If not, ask again with the same members and those of next
     * @param requestId finds the call in the log of the server
     */
    public record Content(Map<String, Object> answer, Optional<Map<String, Object>> next, String requestId) {
        @Override
        public String toString() {
            return "Content(more: " + next.isPresent() + ")";
        }
    }

    /** The values that the server added to one new record. */
    public record Defaults(String collection, long id, Map<String, Object> record) {
        @Override
        public String toString() {
            return "Defaults(" + record.size() + " fields)";
        }
    }

    /**
     * What a write would do.
     *
     * @param more the number of records that are not in the list
     * @param triggers the triggers that ran, or null
     * @param addedFields the fields that {@link Change#addFields} would add. Empty means that the answer does not have
     *     them. It does not mean that no role of the database would see them
     * @param secondLinks warnings about links. It is empty when addedFields is
     * @param renamed the new names of {@link Change#renameField} and {@link Change#renameCollection}. Empty means that
     *     the answer to them does not have it
     * @param rolesChanged the roles of the database that can show something else after the change. Empty means that the
     *     server did not tell it: there are none, or the token does not have the role admin
     * @param outside a text for the person who renames: what keeps the old name
     * @param olderVersions a text for a person: earlier versions of HonkDB cannot open the database afterwards
     * @param reuseRisk a text for a person: the risk of {@link Change#reuseNames}
     * @param schemaKept as in {@link WriteResult}, but always told
     * @param notes one entry for each {@link Change#remember}, in their order. The id of a new note is empty
     * @param content as in {@link WriteResult}. The entry of a "publish" has the changes that visitors would see, and
     *     their hash
     * @param other the members of the answer that this version does not read, by name
     * @param requestId finds the call in the log of the server
     */
    public record DryRunResult(
            List<RecordChange> records, long more, Json triggers, Optional<List<AddedField>> addedFields,
            Optional<List<SecondLink>> secondLinks, Optional<List<Renamed>> renamed,
            Optional<List<String>> rolesChanged, Optional<String> outside, Optional<String> olderVersions,
            Optional<String> reuseRisk, boolean schemaKept, Optional<List<SavedNote>> notes,
            Optional<List<Map<String, Object>>> content, Map<String, Json> other, String requestId) {
        @Override
        public String toString() {
            return "DryRunResult(" + records.size() + " records, " + more + " more)";
        }
    }

    /**
     * A field that a write added, or would add.
     *
     * @param filled the number of records that got the value of {@link Change#filling}
     * @param visibleToRoles the roles of the database that would see the field. The server tells this only in a dry run
     * @param writableByRoles the roles of the database that would write the field, in the same way
     */
    public record AddedField(
            String collection, String field, long filled, RoleAccess visibleToRoles, RoleAccess writableByRoles) {
        @Override
        public String toString() {
            return "AddedField(" + filled + " filled)";
        }
    }

    /**
     * Tells which roles of the database have access. A token with the role admin gets the names. Another one gets only
     * yes or no.
     *
     * @param any tells if at least one role has access. Empty means that the server did not tell it. It does not mean
     *     that no role has access
     * @param names the names of the roles. Empty means that the server did not tell them, so look at any
     */
    public record RoleAccess(Optional<Boolean> any, Optional<List<String>> names) {
        static final RoleAccess NOT_TOLD = new RoleAccess(Optional.empty(), Optional.empty());

        @Override
        public String toString() {
            return any.isEmpty() ? "RoleAccess(not told)"
                    : "RoleAccess(any: " + any.get() + ", names told: " + names.isPresent() + ")";
        }
    }

    /**
     * A warning: the collection has two links to the target now, so has() in a query must name one of them.
     *
     * @param use the text for a query, such as "has(orders.customer)"
     */
    public record SecondLink(String collection, String field, String target, String use) {
        @Override
        public String toString() {
            return "SecondLink";
        }
    }

    /**
     * A field or a collection that a write renamed, or would rename.
     *
     * @param collection the name before the change
     * @param field the name before the change. It is empty when the collection has the new name
     * @param to the new name
     * @param rulesChanged the number of saved rules and unique groups with a new text
     * @param linksChanged the number of link fields with the new name of their target
     * @param rules the names of these rules and groups. Only a token with the role admin gets them
     * @param rolesNotChanged the names of the roles that do not work and keep their text. The server does not tell when
     *     there are none, and only a token with the role admin gets them
     */
    public record Renamed(
            String collection, Optional<String> field, String to, long rulesChanged, long linksChanged,
            Optional<List<String>> rules, Optional<List<String>> rolesNotChanged) {
        @Override
        public String toString() {
            return "Renamed(" + rulesChanged + " rules, " + linksChanged + " links)";
        }
    }

    /**
     * What the server tells about itself.
     *
     * @param version such as "0.2.0"
     * @param schemaChanges the operations of a write that change the fields or the name of a collection, such as
     *     "add_fields". It is empty for a server without them. A later server can have names that this version of the
     *     client does not know
     * @param keyLife how long the server keeps the key of a write, see {@link Client.Builder#writeKeys}. It is 0 when
     *     the server keeps none
     * @param hasMemory true when the server knows the notes of {@link Client#remember} and {@link Client#recall}
     * @param requestBytes the most bytes of a request, or 0 when the server does not tell it
     * @param loadBytes the most bytes of a {@link Client#load}, or 0 when the server does not tell it
     * @param requestId finds the call in the log of the server
     */
    public record ServerInfo(
            String version, List<String> schemaChanges, Duration keyLife, boolean hasMemory, long requestBytes,
            long loadBytes, String requestId) {
        @Override
        public String toString() {
            return "ServerInfo(" + schemaChanges.size() + " schema changes)";
        }
    }

    /**
     * A record at one time. Its values have the classes of {@link Result}.
     *
     * @param record null when there was no record, and when isPurged is true
     * @param isPurged true when somebody removed the values for ever
     */
    public record State(Map<String, Object> record, boolean isPurged) {
        static final State NONE = new State(null, false);

        @Override
        public String toString() {
            return "State(" + (record == null ? 0 : record.size()) + " fields, purged: " + isPurged + ")";
        }
    }

    /**
     * A record before and after a change.
     *
     * @param id is empty only for a new record in a dry run, when the role of the token must not know the next id
     */
    public record RecordChange(String collection, OptionalLong id, State before, State after) {
        @Override
        public String toString() {
            return "RecordChange(" + (id.isPresent() ? id.getAsLong() : "new") + ")";
        }
    }

    /**
     * Selects a part of the history. 0 and an empty text mean "not given".
     *
     * @param collection with id, selects the changes of one record
     * @param change selects the records of one change
     * @param before selects changes before this number
     * @param limit the most entries
     */
    public record HistoryRequest(String collection, long id, long change, long before, int limit) {
        public HistoryRequest {
            Objects.requireNonNull(collection, "collection");
        }

        /** The last changes. */
        public static HistoryRequest latest(int limit) {
            return new HistoryRequest("", 0, 0, 0, limit);
        }

        /** The changes of one record. */
        public static HistoryRequest ofRecord(String collection, long id) {
            return new HistoryRequest(collection, id, 0, 0, 0);
        }

        /** The records of one change. */
        public static HistoryRequest ofChange(long change) {
            return new HistoryRequest("", 0, change, 0, 0);
        }
    }

    /**
     * A part of the history, with the newest change first.
     *
     * @param records the records of one change, when the request selected a change
     * @param more the number of entries that are not in the answer
     * @param requestId finds the call in the log of the server
     */
    public record History(List<HistoryEntry> changes, List<RecordChange> records, long more, String requestId) {
        @Override
        public String toString() {
            return "History(" + changes.size() + " changes, " + records.size() + " records)";
        }
    }

    /**
     * One change.
     *
     * @param undoes the change that this one takes back, or 0
     * @param records the number of records that changed
     * @param isSchema true when the change is one of the structure
     * @param renamed a text for each new name in the change, such as "renamed customers.phone to customers.mobile".
     *     Only a token with the role admin gets it
     * @param before the record before, only in the changes of one record
     * @param after the record after, only in the changes of one record
     */
    public record HistoryEntry(
            long change, Instant at, String by, String reason, long undoes, long records, boolean isSchema,
            Optional<List<String>> renamed, State before, State after) {
        @Override
        public String toString() {
            return "HistoryEntry(" + change + ")";
        }
    }

    /** A field of the type file in a record. */
    public record FilePlace(String collection, long id, String field) {}

    /**
     * A file to save.
     *
     * @param type the media type. Empty means that the server takes it from the name
     */
    public record NewFile(String name, String type, byte[] content) {
        public NewFile {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(content, "content");
        }

        @Override
        public String toString() {
            return "NewFile(" + content.length + " bytes)";
        }
    }

    /** What an upload replaces. When the field has another file, the server saves nothing. */
    public static final class ExpectedFile {
        /** Empty for a field without a file. */
        final String sha256;

        private ExpectedFile(String sha256) {
            this.sha256 = sha256;
        }

        /**
         * Only the file with this hash. The hash is as private as the file.
         *
         * @param sha256 from {@link StoredFile#sha256} or {@link FileInfo#sha256}
         */
        public static ExpectedFile hash(String sha256) {
            if (sha256 == null || !Values.isHash(sha256)) {
                throw HonkException.refuse("an expected file needs a SHA-256 of 64 small hexadecimal digits");
            }
            return new ExpectedFile(sha256);
        }

        /** No file: the field must be without a value. */
        public static ExpectedFile noFile() {
            return new ExpectedFile("");
        }

        @Override
        public String toString() {
            return "ExpectedFile";
        }
    }

    /**
     * A file from the database. Its name and content come from the person who saved it, so do not make a path
     * from the name.
     *
     * @param sha256 the hash of the content, which the client has compared. Empty means that the server did not tell
     *     it. It is as private as the file
     * @param requestId finds the call in the log of the server
     */
    public record StoredFile(String name, byte[] content, Optional<String> sha256, String requestId) {
        @Override
        public String toString() {
            return "StoredFile(" + content.length + " bytes)";
        }
    }

    /**
     * Describes a file in the result of a query.
     *
     * @param sha256 the hash of the content. Empty means that the server did not tell it. It is as private as the file
     */
    public record FileInfo(String name, String type, long size, Optional<String> sha256) {
        @Override
        public String toString() {
            return "FileInfo(" + size + " bytes)";
        }
    }

    /**
     * A complete copy of the database on the server.
     *
     * @param requestId finds the call in the log of the server
     */
    public record Backup(String file, long records, String requestId) {
        @Override
        public String toString() {
            return "Backup(" + records + " records)";
        }
    }

    /** Map.copyOf refuses null values, and a record can have them. */
    private static Map<String, Object> copy(Map<String, ?> map) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }
}
