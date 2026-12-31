package com.github.ibm.mapepire.ws;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jetty.websocket.api.RemoteEndpoint;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.WebSocketAdapter;
import org.eclipse.jetty.websocket.api.WebSocketException;
import org.eclipse.jetty.websocket.api.WebSocketPingPongListener;

import com.github.ibm.mapepire.DataStreamProcessor;
import com.github.ibm.mapepire.MapepireServer;
import com.github.ibm.mapepire.SystemConnection;
import com.github.ibm.mapepire.Tracer;

/**
 * WebSocket endpoint for a single client connection. Hands incoming text messages to a {@link DataStreamProcessor},
 * sends its replies back over the socket, and runs a heartbeat that closes the session if the client stops answering
 * pings.
 */
public class DbWebsocketClient extends WebSocketAdapter implements WebSocketPingPongListener {

    private final CountDownLatch      m_closureLatch = new CountDownLatch(1);
    private final DataStreamProcessor m_io;
    private final Tracer              m_tracer;

    /** Shared scheduler for all heartbeat tasks (daemon threads, so they don't prevent JVM exit). */
    private static final ScheduledExecutorService s_heartbeatScheduler = Executors.newScheduledThreadPool(1, _runnable -> {
        final Thread thread = new Thread(_runnable, "MapepireHeartbeat");
        thread.setDaemon(true);
        return thread;
    });

    /** Timestamp (ms) of the last pong frame received from this client. Initialised to "now" on connect. */
    private final AtomicLong m_lastPongReceivedAt = new AtomicLong(0);

    /** Set to true once the connection is being torn down, to suppress redundant close attempts. */
    private final AtomicBoolean m_closing = new AtomicBoolean(false);

    /** The periodic heartbeat task for this connection, cancelled on close. */
    private ScheduledFuture<?> m_heartbeatTask;

    /**
     * Create the endpoint for a newly authenticated client, including its database connection and per-connection
     * tracer.
     *
     * @param _clientHost
     *            the host name of the client
     * @param _clientAddress
     *            the IP address of the client
     * @param _host
     *            the IBM i host to connect to
     * @param _user
     *            the user profile to connect with
     * @param _pass
     *            the password for the user profile
     * @param _rawCredentials
     *            the credentials as received in the authorization header
     * @throws IOException
     *             if the database connection cannot be set up
     */
    DbWebsocketClient(final String _clientHost, final String _clientAddress, final String _host, final String _user, final char[] _pass, final String _rawCredentials) throws IOException {
        super();

        // Create per-connection tracer instance
        m_tracer = Tracer.getNew();

        final SystemConnection conn = new SystemConnection(_clientHost, _clientAddress, _host, _user, _pass, m_tracer);
        conn.setRawCredentials(_rawCredentials);
        m_io = getDataStream(this, conn);

        // Log connection establishment
        m_tracer.logInfo("WebSocket connection established: " + m_tracer.getConnectionId() + " (Client: " + _clientHost + ", User: " + _user + ")");
    }

