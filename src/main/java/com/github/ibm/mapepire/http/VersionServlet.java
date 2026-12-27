package com.github.ibm.mapepire.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.github.ibm.mapepire.Version;
import com.github.ibm.mapepire.authfile.AuthFile;
import com.github.ibm.mapepire.ws.DbSocketCreator;
import com.ibm.as400.access.AS400;

/**
 * Returns the Mapepire server version. Callers must authenticate with valid IBM i credentials via HTTP Basic
 * authentication. The user profile and client IP are checked against the configured {@link AuthFile} rules.
 */
public class VersionServlet extends BaseJsonServlet {

    private static final String REALM_HEADER_VALUE = "Basic realm=\"mapepire\"";
    private static final String WWW_AUTHENTICATE = "WWW-Authenticate";

    @Override
    protected void doGet(final HttpServletRequest _req, final HttpServletResponse _resp) throws IOException {
        final String auth = _req.getHeader("Authorization");
        if (null == auth) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authorization header missing");
            return;
        }

        if (!auth.startsWith("Basic ")) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid Authorization header");
            return;
        }

        final byte[] decoded;
        try {
            final String asBase64 = auth.substring(6).trim();
            decoded = Base64.getDecoder().decode(asBase64);
        } catch (final IllegalArgumentException _e) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid Base64 in Authorization header");
            return;
        }

        int colonIndex = -1;
        for (int i = 0; i < decoded.length; i++) {
            if (decoded[i] == ':') {
                colonIndex = i;
                break;
            }
        }

        if (colonIndex == -1 || colonIndex == 0 || colonIndex == decoded.length - 1) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid Authorization header");
            return;
        }

        final String username = new String(decoded, 0, colonIndex, StandardCharsets.UTF_8);
        final int passwordLength = decoded.length - colonIndex - 1;
        final char[] password = new char[passwordLength];
        for (int i = 0; i < passwordLength; i++) {
            password[i] = (char) decoded[colonIndex + 1 + i];
        }

        final String clientAddress = _req.getRemoteAddr();
        try {
            AuthFile.getDefault().getAccessRuleAndThrowIfDeny(username, clientAddress);
        } catch (final Exception _e) {
            Arrays.fill(password, '\0');
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Access denied");
            return;
        }

        final String host = DbSocketCreator.getHost();
        AS400 as400 = null;
        try {
            as400 = new AS400(host, username, password);
            as400.validateSignon();
        } catch (final Exception _e) {
            _resp.setHeader(WWW_AUTHENTICATE, REALM_HEADER_VALUE);
            _resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid credentials");
            return;
        } finally {
            Arrays.fill(password, '\0');
            if (null != as400) {
                try {
                    as400.disconnectAllServices();
                } catch (final Exception _ignored) {
                }
            }
        }

        final Map<String, String> response = new HashMap<String, String>();
        response.put("version", Version.s_version);
        writeJsonResponse(_resp, response);
    }
}
