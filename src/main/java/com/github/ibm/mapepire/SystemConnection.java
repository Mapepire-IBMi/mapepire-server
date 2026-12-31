package com.github.ibm.mapepire;

import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

import com.github.ibm.mapepire.authfile.AuthFile;
import com.github.ibm.mapepire.authfile.AuthRule;
import com.github.ibm.mapepire.authfile.AuthRule.RuleType;
import com.github.ibm.mapepire.prometheus.MapepireMetrics;
import com.github.theprez.jcmdutils.StringUtils;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400JDBCConnection;
import com.ibm.as400.access.AS400JDBCDriver;
import com.ibm.as400.access.SecureAS400;

public class SystemConnection {
    // System property names
    private static final String PROP_DEBUG_USER = "mapepire.debug.user";
    private static final String PROP_DEBUG_HOST = "mapepire.debug.host";
    private static final String PROP_DEBUG_PASSWORD = "mapepire.debug.pw";
    private static final String PROP_JDBC_AUTOCONNECT = "codeserver.jdbc.autoconnect";
    private static final String PROP_RESTRICTED_LOCAL_CONNECTION = "jdbc.db2.restricted.local.connection.only";

    // Error messages and codes (client-visible; do not change the values)
    private static final String IMPROPER_USAGE_MESSAGE = "Improper usage";
    private static final String INVALID_USERNAME_MESSAGE = "Invalid Username";
    private static final String INVALID_PASSWORD_MESSAGE = "Invalid Password";
    static final String BASIC_QUERY_ONLY_MESSAGE = "Only basic queries are allowed";
    static final String SQLSTATE_NOT_AUTHORIZED = "42505";
    static final int BASIC_QUERY_ONLY_VENDOR_CODE = -99999;

    private static final String CREDENTIAL_PROPERTY_MESSAGE = "JDBC property not allowed; credentials come from the authenticated connection: ";

