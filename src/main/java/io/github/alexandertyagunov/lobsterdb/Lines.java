package io.github.alexandertyagunov.lobsterdb;

import io.github.alexandertyagunov.lobsterdb.Transport.Call;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/** An answer that arrives line by line. It holds a connection until it is closed. */
final class Lines implements AutoCloseable {
    /** More than the 8 MiB that a row can have. */
    private static final int MAX_LINE = 9 << 20;

    private final Transport transport;
    private final Call call;
    private final Wire wire;
    private final Wire.Body body;
    private final Watch watch;
    private final AtomicBoolean isClosed = new AtomicBoolean();

    Lines(Transport transport, Call call, Wire wire, Wire.Body body, Watch watch) {
        this.transport = transport;
        this.call = call;
        this.wire = wire;
        this.body = body;
        this.watch = watch;
    }

    /** From now on, the time limit also gives the connection back, for a program that forgets to close this. */
    void stay() {
        watch.stayUntil(this::close);
    }

    /** Reads the next line. It is an error when no complete one comes. */
    byte[] line() throws IOException {
        watch.follow(Thread.currentThread());
        return body.nextLine(MAX_LINE);
    }

    /** The answer must end here. */
    void end() throws IOException {
        body.end();
    }

    /** The error for a line that did not come. */
    LobsterException failure(IOException cause) {
        return transport.lost(call, watch, cause).error();
    }

    /** Keeps the connection only when the answer was read to its end. */
    @Override
    public void close() {
        if (isClosed.compareAndSet(false, true)) {
            transport.connections.give(wire, watch);
            watch.close();
        }
    }
}
