package com.github.ibm.mapepire;

import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.github.ibm.mapepire.prometheus.MapepireMetrics;
import com.github.theprez.jcmdutils.StringUtils;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

public abstract class ClientRequest implements Runnable {
    private final SystemConnection m_conn;
    private final String m_id;
    private final DataStreamProcessor m_io;
    private final JsonObject m_reqObj;
    private final Map<String, Object> replyData = new LinkedHashMap<String, Object>();

    protected ClientRequest(final DataStreamProcessor _io, final SystemConnection _conn, final JsonObject _reqObj) {
        m_io = _io;
        m_reqObj = _reqObj;
        m_id = _reqObj.get("id").getAsString();
        m_conn = _conn;
        addReplyData("id", m_id);
    }

    public SystemConnection getConnection() {
        return m_conn;
    }
    public Tracer getTracer() {
        return m_conn.getTracer();
    }
    public String getConnectionId() {
        return getTracer().getConnectionId();
    }

    protected void addReplyData(final String _key, final Object _val) {
        replyData.put(_key, _val);
    }

    protected void mergeReplyData(final ClientRequest _secondary) {
        replyData.putAll(_secondary.replyData);
    }

    public String getId() {
        return m_id;
    }

    protected JsonElement getRequestField(final String _key) {
        return m_reqObj.get(_key);
    }

    public int getRequestFieldInt(final String _key, final int _default) {
        final JsonElement j = getRequestField(_key);
        try {
            return j.getAsInt();
        } catch (final Exception e) {
        }
        return _default;
    }

    public boolean getRequestFieldBoolean(String _key, boolean _default) {
        final JsonElement j = getRequestField(_key);
        try {
            return j.getAsBoolean();
        } catch (final Exception e) {
        }
        return _default;
    }

    public SystemConnection getSystemConnection() {
        return m_conn;
    }

    protected abstract void go() throws Exception;

    public boolean isForcedSynchronous() {
        return false;
    }

    protected void processAfterReplySent() {

    }

    @Override
    public void run() {
        long startTime = System.nanoTime();
        try {
            go();
            addReplyData("success", true);
        } catch (final Exception _e) {
            getConnection().getTracer().logErr(_e);
            addReplyData("error", "" + getErrorStringFromException(_e));
            addReplyData("success", false);
            MapepireMetrics.getInstance().recordFailure();
            if(_e instanceof SQLException) {
                SQLException sqle = (SQLException) _e;
                addReplyData("sql_state", sqle.getSQLState());
                addReplyData("sql_rc", sqle.getErrorCode());
            }
        } finally {
            try {
                addReplyData("execution_time", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime));
                sendreply();
                processAfterReplySent();
            } catch (final Exception e) {
                getConnection().getTracer().logErr(e);
                // In single mode the process serves one client, so a failed reply means nobody is left to serve. Otherwise it
                // concerns only this connection, and exiting would drop every other client.
                if (MapepireServer.isSingleMode()) {
                    System.exit(4);
                }
            }
        }
    }

    private static String getErrorStringFromException(Throwable _e) {
        if (null == _e) {
            return "crazy";
        }
        if (_e instanceof Error || _e instanceof NullPointerException) {
            //return "Internal Error: " + Tracer.exceptionToStackTrace(_e);
            return "Internal Error: " + _e.getClass().getSimpleName()+": "+ _e.getLocalizedMessage();
        }
        String msg = _e.getLocalizedMessage();
        if (StringUtils.isNonEmpty(msg)) {
            return msg;
        }
        msg = _e.getMessage();
        if (StringUtils.isNonEmpty(msg)) {
            return msg;
        }
        return "Internal Error: " + _e.getClass().getSimpleName();
    }

    protected void sendreply() throws IOException {
        m_io.sendResponse(replyData);
        replyData.clear();
    }
}
