package com.github.ibm.mapepire.ws;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.eclipse.jetty.websocket.servlet.ServletUpgradeRequest;
import org.eclipse.jetty.websocket.servlet.ServletUpgradeResponse;
import org.eclipse.jetty.websocket.servlet.WebSocketCreator;

import com.github.ibm.mapepire.MapepireServer;

/**
 * Creates a {@link DbWebsocketClient} for each incoming WebSocket upgrade request, after validating the HTTP Basic
 * authorization header. Also holds the process-wide database host, server port and daemon-mode settings.
 */
public class DbSocketCreator implements WebSocketCreator {
    private static String  s_host = "localhost";
    private static boolean s_isDaemon = false;
    private static int     s_port = MapepireServer.isBasicQueryOnly() ? 8077 : 8076;

    public static void enableDaemon() {
        s_isDaemon = true;
    }

    public static String getHost() {
        return s_host;
    }

    public static int getPort() {
        return s_port;
    }

    public static boolean isDaemon() {
        return s_isDaemon;
    }

    public static void setDatabaseHost(final String _host) {
        s_host = _host;
    }

    public static void setServerPort(final int _port) {
        s_port = _port;
    }

    /**
     * Validate the Basic authorization header of an upgrade request and, if it is well formed, create the WebSocket
     * endpoint that will serve the connection.
     *
     * @param _jettyServerUpgradeRequest
     *            the upgrade request, which must carry a Basic authorization header
     * @param _jettyServerUpgradeResponse
     *            the upgrade response, used to reject requests with a missing or malformed header
     * @return the new endpoint, or null if the request was rejected or the connection could not be created
     */
    @Override
    public Object createWebSocket(final ServletUpgradeRequest _jettyServerUpgradeRequest, final ServletUpgradeResponse _jettyServerUpgradeResponse) {
        final String auth = _jettyServerUpgradeRequest.getHeader("authorization");

        if (null == auth) {
            try {
                _jettyServerUpgradeResponse.sendForbidden("Authorization header missing");
            } catch (final IOException _e) {
                // TODO Auto-generated catch block
                _e.printStackTrace();
            }
            return null;
        }

        if (!auth.startsWith("Basic ")) {
            try {
                _jettyServerUpgradeResponse.sendForbidden("Invalid Authorization header");
            } catch (final IOException _e) {
                // TODO Auto-generated catch block
                _e.printStackTrace();
            }
            return null;
        }

        // base64 decode
        final String asBase64 = auth.substring(6).trim();
        final byte[] decoded = Base64.getDecoder().decode(asBase64);

        // Parse username and password from decoded bytes without creating String for password
        int colonIndex = -1;
        for (int i = 0; i < decoded.length; i++) {
            if (':' == decoded[i]) {
                colonIndex = i;
                break;
            }
        }

        if (-1 == colonIndex || 0 == colonIndex || colonIndex == decoded.length - 1) {
            try {
                _jettyServerUpgradeResponse.sendForbidden("Invalid Authorization header");
            } catch (final IOException _e) {
                // TODO Auto-generated catch block
                _e.printStackTrace();
            }
            return null;
        }

        try {
            // Extract username as String
            final String username = new String(decoded, 0, colonIndex, StandardCharsets.UTF_8);

            // Extract password as char[] directly without creating intermediate String
            final int passwordLength = decoded.length - colonIndex - 1;
            final char[] password = new char[passwordLength];
            for (int i = 0; i < passwordLength; i++) {
                password[i] = (char) decoded[colonIndex + 1 + i];
            }

            return new DbWebsocketClient(_jettyServerUpgradeRequest.getRemoteHostName(), _jettyServerUpgradeRequest.getRemoteAddress(), DbSocketCreator.getHost(), username, password, asBase64);
        } catch (final IOException _e) {
            // TODO Auto-generated catch block
            _e.printStackTrace();
            return null;
        }
    }
}
