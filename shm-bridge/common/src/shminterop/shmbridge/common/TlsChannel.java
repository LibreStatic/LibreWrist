package shminterop.shmbridge.common;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.locks.ReentrantLock;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;

/**
 * Blocking stream adapter for an {@link SSLEngine} over a raw byte stream (an RFCOMM socket; a
 * loopback socket in the host tests). Pure Java.
 *
 * <ul>
 *   <li>{@link #handshake(long)} drives the handshake on the calling thread; a watchdog closes the
 *   raw stream if it does not finish in time (RFCOMM has no read timeout).</li>
 *   <li>Afterwards {@link #in()} and {@link #out()} carry application data. One reader at a time,
 *   any number of writers: every wrap and raw write runs under one write lock, which also covers
 *   post-handshake messages the reader has to answer (e.g. a key update).</li>
 *   <li>Writes larger than a TLS record are split by the engine. {@link #close()} sends
 *   close_notify when no other write is in progress, then closes the raw stream.</li>
 * </ul>
 */
public final class TlsChannel implements Closeable {

    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

    private final SSLEngine engine;
    private final InputStream rawIn;
    private final OutputStream rawOut;
    private final Closeable rawCloser;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Object readLock = new Object();

    /** Received, not yet unwrapped TLS bytes (write mode). */
    private ByteBuffer netIn;
    /** Decrypted application bytes not yet handed out (read mode). */
    private ByteBuffer appIn;
    /** Scratch for wrap output (guarded by writeLock). */
    private ByteBuffer netOut;
    private volatile boolean closed;
    private boolean inboundDone;
    private volatile boolean handshakeDone;

    private final InputStream in = new InputStream() {
        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n < 0 ? -1 : b[0] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            return readApp(b, off, len);
        }

        /** Never blocks (the reader may hold the lock while waiting for the peer). */
        @Override public int available() { return 0; }

