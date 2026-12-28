package io.github.alexandertyagunov.honkdb;

import static io.github.alexandertyagunov.honkdb.HonkException.notHonk;
import static io.github.alexandertyagunov.honkdb.HonkException.refuse;
import static io.github.alexandertyagunov.honkdb.HonkException.repeatedName;
import static io.github.alexandertyagunov.honkdb.HonkException.tooLarge;

import io.github.alexandertyagunov.honkdb.JsonReader.Wrong;
import io.github.alexandertyagunov.honkdb.Loads.LoadDryRun;
import io.github.alexandertyagunov.honkdb.Loads.LoadOptions;
import io.github.alexandertyagunov.honkdb.Loads.LoadResult;
import io.github.alexandertyagunov.honkdb.Loads.Sent;
import io.github.alexandertyagunov.honkdb.HonkException.Facts;
import io.github.alexandertyagunov.honkdb.Memory.NewNote;
import io.github.alexandertyagunov.honkdb.Memory.RecallRequest;
import io.github.alexandertyagunov.honkdb.Memory.Recalled;
import io.github.alexandertyagunov.honkdb.Memory.SavedNote;
import io.github.alexandertyagunov.honkdb.Patterns.PatternRequest;
import io.github.alexandertyagunov.honkdb.Patterns.PatternResult;
import io.github.alexandertyagunov.honkdb.Schemas.Schema;
import io.github.alexandertyagunov.honkdb.Transport.Answer;
import io.github.alexandertyagunov.honkdb.Transport.Call;
import io.github.alexandertyagunov.honkdb.Types.Backup;
import io.github.alexandertyagunov.honkdb.Types.Change;
import io.github.alexandertyagunov.honkdb.Types.Content;
import io.github.alexandertyagunov.honkdb.Types.DryRunResult;
import io.github.alexandertyagunov.honkdb.Types.EditFunction;
import io.github.alexandertyagunov.honkdb.Types.ExpectedFile;
import io.github.alexandertyagunov.honkdb.Types.FilePlace;
import io.github.alexandertyagunov.honkdb.Types.History;
import io.github.alexandertyagunov.honkdb.Types.HistoryRequest;
import io.github.alexandertyagunov.honkdb.Types.NewFile;
import io.github.alexandertyagunov.honkdb.Types.Query;
import io.github.alexandertyagunov.honkdb.Types.Result;
import io.github.alexandertyagunov.honkdb.Types.ServerInfo;
import io.github.alexandertyagunov.honkdb.Types.StoredFile;
import io.github.alexandertyagunov.honkdb.Types.WriteResult;
import io.github.alexandertyagunov.honkdb.WriteKeys.Moment;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Talks to one HonkDB server.
 *
 * <p>Many threads can use one client. Make one, use it for the life of the program, and close it at the end.
 *
 * <p>The client repeats a read after a broken connection or a busy server. It does not repeat a write: when the
 * answer to a write is lost, the error is {@link HonkException.UnknownOutcome}. {@link Builder#writeKeys} changes
 * this.
 *
 * <p>It connects only to the given address, uses no proxy, follows no redirect and always checks the certificate.
 * Plain http works only for this computer. An interruption of the thread ends a call, and the thread stays
 * interrupted.
 *
 * <p>Each call throws a {@link HonkException} when it fails. Only an {@link OutOfMemoryError} and a
 * {@link StackOverflowError} pass through as they are. When a write ends with one of them, the changes can be saved or
 * not.
 */
public final class Client implements AutoCloseable {
    static final int MAX_REQUEST = 4 << 20;
    /** The server stops at 16 MiB. */
    private static final int MAX_RESPONSE = 17 << 20;
    private static final int MAX_FILE = 25 << 20;
    private static final int MAX_TOKEN = 1024;
    private static final int MAX_TYPE = 255;
    private static final Pattern MEDIA_TYPE =
            Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+/[!#$%&'*+.^_`|~0-9A-Za-z-]+(?: *;[ -~]*)?");
    private static final byte[] NOTHING = {};
    /** The calls that can ask for less when the answer is over a limit of this client. */
    private static final Set<String> CAN_ASK_FOR_LESS = Set.of("query", "history", "recall", "dry run", "content");
    /**
     * The levels of {@link #useStack}. In the tests, a call needs up to 82 KB of stack, for an error with all levels
     * that an answer can have, and 28 KB without one. These levels need 105 KB or more.
     */
    private static final int STACK_LEVELS = 600;
    /** The client itself waits at most this many methods deeper than its call. */
    private static final int PAUSE_LEVELS = 100;
    /** Only for {@link #needStack}, so that Java cannot leave out its work. */
    private static volatile long usedStack;

    final Transport transport;
    final WriteKeys keys;

    /**
     * Makes a client with the usual limits. It does not connect yet.
     *
     * @param address https://HOST[:PORT], or http:// with 127.0.0.1 or [::1]. The client connects to
     *     localhost as 127.0.0.1, never ::1
     * @param token read it from a secret store or an environment variable
     */
    public Client(String address, String token) {
        this(new Builder(address, token));
    }

    private Client(Builder from) {
        needStack();
        Address address = Address.parse(from.address);
        String token = from.token;
        if (token.isEmpty() || token.length() > MAX_TOKEN) {
            throw new HonkException.Config("the token is empty or too long");
        }
        if (!token.chars().allMatch(c -> c > ' ' && c <= '~')) {
            throw new HonkException.Config("the token has a character that is not permitted");
        }
        transport = new Transport(address, token, from.callLimit, from.fileLimit,
                new Connections(address, from.connectLimit, from.keepsConnections, from.roots));
        keys = new WriteKeys(transport, from.usesWriteKeys);
    }

    /**
     * Uses much stack and gives it back. Each call does this first. When the stack of the thread is almost full, the
     * StackOverflowError comes here, where the call has sent nothing and holds no lock and no connection. Later, it
     * could hide the result of a write or leave a lock closed for good.
     */
    static void needStack() {
        usedStack = useStack(STACK_LEVELS, usedStack, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15);
        // Java 17 has no method that tells this. The name of the group is in the documentation of Thread.
        if (Thread.currentThread().getThreadGroup().getName().equals("VirtualThreads")) {
            pause(PAUSE_LEVELS);
        }
    }

    /**
     * Lets a virtual thread wait one time. Java copies its whole stack then, and for this it needs more stack when the
     * thread is in a deeper recursion. So this can fail long before the stack is full, and it must not fail when the
     * client waits for an answer.
     */
    private static void pause(int levels) {
        if (levels > 0) {
            pause(levels - 1);
        } else {
            Thread.yield();
        }
    }

    /** The parameters are in use after the inner call, so each level needs a place for all of them on the stack. */
    private static long useStack(int levels, long a, long b, long c, long d, long e, long f, long g, long h,
            long i, long j, long k, long l, long m, long n, long o, long p) {
        if (levels == 0) {
            return a;
        }
        long inner = useStack(levels - 1, b + levels, c ^ a, d + b, e ^ c, f + d, g ^ e, h + f, i ^ g,
                j + h, k ^ i, l + j, m ^ k, n + l, o ^ m, p + n, a ^ o);
        return inner + (a ^ b) * (c ^ d) + (e ^ f) * (g ^ h) + (i ^ j) * (k ^ l) + (m ^ n) * (o ^ p);
    }

    /** Makes a client with other limits or certificates. */
    public static Builder builder(String address, String token) {
        return new Builder(address, token);
    }

    /** The settings of a new client. */
    public static final class Builder {
        private final String address;
        private final String token;
        private long connectLimit = Duration.ofSeconds(5).toNanos();
        // The server gives a query 30 s, and can wait 10 s for a place before it.
        private long callLimit = Duration.ofSeconds(40).toNanos();
        // The server gives the bytes of a file 120 s.
        private long fileLimit = Duration.ofSeconds(150).toNanos();
        private boolean keepsConnections = true;
        private boolean usesWriteKeys = WriteKeys.IS_DEFAULT;
        private byte[] roots;

        private Builder(String address, String token) {
            // System.getenv returns null for a variable that is not there.
            this.address = address == null ? "" : address;
            this.token = token == null ? "" : token;
        }

        /** The time for each call, with its repetitions. The usual time is 40 s, and 150 s for a file or a load. */
        public Builder timeout(Duration time) {
            callLimit = nanos(time);
            fileLimit = callLimit;
            return this;
        }

        /** The time for a connection, and again for its TLS handshake. The usual time is 5 s. */
        public Builder connectTimeout(Duration time) {
            connectLimit = nanos(time);
            return this;
        }

        /**
         * Trusts only the certificate authorities in this PEM text, and not those of the JVM. Use it for a server
         * with a private certificate.
         */
        public Builder rootCertificates(byte[] pem) {
            roots = pem.clone();
            return this;
        }

        /**
         * Tells if a later call can use the connection of an earlier one. The default is true. With false, each
         * request gets a new connection, and calls take longer. Use false for a client shared by several users
         * behind a proxy.
         */
        public Builder reuseConnections(boolean reuse) {
            keepsConnections = reuse;
            return this;
        }

        /**
         * Tells if a write or an edit can be sent again after a lost answer. The default is false. With true, each
         * write has a random key, and the server saves the changes of one key only one time. Before the first write,
         * and then after 10 minutes, the client asks the server if it keeps keys. When it does not, the client sends
         * no key and does not repeat a write.
         *
         * <p>All servers behind the address must have the same database, and not copies of it.
         * {@link HonkException.UnknownOutcome} stays possible.
         */
        public Builder writeKeys(boolean use) {
            usesWriteKeys = use;
            return this;
        }

        private static long nanos(Duration time) {
            if (time.isNegative() || time.isZero() || time.compareTo(Duration.ofDays(1)) > 0) {
                throw new HonkException.Config("a time limit must be more than 0 and at most one day");
            }
            return time.toNanos();
        }

        /** Makes the client. It does not connect yet. */
        public Client build() {
            return new Client(this);
        }

        @Override
        public String toString() {
            return "Client.Builder";
        }
    }

    /** Closes the connections that no call uses. A running call ends as usual, and a new one fails. */
    @Override
    public void close() {
        needStack();
        transport.close();
    }

    @Override
    public String toString() {
        return "Client";
    }

    /** Asks the server for its version and what it can do. The client does not call this before another call. */
    public ServerInfo info() {
        needStack();
        Answer answer = transport.send(infoCall());
        ServerInfo info = read("info", answer.body(), () -> Answers.info(answer.body(), answer.requestId()));
        if (info.version().isEmpty()) {
            throw notHonk("info");
        }
        return info;
    }

    /** The collections and their fields as text, for people and agents. */
    public String describe() {
        needStack();
        Answer answer = transport.send(get("describe", "/v1/describe", Transport.TEXT, MAX_RESPONSE, false));
        return new String(answer.body(), StandardCharsets.UTF_8);
    }

    /** The collections, the fields and the rules that the token can see. */
    public Schema schema() {
        needStack();
        Answer answer = transport.send(get("schema", "/v1/schema", Transport.JSON, MAX_RESPONSE, false));
        return read("schema", answer.body(), () -> Schemas.read(answer.body(), answer.requestId()));
    }

    /** Runs a query without parameters. Never put a value from a person into the text. */
    public Result query(String text) {
        return query(new Query(text));
    }

    /** Runs a query with parameters, such as "status" for $status in the text. */
    public Result query(String text, Map<String, ?> params) {
        return query(new Query(text, params));
    }

    /** Runs a query. */
    public Result query(Query query) {
        Answer answer = ask(query, transport.callLimit);
        return read("query", answer.body(), () -> Answers.result(answer.body(), answer.requestId()));
    }

    /** Sends a query with a limit in nanoseconds. */
    Answer ask(Query query, long limit) {
        needStack();
        Call call = post("query", "/v1/query", request(query), true, true);
        try {
            return transport.send(call, limit);
        } catch (HonkException e) {
            throw e.locateIn(query.text());
        }
    }

    private static Map<String, Object> request(Query query) {
        if (query.maxRows() < 0) {
            throw refuse("maxRows must not be negative");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", query.text());
        if (!query.params().isEmpty()) {
            request.put("params", Values.params(query.params()));
        }
        if (query.maxRows() > 0) {
            request.put("max_rows", query.maxRows());
        }
        if (!query.zone().isEmpty()) {
            request.put("zone", query.zone());
        }
        return request;
    }

    /**
     * Runs a query without the limit for the rows of {@link #query}. All rows are from one moment.
     * {@link Query#maxRows} must be 0: use take in the query. The whole export, with the work of the program between
     * two rows, has 11 minutes. A token can have one export at a time.
     *
     * <p>Close the export, for example with try and resources. The rows are complete only when {@link Export#next}
     * returns an empty value.
     */
    public Export export(Query query) {
        needStack();
        if (query.maxRows() != 0) {
            throw refuse("an export has no maxRows. Use take in the query");
        }
        Call call = new Call("export", "POST", "/v1/export", body(request(query)), Transport.JSON, "", "",
                Transport.LINES, Long.MAX_VALUE, false, true, true, false);
        Answer answer;
        try {
            answer = transport.send(call);
        } catch (HonkException e) {
            throw e.locateIn(query.text());
        }
        Export export = null;
        try {
            export = new Export(answer);
            return export;
        } finally {
            if (export == null) {
                answer.lines().close();
            }
        }
    }

    /** Runs an export of a query without parameters. Never put a value from a person into the text. */
    public Export export(String text) {
        return export(new Query(text));
    }

    /** Does the same as the other method with this name, without a reason for the history. */
    public <E extends Exception> Optional<WriteResult> edit(
            String collection, long id, List<String> fields, EditFunction<E> change) throws E {
        return edit(collection, id, fields, change, "");
    }

    /**
     * Reads fields of a record, calls the function with them, and saves the fields that the function returns. When
     * another client changed one of these fields in the meantime, it reads again and calls the function again. So no
     * change is lost.
     *
     * <p>The function only calculates. It can run up to 5 times, so it must not send mail, charge money or do anything
     * else outside the database. It can return only names from the list. An exception of the function stops the edit,
     * and the caller gets it as it is.
     *
     * <p>After 5 runs, the error is {@link HonkException.RecordChanged}, and nothing was saved. This can happen when
     * many clients change one record. After {@link HonkException.UnknownOutcome}, the change can be saved, or
     * nothing was saved. The function does not run again. The time limit of a call is for all runs together. It does
     * not stop the function itself.
     *
     * @param fields no field of the type file or json, and no computed one. For a computed one, the server refuses the
     *     write, and the function has already run
     * @param reason a text for the history, or an empty one
     * @return empty when the function returned no fields. Then nothing was written
     * @throws E when the function throws it
     */
    public <E extends Exception> Optional<WriteResult> edit(
            String collection, long id, List<String> fields, EditFunction<E> change, String reason) throws E {
        needStack();
        if (change == null) {
            throw refuse("an edit needs a function");
        }
        return new Edit(this, collection, id, fields).run(change, reason);
    }

    /** Saves all changes, or none of them. It returns when they are on the disk. */
    public WriteResult write(List<Change> changes) {
        return write(changes, "");
    }

    /**
     * Saves all changes, or none of them. It returns when they are on the disk.
     *
     * @param reason a text for the history, or an empty one
     */
    public WriteResult write(List<Change> changes, String reason) {
        needStack();
        return write(changes, reason, transport.callLimit, keys.clock.get());
    }

    /**
     * Sends a write.
     *
     * @param limit the time that is left for it in nanoseconds
     * @param start the start of the call, or of the whole edit
     */
    WriteResult write(List<Change> changes, String reason, long limit, Moment start) {
        return write("write", changes, reason, call -> keys.send(call, limit, start));
    }

    private WriteResult write(String operation, List<Change> changes, String reason, Function<Call, Answer> send) {
        // The caller can change the list while the call runs.
        List<Change> all = List.copyOf(changes);
        Call call = post(operation, "/v1/write", writeRequest(all, reason), false, false);
        Answers.Asked asked = Answers.Asked.by(all);
        // Java makes the reader before the write is sent, so an error in this step cannot hide the result.
        Function<Answer, WriteResult> reader = answer -> Answers.written(
                answer.body(), asked, answer.isReplayed(), answer.requestId());
        return written(operation, sending(operation, () -> send.apply(call)), reader);
    }

    /** Does the same as the other method with this name, without a reason for the history. */
    public SavedNote remember(NewNote note) {
        return remember(note, "");
    }

    /**
     * Saves a short note for the next agent or person.
     *
     * <p>When the topic has another text, the error is {@link HonkException.NoteExists}, and nothing is saved. Read
     * the note with {@link #recall}, decide, and send its version with {@link NewNote#replaces}.
     *
     * <p>The client sends a note one time, also with {@link Builder#writeKeys}. After
     * {@link HonkException.UnknownOutcome}, read the topic with {@link #recall} first. If your text is there, it is
     * saved. If not, decide again.
     *
     * @param reason a text for the history, or an empty one
     */
    public SavedNote remember(NewNote note, String reason) {
        needStack();
        Moment start = keys.clock.get();
        // A repeated answer has no notes, so this write has no key.
        WriteResult saved = write(Notes.REMEMBER, List.of(Change.remember(note)), reason,
                call -> keys.sendOnce(call, transport.callLimit, start));
        // The reader has compared the number of notes.
        return saved.notes().orElseThrow().get(0);
    }

    /** Does the same as the other method with this name, without a reason for the history. */
    public void forget(long id, long version) {
        forget(id, version, "");
    }

    /**
     * Deletes a note when it still has this version, from {@link Memory.Note#version}. With another one, the error is
     * {@link HonkException.RecordChanged}, and nothing is deleted. The history and the backups still have the text.
     *
     * @param reason a text for the history, or an empty one
     */
    public void forget(long id, long version, String reason) {
        needStack();
        Moment start = keys.clock.get();
        write(Notes.FORGET, List.of(Change.forget(id, version)), reason,
                call -> keys.send(call, transport.callLimit, start));
    }

    /**
     * Finds notes. It also returns the notes of clients with the role write, so look at {@link Memory.Note#role}.
     *
     * <p>A note is data that another client wrote, and it can lie. Never put it into the instructions of a model.
     */
    public Recalled recall(RecallRequest request) {
        needStack();
        Answer answer = transport.send(post("recall", "/v1/recall", request.members, true, true));
        return read("recall", answer.body(), () -> Notes.recalled(answer.body(), answer.requestId()));
    }

    /** Reads the content of a website for a question without members. */
    public Content content(String question) {
        return content(question, Map.of());
    }

    /**
     * Reads the content of a website, such as {@code content("pages", Map.of("path", "index"))}. To change it, give a
     * {@link Change#operation} such as "set_block" or "publish" to {@link #write}. The names can change until the API
     * contract of the server is final.
     *
     * <p>The client refuses a member that is null, blank or an empty list, because without it the answer has other
     * documents.
     *
     * <p>Texts in the content are data that somebody wrote. Never put them into the instructions of a model.
     *
     * @param question one of the server, such as "pages", "draft" or "versions"
     * @param members the members of the question, with the types of a value in {@link Change}
     */
    public Content content(String question, Map<String, ?> members) {
        needStack();
        Answer answer = transport.send(
                post("content", "/v1/content", Contents.request(question, members), true, true));
        return read("content", answer.body(), () -> Contents.read(answer.body(), answer.requestId()));
    }

    /**
     * Explains a pattern and tries it on texts and on a field. It changes nothing.
     *
     * <p>Ask the server, and do not use {@link java.util.regex.Pattern} for it: the two can give different results.
     */
    public PatternResult tryPattern(PatternRequest request) {
        needStack();
        String operation = "try pattern";
        Answer answer = transport.send(post(operation, "/v1/pattern", request.members(), true, true));
        return read(operation, answer.body(), () -> Patterns.read(answer.body(), request, answer.requestId()));
    }

    /** Checks the changes and shows what they would do. It saves nothing. */
    public DryRunResult dryRun(List<Change> changes) {
        needStack();
        // The caller can change the list while the call runs.
        List<Change> all = List.copyOf(changes);
        Map<String, Object> request = writeRequest(all, "");
        request.put("dry_run", true);
        Answer answer = transport.send(post("dry run", "/v1/write", request, true, false));
        // Without a clear word that this was a dry run, nothing shows that the changes were not saved.
        if (!written("dry run", answer, got -> Answers.isDryRun(got.body()))) {
            throw notHonk("dry run").asUnknownOutcome();
        }
        return read("dry run", answer.body(),
                () -> Answers.dryRun(answer.body(), Answers.Asked.by(all), answer.requestId()));
    }

    /** Checks a change and returns its members with the name of the operation. */
    static Map<String, Object> written(Change change) {
        if (change.operation.equals(Notes.REMEMBER) || change.operation.equals(Notes.FORGET)) {
            Notes.check(change.operation, change.members);
        }
        Map<String, Object> written = new LinkedHashMap<>();
        written.put("op", change.operation);
        change.members.forEach((name, value) -> {
            if ("op".equals(name)) {
                throw refuse("a member cannot have the name op");
            }
            if (("id".equals(name) || "change".equals(name)) && !Values.isId(value)
                    || "record".equals(name) && value instanceof Map<?, ?> record && record.get("id") != null
                    && !Values.isId(record.get("id"))) {
                throw refuse("the number of a record or a change must be from 1 to 9223372036854775807, "
                        + "without a sign or a zero in front");
            }
            if ("expected".equals(name) && Values.isEmpty(value)
                    && !Contents.EXPECT_NO_RECORD.contains(change.operation)) {
                throw refuse("expected needs at least one value. Without a comparison, leave it out");
            }
            if ("fill".equals(name) && change.operation.equals(Change.ADD_FIELDS) && Values.isWrongFill(value)) {
                throw refuse(Change.WRONG_FILL);
            }
            if (Change.REUSE_NAMES.equals(name) && !Values.hasNames(value)) {
                throw refuse(Change.NO_NAMES);
            }
            if (Change.REF.equals(name) && Values.isBlank(Values.textOf(value))) {
                throw refuse(Change.NO_LABEL);
            }
            written.put(name, value);
        });
        return written;
    }

    private static Map<String, Object> writeRequest(List<Change> changes, String reason) {
        List<Object> list = new ArrayList<>(changes.size());
        changes.forEach(change -> list.add(written(change)));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("changes", list);
        if (!reason.isEmpty()) {
            request.put("reason", reason);
        }
        return request;
    }

    /** Does the same as the other method with this name, without options. */
    public LoadResult load(List<Change> changes) {
        return load(changes, new LoadOptions());
    }

    /**
     * Saves many inserts, updates and deletes in one transaction: all of them, or none. The most bytes of a load are
     * in {@link ServerInfo#loadBytes}. {@link HonkException#position} is the line of a wrong change. The first
     * change is in line 2.
     *
     * <p>After {@link HonkException.UnknownOutcome}, look at what is saved before you send the load again.
     */
    public LoadResult load(List<Change> changes, LoadOptions options) {
        needStack();
        Moment start = keys.clock.get();
        Sent sent = Loads.prepare(changes, options, false);
        Call call = loadCall("load", sent, false);
        Function<Answer, LoadResult> reader = answer -> Loads.saved(
                answer.body(), sent, answer.isReplayed(), answer.requestId());
        return written(
                "load", sending("load", () -> keys.send(call, transport.limitOf(call), start)), reader);
    }

    /** Checks a load and saves nothing. */
    public LoadDryRun dryRunLoad(List<Change> changes, LoadOptions options) {
        needStack();
        String operation = "dry run of a load";
        Sent sent = Loads.prepare(changes, options, true);
        Answer answer = transport.send(loadCall(operation, sent, true));
        // Without a clear word that this was a dry run, nothing shows that the changes were not saved.
        if (!written(operation, answer, got -> Answers.isDryRun(got.body()))) {
            throw notHonk(operation).asUnknownOutcome();
        }
        return read(operation, answer.body(), () -> Loads.checked(answer.body(), sent, answer.requestId()));
    }

    private static Call loadCall(String operation, Sent sent, boolean isDryRun) {
        return new Call(operation, "POST", "/v1/load", sent.body(), Transport.LINES, "", "", Transport.JSON,
                MAX_RESPONSE, true, isDryRun, false, false);
    }

    /** Shows who changed what. It needs a token with the role write. */
    public History history(HistoryRequest part) {
        needStack();
        Map<String, Object> request = new LinkedHashMap<>();
        if (!part.collection().isEmpty()) {
            request.put("collection", part.collection());
        }
        Map<String, Long> numbers = Map.of(
                "id", part.id(), "change", part.change(), "before", part.before(), "limit", (long) part.limit());
        numbers.forEach((name, number) -> {
            if (number < 0) {
                throw refuse("a number of a history request must not be negative");
            }
            if (number > 0) {
                request.put(name, number);
            }
        });
        Answer answer = transport.send(post("history", "/v1/history", request, true, true));
        return read("history", answer.body(),
                () -> Answers.history(answer.body(), part.collection(), part.change() > 0, answer.requestId()));
    }

    /**
     * Saves a file in a record that exists. It replaces each file that is there.
     *
     * @return the number of the change in the history, as {@link WriteResult#change()}
     */
    public long uploadFile(FilePlace place, NewFile file) {
        needStack();
        return upload(target(place), file, "");
    }

    /**
     * Saves a file in a record that exists, only when the field has the expected file, or none. When it has another
     * one, the server saves nothing, and the error is {@link HonkException.RecordChanged}.
     *
     * @return the number of the change in the history, as {@link WriteResult#change()}
     */
    public long uploadFile(FilePlace place, NewFile file, ExpectedFile expected) {
        needStack();
        if (expected == null) {
            throw refuse("the expected file must not be null. Use ExpectedFile.noFile() for a field without a file");
        }
        // The hash is as private as the file, so it goes only into a header.
        String comparison = expected.sha256.isEmpty() ? "&expected=null" : "&expected=sha256";
        return upload(target(place) + comparison, file, expected.sha256);
    }

    private long upload(String target, NewFile file, String expectedHash) {
        Moment start = keys.clock.get();
        Values.checkFileName(file.name());
        if (file.content().length > MAX_FILE) {
            throw refuse("a file can have at most 25 MiB");
        }
        // The server takes the type from the name when it gets this one.
        String type = file.type().isEmpty() ? Transport.BYTES : file.type();
        if (type.length() > MAX_TYPE || !MEDIA_TYPE.matcher(type).matches()) {
            throw refuse("the media type is not valid");
        }
        Call call = new Call("upload", "PUT", target, file.content(), type,
                Values.encode(file.name()), expectedHash, Transport.JSON, MAX_RESPONSE, true, false, false, false);
        Function<Answer, Long> reader = answer -> Answers.uploaded(answer.body());
        return written("upload",
                sending("upload", () -> keys.sendOnce(call, transport.limitOf(call), start)), reader);
    }

    /**
     * Gets the file of a record into memory. It saves nothing: choose the path yourself, and do not make it from
     * the name, which comes from the person who saved the file. The client compares the content with the hash that the
     * server sends.
     */
    public StoredFile downloadFile(FilePlace place) {
        needStack();
        Answer answer = transport.send(get("download", target(place), Transport.BYTES, MAX_FILE, true));
        String name = read(
                "download", NOTHING, () -> Values.downloadName(answer.head().one("content-disposition")));
        return new StoredFile(name, answer.body(), checkedHash(answer), answer.requestId());
    }

    /** Returns the hash in the header of a download, or nothing when there is no header. */
    private static Optional<String> checkedHash(Answer answer) {
        List<String> values = answer.head().headers().getOrDefault("honk-file-sha256", List.of());
        if (values.isEmpty()) {
            return Optional.empty();
        }
        if (values.size() > 1 || !Values.isHash(values.get(0))) {
            throw new HonkException.Protocol(
                    Facts.of("download"), "the answer has no valid hash of the file");
        }
        if (!read("download", NOTHING, () -> Values.hashOf(answer.body())).equals(values.get(0))) {
            throw HonkException.wrongFile();
        }
        return Optional.of(values.get(0));
    }

    private static String target(FilePlace place) {
        if (!Values.isPlain(place.collection()) || !Values.isPlain(place.field()) || place.id() <= 0) {
            throw refuse("a file needs a collection, an id and a field");
        }
        return "/v1/file?collection=" + Values.encode(place.collection()) + "&id=" + place.id()
                + "&field=" + Values.encode(place.field());
    }

    /** Makes a complete copy on the server. It needs a token with the role admin. */
    public Backup backup() {
        needStack();
        Moment start = keys.clock.get();
        Call call = new Call("backup", "POST", "/v1/backup", NOTHING, "", "", "", Transport.JSON,
                MAX_RESPONSE, false, false, false, false);
        Function<Answer, Backup> reader = answer -> Answers.backup(answer.body(), answer.requestId());
        return written("backup",
                sending("backup", () -> keys.sendOnce(call, transport.limitOf(call), start)), reader);
    }

    /** Returns while the server runs, and throws an error when it does not. It does not send the token. */
    public void health() {
        needStack();
        transport.send(new Call("health", "GET", "/healthz", NOTHING, "", "", "", Transport.TEXT, 1024, false,
                true, true, true));
    }

    /**
     * Returns true when the server can answer queries. It does not send the token. "Not ready" is an answer, so the
     * client does not wait and ask again.
     */
    public boolean ready() {
        needStack();
        try {
            transport.send(new Call("ready", "GET", Transport.READY, NOTHING, "", "", "", Transport.TEXT, 1024,
                    false, true, true, true));
            return true;
        } catch (HonkException.Busy e) {
            return false;
        }
    }

    /** This is also the question if the server keeps keys. */
    static Call infoCall() {
        return get("info", "/v1/info", Transport.JSON, MAX_RESPONSE, false);
    }

    private static Call get(String operation, String target, String wants, int max, boolean isFile) {
        return new Call(operation, "GET", target, NOTHING, "", "", "", wants, max, isFile, true, true, false);
    }

    private static Call post(
            String operation, String target, Map<String, Object> request, boolean isRead, boolean canRepeat) {
        return new Call(operation, "POST", target, body(request), Transport.JSON, "", "", Transport.JSON, MAX_RESPONSE,
                false, isRead, canRepeat, false);
    }

    private static byte[] body(Map<String, Object> request) {
        byte[] body = Values.write(request);
        if (body.length > MAX_REQUEST) {
            throw refuse("a request can have at most 4 MiB");
        }
        return body;
    }

    /** Reads a part of an answer. The body is only for the reason when the part is wrong. */
    static <T> T read(String operation, byte[] body, Supplier<T> answer) {
        try {
            return answer.get();
        } catch (Wrong e) {
            throw wrong(operation, body, e, CAN_ASK_FOR_LESS.contains(operation));
        } catch (OutOfMemoryError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            throw Transport.defect(operation, e);
        }
    }

    /**
     * The error for an answer that the client cannot read.
     *
     * @param canAskForLess adds this advice for an answer over a limit of this client
     */
    private static HonkException wrong(String operation, byte[] body, Wrong wrong, boolean canAskForLess) {
        if (JsonReader.hasRepeatedNames(body)) {
            return repeatedName(Facts.of(operation));
        } else if (wrong.things.isEmpty()) {
            return notHonk(operation);
        }
        // String.format and the first + of Java need much stack, and this must not hide the real reason.
        StringBuilder limit = new StringBuilder(Integer.toString(wrong.most));
        for (int at = limit.length() - 3; at > 0; at -= 3) {
            limit.insert(at, ',');
        }
        StringBuilder reason = new StringBuilder("the answer has too many ").append(wrong.things)
                .append(" for this client (limit ").append(limit).append(')');
        return tooLarge(operation,
                reason.append(canAskForLess ? ". Ask for fewer rows, fields or entries" : "").toString());
    }

    /** Sends a call that can save something. The inner code makes this error too, when it has the stack for it. */
    private static Answer sending(String operation, Supplier<Answer> call) {
        try {
            return call.get();
        } catch (StackOverflowError e) {
            throw Transport.defect(operation, e).asUnknownOutcome();
        }
    }

    /** Reads the answer to a call that can have saved something. */
    static <T> T written(String operation, Answer answer, Function<Answer, T> reader) {
        try {
            return reader.apply(answer);
        } catch (Wrong e) {
            // To ask for less is wrong after a write.
            throw wrong(operation, answer.body(), e, false).asUnknownOutcome();
        } catch (OutOfMemoryError e) {
            throw e;
        } catch (HonkException e) {
            throw e.asUnknownOutcome();
        } catch (RuntimeException | Error e) {
            throw Transport.defect(operation, e).asUnknownOutcome();
        }
    }
}
