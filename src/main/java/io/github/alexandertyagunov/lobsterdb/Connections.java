package io.github.alexandertyagunov.lobsterdb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** The connections to the one server of a client. */
final class Connections implements AutoCloseable {
    private static final int MAX_OPEN = 64;
    private static final int MAX_IDLE = 16;
    /** The server closes an idle connection after 10 s. Close it earlier, so no request meets that. */
    private static final long IDLE_TIME = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_PEM = 4 << 20;
    /** The kinds of a name in a certificate, from RFC 5280. */
    private static final int DNS_NAME = 2;
    private static final int IP_ADDRESS = 7;

    /** There is no connection. The message has no address and no part of a certificate. */
    static final class Failed extends IOException {
        private static final long serialVersionUID = 1;

        final boolean canRepeat;

        Failed(String reason, boolean canRepeat) {
            super(reason);
            this.canRepeat = canRepeat;
        }
    }

    private final Address address;
    private final long connectLimit;
    private final boolean keepsConnections;
    private final SSLContext tls;
    /** One for each open call. A test can count them. */
    final Semaphore places = new Semaphore(MAX_OPEN);
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Wire> idle = new ArrayDeque<>();
    private final ScheduledThreadPoolExecutor timer;
    private boolean isPruning;
    private boolean isClosed;