        @Override public void close() throws IOException { TlsChannel.this.close(); }
    };

    private final OutputStream out = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            writeApp(ByteBuffer.wrap(b, off, len));
        }

        @Override public void flush() {
            // every write is sent and flushed at once
        }

        @Override public void close() throws IOException { TlsChannel.this.close(); }
    };

    public TlsChannel(SSLEngine engine, InputStream rawIn, OutputStream rawOut, Closeable rawCloser) {
        this.engine = engine;
        this.rawIn = rawIn;
        this.rawOut = rawOut;
        this.rawCloser = rawCloser;
        int packet = engine.getSession().getPacketBufferSize();
        int app = engine.getSession().getApplicationBufferSize();
        netIn = ByteBuffer.allocate(packet);
        appIn = ByteBuffer.allocate(app);
        appIn.flip();
        netOut = ByteBuffer.allocate(packet);
    }

    public SSLEngine engine() { return engine; }

    public InputStream in() { return in; }

    public OutputStream out() { return out; }

    /** Runs the handshake; the raw stream is closed when it takes longer than {@code timeoutMs}. */
    public void handshake(long timeoutMs) throws IOException {
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(timeoutMs);
                } catch (InterruptedException e) {
                    return;
                }
                if (!handshakeDone) closeRaw();
            }
        }, "bridge-tls-handshake-timeout");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            engine.beginHandshake();
            while (true) {
                SSLEngineResult.HandshakeStatus hs = engine.getHandshakeStatus();
                switch (hs) {
                    case NEED_WRAP:
                        wrapAndSend(EMPTY);
                        break;
                    case NEED_TASK:
                        runTasks();
                        break;
                    case NEED_UNWRAP:
                        synchronized (readLock) {
                            if (unwrapOnce(true) == SSLEngineResult.Status.CLOSED) {
                                throw new SSLException("closed during the handshake");
                            }
                        }
                        break;
                    case FINISHED:
                    case NOT_HANDSHAKING:
                        handshakeDone = true;
                        return;
                    default:  // NEED_UNWRAP_AGAIN (DTLS): unwrap what is buffered
                        synchronized (readLock) { unwrapOnce(false); }
                }
            }
        } catch (IOException e) {
            if (closed && !handshakeDone) throw new InterruptedIOException("TLS handshake timed out or closed");
            throw e;
        } finally {
            watchdog.interrupt();
        }
    }

    private void runTasks() {
        Runnable r;
        while ((r = engine.getDelegatedTask()) != null) r.run();
    }

    /** One unwrap; reads raw bytes when the engine needs more (if allowed). Caller holds readLock. */
    private SSLEngineResult.Status unwrapOnce(boolean mayRead) throws IOException {
        while (true) {
            netIn.flip();
            appIn.compact();
            SSLEngineResult r;
            try {
                r = engine.unwrap(netIn, appIn);
            } finally {
                appIn.flip();
                netIn.compact();
            }
            switch (r.getStatus()) {
                case BUFFER_UNDERFLOW:
                    if (!mayRead) return r.getStatus();
                    if (netIn.remaining() == 0 || netIn.capacity() < engine.getSession().getPacketBufferSize()) {
                        netIn = grow(netIn, Math.max(netIn.capacity() * 2, engine.getSession().getPacketBufferSize()));
                    }
                    int n = rawIn.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining());
                    if (n < 0) throw new EOFException("EOF");
                    netIn.position(netIn.position() + n);
                    continue;
                case BUFFER_OVERFLOW:
                    appIn = growRead(appIn, Math.max(appIn.capacity() * 2, engine.getSession().getApplicationBufferSize()));
                    continue;
                case CLOSED:
                    inboundDone = true;
                    return r.getStatus();
                default:
                    if (r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks();
                    return r.getStatus();
            }
        }
    }

    private int readApp(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        synchronized (readLock) {
            while (!appIn.hasRemaining()) {
                if (inboundDone || closed) return -1;
                try {
                    unwrapOnce(true);
                } catch (EOFException e) {
                    inboundDone = true;
                    return -1;
                }
                // Post-handshake messages (key update, tickets) may need an answer or a task.
                SSLEngineResult.HandshakeStatus hs = engine.getHandshakeStatus();
                if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks();
                if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) wrapAndSend(EMPTY);
            }
            int n = Math.min(len, appIn.remaining());
            appIn.get(b, off, n);
            return n;
        }
    }

    private void writeApp(ByteBuffer src) throws IOException {
        if (closed) throw new IOException("TLS channel closed");
        wrapAndSend(src);
    }

    private void wrapAndSend(ByteBuffer src) throws IOException {
        writeLock.lock();
        try {
            do {
                netOut.clear();
                SSLEngineResult r = engine.wrap(src, netOut);
                if (r.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                    netOut = ByteBuffer.allocate(Math.max(netOut.capacity() * 2, engine.getSession().getPacketBufferSize()));
                    continue;
                }
                netOut.flip();
                if (netOut.hasRemaining()) rawOut.write(netOut.array(), netOut.arrayOffset(), netOut.remaining());
                if (r.getStatus() == SSLEngineResult.Status.CLOSED) break;
                if (r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) runTasks();
                if (!src.hasRemaining() && !handshakeDone) break;  // the handshake loop asks again
            } while (src.hasRemaining()
                    || (handshakeDone && engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP));
            rawOut.flush();
        } finally {
            writeLock.unlock();
        }
    }

    private static ByteBuffer grow(ByteBuffer writeMode, int cap) {
        ByteBuffer n = ByteBuffer.allocate(cap);
        writeMode.flip();
        n.put(writeMode);
        return n;
    }

    private static ByteBuffer growRead(ByteBuffer readMode, int cap) {
        ByteBuffer n = ByteBuffer.allocate(cap);
        n.put(readMode);
        n.flip();
        return n;
    }

    /** Sends close_notify unless another write holds the lock, then closes the raw stream (idempotent). */
    @Override public void close() {
        if (closed) return;
        closed = true;
        if (handshakeDone && writeLock.tryLock()) {
            try {
                engine.closeOutbound();
                netOut.clear();
                engine.wrap(EMPTY, netOut);
                netOut.flip();
                if (netOut.hasRemaining()) {
                    rawOut.write(netOut.array(), netOut.arrayOffset(), netOut.remaining());
                    rawOut.flush();
                }
            } catch (Exception ignored) {
                // best effort
            } finally {
                writeLock.unlock();
            }
        }
        closeRaw();
    }

    private void closeRaw() {
        closed = true;
        try { rawCloser.close(); } catch (Exception ignored) {}
    }
}
