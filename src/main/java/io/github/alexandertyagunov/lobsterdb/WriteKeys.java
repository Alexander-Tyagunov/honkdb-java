package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.LobsterException.Facts;
import io.github.alexandertyagunov.lobsterdb.Transport.Answer;
import io.github.alexandertyagunov.lobsterdb.Transport.Call;
import io.github.alexandertyagunov.lobsterdb.Transport.Failure;
import io.github.alexandertyagunov.lobsterdb.Transport.Outcome;
import java.util.Base64;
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
    private Pending<Long> reading;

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
            return sendOnce(call, limit, start);
        }
        long end = System.nanoTime() + limit;
        if (isOver(call, start)) {
            throw new LobsterException.Timeout(Facts.of(call.operation()), "the time is over, nothing was sent");
        }
        long life;
        try {
            life = life(end);
        } catch (LobsterException e) {
            throw e.asNotSent(call.operation());
        }
        String key = life > 0 ? newKey() : "";
        Moment first = clock.get();
        // The longest time between the first try and this one. The first try has no such limit.
        long most = -1;
        // The first error after which the write can be saved. Then only a clear 200 is a success.
        LobsterException open = null;
        for (int attempt = 1; ; attempt++) {
            long limitOfTry = most;
            Outcome outcome = transport.attempt(call, key, left(end), attempt > 1,
                    () -> limitOfTry < 0 ? isOver(call, start) : isLate(call, start, first, limitOfTry));
            if (outcome instanceof Answer answer) {
                return answer;
            }
            Failure failure = (Failure) outcome;
            LobsterException error = failure.error();
            if (error instanceof LobsterException.SavedAnswerUnavailable) {
                throw error; // This is as clear as a 200, also after an open write.
            }
            if (open == null && error instanceof LobsterException.UnknownOutcome) {
                open = error;
            }
            if (attempt == 1 && !key.isEmpty() && error.status() == 400) {
                // Another server can be behind the address now, one that does not know keys.
                forget();
            }
            // An answer with a status had the right check value, so it is for this request.
            boolean canRepeat = !key.isEmpty() && error.status() == 0 && failure.again() != Transport.NEVER
                    && attempt < Transport.MAX_ATTEMPTS;
            long lifeNow = canRepeat ? lifeNow(end, attempt) : 0;
            if (lifeNow == 0) {
                throw open == null ? error : open;
            }
            // Half of the time of the server is a second limit, for one that forgets keys early.
            most = Math.min(life, lifeNow) / 2;
        }
    }

    /** Sends a call that can save something, one time and without a key. The parameters are those of send. */
    Answer sendOnce(Call call, long limit, Moment start) {
        Outcome outcome = transport.attempt(call, "", limit, false, () -> isOver(call, start));
        if (outcome instanceof Answer answer) {
            return answer;
        }
        throw ((Failure) outcome).error();
    }

    private static long left(long end) {
        return Math.max(0, end - System.nanoTime());
    }

    /**
     * Tells if the time of the call is over. The timers can stop while the computer sleeps, so this looks at two
     * clocks. When that of the computer went back, only the steady one counts.
     */
    private boolean isOver(Call call, Moment start) {
        return isOver(call, start, clock.get());
    }

    private boolean isOver(Call call, Moment start, Moment now) {
        return start.passed(now) >= transport.limitOf(call);
    }

    /** Tells if a repeat comes too late for the call, too long after the first try, or if this is not clear. */
    private boolean isLate(Call call, Moment start, Moment first, long most) {
        Moment now = clock.get();
        return isOver(call, start, now) || first.isAfter(now) || first.passed(now) > most;
    }

    /** Waits, and then asks the server how long it keeps a key now. It returns 0 when no other try can follow. */
    private long lifeNow(long end, int attempt) {
        try {
            long delay = TimeUnit.MILLISECONDS.toNanos(
                    ThreadLocalRandom.current().nextLong(Transport.FIRST_DELAY << attempt));
            TimeUnit.NANOSECONDS.sleep(Math.min(delay, left(end)));
            long life = read(end);
            return left(end) > 0 ? life : 0;
        } catch (InterruptedException e) {
            Watch.interruptAgain();
            return 0;
        } catch (OutOfMemoryError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            // The write is perhaps open, and its error is the one that counts.
            return 0;
        }
    }

    /** Returns 128 random bits as 22 characters. */
    private String newKey() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(transport.randomBytes(KEY_BYTES));
    }

    /** Returns how long the server keeps a key. Writes that start together ask one time. */
    private long life(long end) {
        while (true) {
            // Made before the lock, so no error can come between the lock and the answer to the others.
            Pending<Long> own = new Pending<>();
            Pending<Long> question;
            synchronized (this) {
                if (support != null) {
                    Moment now = clock.get();
                    if (!support.at.isAfter(now) && support.at.passed(now) < SUPPORT_TIME) {
                        return support.life;
                    }
                    support = null;
                }
                if (reading == null) {
                    reading = own;
                }
                question = reading;
            }
            if (question == own) {
                // This one asks for all writes that wait.
                Long life = null;
                Throwable failure = null;
                try {
                    life = read(end);
                    return life;
                } catch (Throwable e) {
                    failure = e;
                    throw e;
                } finally {
                    synchronized (this) {
                        reading = null;
                    }
                    own.end(life, failure);
                }
            }
            try {
                if (question.hasValue(left(end))) {
                    return question.value();
                }
            } catch (InterruptedException e) {
                Watch.interruptAgain();
                throw new LobsterException.Timeout(Facts.of("info"), "the thread was interrupted");
            } catch (TimeoutException e) {
                throw new LobsterException.Timeout(Facts.of("info"), "there was no answer in time");
            }
            // The time limit or the interruption of another call says nothing about this one.
            boolean isOwn = question.error() instanceof LobsterException.Timeout timeout && timeout.status() == 0;
            if (question.error() instanceof LobsterException error && !isOwn) {
                throw error;
            }
        }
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
            Answer answer = transport.send(Client.infoCall(), left(end));
            life = Client.read("info", answer.body(), () -> Answers.keyLife(answer.body())).toNanos();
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
