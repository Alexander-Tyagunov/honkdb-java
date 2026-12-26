package io.github.alexandertyagunov.lobsterdb;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Ends one call when its time is over or its thread is interrupted. It closes the connection, because no timeout of
 * a socket covers a write, and none covers a server that sends one byte at a time.
 */
final class Watch implements AutoCloseable {
    private static final long STEP = 50;

    /** Why a call must end. */
    enum End { NONE, TIME, INTERRUPT }

    private Thread caller = Thread.currentThread();
    private final long start = System.nanoTime();
    private final long limit;
    private final ScheduledFuture<?> task;
    private long phaseEnd = Long.MAX_VALUE;
    private Socket socket;
    private Runnable atEnd = () -> { };
    private End end = End.NONE;
    /** The server can have a part of a request of this call. Only the thread of the call uses this. */
    boolean isSent;

    /**
     * Starts the time of a call.
     *
     * @param limit the time for the call in nanoseconds
     */
    Watch(ScheduledExecutorService timer, long limit) {
        this.limit = limit;
        task = timer.scheduleWithFixedDelay(this::tick, STEP, STEP, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        Runnable last;
        synchronized (this) {
            last = look() == End.NONE ? null : atEnd;
        }
        if (last != null) {
            last.run();
        }
    }

    /**
     * Continues after the call has returned, for an answer that the program reads itself.
     *
     * @param last runs when the time is over or the thread is interrupted. It must close this watch
     */
    synchronized void stayUntil(Runnable last) {
        atEnd = last;
    }

    /** Looks at another thread for an interruption: the one that reads the answer now. */
    synchronized void follow(Thread reader) {
        caller = reader;
    }

    private long used() {
        return System.nanoTime() - start;
    }

    /** The nanoseconds that are left for the call and for its present phase. It is 0 when the time is over. */
    synchronized long left() {
        return Math.max(0, Math.min(limit, phaseEnd) - used());
    }

    /** Starts a phase with its own limit, such as a connection. */
    synchronized void phase(long nanos) {
        phaseEnd = used() + nanos;
    }

    synchronized void endPhase() {
        phaseEnd = Long.MAX_VALUE;
    }

    /** Looks at the time now, and returns why the call must end. */
    synchronized End look() {
        if (end == End.NONE) {
            if (isInterrupted()) {
                end = End.INTERRUPT;
            } else if (left() == 0) {
                end = End.TIME;
            }
        }
        if (end != End.NONE && socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // It cannot be used, and that is the aim.
            }
            socket = null;
        }
        return end;
    }

    /** The thread can be of a class of the program. An error in its method must not stop the time limit. */
    private boolean isInterrupted() {
        try {
            return caller.isInterrupted();
        } catch (RuntimeException | Error e) {
            return false;
        }
    }

    /** Keeps the interruption for the caller. An error in the method of its thread must not hide a result. */
    static void interruptAgain() {
        try {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            // The call ends as it would without this error.
        }
    }

    /** Closes this connection when the call must end. */
    synchronized void guard(Socket connection) {
        socket = connection;
        look();
    }

    /** Stops to guard. It returns false when the connection is closed already. */
    synchronized boolean release() {
        boolean isOpen = socket != null;
        socket = null;
        return isOpen;
    }

    @Override
    public void close() {
        task.cancel(false);
    }
}
