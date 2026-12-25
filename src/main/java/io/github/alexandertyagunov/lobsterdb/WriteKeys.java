package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Facts;
import io.github.alexandertyagunov.lobsterdb.Transport.Answer;
import io.github.alexandertyagunov.lobsterdb.Transport.Call;
import io.github.alexandertyagunov.lobsterdb.Transport.Failure;
import io.github.alexandertyagunov.lobsterdb.Transport.Outcome;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Sends the writes of a client. When the server keeps keys and the answer to a write is lost, it sends the same bytes
 * with the same key again, and the server saves them only one time.
 */
final class WriteKeys {
    /** The default of {@link Client.Builder#writeKeys}. */
    static final boolean IS_DEFAULT = false;
    static final String HEADER = "Idempotency-Key";
    /** How long the client keeps the answer of /v1/info about keys. */
    private static final long SUPPORT_TIME = TimeUnit.MINUTES.toNanos(10);
    private static final int KEY_BYTES = 16;

    /**
     * A time on two clocks, in nanoseconds. The steady one can stop while the computer sleeps, and a person can change
     * the other.
     */
    record Moment(long steady, long wall) {
        static Moment now() {
            return new Moment(System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis()));
        }

        /** The longer time of the two clocks. */
        long passed(Moment now) {
            return Math.max(now.steady - steady, now.wall - wall);
        }

        /** The clock of the computer went back. */
        boolean isAfter(Moment now) {
            return now.wall < wall;
        }
    }

    /** What the server told about keys. The life is how long it keeps one, or 0 when it has none. */
    record Support(long life, Moment at) {}

    final boolean isOn;
    private final Transport transport;
    /** A test can set another one. */
    Supplier<Moment> clock = Moment::now;
    /** Null when the client has to ask. A test can make it older. */
    Support support;
    /** A question that several writes wait for, or null. */
    private CompletableFuture<Long> reading;

    WriteKeys(Transport transport, boolean isOn) {
        this.transport = transport;
        this.isOn = isOn;
    }

    @Override
    public String toString() {
        return "WriteKeys";
    }

    /**
     * Sends a write.
     *
     * @param limit the time that is left for it in nanoseconds
     * @param start the start of the call, or of the whole edit
     */
    Answer send(Call call, long limit, Moment start) {
        if (!isOn) {
            return transport.send(call, limit);
        }
        long end = System.nanoTime() + limit;
        checkTime(call, start);
        long life;
        try {
            life = life(end);
        } catch (LobsterException e) {
            throw e.asNotSent(call.operation());
        }
        String key = life > 0 ? newKey() : "";
        checkTime(call, start);
        Moment first = clock.get();
        // The first error after which the write can be saved. Then only a clear 200 is a success.
        LobsterException open = null;
        for (int attempt = 1; ; attempt++) {
            Outcome outcome = transport.attempt(call, key, left(end), attempt > 1);
            if (outcome instanceof Answer answer) {
                return answer;
            }
            Failure failure = (Failure) outcome;
            LobsterException error = failure.error();
            if (open == null && error instanceof LobsterException.UnknownOutcome) {
                open = error;
            }
            if (attempt == 1 && !key.isEmpty() && error.status() == 400) {
                // Another server can be behind the address now, one that does not know keys.
                forget();
            }
            // An answer with a status had the right check value, so it is for this request.
            if (key.isEmpty() || error.status() != 0 || failure.again() == Transport.NEVER
                    || attempt == Transport.MAX_ATTEMPTS || !canSendAgain(end, first, life, attempt)) {
                throw open == null ? error : open;
            }
        }
    }

    private static long left(long end) {
        return Math.max(0, end - System.nanoTime());
    }

    /**
     * Throws an error when the time of the call is over. The timers can stop while the computer sleeps, so this also
     * looks at the other clock. When that one went back, only the steady clock counts.
     */
    private void checkTime(Call call, Moment start) {
        if (start.passed(clock.get()) >= transport.callLimit) {
            throw new LobsterException.Timeout(Facts.of(call.operation()), "the time is over, nothing was sent");
        }
    }

    /** Waits, asks the server if it still keeps keys, and then looks at the time. */
    private boolean canSendAgain(long end, Moment first, long life, int attempt) {
        try {
            long delay = TimeUnit.MILLISECONDS.toNanos(
                    ThreadLocalRandom.current().nextLong(Transport.FIRST_DELAY << attempt));
            TimeUnit.NANOSECONDS.sleep(Math.min(delay, left(end)));
            long lifeNow = read(end);
            Moment now = clock.get();
            return !first.isAfter(now) && lifeNow > 0 && first.passed(now) <= Math.min(life, lifeNow) / 2
                    && left(end) > 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            // The write is open, and its error is the one that counts.
            return false;
        }
    }

    /** Returns 128 random bits as 22 characters. */
    private String newKey() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(transport.randomBytes(KEY_BYTES));
    }

    /** Returns how long the server keeps a key. Writes that start together ask one time. */
    private long life(long end) {
        while (true) {
            CompletableFuture<Long> question;
            boolean isFirst;
            synchronized (this) {
                if (support != null) {
                    Moment now = clock.get();
                    if (!support.at.isAfter(now) && support.at.passed(now) < SUPPORT_TIME) {
                        return support.life;
                    }
                    support = null;
                }
                isFirst = reading == null;
                if (isFirst) {
                    reading = new CompletableFuture<>();
                }
                question = reading;
            }
            if (isFirst) {
                return ask(question, end);
            }
            try {
                return question.get(left(end), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LobsterException.Timeout(Facts.of("info"), "the thread was interrupted");
            } catch (TimeoutException e) {
                throw new LobsterException.Timeout(Facts.of("info"), "there was no answer in time");
            } catch (ExecutionException e) {
                // The time limit or the interruption of another call says nothing about this one.
                boolean isOwn = e.getCause() instanceof LobsterException.Timeout timeout && timeout.status() == 0;
                if (e.getCause() instanceof LobsterException error && !isOwn) {
                    throw error;
                }
            }
        }
    }

    /** Asks the server for all writes that wait. */
    private long ask(CompletableFuture<Long> question, long end) {
        try {
            long life = read(end);
            endQuestion();
            question.complete(life);
            return life;
        } catch (Throwable e) {
            endQuestion();
            question.completeExceptionally(e);
            throw e;
        }
    }

    private synchronized void endQuestion() {
        reading = null;
    }

    private synchronized void forget() {
        support = null;
    }

    private synchronized void keep(Support answer) {
        support = answer;
    }

    /** Asks the server now, and keeps only a clear answer. */
    private long read(long end) {
        Moment at = clock.get();
        long life = 0;
        try {
            Answer answer = transport.send(Client.info(), left(end));
            life = Client.read("info", answer.body(), () -> Answers.keyLife(answer.body()));
        } catch (LobsterException e) {
            // A token or a proxy that does not permit the question, or a server that does not know it.
            if (e.status() != 403 && e.status() != 404) {
                throw e;
            }
        }
        keep(new Support(life, at));
        return life;
    }
}
