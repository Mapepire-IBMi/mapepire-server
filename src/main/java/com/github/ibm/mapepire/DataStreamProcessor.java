package com.github.ibm.mapepire;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.github.ibm.mapepire.requests.BadReq;
import com.github.ibm.mapepire.requests.BlockRetrievableRequest;
import com.github.ibm.mapepire.requests.CloseSqlCursor;
import com.github.ibm.mapepire.requests.DoVe;
import com.github.ibm.mapepire.requests.Exit;
import com.github.ibm.mapepire.requests.GetClDoc;
import com.github.ibm.mapepire.requests.GetCLJob;
import com.github.ibm.mapepire.requests.GetCmdXml;
import com.github.ibm.mapepire.requests.GetDbJob;
import com.github.ibm.mapepire.requests.GetTraceData;
import com.github.ibm.mapepire.requests.GetVersion;
import com.github.ibm.mapepire.requests.IncompleteReq;
import com.github.ibm.mapepire.requests.Ping;
import com.github.ibm.mapepire.requests.PrepareSql;
import com.github.ibm.mapepire.requests.PreparedExecute;
import com.github.ibm.mapepire.requests.Reconnect;
import com.github.ibm.mapepire.requests.RunCL;
import com.github.ibm.mapepire.requests.RunSql;
import com.github.ibm.mapepire.requests.RunSqlCL;
import com.github.ibm.mapepire.requests.RunSqlMore;
import com.github.ibm.mapepire.requests.SetConfig;
import com.github.ibm.mapepire.requests.UnknownReq;
import com.github.ibm.mapepire.requests.UnparsableReq;
import com.github.theprez.jcmdutils.StringUtils;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class DataStreamProcessor implements Runnable {
    private static final int REPLY_BUFFER_SIZE = 64 * 1024;

    private static final Gson s_gson = new GsonBuilder().serializeNulls().create();

    // Java system property that sets the maximum number of threads used to run requests concurrently
    public static final String THREADPOOL_PROP_MAX_REQUEST_THREADS = "mapepire.requests.maxthreads";
    private static final int THREADPOOL_DEFAULT_MAX_REQUEST_THREADS = 8000;
    private static final int THREADPOOL_CORE_REQUEST_THREADS = 7;
    private static final int THREADPOOL_REQUEST_QUEUE_CAPACITY = 1000;
    private static final long THREADPOOL_REQUEST_THREAD_IDLE_TIMEOUT_MINUTES = 1;
    private static final int THREADPOOL_MAX_REQUEST_THREADS = resolveMaxRequestThreads();
    private static final AtomicLong s_requestThreadCounter = new AtomicLong(0);

    // The pool that runs every asynchronous request, shared by all connections in this JVM. A request is
    // asynchronous unless it is run in test mode, is forced synchronous by the caller, or reports that it must
    // run synchronously; see dispatch(). Expected behavior:
    //
    // 1. Core threads. While fewer than THREADPOOL_CORE_REQUEST_THREADS threads exist, every submitted request
    //    starts a new thread, even if other threads are idle. Core threads are created lazily as requests
    //    arrive; none are pre-started. Once created, core threads are never reclaimed, so an idle server
    //    keeps that many threads parked.
    //
    // 2. Growth before queueing. Beyond the core size, a request starts a new thread whenever every existing
    //    thread is busy and the pool is below THREADPOOL_MAX_REQUEST_THREADS. A request is only placed in the
    //    queue when an idle thread is available to take it right away, or when the pool is already at its
    //    maximum size. A request therefore never waits behind long-running work while the pool can still
    //    grow, which matters because a single request can hold a thread for as long as a database statement
    //    runs. (A stock ThreadPoolExecutor does the opposite: it fills its queue before growing past the core
    //    size. GrowBeforeQueueingQueue exists to prevent that.)
    //
    // 3. Maximum size. THREADPOOL_MAX_REQUEST_THREADS defaults to THREADPOOL_DEFAULT_MAX_REQUEST_THREADS and
    //    can be changed with the THREADPOOL_PROP_MAX_REQUEST_THREADS Java system property. If it is smaller than
    //    THREADPOOL_CORE_REQUEST_THREADS, the core size is lowered to match it.
    //
    // 4. Queueing at the maximum. Once the pool is at its maximum size and every thread is busy, requests wait
    //    in a bounded queue of THREADPOOL_REQUEST_QUEUE_CAPACITY entries and run in arrival order as threads
    //    free up.
    //
    // 5. Overflow. When the pool is at its maximum size, every thread is busy, and the queue is full, the
    //    request is run on the thread that submitted it (CallerRunsPolicy). For this class that is the
    //    connection's reader thread, so that connection stops reading further requests until the overflowed
    //    request finishes. This pushes back on a client that is sending faster than the server can run
    //    requests. No request is dropped, and none fails with a RejectedExecutionException.
    //
    // 6. Idle timeout. A non-core thread that has been idle for THREADPOOL_REQUEST_THREAD_IDLE_TIMEOUT_MINUTES
    //    exits, so after a burst the pool shrinks back to the core size. Core threads do not time out.
    //
    // 7. Thread names. Threads are named "WebSocket-<n>", where <n> is a process-wide counter that only
    //    increases (s_requestThreadCounter). Numbers are not reused, so a high number does not mean that many
    //    threads currently exist.
    //
    // 8. Ordering. The pool does not order requests across threads. Requests from one
    //    connection may run concurrently and may finish in any order, exactly as they did when each request
    //    had a thread of its own. Responses are still written one at a time per connection; see
    //    sendResponse(). Threads are non-daemon, as before.
    private static final ThreadPoolExecutor s_requestExecutor = createRequestExecutor();

    private final SystemConnection m_conn;
    private final BufferedReader m_in;
    private final PrintStream m_out;
    private final Map<String, RunSql> m_queriesMap = new HashMap<String, RunSql>();
    private final Map<String, PrepareSql> m_prepStmtMap = new HashMap<String, PrepareSql>();
    private final boolean m_isTestMode;

    public DataStreamProcessor(final InputStream _in, final PrintStream _out, final SystemConnection _conn, final boolean _isTestMode) throws UnsupportedEncodingException {
        m_in = new BufferedReader(new InputStreamReader(_in, "UTF-8"));
        m_out = _out;
        m_conn = _conn;
        m_isTestMode = _isTestMode;
    }

    /**
     * Determine the maximum number of request threads. The default is
     * {@link #THREADPOOL_DEFAULT_MAX_REQUEST_THREADS}; it can be overridden with the
     * {@link #THREADPOOL_PROP_MAX_REQUEST_THREADS} Java system property. A value that is not a positive integer
     * is ignored with a warning.
     *
     * @return the maximum number of threads used to run requests concurrently
     */
    private static int resolveMaxRequestThreads() {
        final String str = System.getProperty(THREADPOOL_PROP_MAX_REQUEST_THREADS);
        if (StringUtils.isEmpty(str)) {
            return THREADPOOL_DEFAULT_MAX_REQUEST_THREADS;
        }
        try {
            final int maxThreads = Integer.parseInt(str.trim());
            if (0 < maxThreads) {
                return maxThreads;
            }
        } catch (final NumberFormatException _e) {
            // Fall through to the warning below
        }
        Tracer.globalWarn("Invalid " + THREADPOOL_PROP_MAX_REQUEST_THREADS + " value '" + str + "', using default " + THREADPOOL_DEFAULT_MAX_REQUEST_THREADS);
        return THREADPOOL_DEFAULT_MAX_REQUEST_THREADS;
    }

    /**
     * Create the pool that runs asynchronous requests, using the configured pool settings.
     *
     * @return the new pool
     * @see #createRequestExecutor(int, int, int, long)
     */
    private static ThreadPoolExecutor createRequestExecutor() {
        return createRequestExecutor(THREADPOOL_CORE_REQUEST_THREADS, THREADPOOL_MAX_REQUEST_THREADS, THREADPOOL_REQUEST_QUEUE_CAPACITY,
                TimeUnit.MINUTES.toMillis(THREADPOOL_REQUEST_THREAD_IDLE_TIMEOUT_MINUTES));
    }

    /**
     * Create a pool that runs asynchronous requests. The pool starts a new thread for each request until
     * {@code _maxThreads} threads exist, and only then queues requests. Idle threads beyond the core size exit
     * after {@code _idleTimeoutMillis}. Threads are named {@code WebSocket-<number>}. If the queue is full, the
     * request runs on the thread that submitted it. Visible to the package so that tests can build pools with
     * different settings.
     *
     * @param _coreThreads
     *            the number of threads to keep once created; lowered to {@code _maxThreads} if larger
     * @param _maxThreads
     *            the maximum number of threads
     * @param _queueCapacity
     *            the number of requests that may wait once the pool is at its maximum size
     * @param _idleTimeoutMillis
     *            how long a thread beyond the core size may be idle before it exits, in milliseconds
     * @return the new pool
     */
    static ThreadPoolExecutor createRequestExecutor(final int _coreThreads, final int _maxThreads, final int _queueCapacity, final long _idleTimeoutMillis) {
        final GrowBeforeQueueingQueue queue = new GrowBeforeQueueingQueue(_queueCapacity);
        final ThreadFactory threadFactory = new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable _task) {
                return new Thread(_task, "WebSocket-" + s_requestThreadCounter.incrementAndGet());
            }
        };
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(Math.min(_coreThreads, _maxThreads), _maxThreads,
                _idleTimeoutMillis, TimeUnit.MILLISECONDS, queue, threadFactory, new ThreadPoolExecutor.CallerRunsPolicy());
        queue.setExecutor(executor);
        return executor;
    }

    private void dispatch(final ClientRequest _req) {
        dispatch(_req, false);
    }

    /**
     * Run a request, either on the calling thread or on a pooled thread.
     * <p>
     * The request runs synchronously when in test mode, when {@code _isForcedSynchronous} is set, or when the
     * request itself reports that it must run synchronously; otherwise it runs asynchronously.
     *
     * @param _req
     *            the request to run
     * @param _isForcedSynchronous
     *            whether the caller requires the request to run synchronously
     */
    private void dispatch(final ClientRequest _req, final boolean _isForcedSynchronous) {
        if (m_isTestMode || _isForcedSynchronous || _req.isForcedSynchronous()) {
            m_conn.getTracer().logInfo("synchronously dispatcing a request of type: " + _req.getClass().getSimpleName());
            _req.run();
        } else {
            m_conn.getTracer().logInfo("asynchronously dispatcing a request of type: " + _req.getClass().getSimpleName());
            s_requestExecutor.execute(_req);
        }
    }

    /**
     * Read requests from the input stream, one per line, and process each until the stream ends. Empty lines
     * and lines beginning with {@code //} are skipped. Any failure while reading terminates the JVM.
     */
    @Override
    public void run() {
        try {
            String requestString = null;
            while (null != (requestString = m_in.readLine())) {
                if (StringUtils.isEmpty(requestString)) {
                    continue;
                }
                m_conn.getTracer().logDatastreamIn(requestString);
                if (requestString.startsWith("//")) {
                    continue;
                }

                run(requestString);
            }
        } catch (final Exception _e) {
            m_conn.getTracer().logErr(_e);
            System.exit(6);
        }
    }

    /**
     * Parse a single JSON request and dispatch it to the handler for its {@code type}. Requests that cannot be
     * parsed, that lack a {@code type} or {@code id}, or that refer to an unknown correlation ID are answered
     * with an error response rather than throwing.
     *
     * @param _requestString
     *            the raw JSON text of the request
     */
    public void run(final String _requestString) {
        final JsonElement reqElement;
        final JsonObject reqObj;
        try {
            reqElement = JsonParser.parseString(_requestString);
            reqObj = reqElement.getAsJsonObject();
        } catch (final Exception _e) {
            dispatch(new UnparsableReq(this, m_conn, _requestString));
            return;
        }
        final JsonElement type = reqObj.get("type");
        if (null == type || null == reqObj.get("id")) {
            dispatch(new IncompleteReq(this, m_conn, _requestString));
            return;
        }
        final JsonElement contId = reqObj.get("cont_id");
        final String typeString = type.getAsString();
        switch (typeString) {
            case "ping":
                dispatch(new Ping(this, m_conn, reqObj));
                break;
            case "sql":
                final RunSql runSqlReq = new RunSql(this, m_conn, reqObj);
                m_queriesMap.put(runSqlReq.getId(), runSqlReq);
                dispatch(runSqlReq);
                break;
            case "prepare_sql":
                final PrepareSql prepSqlReq = new PrepareSql(this, m_conn, reqObj, false);
                m_prepStmtMap.put(prepSqlReq.getId(), prepSqlReq);
                dispatch(prepSqlReq);
                break;
            case "prepare_sql_execute":
                final PrepareSql prepSqlExecReq = new PrepareSql(this, m_conn, reqObj, true);
                m_prepStmtMap.put(prepSqlExecReq.getId(), prepSqlExecReq);
                dispatch(prepSqlExecReq);
                break;
            case "sqlmore": {
                if (null == contId) {
                    dispatch(new BadReq(this, m_conn, reqObj, "Correlation ID not specified"));
                    break;
                }
                BlockRetrievableRequest prev = m_queriesMap.get(contId.getAsString());
                if (null == prev) {
                    prev = m_prepStmtMap.get(contId.getAsString());
                }
                if (null == prev) {
                    dispatch(new BadReq(this, m_conn, reqObj, "invalid correlation ID"));
                    break;
                }
                dispatch(new RunSqlMore(this, reqObj, prev));
                break;
            }
            case "sqlclose": {
                if (null == contId) {
                    dispatch(new BadReq(this, m_conn, reqObj, "Correlation ID not specified"));
                    break;
                }
                BlockRetrievableRequest prev = m_queriesMap.get(contId.getAsString());
                if (null == prev) {
                    prev = m_prepStmtMap.get(contId.getAsString());
                }
                if (null == prev) {
                    dispatch(new BadReq(this, m_conn, reqObj, "invalid correlation ID"));
                    break;
                }
                dispatch(new CloseSqlCursor(this, reqObj, prev));

                m_queriesMap.remove(contId.getAsString());
                m_prepStmtMap.remove(contId.getAsString());
                break;
            }
            case "execute":
                if (null == contId) {
                    dispatch(new BadReq(this, m_conn, reqObj, "Correlation ID not specified"));
                    break;
                }
                final PrepareSql prevP = m_prepStmtMap.get(contId.getAsString());
                if (null == prevP) {
                    dispatch(new BadReq(this, m_conn, reqObj, "invalid correlation ID"));
                    break;
                }
                dispatch(new PreparedExecute(this, reqObj, prevP));
                break;
            case "rccl":
                dispatch(new RunCL(this, m_conn, reqObj));
                break;
            case "cl":
                dispatch(new RunSqlCL(this, m_conn, reqObj));
                break;
            case "dove":
                dispatch(new DoVe(this, m_conn, reqObj));
                break;
            case "connect":
                dispatch(new Reconnect(this, m_conn, reqObj));
                break;
            case "getdbjob":
                dispatch(new GetDbJob(this, m_conn, reqObj));
                break;
            case "getrccljob":
                dispatch(new GetCLJob(this, m_conn, reqObj));
                break;
            case "getversion":
                dispatch(new GetVersion(this, m_conn, reqObj));
                break;
            case "setconfig":
                dispatch(new SetConfig(this, m_conn, reqObj));
                break;
            case "gettracedata":
                dispatch(new GetTraceData(this, m_conn, reqObj));
                break;
            case "getcldoc":
                dispatch(new GetClDoc(this, m_conn, reqObj));
                break;
            case "getcmdxml":
                dispatch(new GetCmdXml(this, m_conn, reqObj));
                break;
            case "exit":
                dispatch(new Exit(this, m_conn, reqObj));
                break;
            default:
                dispatch(new UnknownReq(this, m_conn, reqObj, typeString));
        }

    }

    /**
     * Write a single response to the output stream as one UTF-8 line, and trace it. Writes are serialized so
     * that responses from concurrently running requests are never interleaved.
     *
     * @param _response
     *            the JSON text of the response
     * @throws UnsupportedEncodingException
     *             if UTF-8 is not supported by the JVM
     * @throws IOException
     *             if the response cannot be written
     */
    public void sendResponse(final String _response) throws UnsupportedEncodingException, IOException {
        synchronized (m_out) {
            m_out.write((_response.endsWith("\n") ? _response : (_response + "\n")).getBytes("UTF-8"));
            m_conn.getTracer().logDatastreamOut(_response);
            m_out.flush();
        }
    }

    /**
     * Serialize a response directly to the output stream as one UTF-8 line, without building an intermediate
     * JSON string. Output goes through a buffered writer created for this response alone, and is flushed once
     * the whole line has been written. Writes are serialized so that responses from concurrently running
     * requests are never interleaved.
     *
     * @param _data
     *            the reply fields to serialize as a single JSON object
     * @throws IOException
     *             if the response cannot be written
     */
    public void sendResponse(final Map<String, Object> _data) throws IOException {
        final BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(m_out, StandardCharsets.UTF_8), REPLY_BUFFER_SIZE);
        synchronized (m_out) {
            s_gson.toJson(_data, writer);
            writer.write('\n');
            //TODO: determine how to handle tracing this data stream, if at all. Probably best left up to clients anyway
            //  m_conn.getTracer().logDatastreamOut(_response);
            writer.flush();
        }
    }

    public void end() {
        m_conn.close();
    }

    /**
     * A bounded queue that refuses a task while every pool thread is busy and the pool can still grow. A
     * {@link ThreadPoolExecutor} starts a thread beyond its core size only when its queue refuses a task, so
     * this makes the pool grow to its maximum size before any request has to wait in the queue.
     */
    private static final class GrowBeforeQueueingQueue extends LinkedBlockingQueue<Runnable> {

        private static final long serialVersionUID = 1L;

        private volatile ThreadPoolExecutor m_executor = null;

        private GrowBeforeQueueingQueue(final int _capacity) {
            super(_capacity);
        }

        @Override
        public boolean offer(final Runnable _task) {
            final ThreadPoolExecutor executor = m_executor;
            if (null != executor && executor.getPoolSize() < executor.getMaximumPoolSize() && executor.getActiveCount() >= executor.getPoolSize()) {
                return false;
            }
            return super.offer(_task);
        }

        private void setExecutor(final ThreadPoolExecutor _executor) {
            m_executor = _executor;
        }
    }

}
