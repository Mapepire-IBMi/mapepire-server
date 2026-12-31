package com.github.ibm.mapepire.prometheus;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jetty.io.ConnectionStatistics;

import com.github.ibm.mapepire.DataStreamProcessor;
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
    private final AtomicLong  m_failedResponses = new AtomicLong();
    private final Set<String> m_signedOnUsers = ConcurrentHashMap.newKeySet();

    // Set once at startup when Prometheus is enabled; null until then
    private volatile ConnectionStatistics m_connectionStats = null;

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
     * Count one more response sent to a client with {@code success} equal to {@code false}. Does nothing unless
     * Prometheus is enabled.
     */
    public void recordFailure() {
        if (!MapepireServer.isPrometheusEnabled()) {
            return;
        }
        m_failedResponses.incrementAndGet();
    }

    /**
     * Provide the statistics that the server's connector maintains about its connections, from which the
     * connection metrics are read.
     *
     * @param _stats
     *            the connection statistics, which must be registered with the connector
     */
    public void setConnectionStatistics(final ConnectionStatistics _stats) {
        m_connectionStats = _stats;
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
        appendMetric(sb, "mapepire_failed_responses_total", "counter", "Total number of responses sent with success equal to false.", m_failedResponses.get());
        final ConnectionStatistics connectionStats = m_connectionStats;
        if (null != connectionStats) {
            appendMetric(sb, "mapepire_active_connections", "gauge", "Number of currently active connections.", connectionStats.getConnections());
            appendMetric(sb, "mapepire_connections_total", "counter", "Total number of connections opened.", connectionStats.getConnectionsTotal());
            appendMetric(sb, "mapepire_connections_max", "gauge", "Maximum number of connections that have been open at once.", connectionStats.getConnectionsMax());
            appendMetric(sb, "mapepire_connection_duration_max_seconds", "gauge", "Longest duration of any connection, in seconds.", connectionStats.getConnectionDurationMax() / 1000.0);
            appendMetric(sb, "mapepire_received_bytes_total", "counter", "Total number of bytes received on connections.", connectionStats.getReceivedBytes());
            appendMetric(sb, "mapepire_sent_bytes_total", "counter", "Total number of bytes sent on connections.", connectionStats.getSentBytes());
            appendMetric(sb, "mapepire_received_messages_total", "counter", "Total number of messages received on connections.", connectionStats.getReceivedMessages());
            appendMetric(sb, "mapepire_sent_messages_total", "counter", "Total number of messages sent on connections.", connectionStats.getSentMessages());
        }
        appendMetric(sb, "mapepire_request_thread_pool_size", "gauge", "Current number of threads in the request thread pool.", DataStreamProcessor.getRequestThreadPoolSize());
        appendJavaMetrics(sb);
        return sb.toString();
    }

    /**
     * Append generic JVM metrics, read from the platform MXBeans and {@link Runtime} at the time of the call.
     *
     * @param _sb
     *            where to append the metrics text
     */
    private static void appendJavaMetrics(final StringBuilder _sb) {
        appendMetric(_sb, "_java_uptime_seconds", "gauge", "Time the JVM has been running, in seconds.", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        appendMetric(_sb, "_java_threads_current", "gauge", "Current number of live threads, daemon and non-daemon.", ManagementFactory.getThreadMXBean().getThreadCount());
        appendMetric(_sb, "_java_threads_max", "gauge", "Peak number of live threads since the JVM started.", ManagementFactory.getThreadMXBean().getPeakThreadCount());

        // Negative when the platform cannot report a load average, in which case the metric is left out
        final double loadAverage = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        if (0 <= loadAverage) {
            appendMetric(_sb, "_java_load_average", "gauge", "System load average for the last minute.", loadAverage);
        }

        long gcCount = 0;
        for (final GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            // Negative when a collector cannot report its count
            gcCount += Math.max(0, gc.getCollectionCount());
        }
        appendMetric(_sb, "_java_gc_collections_total", "counter", "Total number of garbage collections, across all collectors.", gcCount);

        final Runtime runtime = Runtime.getRuntime();
        final long bytesPerMb = 1024 * 1024;
        appendMetric(_sb, "_java_heap_max_megabytes", "gauge", "Maximum heap size the JVM will attempt to use, in MB.", runtime.maxMemory() / bytesPerMb);
        appendMetric(_sb, "_java_heap_allocated_megabytes", "gauge", "Heap size currently allocated by the JVM, in MB.", runtime.totalMemory() / bytesPerMb);
        appendMetric(_sb, "_java_heap_used_megabytes", "gauge", "Heap currently in use, in MB.", (runtime.totalMemory() - runtime.freeMemory()) / bytesPerMb);
    }

    private static void appendMetric(final StringBuilder _sb, final String _name, final String _type, final String _help, final Number _value) {
        _sb.append("# HELP ").append(_name).append(' ').append(_help).append('\n');
        _sb.append("# TYPE ").append(_name).append(' ').append(_type).append('\n');
        _sb.append(_name).append(' ').append(_value).append('\n');
    }
}
