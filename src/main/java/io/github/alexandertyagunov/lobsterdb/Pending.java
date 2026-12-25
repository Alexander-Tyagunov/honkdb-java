package io.github.alexandertyagunov.lobsterdb;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A result that other threads wait for. It is not a CompletableFuture: a thread of a ForkJoinPool that waits for one
 * can run another task of the program in the meantime, and then the call takes as long as that task.
 */
final class Pending<T> {
    private final CountDownLatch isDone = new CountDownLatch(1);
    private T value;
    private Throwable error;

    /** Ends the wait of all threads. One of the two is null. Only the first call counts. */
    synchronized void end(T result, Throwable failure) {
        if (isDone.getCount() > 0) {
            value = result;
            error = failure;
            isDone.countDown();
        }
    }

    /**
     * Waits at most this time in nanoseconds.
     *
     * @return true when there is a value, and false when there is an error
     */
    boolean hasValue(long nanos) throws InterruptedException, TimeoutException {
        if (!isDone.await(nanos, TimeUnit.NANOSECONDS)) {
            throw new TimeoutException();
        }
        return error == null;
    }

    /** Only after hasValue. */
    T value() {
        return value;
    }

    /** Only after hasValue. */
    Throwable error() {
        return error;
    }
}
