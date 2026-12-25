package io.github.alexandertyagunov.lobsterdb;

import static io.github.alexandertyagunov.lobsterdb.ContractTest.INSERT;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.json;
import static io.github.alexandertyagunov.lobsterdb.FakeServer.write;
import static io.github.alexandertyagunov.lobsterdb.Tests.TOKEN;
import static io.github.alexandertyagunov.lobsterdb.Tests.VALUE;
import static io.github.alexandertyagunov.lobsterdb.Tests.equal;
import static io.github.alexandertyagunov.lobsterdb.Tests.fails;
import static io.github.alexandertyagunov.lobsterdb.Tests.isTrue;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Timeout;
import io.github.alexandertyagunov.lobsterdb.LobsterException.UnknownOutcome;
import io.github.alexandertyagunov.lobsterdb.Tests.Test;
import io.github.alexandertyagunov.lobsterdb.Types.FilePlace;
import io.github.alexandertyagunov.lobsterdb.Types.NewFile;
import io.github.alexandertyagunov.lobsterdb.WriteKeys.Moment;
import io.github.alexandertyagunov.lobsterdb.WriteKeys.Support;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** The time limit of calls that save something, and code of the program that fails while they run. */
final class CallerTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final String SAVED = "{\"committed\":true,\"inserted_ids\":[\"1\"],\"change\":7}";
    private static final String BACKUP = "{\"file\":\"a\",\"records\":1}";

    private CallerTest() {}

    /** A call that can save something, and its usual time limit. */
    private record Saving(String name, long limit, Tests.Call call) {
        /** The client can send it again. */
        boolean hasKey(boolean usesKeys) {
            return usesKeys && (name.equals("write") || name.equals("edit"));
        }
    }

    private static final List<Saving> SAVING = List.of(
            new Saving("write", 40 * SECOND, client -> client.write(INSERT)),
            new Saving("edit", 40 * SECOND,
                    client -> client.edit("products", 7, List.of("stock"), record -> Map.of("stock", 4))),
            new Saving("upload", 150 * SECOND, client ->
                    client.uploadFile(new FilePlace("notes", 1, "scan"), new NewFile("a.txt", "", new byte[1]))),
            new Saving("backup", 40 * SECOND, Client::backup));

    /** Counts the calls that can save something. */
    private static final class SavingServer implements AutoCloseable {
        final AtomicInteger saves = new AtomicInteger();
        /** The next calls that get no answer. */
        final AtomicInteger lost = new AtomicInteger();
        volatile Runnable onSave = () -> {};
        volatile String saved = json(SAVED);
        final FakeServer fake = FakeServer.withInfo(this::answers);

        SavingServer(int lost) throws IOException {
            this.lost.set(lost);
        }

        private boolean answers(FakeServer.Request request, OutputStream out) throws IOException {
            if (request.target().equals("/v1/query")) {
                return write(out, json("{\"columns\":[\"id\",\"stock\"],\"types\":[\"int\",\"int\"],"
                        + "\"rows\":[[\"7\",\"5\"]],\"stats\":{\"rows\":1,\"truncated\":false}}"));
            }
            if (request.target().equals("/v1/info")) {
                return write(out, json(KeysTest.WITH_KEYS));
            }
            saves.incrementAndGet();
            onSave.run();
            if (lost.getAndDecrement() > 0) {
                return false;
            }
            return write(out, request.target().equals("/v1/backup") ? json(BACKUP) : saved);
        }

        Client client(boolean usesKeys) {
            return builder(usesKeys).build();
        }

        Client.Builder builder(boolean usesKeys) {
            return Client.builder(fake.address(), TOKEN).writeKeys(usesKeys);
        }

        @Override
        public void close() throws IOException {
            fake.close();
        }
    }

    private static void isNotSent(String name, LobsterException error) {
        isTrue(name + ": " + error, error.getMessage().contains("nothing was sent"));
    }

    /**
     * The clock jumps over the time limit at each place where the client looks at it, one after the other. The last one
     * is after the connection opened, and before the first byte.
     */
    @Test
    static void sdk13_TimeIsOver() throws Exception {
        for (Saving saving : SAVING) {
            for (boolean usesKeys : new boolean[] {false, true}) {
                for (boolean isSteady : new boolean[] {false, true}) {
                    int places = 0;
                    while (jumpAt(places + 2, saving, usesKeys, isSteady)) {
                        places++;
                    }
                    int least = saving.hasKey(usesKeys) ? 7 : 2;
                    isTrue(saving.name + ", keys " + usesKeys + ": only " + places + " places", places >= least);
                }
            }
        }
    }

    /** Returns false when the client looked at the clock less often. */
    private static boolean jumpAt(int place, Saving saving, boolean usesKeys, boolean isSteady) throws Exception {
        String name = saving.name + ", keys " + usesKeys + ", steady clock " + isSteady + ", place " + place;
        AtomicInteger looks = new AtomicInteger();
        AtomicInteger savesAtJump = new AtomicInteger();
        try (SavingServer server = new SavingServer(saving.hasKey(usesKeys) ? 1 : 0);
                Client client = server.client(usesKeys)) {
            client.keys.clock = () -> {
                int look = looks.incrementAndGet();
                if (look == place) {
                    savesAtJump.set(server.saves.get());
                }
                Moment now = Moment.now();
                long more = look >= place ? saving.limit : 0;
                return new Moment(now.steady() + (isSteady ? more : 0), now.wall() + (isSteady ? 0 : more));
            };
            AtomicReference<LobsterException> error = new AtomicReference<>();
            try {
                saving.call.run(client);
            } catch (LobsterException e) {
                error.set(e);
            }
            if (looks.get() < place) {
                equal(name, null, error.get());
                return false;
            }
            isTrue(name + ": no error", error.get() != null);
            if (savesAtJump.get() == 0) {
                equal(name, Timeout.class, error.get().getClass());
                isNotSent(name, error.get());
            } else {
                equal(name, UnknownOutcome.class, error.get().getClass());
            }
            equal(name + ": calls that were sent", savesAtJump.get(), server.saves.get());
            return true;
        }
    }

    /** The computer sleeps while a connection opens. */
    @Test
    static void sdk13_TimeIsOverWhileConnecting() throws Exception {
        for (Saving saving : SAVING) {
            for (boolean isRepeat : new boolean[] {false, true}) {
                if (saving.name.equals("edit") || isRepeat && !saving.name.equals("write")) {
                    continue; // The write of an edit uses the connection of its query.
                }
                String name = saving.name + ", repeat " + isRepeat;
                try (SavingServer server = new SavingServer(isRepeat ? 1 : 0);
                        Client client = server.client(isRepeat)) {
                    // The first look with a place is after the connection opened, and before the first byte.
                    client.keys.clock = () -> {
                        Moment now = Moment.now();
                        boolean hasPlace = client.transport.connections.places.availablePermits() < 64;
                        return hasPlace && server.saves.get() == (isRepeat ? 1 : 0)
                                ? new Moment(now.steady(), now.wall() + saving.limit) : now;
                    };
                    if (isRepeat) {
                        fails(UnknownOutcome.class, name, () -> saving.call.run(client));
                    } else {
                        isNotSent(name, fails(Timeout.class, name, () -> saving.call.run(client)));
                    }
                    equal(name + ": sent", isRepeat ? 1 : 0, server.saves.get());
                }
            }
        }
    }

    /** A dry run saves nothing, so the clock of the computer does not stop it. */
    @Test
    static void clocksOfADryRun() throws Exception {
        try (SavingServer server = new SavingServer(0); Client client = server.client(false)) {
            AtomicInteger looks = new AtomicInteger();
            client.keys.clock = () -> new Moment(looks.incrementAndGet() * 100 * SECOND, 0);
            // The server of these tests gives the answer to a write.
            fails(UnknownOutcome.class, "dry run", () -> client.dryRun(INSERT));
            equal("sent", 1, server.saves.get());
        }
    }

    /** A complete 200 that the client cannot read is never sent again. */
    @Test
    static void sdk13_UnreadableAnswers() throws Exception {
        for (boolean usesKeys : new boolean[] {false, true}) {
            for (String answer : List.of(json(""), json("{"), json("[]"), json("{}"), json("{\"committed\":\"yes\"}"),
                    json("{\"committed\":false}"), FakeServer.text(SAVED))) {
                try (SavingServer server = new SavingServer(0); Client client = server.client(usesKeys)) {
                    server.saved = answer;
                    fails(UnknownOutcome.class, answer, () -> client.write(INSERT));
                    equal(answer, 1, server.saves.get());
                }
            }
        }
    }

    @Test
    static void sdk13_RefusedConnections() throws Exception {
        for (boolean usesKeys : new boolean[] {false, true}) {
            SavingServer server = new SavingServer(1);
            try (Client client = server.client(usesKeys)) {
                // The client knows the server already, so it does not ask before the write.
                client.keys.support = new Support(3600 * SECOND, Moment.now());
                try (Socket holder = server.fake.refuse()) {
                    isTrue("the port is kept", holder.isBound());
                    fails(LobsterException.Connection.class, "none was sent", () -> client.write(INSERT));
                    equal("sent", 0, server.saves.get());
                }
            }
        }
        // The first try is sent, and then the server is gone.
        SavingServer server = new SavingServer(1);
        AtomicReference<Socket> holder = new AtomicReference<>();
        try (Client client = server.client(true)) {
            server.onSave = () -> {
                try {
                    holder.set(server.fake.refuse());
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            };
            fails(UnknownOutcome.class, "one was sent", () -> client.write(INSERT));
            equal("sent", 1, server.saves.get());
        } finally {
            if (holder.get() != null) {
                holder.get().close();
            }
        }
    }

    /** A thread of a program with a defect. */
    private static final class BrokenThread extends Thread {
        private final AtomicBoolean isBroken;

        BrokenThread(Runnable task, AtomicBoolean isBroken) {
            super(task);
            this.isBroken = isBroken;
        }

        @Override
        public boolean isInterrupted() {
            look();
            return super.isInterrupted();
        }

        @Override
        public void interrupt() {
            super.interrupt();
            look();
        }

        private void look() {
            if (isBroken.get()) {
                throw new IllegalStateException(VALUE);
            }
        }
    }

    /** Runs a call in a broken thread, and returns its error or null. The thread must end in 5 seconds. */
    private static Throwable inBrokenThread(AtomicBoolean isBroken, AtomicReference<Thread> thread, Tests.Action action)
            throws InterruptedException {
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread caller = new BrokenThread(() -> {
            try {
                action.run();
            } catch (Throwable e) {
                error.set(e);
            }
        }, isBroken);
        caller.setDaemon(true);
        thread.set(caller);
        caller.start();
        caller.join(5000);
        isTrue("the call ends", !caller.isAlive());
        return error.get();
    }

    @Test
    static void sdk13_BrokenThread() throws Exception {
        for (Saving saving : SAVING) {
            for (String end : List.of("lost", "no answer", "interrupted")) {
                String name = saving.name + ", " + end;
                AtomicBoolean isBroken = new AtomicBoolean();
                AtomicReference<Thread> thread = new AtomicReference<>();
                try (SavingServer server = new SavingServer(end.equals("interrupted") ? 0 : 9);
                        Client client = server.builder(true).timeout(Duration.ofSeconds(2)).build()) {
                    CountDownLatch isOver = new CountDownLatch(1);
                    server.onSave = () -> {
                        isBroken.set(true);
                        try {
                            if (end.equals("no answer")) {
                                isOver.await(10, TimeUnit.SECONDS);
                            } else if (end.equals("interrupted")) {
                                thread.get().interrupt();
                            }
                        } catch (InterruptedException | IllegalStateException e) {
                            // The second one is from the broken thread.
                        }
                    };
                    Throwable error = inBrokenThread(isBroken, thread, () -> saving.call.run(client));
                    isOver.countDown();
                    isTrue(name + ": " + error, error instanceof UnknownOutcome
                            || error == null && end.equals("interrupted"));
                    if (error != null) {
                        Tests.noMarks(name, error);
                    }
                    server.lost.set(0);
                    server.onSave = () -> {};
                    client.write(INSERT);
                }
            }
        }
    }

    /** An error of Java in a later try, and before the first one. */
    @Test
    static void sdk13_ErrorsOfJava() throws Exception {
        for (int good = 0; good < 5; good++) {
            for (Error defect : List.of(new StackOverflowError(VALUE), new NoClassDefFoundError(VALUE),
                    new OutOfMemoryError(VALUE))) {
                String name = defect.getClass().getSimpleName() + " after " + good;
                try (SavingServer server = new SavingServer(1); Client client = server.client(true)) {
                    // The values are for the question, the key, the first try, the second question and the repeat.
                    client.transport.random = new BrokenRandom(good, defect);
                    Throwable error = null;
                    try {
                        client.write(INSERT);
                    } catch (LobsterException | Error e) {
                        error = e;
                    }
                    if (defect instanceof OutOfMemoryError) {
                        isTrue(name + " passes", error == defect);
                    } else if (good >= 3) {
                        isTrue(name + ": " + error, error instanceof UnknownOutcome);
                        Tests.noMarks(name, error);
                    }
                    equal(name + ": sent", good < 3 ? 0 : 1, server.saves.get());
                    // Nothing stays taken that later calls need.
                    client.transport.random = new SecureRandom();
                    server.lost.set(0);
                    client.write(INSERT);
                    equal("places", 64, client.transport.connections.places.availablePermits());
                }
            }
        }
    }

    private static final class BrokenRandom extends SecureRandom {
        private static final long serialVersionUID = 1;
        private final AtomicInteger good;
        private final Error defect;

        BrokenRandom(int good, Error defect) {
            this.good = new AtomicInteger(good);
            this.defect = defect;
        }

        @Override
        public void nextBytes(byte[] bytes) {
            if (good.getAndDecrement() <= 0) {
                throw defect;
            }
            super.nextBytes(bytes);
        }
    }

    /** An error between the opening of a connection and the first byte gives the place back. */
    @Test
    static void errorsAfterTheConnection() throws Exception {
        try (SavingServer server = new SavingServer(0); Client client = server.client(false)) {
            for (int i = 0; i < 100; i++) {
                AtomicInteger looks = new AtomicInteger();
                Error defect = i % 2 == 0 ? new StackOverflowError() : new OutOfMemoryError();
                // The third look is after the connection.
                client.keys.clock = () -> {
                    if (looks.incrementAndGet() == 3) {
                        throw defect;
                    }
                    return Moment.now();
                };
                try {
                    client.write(INSERT);
                    throw new AssertionError("no error");
                } catch (LobsterException.Protocol e) {
                    isTrue("a stack overflow", i % 2 == 0);
                } catch (OutOfMemoryError e) {
                    isTrue("the same error", e == defect);
                }
            }
            equal("sent", 0, server.saves.get());
            equal("places", 64, client.transport.connections.places.availablePermits());
            client.keys.clock = Moment::now;
            client.write(INSERT);
        }
    }

    /** A function that throws leaves nothing behind that later calls wait for. */
    @Test
    static void errorsOfAnEditFunction() throws Exception {
        try (SavingServer server = new SavingServer(0); Client client = server.client(true)) {
            for (int i = 0; i < 100; i++) {
                RuntimeException own = new IllegalStateException();
                Error defect = new StackOverflowError();
                boolean isError = i % 2 == 0;
                try {
                    client.edit("products", 7, List.of("stock"), record -> {
                        if (isError) {
                            throw defect;
                        }
                        throw own;
                    });
                    throw new AssertionError("no error");
                } catch (IllegalStateException | StackOverflowError e) {
                    isTrue("the error of the function", e == (isError ? defect : own));
                }
            }
            equal("places", 64, client.transport.connections.places.availablePermits());
            client.write(INSERT);
            equal("sent", 1, server.saves.get());
        }
    }

    /** A thread of a pool that waits in a call does not run other tasks of the program. */
    @Test
    static void waitingInAPool() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answered = new CountDownLatch(1);
        FakeServer.Handler handler = (request, out) -> {
            if (request.target().equals("/v1/info")) {
                asked.countDown();
                try {
                    answered.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return write(out, json(KeysTest.WITH_KEYS));
            }
            return write(out, json(SAVED));
        };
        ForkJoinPool pool = new ForkJoinPool(1);
        try (FakeServer fake = FakeServer.withInfo(handler);
                Client client = Client.builder(fake.address(), TOKEN).writeKeys(true)
                        .timeout(Duration.ofSeconds(10)).build()) {
            Thread first = new Thread(() -> client.write(INSERT));
            first.start();
            asked.await();
            List<String> order = new ArrayList<>();
            ForkJoinTask<?> call = pool.submit(() -> {
                // This task waits in the queue of the same thread.
                ForkJoinTask<?> other = ForkJoinTask.adapt((Runnable) () -> order.add("other task")).fork();
                client.write(INSERT);
                order.add("call");
                return other;
            });
            Thread.sleep(500);
            answered.countDown();
            ((ForkJoinTask<?>) call.get(10, TimeUnit.SECONDS)).get(10, TimeUnit.SECONDS);
            equal("the order", List.of("call", "other task"), order);
            first.join();
        } finally {
            pool.shutdownNow();
        }
        // Only "localhost" itself has a known address. The lookup of another name runs in its own thread.
        ForkJoinPool names = new ForkJoinPool(1);
        try (Client client = Client.builder("https://name.localhost:1", TOKEN).timeout(Duration.ofSeconds(3)).build()) {
            List<String> order = new ArrayList<>();
            ForkJoinTask<?> call = names.submit(() -> {
                ForkJoinTask<?> other = ForkJoinTask.adapt((Runnable) () -> order.add("other task")).fork();
                try {
                    client.write(INSERT);
                } catch (LobsterException e) {
                    order.add("call");
                }
                return other;
            });
            ((ForkJoinTask<?>) call.get(10, TimeUnit.SECONDS)).get(10, TimeUnit.SECONDS);
            equal("the order", List.of("call", "other task"), order);
        } finally {
            names.shutdownNow();
        }
    }
}