    /**
     * Record the new session, apply the idle timeout and, if enabled, start the heartbeat for this connection.
     *
     * @param _sess
     *            the newly connected session
     */
    @Override
    public void onWebSocketConnect(final Session _sess) {
        super.onWebSocketConnect(_sess);
        _sess.setIdleTimeout(MapepireServer.getWsIdleTimeoutMillis());
        m_tracer.logInfo("Socket Connected: " + _sess + " [Connection ID: " + m_tracer.getConnectionId() + "]");

        // Treat the moment of connect as the first implicit pong so that the first heartbeat
        // check does not immediately evict a freshly connected client.
        m_lastPongReceivedAt.set(System.currentTimeMillis());

        final long intervalMs = MapepireServer.getHeartbeatIntervalMillis();
        if (intervalMs > 0) {
            m_heartbeatTask = s_heartbeatScheduler.scheduleAtFixedRate(this::runHeartbeat, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void onWebSocketPing(final ByteBuffer _payload) {
        // Server-initiated pings only; nothing to do here.
    }

    @Override
    public void onWebSocketPong(final ByteBuffer _payload) {
        m_lastPongReceivedAt.set(System.currentTimeMillis());
    }

    @Override
    public void onWebSocketText(final String _message) {
        super.onWebSocketText(_message);
        m_io.run(_message);
    }

    /**
     * Stop the heartbeat, end the data stream processor and release anything waiting in {@link #awaitClosure()}.
     *
     * @param _statusCode
     *            the WebSocket close status code
     * @param _reason
     *            the close reason, if any
     */
    @Override
    public void onWebSocketClose(final int _statusCode, final String _reason) {
        cancelHeartbeat();
        m_io.end();
        super.onWebSocketClose(_statusCode, _reason);

        // Log connection closure
        m_tracer.logInfo("WebSocket connection closed: " + m_tracer.getConnectionId() + " (Status: " + _statusCode + ", Reason: " + _reason + ")");

        m_closureLatch.countDown();
    }

    /**
     * Stop the heartbeat, end the data stream processor and record the error in the per-connection trace.
     *
     * @param _cause
     *            the error reported by the WebSocket layer
     */
    @Override
    public void onWebSocketError(final Throwable _cause) {
        cancelHeartbeat();
        m_io.end();
        super.onWebSocketError(_cause);
        // Log error to per-connection trace
        m_tracer.logErr("WebSocket error on connection " + m_tracer.getConnectionId() + ": " + _cause.getMessage());
        m_tracer.logErr(_cause);
    }

    public void awaitClosure() throws InterruptedException {
        m_closureLatch.await();
    }

    // ---------------------------------------------------------------------------
    // Heartbeat helpers
    // ---------------------------------------------------------------------------

    /**
     * Called periodically by the scheduler. Sends a WS ping frame and checks
     * whether the previous ping was answered in time. If the client has been
     * silent for longer than the configured timeout the session is closed.
     */
    private void runHeartbeat() {
        final Session sess = getSession();
        if (null == sess || !sess.isOpen()) {
            cancelHeartbeat();
            return;
        }

        final long silenceMs = System.currentTimeMillis() - m_lastPongReceivedAt.get();
        final long timeoutMs = MapepireServer.getHeartbeatTimeoutMillis();

        if (silenceMs > timeoutMs) {
            if (m_closing.compareAndSet(false, true)) {
                Tracer.globalWarn("Heartbeat timeout on connection " + m_tracer.getConnectionId() + " (no pong for " + silenceMs + " ms). Closing session.");
                cancelHeartbeat();
                try {
                    sess.close(1001, "Heartbeat timeout");
                } catch (final Exception _e) {
                    m_tracer.logErr("Error closing timed-out session " + m_tracer.getConnectionId() + ": " + _e.getMessage());
                }
            }
            return;
        }

        // Send ping - errors here are non-fatal; the next check cycle will catch a dead connection.
        try {
            sess.getRemote().sendPing(ByteBuffer.allocate(0));
        } catch (final Exception _e) {
            m_tracer.logErr("Could not send heartbeat ping on connection " + m_tracer.getConnectionId() + ": " + _e.getMessage());
        }
    }

    private void cancelHeartbeat() {
        final ScheduledFuture<?> task = m_heartbeatTask;
        if (null != task) {
            task.cancel(false);
        }
    }

    /**
     * Build the data stream processor that reads requests handed to it by {@link #onWebSocketText(String)} and writes
     * replies to the given endpoint. By default replies are sent with a {@link WsPrintWriter}; setting the system
     * property <code>mapepire.debug.oldwsimpl</code> selects the previous implementation instead.
     *
     * @param _endpoint
     *            the endpoint that replies are sent to
     * @param _conn
     *            the database connection the processor runs requests against
     * @return the new data stream processor
     * @throws UnsupportedEncodingException
     *             if the UTF-8 encoding is not available
     */
    private static DataStreamProcessor getDataStream(final DbWebsocketClient _endpoint, final SystemConnection _conn) throws UnsupportedEncodingException {

        final InputStream in = new ByteArrayInputStream(new byte[0]);
        // retaining the old implementation hiddenly, as I have plenty of uncertainty that the
        // major change will break something.
        if (Boolean.getBoolean("mapepire.debug.oldwsimpl")) {

            final OutputStream outStream = new OutputStream() {
                private final ByteArrayOutputStream m_payload = new ByteArrayOutputStream();

                @Override
                public synchronized void write(final int _b) {
                    m_payload.write((byte) _b);
                }

                @Override
                public synchronized void write(final byte[] _b, final int _off, final int _len) {
                    m_payload.write(_b, _off, _len);
                }

                public byte[] getBytes() {
                    return m_payload.toByteArray();
                }

                /**
                 * Send everything written so far as one text message, terminated by a newline, and reset the buffer.
                 *
                 * @throws IOException
                 *             if the buffered bytes cannot be decoded
                 */
                @Override
                public synchronized void flush() throws IOException {
                    if (null != _endpoint.getRemote()) {
                        if (0 != m_payload.size()) {
                            final String message = m_payload.toString("UTF-8") + "\n";
                            try {
                                _endpoint.getRemote().sendString(message);
                            } catch (final WebSocketException _e) {
                                _endpoint.m_tracer.logErr("Could not send message on connection " + _endpoint.m_tracer.getConnectionId() + ": " + _e.getMessage());
                            }
                        }
                    }
                    m_payload.reset();
                }
            };
            final PrintStream out = new PrintStream(outStream);
            final PrintWriter pw = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
            return new DataStreamProcessor(in, pw, _conn, false);
        }

        final WsPrintWriter pw2 = new WsPrintWriter(_endpoint);
        return new DataStreamProcessor(in, pw2, _conn, false);
    }

    private static void logSendFailure(final DbWebsocketClient _endpoint, final WebSocketException _e) {
        _endpoint.m_tracer.logErr("Could not send message on connection " + _endpoint.m_tracer.getConnectionId() + ": " + _e.getMessage());
    }

    private static class WsPrintWriter extends PrintWriter {

        /**
         * Create a writer that sends everything written to it to the client of the given endpoint, as the frames of one
         * text message per newline-terminated reply.
         *
         * @param _endpoint
         *            the endpoint whose remote client receives the output
         */
        public WsPrintWriter(final DbWebsocketClient _endpoint) {
            super(new Writer() {

                // Whether a message has been started but not yet ended. Only touched while holding this writer's lock
                private boolean m_isMessageOpen = false;

                /**
                 * Send the characters as one frame of the current message. The frame is the last of its message if it
                 * ends in a newline.
                 *
                 * @param _cbuf
                 *            the buffer holding the characters
                 * @param _off
                 *            the offset of the first character to send
                 * @param _len
                 *            the number of characters to send
                 * @throws IOException
                 *             never thrown here; send failures are logged
                 */
                @Override
                public void write(final char[] _cbuf, final int _off, final int _len) throws IOException {
                    final RemoteEndpoint remote = _endpoint.getRemote();
                    if (null != remote) {
                        try {
                            final boolean isLast = _len > 0 && '\n' == _cbuf[_off + _len - 1];
                            remote.sendPartialString(new String(_cbuf, _off, _len), isLast);
                            m_isMessageOpen = !isLast;
                        } catch (final WebSocketException _e) {
                            logSendFailure(_endpoint, _e);
                        }
                    }
                }

                /**
                 * End the current message if one is still open, then flush the remote endpoint.
                 *
                 * @throws IOException
                 *             never thrown here; send failures are logged
                 */
                @Override
                public void flush() throws IOException {
                    final RemoteEndpoint remote = _endpoint.getRemote();
                    if (null != remote) {
                        try {
                            // A write that ended in a newline has already ended the message; ending it again would send a second, empty one
                            if (m_isMessageOpen) {
                                remote.sendPartialString("\n", true);
                                m_isMessageOpen = false;
                            }
                            remote.flush();
                        } catch (final WebSocketException _e) {
                            logSendFailure(_endpoint, _e);
                        }
                    }
                }

                @Override
                public void close() throws IOException {
                    flush();
                }

            });
        }

    }
}
