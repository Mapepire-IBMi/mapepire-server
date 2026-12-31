package com.github.ibm.mapepire.prometheus;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.github.ibm.mapepire.MapepireServer;
import com.github.theprez.jcmdutils.StringUtils;

/**
 * Holds every metric the server exports to Prometheus, and renders them in the Prometheus text exposition format
 * (version 0.0.4). All metrics live in this one singleton so that any part of the server can update them without
 * having to be handed a reference.
 */
public class MapepireMetrics {
    public static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private static final MapepireMetrics s_instance = new MapepireMetrics();

    private final AtomicLong  m_totalRequests = new AtomicLong();
    private final Set<String> m_signedOnUsers = ConcurrentHashMap.newKeySet();

    private MapepireMetrics() {
    }

    /**
     * Get the one and only metrics object.
     *
     * @return the singleton; never {@code null}
     */
    public static MapepireMetrics getInstance() {
        return s_instance;
    }

    /**
     * Count one more request received from a client. Does nothing unless Prometheus is enabled.
     */
    public void recordRequest() {
        if (!MapepireServer.isPrometheusEnabled()) {
            return;
        }
        m_totalRequests.incrementAndGet();
    }

    /**
     * Note that a user has signed on. Signing on more than once as the same user does not change the count of
     * unique users. Does nothing unless Prometheus is enabled.
     *
     * @param _user
     *            the user profile that signed on; ignored if {@code null} or empty
     */
    public void recordSignOn(final String _user) {
        if (!MapepireServer.isPrometheusEnabled()) {
            return;
        }
        if (StringUtils.isNonEmpty(_user)) {
            m_signedOnUsers.add(_user);
        }
    }

    /**
     * Render all metrics in the Prometheus text exposition format.
     *
     * @return the metrics text, ending with a newline
     */
    public String toPrometheusText() {
        final StringBuilder sb = new StringBuilder();
        appendMetric(sb, "mapepire_requests_total", "counter", "Total number of requests received.", m_totalRequests.get());
        appendMetric(sb, "mapepire_unique_users", "gauge", "Number of unique users that have signed on.", m_signedOnUsers.size());
        return sb.toString();
    }

    private static void appendMetric(final StringBuilder _sb, final String _name, final String _type, final String _help, final long _value) {
        _sb.append("# HELP ").append(_name).append(' ').append(_help).append('\n');
        _sb.append("# TYPE ").append(_name).append(' ').append(_type).append('\n');
        _sb.append(_name).append(' ').append(_value).append('\n');
    }
}