    // JDBC properties that would set the connection's identity. A client must not supply these, or it could connect
    // as a different user profile from the one the auth rules were checked against.
    private static final Set<String> s_credentialJdbcProperties = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList("user", "password")));

    // Non-standard defaults for Toolbox JDBC properties. Each is used only when the client does not specify a property with exactly
    // the same name, including its case. They are added to the URL of a Toolbox ("jdbc:as400:") connection, but not to a Kerberos
    // connection or to a native ("jdbc:db2:*LOCAL" or "jdbc:default:connection") connection.
    private static final Properties s_defaultJtOpenProperties = new Properties();
    static {
        // Fetch initial rows with the SELECT execute rather than on a separate round-trip
        s_defaultJtOpenProperties.setProperty("prefetch", "true");
        // Block records for all cursors unless FOR UPDATE is specified, reducing network round-trips
        s_defaultJtOpenProperties.setProperty("block criteria", "2");
        // Retrieve large blocks (10 MB vs. the 32 KB default) to speed up large result sets
        s_defaultJtOpenProperties.setProperty("block size", "10000");
        // Piggyback cursor closes onto the next request instead of paying a synchronous round-trip on close
        s_defaultJtOpenProperties.setProperty("lazy close", "true");
        // Disable Nagle's algorithm to avoid delayed-ACK stalls on small request/response round-trips
        s_defaultJtOpenProperties.setProperty("tcp no delay", "true");
    }

    public enum ConnectionMethod {
        TCP, CLI;

        public static ConnectionMethod getDefault() {
            return MapepireServer.isSingleMode() ? CLI : TCP;
        }
    }

    private Connection m_conn;
    private AS400 m_localIBMi;
    private ConnectionMethod m_lastUsedConnectionMethod = ConnectionMethod.CLI;
    /**
     * A copy of the JDBC properties passed to the last call to {@code reconnect()}, which are used if the
     * connection is reopened automatically. It includes the {@code access=read only} that {@code reconnect()}
     * adds when it restricts a connection to basic queries, so a connection that was restricted stays
     * restricted when it is reopened automatically. It never includes the defaults in
     * {@code s_defaultJtOpenProperties}, which are added only when the connection URL is built.
     */
    private ConnectionProperties m_lastUsedJdbcProps = new ConnectionProperties();
    /**
     * The IBM i system to connect to. In daemon mode this is the host name the client asked for, and is never
     * empty. In single mode it comes from the {@code mapepire.debug.host} system property and is usually
     * {@code null}, which means the local system ({@code localhost}).
     */
    private final String m_host;
    /**
     * The IBM i user profile to connect as. In daemon mode this is the user the client authenticated as, and is
     * never empty and never contains {@code *}. In single mode it comes from the {@code mapepire.debug.user}
     * system property, falling back to the user the server process runs as. A value containing {@code @} is
     * treated as a Kerberos principal.
     */
    private final String m_userProfile;
    /**
     * The password for {@link #m_userProfile}. In daemon mode this is never {@code null} or empty. In single mode
     * it comes from the {@code mapepire.debug.pw} system property and is usually {@code null}, in which case the
     * connection is made without explicit credentials. This is a secret: it must never be logged, traced, or
     * included in an exception message.
     */
    private final char[] m_password;
    private final ClientSpecialRegisters m_clientRegs;
    private String m_applicationName;
    private final String m_clientAddress;
    private final Tracer m_tracer;
    // Raw Base64 "user:pass" from the WebSocket Authorization header.
    // Stored so BlobStore can validate HTTP /blob/{token} requests.
    private String m_rawCredentials = null;
    private boolean m_isBasicQueryOnly = true;

    private final BasicQueryVerifier m_basicQueryVerifier = new BasicQueryVerifier();

    /**
     * Create a connection for single mode. The user, host, and password are taken from the
     * {@code mapepire.debug.*} system properties, falling back to the user the server process runs as on the
     * local system.
     *
     * @throws IOException
     *             if the server is not running in single mode
     */
    public SystemConnection() throws IOException {
        if (!MapepireServer.isSingleMode()) {
            throw new IOException(IMPROPER_USAGE_MESSAGE);
        }
        final ClientSpecialRegistersVSCode clientRegs = new ClientSpecialRegistersVSCode();
        m_clientRegs = clientRegs;
        m_clientAddress = clientRegs.getClientAddress();
        m_userProfile = System.getProperty(PROP_DEBUG_USER, System.getProperty("user.name"));
        m_tracer = Tracer.getNew();
        m_host = System.getProperty(PROP_DEBUG_HOST, null);
        final String debugpw = System.getProperty(PROP_DEBUG_PASSWORD);
        m_password = null == debugpw ? null : debugpw.toCharArray();

    }

    /**
     * Create a connection for daemon mode, on behalf of a remote client that has supplied credentials.
     *
     * @param _clientHost
     *            the host name of the connecting client, recorded in the client special registers
     * @param _clientAddress
     *            the IP address of the connecting client, checked against the auth rules file on connect
     * @param _host
     *            the IBM i system to connect to; must not be empty or contain {@code *}
     * @param _user
     *            the IBM i user profile to connect as; must not be empty or contain {@code *}
     * @param _pass
     *            the password for {@code _user}; must not be {@code null} or empty
     * @param _tracer
     *            the per-connection tracer
     * @throws IOException
     *             if the server is running in single mode, or the user, host, or password is invalid
     */
    public SystemConnection(final String _clientHost, final String _clientAddress, final String _host, final String _user, final char[] _pass, final Tracer _tracer) throws IOException {
        super();
        if (MapepireServer.isSingleMode()) {
            throw new IOException(IMPROPER_USAGE_MESSAGE);
        }
        m_host = _host;
        if (StringUtils.isEmpty(_user) || _user.contains("*")) {
            throw new IOException(INVALID_USERNAME_MESSAGE);
        }
        if (StringUtils.isEmpty(_host) || _host.contains("*")) {
            throw new IOException("Invalid Hostname");
        }
        if (null == _pass || 0 == _pass.length) {
            throw new IOException(INVALID_PASSWORD_MESSAGE);
        }
        m_userProfile = _user;
        m_password = _pass;
        m_clientAddress = _clientAddress;
        m_clientRegs = new ClientSpecialRegistersRemote(_clientHost, _clientAddress, _user);
        m_tracer = _tracer;
    }

    /** Returns the raw Base64 Authorization credentials, or {@code null} in single mode. */
    public String getRawCredentials() {
        return m_rawCredentials;
    }

    /** Called by {@link com.github.ibm.mapepire.ws.DbWebsocketClient} at connection time. */
    public void setRawCredentials(final String _rawCredentials) {
        m_rawCredentials = _rawCredentials;
    }

    public static boolean isRunningOnIBMi() {
        return System.getProperty("os.name", "").contains("400") || new File("/usr/bin/qsh").exists();
    }

    /**
     * Return the current JDBC connection. If there is no open connection and the
     * {@code codeserver.jdbc.autoconnect} system property is set, reconnect using the settings from the last
     * connection attempt.
     *
     * @return the open JDBC connection
     * @throws SQLException
     *             if there is no open connection and autoconnect is disabled, or reconnecting fails
     */
    public synchronized Connection getJdbcConnection() throws SQLException {
        if (null != m_conn && !m_conn.isClosed()) {
            return m_conn;
        }
        if (Boolean.getBoolean(PROP_JDBC_AUTOCONNECT)) {
            return reconnect(m_lastUsedConnectionMethod, m_lastUsedJdbcProps, m_applicationName);
        }
        throw new SQLException("Not connected");
    }

    /**
     * @return the {@link AS400} object for the current JDBC connection, or {@code null} if the connection is not
     *         a jt400 connection
     * @throws SQLException
     *             if there is no open JDBC connection
     */
    public synchronized AS400 getSystem() throws SQLException {
        final Connection connection = getJdbcConnection();
        if (connection instanceof AS400JDBCConnection) {
            return ((AS400JDBCConnection) connection).getSystem();
        }

        if (null == m_localIBMi && isRunningOnIBMi()) {
            final boolean secure = "true".equals(m_lastUsedJdbcProps.getProperty("secure"));
            m_localIBMi = secure ? new SecureAS400() : new AS400();
        }

        return m_localIBMi;
    }

    /**
     * Return the qualified name ({@code number/user/name}) of the database server job behind the current JDBC
     * connection. Never fails: if the name cannot be determined, the error is traced and a placeholder is
     * returned.
     *
     * @return the qualified job name, or {@code ??????/??????/??????} if it cannot be determined
     * @throws SQLException
     *             declared for callers; not currently thrown
     */
    public String getJdbcJobName() throws SQLException {
        try {
            final Connection c = getJdbcConnection();
            if (c instanceof AS400JDBCConnection) {
                return makePrettyJobNameFromJt400Name(((AS400JDBCConnection) c).getServerJobIdentifier());
            }
            return c.getClass().getMethod("getServerJobName").invoke(c).toString();
        } catch (final Exception _e) {
            // Deliberately broad: besides the SQLException and the several reflection exceptions, the reflective
            // fallback can fail with runtime exceptions (a null return, a driver without the method). Every failure
            // has the same outcome -- a placeholder name -- so there is nothing gained by listing them separately.
            m_tracer.logErr(_e);
            return "??????/??????/??????";
        }
    }

    private String makePrettyJobNameFromJt400Name(final String _jobString) {
        final String name = _jobString.substring(0, 10).trim();
        final String user = _jobString.substring(10, 20).trim();
        final String number = _jobString.substring(20).trim();
        return String.format("%s/%s/%s", number, user, name);
    }

    /**
     * Close the current JDBC connection, if there is one. For a jt400 connection, all services on the
     * underlying {@link AS400} object are disconnected. Errors are traced, not thrown.
     */
    public synchronized void close() {
        if (null != m_conn) {
            try {
                final AS400 system = getSystem();
                if (null != system) {
                    system.disconnectAllServices();
                } else {
                    m_conn.close();
                }
            } catch (final Exception _e) {
                getTracer().logErr(_e);
            }
            m_conn = null;
        }

        if (null != m_localIBMi) {
            try {
                m_localIBMi.disconnectAllServices();
            } catch (final Exception _e) {
                getTracer().logErr(_e);
            }
            m_localIBMi = null;
        }
    }

    /**
     * Close any current JDBC connection and open a new one, from JDBC properties given in their
     * semicolon-separated string form. The string is parsed into a {@link ConnectionProperties}, which keeps
     * only the {@code name=value} entries, so an entry without an {@code =} is dropped, and then
     * {@link #reconnect(ConnectionMethod, ConnectionProperties, String)} is called.
     *
     * @param _connectionMethod
     *            how to connect; {@link ConnectionMethod#CLI} is only honored in single mode on IBM i
     * @param _jdbcProps
     *            semicolon-separated JDBC properties supplied by the client, or {@code null}
     * @param _applicationName
     *            the client application name for the special registers, or empty to keep the previous one
     * @return the new JDBC connection
     * @throws SQLException
     *             if the client's JDBC properties include a {@code user} or {@code password} property with an
     *             {@code =}, if the connection is refused by an auth rule, or if it cannot be opened
     */
    public synchronized Connection reconnect(final ConnectionMethod _connectionMethod, final String _jdbcProps, final String _applicationName) throws SQLException {
        return reconnect(_connectionMethod, new ConnectionProperties(_jdbcProps), _applicationName);
    }

    /**
     * Close any current JDBC connection and open a new one. The connection is first checked against the auth
     * rules file; if the server, the matching rule, or the client's JDBC properties restrict it to basic queries,
     * the connection is opened read-only. In that case {@code access=read only} is set in a copy of
     * {@code _jdbcProps}, which is used to open the connection and kept for reconnecting later, and
     * {@code _jdbcProps} itself is not changed.
     * The defaults in {@code s_defaultJtOpenProperties} are added to the URL of a Toolbox ({@code jdbc:as400:})
     * connection for any property that {@code _jdbcProps} does not specify, but not to a Kerberos connection or
     * a native connection. The connection string, which has no credentials or properties in it, is logged.
     *
     * @param _connectionMethod
     *            how to connect; {@link ConnectionMethod#CLI} is only honored in single mode on IBM i
     * @param _jdbcProps
     *            the JDBC properties supplied by the client; this object is not changed
     * @param _applicationName
     *            the client application name for the special registers, or empty to keep the previous one
     * @return the new JDBC connection
     * @throws SQLException
     *             if the client's JDBC properties include a {@code user} or {@code password} property, if the
     *             connection is refused by an auth rule, or if it cannot be opened
     */
    public synchronized Connection reconnect(final ConnectionMethod _connectionMethod, final ConnectionProperties _jdbcProps, final String _applicationName) throws SQLException {
        // Checked before close() so that a rejected request leaves the current connection in place
        throwIfCredentialPropertySupplied(_jdbcProps);
        close();
        if (StringUtils.isNonEmpty(_applicationName)) {
            m_applicationName = _applicationName;
        }

        // Store connection settings
        m_lastUsedConnectionMethod = _connectionMethod;
        final ConnectionProperties jdbcProps = new ConnectionProperties(_jdbcProps);
        m_lastUsedJdbcProps = jdbcProps;

        try {
            // check if this connection is allowed by our security rules file
            final AuthRule accessRule = AuthFile.getDefault().getAccessRuleAndThrowIfDeny(m_userProfile, m_clientAddress);

            m_isBasicQueryOnly = MapepireServer.isBasicQueryOnly() || (RuleType.ALLOWBASICONLY == accessRule.getRuleType()) || isReadOnlyRequestedByProperty(_jdbcProps);
            if (m_isBasicQueryOnly) {
                jdbcProps.set("access", "read only");
            }

            if (isUsingKerberos()) {
                // Create AS400 object
                final AS400 as400System;
                final String systemName = (null != m_host) ? m_host : "localhost";

                if (null != m_userProfile && null != m_password) {
                    as400System = new AS400(systemName, m_userProfile, m_password);
                } else {
                    as400System = new AS400(systemName);
                }

                // Create AS400JDBCConnection from AS400 object
                final AS400JDBCDriver driver = new AS400JDBCDriver();

                // Connect with null database name (database name should only be used for IASP connections)
                final Connection conn = driver.connect(as400System, jdbcProps.getProperties(), null);
                // Rule user names are IBM i user profile names and are never expected to be Kerberos principals (the
                // rule syntax cannot even express an '@'). Here m_userProfile is a principal, so the rule check before
                // connecting could only have matched wildcard rules. Re-check against the IBM i user profile that the
                // principal mapped to, which is only known now that the connection has been made. This can only
                // tighten the earlier result: a deny refuses the connection, and ALLOWBASICONLY restricts it.
                final String realUserProfile;
                try {
                    realUserProfile = getCurrentUserProfile(conn);
                    final AuthRule realUserAccessRule = AuthFile.getDefault().getAccessRuleAndThrowIfDeny(realUserProfile, m_clientAddress);
                    m_isBasicQueryOnly = m_isBasicQueryOnly || (RuleType.ALLOWBASICONLY == realUserAccessRule.getRuleType());
                    if (m_isBasicQueryOnly) {
                        // The connection may have been opened without "access=read only" if only the real user
                        // profile's rule restricts it, so make it read-only before verifying that it is
                        conn.setReadOnly(true);
                    }
                    m_conn = verifyReadOnlyAtDriver(conn);
                } catch (final Exception _e) {
                    // On failure the connection is never stored in m_conn, so close() cannot reach it; close it here
                    try {
                        conn.close();
                    } catch (final SQLException _closeErr) {
                        _e.addSuppressed(_closeErr);
                    }
                    throw _e;
                }
                m_conn.setClientInfo(m_clientRegs.getProperties(_applicationName));
                MapepireMetrics.getInstance().recordSignOn(realUserProfile);
                return m_conn;
            }
            DriverManager.registerDriver(new AS400JDBCDriver());
            final String connectionString = getConnectionString();
            getTracer().logInfo("Using connection string " + connectionString);

            final Connection connection;
            if (connectionString.startsWith("jdbc:as400:")) {
                final String jdbcPropsStr = jdbcProps.getJdbcString(s_defaultJtOpenProperties);
                final String jdbcUrl = StringUtils.isNonEmpty(jdbcPropsStr) ? connectionString + ";" + jdbcPropsStr : connectionString;
                if (MapepireServer.isSingleMode()) {
                    connection = DriverManager.getConnection(jdbcUrl);
                } else {
                    connection = DriverManager.getConnection(jdbcUrl, getConnectionUserAndPasswordProperties());
                }
            } else {
                final String jdbcPropsStr = jdbcProps.getJdbcString();
                final String jdbcUrl = StringUtils.isNonEmpty(jdbcPropsStr) ? connectionString + ";" + jdbcPropsStr : connectionString;
                connection = DriverManager.getConnection(jdbcUrl);
            }
            m_conn = verifyReadOnlyAtDriver(connection);
            m_conn.setClientInfo(m_clientRegs.getProperties(_applicationName));
            MapepireMetrics.getInstance().recordSignOn(m_userProfile);
            return m_conn;

        } catch (final Exception _e) {
            throw new SQLException(_e);
        }
    }

    /**
     * Return the IBM i user profile that the given connection is running as, by querying {@code CURRENT_USER}.
     * For a Kerberos connection this is the profile the principal was mapped to, which is not otherwise known
     * until the connection has been made.
     *
     * @param _conn
     *            an open JDBC connection
     * @return the connection's current user profile, with trailing blanks removed
     * @throws SQLException
     *             if the query fails or returns no row
     */
    private static String getCurrentUserProfile(final Connection _conn) throws SQLException {
        try (final Statement s = _conn.createStatement(); final ResultSet rs = s.executeQuery("values(CURRENT_USER)")) {
            if (!rs.next()) {
                throw new SQLException("Unable to determine the current user profile");
            }
            return rs.getString(1).trim();
        }
    }

    /**
     * Returns whether the client-supplied JDBC properties request read-only access, that is, contain an
     * {@code access=read only} property. The name must be exactly {@code access}, in lower case; the value
     * {@code read only} is matched ignoring case. Surrounding whitespace was already removed from both when
     * the properties were created.
     *
     * @param _jdbcProps
     *            the JDBC properties supplied by the client
     * @return {@code true} if the {@code access} property has the value {@code read only}
     */
    private static boolean isReadOnlyRequestedByProperty(final ConnectionProperties _jdbcProps) {
        return "read only".equalsIgnoreCase(_jdbcProps.getProperty("access"));
    }

    /**
     * Refuse client-supplied JDBC properties that would set the connection's user profile or password. The
     * credentials must always be the ones the client authenticated with, because those are what the auth rules
     * were checked against. Property names are matched ignoring case; surrounding whitespace was already
     * removed from them when the properties were created. The property's value is never included in the
     * exception message.
     * <p>
     * This only sees the properties that are in the {@link ConnectionProperties}. A credential property that
     * was given without an {@code =} is not kept there, so it is not refused by this method.
     *
     * @param _jdbcProps
     *            the JDBC properties supplied by the client
     * @throws SQLException
     *             if any property is a credential property
     */
    private static void throwIfCredentialPropertySupplied(final ConnectionProperties _jdbcProps) throws SQLException {
        for (final String name : _jdbcProps.getProperties().stringPropertyNames()) {
            final String lowerCaseName = name.toLowerCase(Locale.ROOT);
            if (s_credentialJdbcProperties.contains(lowerCaseName)) {
                throw new SQLException(CREDENTIAL_PROPERTY_MESSAGE + lowerCaseName, SQLSTATE_NOT_AUTHORIZED);
            }
        }
    }

    /**
     * If this connection is restricted to basic queries, verify that the driver really did open the given
     * connection read-only, and mark it read-only. Does nothing if the connection is not restricted.
     *
     * @param _conn
     *            the newly opened JDBC connection
     * @return {@code _conn}
     * @throws SQLException
     *             if the connection is restricted but the driver did not honor read-only mode
     */
    private Connection verifyReadOnlyAtDriver(final Connection _conn) throws SQLException {
        if (!m_isBasicQueryOnly) {
            return _conn;
        }
        // Tracer.getGlobalTracer().logInfo("Connection type is " + _conn.getClass().getName());
        if (!_conn.isReadOnly()) {
            throw new SQLException(BASIC_QUERY_ONLY_MESSAGE, SQLSTATE_NOT_AUTHORIZED, BASIC_QUERY_ONLY_VENDOR_CODE);
        }
        try (final Statement s = _conn.createStatement()) {
            boolean isProbeAccepted = false;
            try {
                s.execute("CALL systools.lprintf('ERROR: Disregard of read only mode detected')");
                isProbeAccepted = true;
            } catch (final SQLException _e) {
                // expected condition. If we're read-only, this should fail
            }
            // Thrown outside the try above so that the catch cannot swallow it
            if (isProbeAccepted) {
                throw new SQLException(BASIC_QUERY_ONLY_MESSAGE, SQLSTATE_NOT_AUTHORIZED, BASIC_QUERY_ONLY_VENDOR_CODE);
            }
        }
        _conn.setReadOnly(true);
        return _conn;
    }

    public String getHost() {
        return null == m_host ? "localhost" : m_host;
    }

    /**
     * Supply Toolbox credentials separately so JDBC URL delimiters in a password are preserved.
     *
     * @return JDBC credentials, or empty properties if single mode does not provide an explicit pair
     * @throws IOException
     *             if the server is in daemon mode and the user profile or password is invalid
     */
    private Properties getConnectionUserAndPasswordProperties() throws IOException {
        if (!MapepireServer.isSingleMode()) {
            if (StringUtils.isEmpty(m_userProfile) || m_userProfile.contains("*")) {
                throw new IOException(INVALID_USERNAME_MESSAGE);
            }
            if (StringUtils.isEmpty(m_password)) {
                throw new IOException(INVALID_PASSWORD_MESSAGE);
            }
        }
        final Properties properties = new Properties();
        if (null != m_userProfile && null != m_password) {
            properties.setProperty("user", m_userProfile);
            properties.setProperty("password", new String(m_password));
        }
        return properties;
    }

    /**
     * @return the native or Toolbox JDBC URL without embedded credentials
     */
    private String getConnectionString() {
        if (isRunningOnIBMi() && MapepireServer.isSingleMode() && (ConnectionMethod.CLI == m_lastUsedConnectionMethod)) {
            return Boolean.getBoolean(PROP_RESTRICTED_LOCAL_CONNECTION) ? "jdbc:default:connection" : "jdbc:db2:*LOCAL";
        }
        return "jdbc:as400:" + getHost();
    }

    private boolean isUsingKerberos() {
        if (null == m_userProfile) {
            return false;
        }
        return m_userProfile.contains("@");
    }

    public Tracer getTracer() {
        return m_tracer;
    }

    public String getConnectionId() {
        return getTracer().getConnectionId();
    }

    public ClientSpecialRegisters getCSRs() {
        return m_clientRegs;
    }

    /**
     * Verify that the given SQL is a basic query, if this connection is restricted to basic queries. A
     * basic query is a query statement that only reads schemas, tables, columns, variables, and
     * allow-listed functions. Does nothing if the connection is not restricted.
     *
     * @param _sql
     *            the SQL statement the client wants to run
     * @throws SQLException
     *             if the connection is restricted and the statement is not a basic query, or the
     *             statement cannot be parsed
     */
    public void verifyBasicQueryOnly(final String _sql) throws SQLException {
        if (!m_isBasicQueryOnly) {
            return;
        }
        m_basicQueryVerifier.verify(getJdbcConnection(), _sql);
    }

    public boolean isBasicQueryOnly() {
        return m_isBasicQueryOnly;
    }
}