    /**
     * Prepares connections, and opens none.
     *
     * @param connectLimit the time for a connection, and again for its TLS handshake, in nanoseconds
     * @param keepsConnections a later call can use the connection of an earlier one
     * @param roots certificate authorities as PEM text, or null for those of the JVM
     */
    Connections(Address address, long connectLimit, boolean keepsConnections, byte[] roots) {
        this.address = address;
        this.connectLimit = connectLimit;
        this.keepsConnections = keepsConnections;
        // This also reads the certificates for an address without TLS, so a mistake in them does not stay hidden.
        tls = address.isTls() || roots != null ? context(roots) : null;
        timer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "lobsterdb-timer");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        // A call that runs keeps its time limit after close().
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    private static SSLContext context(byte[] roots) {
        try {
            KeyStore store = null;
            if (roots != null) {
                store = KeyStore.getInstance(KeyStore.getDefaultType());
                store.load(null, null);
                int count = 0;
                for (Certificate root : certificates(roots)) {
                    store.setCertificateEntry("root" + count++, root);
                }
                if (count == 0) {
                    throw new CertificateException();
                }
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException | IOException e) {
            throw new LobsterException.Config(roots == null
                    ? "the certificate authorities of the JVM cannot be read"
                    : "the PEM text has no valid certificate");
        }
    }

    private static Collection<? extends Certificate> certificates(byte[] pem) throws CertificateException {
        if (pem.length > MAX_PEM) {
            throw new CertificateException();
        }
        return CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem));
    }

    boolean keepsConnections() {
        return keepsConnections;
    }

    /** Starts the time of a call. */
    Watch watch(long limit) {
        try {
            return new Watch(timer, limit);
        } catch (RejectedExecutionException e) {
            throw LobsterException.refuse("the client is closed");
        }
    }

    /**
     * Gives a connection to the server. The watch closes it when the call must end.
     *
     * @param isNew no other request used the connection
     */
    Wire take(Watch watch, boolean isNew) throws IOException {
        if (watch.look() != Watch.End.NONE) {
            throw new InterruptedIOException();
        }
        try {
            if (!places.tryAcquire(watch.left(), TimeUnit.NANOSECONDS)) {
                throw new InterruptedIOException();
            }
        } catch (InterruptedException e) {
            throw interrupted();
        }
        Wire wire = null;
        boolean isReady = false;
        try {
            wire = isNew ? null : idle();
            if (wire == null) {
                wire = open(watch);
            } else {
                wire.guard(watch);
            }
            isReady = watch.look() == Watch.End.NONE;
            if (!isReady) {
                throw new InterruptedIOException();
            }
            return wire;
        } finally {
            if (!isReady) {
                watch.release();
                places.release();
                if (wire != null) {
                    wire.close();
                }
            }
        }
    }

    /** Takes a connection back after a call. */
    void give(Wire wire, Watch watch) {
        boolean isKept = false;
        try {
            isKept = watch.release() && keepsConnections && wire.canBeUsedAgain() && keep(wire);
        } catch (OutOfMemoryError e) {
            throw e;
        } catch (RuntimeException | Error e) {
            // The call has its result, and this must not replace it. The connection is closed below.
        } finally {
            // A place that does not come back is one less for all later calls.
            places.release();
            if (!isKept) {
                wire.close();
            }
        }
    }

    private boolean keep(Wire wire) {
        lock.lock();
        try {
            if (isClosed || idle.size() >= MAX_IDLE) {
                return false;
            }
            pruneLater();
            wire.idleSince = System.nanoTime();
            idle.push(wire);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private Wire idle() {
        while (true) {
            Wire wire;
            lock.lock();
            try {
                wire = idle.poll();
            } finally {
                lock.unlock();
            }
            if (wire == null) {
                return null;
            }
            if (System.nanoTime() - wire.idleSince < IDLE_TIME && !wire.isStale()) {
                return wire;
            }
            wire.close();
        }
    }

    /** Closes the connections that no call uses. After one breaks, the others are probably broken too. */
    void dropIdle() {
        List<Wire> all;
        lock.lock();
        try {
            all = new ArrayList<>(idle);
            idle.clear();
        } finally {
            lock.unlock();
        }
        all.forEach(Wire::close);
    }

    /** The caller has the lock. One task is enough for all connections. */
    private void pruneLater() {
        if (!isPruning) {
            timer.schedule(this::prune, IDLE_TIME, TimeUnit.NANOSECONDS);
            isPruning = true;
        }
    }

    private void prune() {
        List<Wire> old = new ArrayList<>();
        lock.lock();
        try {
            isPruning = false;
            long now = System.nanoTime();
            for (Iterator<Wire> all = idle.iterator(); all.hasNext(); ) {
                Wire wire = all.next();
                if (now - wire.idleSince >= IDLE_TIME) {
                    all.remove();
                    old.add(wire);
                }
            }
            if (!idle.isEmpty() && !isClosed) {
                pruneLater();
            }
        } finally {
            lock.unlock();
        }
        old.forEach(Wire::close);
    }

    private Wire open(Watch watch) throws IOException {
        watch.phase(connectLimit);
        List<InetAddress> addresses = address.isTls() ? lookup(watch) : address.resolve();
        for (int i = 0; i < addresses.size(); i++) {
            // Not new Socket(): it uses the SOCKS proxy of the system properties. Only a channel can tell without a
            // delay that the server has closed it.
            SocketChannel channel = SocketChannel.open();
            Socket socket = channel.socket();
            boolean isOpen = false;
            try {
                watch.guard(socket);
                socket.setTcpNoDelay(true);
                // An address that does not answer leaves time for the others.
                int time = millis(watch.left() / (addresses.size() - i));
                socket.connect(new InetSocketAddress(addresses.get(i), address.port()), time);
                if (!address.isTls() && !socket.getInetAddress().isLoopbackAddress()) {
                    throw new Failed("plain http is only for this computer", false);
                }
                Wire wire = new Wire(channel, address.isTls() ? secure(socket, watch) : socket);
                watch.endPhase();
                isOpen = true;
                return wire;
            } catch (Failed e) {
                throw e;
            } catch (IOException e) {
                if (watch.look() != Watch.End.NONE) {
                    throw e;
                }
            } finally {
                if (!isOpen) {
                    watch.release();
                    socket.close();
                }
            }
        }
        throw new Failed("there is no connection to the server", true);
    }

    /** Rounds up, so the watch sees the end of the time first and the error is always a Timeout. */
    private static int millis(long nanos) {
        return (int) Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(nanos) + 1);
    }

    /** The lookup of a name has no time limit in Java, so it runs in its own thread. */
    private List<InetAddress> lookup(Watch watch) throws IOException {
        Pending<List<InetAddress>> found = new Pending<>();
        Thread thread = new Thread(() -> {
            try {
                found.end(address.resolve(), null);
            } catch (IOException | RuntimeException | Error e) {
                found.end(null, e);
            }
        }, "lobsterdb-lookup");
        thread.setDaemon(true);
        thread.start();
        try {
            if (found.hasValue(watch.left())) {
                return found.value();
            }
        } catch (InterruptedException e) {
            throw interrupted();
        } catch (TimeoutException e) {
            throw new InterruptedIOException();
        }
        throw new Failed("the name of the server has no address", true);
    }

    private static InterruptedIOException interrupted() {
        Watch.interruptAgain();
        return new InterruptedIOException();
    }

    private SSLSocket secure(Socket socket, Watch watch) throws IOException {
        watch.phase(connectLimit);
        SSLSocket secure =
                (SSLSocket) tls.getSocketFactory().createSocket(socket, address.host(), address.port(), true);
        SSLParameters rules = secure.getSSLParameters();
        rules.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
        // Without this, Java accepts a valid certificate of any other server.
        rules.setEndpointIdentificationAlgorithm("HTTPS");
        secure.setSSLParameters(rules);
        try {
            secure.startHandshake();
        } catch (SSLException e) {
            if (watch.look() != Watch.End.NONE) {
                throw e;
            }
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof CertificateException) {
                    throw new Failed("the certificate of the server is not valid, or it is for another name", false);
                }
            }
            throw new Failed("there is no secure connection to the server", false);
        }
        // The caller closes the connection, and no byte of a request was sent.
        if (!hasNames(secure)) {
            throw new Failed("the certificate of the server is not valid, or it has no list of names", false);
        }
        return secure;
    }

    /**
     * Tells if the certificate has the list of the names or the addresses of the server. Without it, Java compares the
     * common name, which an authority does not have to check.
     */
    private boolean hasNames(SSLSocket secure) {
        boolean isNumber = address.host().contains(":") || address.host().matches("[0-9.]+");
        int wanted = isNumber ? IP_ADDRESS : DNS_NAME;
        try {
            Collection<List<?>> names = secure.getSession().getPeerCertificates()[0] instanceof X509Certificate own
                    ? own.getSubjectAlternativeNames() : null;
            return names != null && names.stream().anyMatch(name -> name.get(0).equals(wanted));
        } catch (CertificateException | SSLException e) {
            return false;
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            isClosed = true;
        } finally {
            lock.unlock();
        }
        dropIdle();
        timer.shutdown();
    }
}
