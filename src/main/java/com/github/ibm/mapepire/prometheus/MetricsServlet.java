package com.github.ibm.mapepire.prometheus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Exposes the server's metrics to Prometheus. Callers must authenticate with HTTP Basic authentication using the
 * Prometheus scrape credentials, which are not IBM i credentials.
 */
public class MetricsServlet extends HttpServlet {
    private static final String REALM_HEADER_VALUE = "Basic realm=\"mapepire-metrics\"";
    private static final String WWW_AUTHENTICATE = "WWW-Authenticate";
    private static final String BASIC_PREFIX = "Basic ";

    // TODO: make the scrape password configurable instead of hardcoded
    private static final String METRICS_USER = "prometheus";
    private static final String METRICS_PASSWORD = "curiousprometheus";

    @Override
    protected void doGet(final HttpServletRequest _req, final HttpServletResponse _resp) throws IOException {
        if (!isAuthorized(_req.getHeader("Authorization"))) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized");
            return;
        }
        _resp.setContentType(MapepireMetrics.CONTENT_TYPE);
        _resp.setStatus(HttpServletResponse.SC_OK);
        _resp.getWriter().write(MapepireMetrics.getInstance().toPrometheusText());
    }

    /**
     * Check an HTTP {@code Authorization} header against the Prometheus scrape credentials. The comparison takes the
     * same time regardless of how much of the credentials match.
     *
     * @param _authHeader
     *            the value of the {@code Authorization} header, or {@code null} if absent
     * @return {@code true} only if the header carries Basic credentials with the expected user and password
     */
    private static boolean isAuthorized(final String _authHeader) {
        if (null == _authHeader || !_authHeader.startsWith(BASIC_PREFIX)) {
            return false;
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(_authHeader.substring(BASIC_PREFIX.length()).trim());
        } catch (final IllegalArgumentException _e) {
            return false;
        }
        final byte[] expected = (METRICS_USER + ":" + METRICS_PASSWORD).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, decoded);
    }
}
