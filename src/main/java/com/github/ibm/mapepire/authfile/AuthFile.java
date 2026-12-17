package com.github.ibm.mapepire.authfile;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.github.ibm.mapepire.MapepireServer;
import com.github.ibm.mapepire.SystemConnection;
import com.github.ibm.mapepire.Tracer;
import com.github.ibm.mapepire.authfile.AuthRule.AuthCheckResult;
import com.github.ibm.mapepire.authfile.AuthRule.RuleType;
import com.github.theprez.jcmdutils.ProcessLauncher;
import com.github.theprez.jcmdutils.ProcessLauncher.ProcessResult;
import com.github.theprez.jcmdutils.StringUtils;

/**
 * Loads and evaluates the IP/user connection rules, read from the rules file and, on IBM i, the
 * QAIE.IPRULES governance table. The rules are loaded on first use and, once
 * {@link #startPeriodicReload()} has been called, re-read every {@value #RELOAD_INTERVAL_MINUTES} minutes so that
 * changes take effect without a server restart.
 */
public class AuthFile {

    private static final String DEFAULT_SEC_FILE = "/QOpenSys/etc/mapepire/iprules.conf";
    private static final String DEFAULT_SEC_FILE_SINGLEMODE = "/QOpenSys/etc/mapepire/iprules-single.conf";
    private static final long GOVERNANCE_QUERY_TIMEOUT_SECONDS = 60;
    private static final long RELOAD_INTERVAL_MINUTES = 5;
    private static AuthFile s_defaultInstance = null;
    private static final Pattern s_authRulePattern = Pattern.compile("^\\s*(deny|allow|allowbasiconly)\\s+([*\\w]+)\\s*@\\s*([0-9*:.]+)\\s*$", Pattern.CASE_INSENSITIVE);

    // IBM-supplied user profiles, which may never connect regardless of the configured rules. From "IBM-supplied
    // user profiles" in the IBM i 7.6 Security reference: https://www.ibm.com/docs/en/i/7.6.0?topic=sup-supplied-user-profiles
    //@formatter:off
    private static final Set<String> s_ibmSuppliedProfiles = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "QADSM", "QAFDFTUSR", "QAFOWN", "QAFUSR", "QAIUSER", "QANZAGENT", "QAUTPROF", "QBRMS", "QCLUMGT", "QCLUSTER",
            "QDBSHR", "QDBSHRDO", "QDFTOWN", "QDIRSRV", "QDLFM", "QDOC", "QDSNX", "QEJB", "QEJBSVR", "QFNC",
            "QGATE", "QIPP", "QLPAUTO", "QLPINSTALL", "QLWISVR", "QMQM", "QMSF", "QNETSPLF", "QNFSANON", "QNTP",
            "QONDADM", "QPEX", "QPGMR", "QPGMR_NC", "QRCL", "QRDARS400", "QRDARS4001", "QRDARS4002", "QRDARS4003", "QRDARS4004",
            "QRDARS4005", "QRDARSADM", "QRJE", "QRMTCAL", "QRSC", "QSECOFR", "QSECOFR_NC", "QSNADS", "QSPL", "QSPLJOB",
            "QSRV", "QSRVAGT", "QSRVBAS", "QSSHD", "QSVCCS", "QSVCM", "QSVSM", "QSVSMSS", "QSYS", "QSYSOPR",
            "QSYSOPR_NC", "QTCM", "QTCP", "QTFTP", "QTMHHTP1", "QTMHHTTP", "QTMPLPD", "QTMTWSG", "QTSTRQS", "QUSER",
            "QUSER_NC", "QWEBADMIN", "QWSERVICE", "QYCMCIMOM", "QYPSJSVR", "QYPUOWN"
        )));
    //@formatter:on
    
    public static synchronized AuthFile getDefault() {
        if (null != s_defaultInstance) {
            return s_defaultInstance;
        }
        return s_defaultInstance = new AuthFile(MapepireServer.isSingleMode() ? DEFAULT_SEC_FILE_SINGLEMODE : DEFAULT_SEC_FILE);
    }

    public static synchronized void disableDefaultAuthFile() {
        s_defaultInstance = new AuthFile("/dev/null");
    }

    private final File m_file;

    // Replaced wholesale by each (re)load and never modified afterwards, so readers can use a snapshot without locking
    private volatile List<AuthRule> m_rules;

    private ScheduledExecutorService m_reloadScheduler;

    public AuthFile(final File _file) {
        m_file = _file;
    }

    public AuthFile(final String _file) {
        this(new File(_file));
    }

    /**
     * Get the current rules, loading them on first use. Subsequent calls return the rules most recently loaded,
     * including any reload performed by {@link #startPeriodicReload()}.
     *
     * @return the rules, in evaluation order
     * @throws IOException
     *             if the rules have not been loaded yet and cannot be loaded
     */
    public List<AuthRule> getRules() throws IOException {
        final List<AuthRule> rules = m_rules;
        if (null != rules) {
            return rules;
        }
        synchronized (this) {
            if (null == m_rules) {
                m_rules = loadRules(true);
            }
            return m_rules;
        }
    }

    /**
     * Begin re-reading the rules every {@value #RELOAD_INTERVAL_MINUTES} minutes, from the rules file and the
     * governance table. A reload that fails is logged and the previously loaded rules stay in effect. Calling this
     * more than once has no further effect.
     */
    public synchronized void startPeriodicReload() {
        if (null != m_reloadScheduler) {
            return;
        }
        // Daemon thread, so that it never prevents the JVM from exiting
        m_reloadScheduler = Executors.newSingleThreadScheduledExecutor(_r -> {
            final Thread thread = new Thread(_r, "MapepireIpRulesReload");
            thread.setDaemon(true);
            return thread;
        });
        // Fixed delay rather than fixed rate, so a slow governance table query can never overlap the next reload
        m_reloadScheduler.scheduleWithFixedDelay(this::reloadRules, RELOAD_INTERVAL_MINUTES, RELOAD_INTERVAL_MINUTES, TimeUnit.MINUTES);
    }

    /**
     * Re-read the rules and, if that succeeds, make them the rules in effect. Never throws: an exception escaping a
     * scheduled task would silently cancel all later reloads. On failure the previous rules are kept, so a transient
     * problem such as a timed-out governance table query does not change who may connect.
     */
    private void reloadRules() {
        try {
            final List<AuthRule> newRules = loadRules(false);
            final List<AuthRule> oldRules = m_rules;
            m_rules = newRules;
            if (null == oldRules || !describeRules(oldRules).equals(describeRules(newRules))) {
                Tracer.globalInfo("IP rules changed. Now using " + newRules.size() + " rules.");
            }
        } catch (final Exception _e) {
            Tracer.globalErr("Unable to reload IP rules. Continuing to use the previously loaded rules.");
            Tracer.globalErr(_e);
        }
    }

    /**
     * Render the rules as text, so that two rule lists can be compared by what they allow and deny. Where a rule came
     * from (file line or table entry) is deliberately left out.
     *
     * @param _rules
     *            the rules to render
     * @return one line per rule, in order
     */
    private static String describeRules(final List<AuthRule> _rules) {
        final StringBuilder sb = new StringBuilder();
        for (final AuthRule rule : _rules) {
            sb.append(rule.getRuleType()).append(' ').append(rule.m_user).append('@').append(rule.m_ip).append('\n');
        }
        return sb.toString();
    }

    /**
     * Read the rules from the rules file and, on IBM i, the governance table. This is deliberately not synchronized: the
     * governance table query can take up to {@value #GOVERNANCE_QUERY_TIMEOUT_SECONDS} seconds and must not block
     * connections that are being checked against the rules already in effect.
     *
     * @param _isInitialLoad
     *            {@code true} for the first load at startup, {@code false} for a periodic reload. A writable rules file is
     *            warned about and has its permissions tightened only on the initial load, so that the same warning is not
     *            repeated every {@value #RELOAD_INTERVAL_MINUTES} minutes
     * @return the rules, in evaluation order: file rules first, then table rules
     * @throws IOException
     *             if the file is unreadable, or the file or governance table contains an invalid entry or cannot be processed
     */
    private List<AuthRule> loadRules(final boolean _isInitialLoad) throws IOException {
        final List<AuthRule> ret = new LinkedList<AuthRule>();
        if (m_file.isFile()) {
            if (!m_file.canRead()) {
                Tracer.globalErr("IP security rules file not readable. Disabling IP security. File location: " + m_file.getAbsolutePath());
                throw new FileNotFoundException(m_file.getAbsolutePath());
            }
            if (_isInitialLoad && m_file.canWrite()) {
                Tracer.globalWarn("WARNING: IP security rules file is writable: " + m_file.getAbsolutePath());
                final ProcessResult chmodResult =ProcessLauncher.exec("/QOpenSys/usr/bin/chmod o-w " + m_file.getAbsolutePath());
                Tracer.globalInfo("Exit code from chmod command: " + chmodResult.getExitStatus());
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(m_file), "UTF-8"))) {
                String line = null;
                int lineNumber = 0;
                while (null != (line = br.readLine())) {
                    lineNumber++;
                    final AuthRule rule = parseAuthRuleFromLine(false, lineNumber, line);
                    if (null != rule) {
                        ret.add(rule);
                    }
                }
            }
        } else {
            Tracer.globalInfo("IP security rules file not found: " + m_file.getAbsolutePath());
        }
        if (SystemConnection.isRunningOnIBMi() && new File("/qsys.lib/qusraie.lib/iprules.file").exists()) {
            // This check is intentionally brutal. If this fails, Mapepire startup will fail, for security reasons
            Tracer.globalInfo("Attempting to load IP rules from governance table.");
            final Process p =Runtime.getRuntime().exec(new String[] { "/usr/bin/qsh", "-c", "/usr/bin/db2 -s \"select RULE, FILTER from QUSRAIE.IPRULES order by priority desc\"" });
            
            boolean hasProcessedSomeOutput = false;
            // qsh will convert the output from the database to the current job CCSID. Easiest way to guess at this is through the "os400.job.file.encoding" property
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), System.getProperty("os400.job.file.encoding", "Cp037")))) {
                String line = null;
                int lineNumber = 0;
                boolean isSkippingHeaderLines = true;
                while (null != (line = br.readLine())) {
                    hasProcessedSomeOutput = true;
                    lineNumber++;
                    if (isSkippingHeaderLines) {
                        if (line.trim().startsWith("--")) {
                            isSkippingHeaderLines = false;
                            continue;
                        } else {
                            continue;
                        }
                    } else {
                        if (line.trim().isEmpty()) {
                            break;
                        }
                    }
                    Tracer.globalInfo("Processing rule from governance table: " + line);
                    final AuthRule rule = parseAuthRuleFromLine(true, lineNumber, line);
                    if (null != rule) {
                        ret.add(rule);
                    }
                }
                if (isSkippingHeaderLines) {
                    // we got to the end without encountering a line starting with '--'.
                    // That means we are processing output in a different CCSID than qsh is returning
                    throw new IOException("Error processing contents of governance table");
                }
            }
            // Bounded wait: stderr is never drained, so an unbounded wait could hang startup indefinitely
            final boolean isExited;
            try {
                isExited = p.waitFor(GOVERNANCE_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (final InterruptedException _e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
                throw new IOException("Interrupted while processing governance table", _e);
            }
            if (!isExited) {
                p.destroyForcibly();
                throw new IOException("Timed out processing governance table");
            }
            // crazy check for whether we have processed output is because the command returns nonzero if there are zero rows!!
            if (0 != p.exitValue() && !hasProcessedSomeOutput) {
                throw new IOException("Error processing governance table");
            }
        }
        return ret;
    }

    private AuthRule parseAuthRuleFromLine(final boolean _isFromTable, final int _lineNumber, final String _line) throws IOException {
        final String line = _line.trim();

        if (line.startsWith("//") || line.startsWith("#") || line.startsWith("--") || line.isEmpty()) {
            // comment or empty line, ignore it
            return null;
        }
        final Matcher m = s_authRulePattern.matcher(line);
        if (!m.matches()) {
            throw new IOException("Invalid entry in authorization configuration at line " + _lineNumber);
        }
        final RuleType ruleType = RuleType.valueOf(m.group(1).toUpperCase());
        final String user = m.group(2);
        final String ip = m.group(3);
        return new AuthRule(_isFromTable, _lineNumber, ruleType, user, ip);
    }

    /**
     * Find the rule that governs a connection, refusing the connection if that rule is a deny. IBM-supplied user
     * profiles are always refused, before any configured rule is consulted. Otherwise, rules are evaluated in order
     * and the last matching rule wins; if no rule matches, the connection is allowed.
     *
     * @param _user
     *            the user profile requesting the connection
     * @param _ip
     *            the client IP address the connection originated from
     * @return the last matching rule, or a synthesized allow rule if none matched
     * @throws IOException
     *             if the user is empty or an IBM-supplied profile, the connection is refused by a security rule, or the
     *             rules cannot be loaded
     */
    public AuthRule getAccessRuleAndThrowIfDeny(final String _user, final String _ip) throws IOException {
        if (StringUtils.isEmpty(_user)) {
            throw new IOException("Connection refused (empty userid)");
        }
        if (s_ibmSuppliedProfiles.contains(_user.trim().toUpperCase(Locale.ROOT))) {
            throw new IOException("Connection refused by built-in security rule");
        }
        AuthRule lastMatchingRule = null;
        for (final AuthRule rule : getRules()) {
            final AuthCheckResult checkResult = rule.check(_user, _ip);
            if (checkResult.isMatch()) {
                lastMatchingRule = rule;
            }
        }
        if (null == lastMatchingRule) {
            Tracer.globalInfo(String.format("Connection for %s@%s has no matching governance rule", _user, _ip));
            return new AuthRule(false, -1, RuleType.ALLOW, _user, _ip);
        }

        if (null != lastMatchingRule && RuleType.DENY == lastMatchingRule.getRuleType()) {
            throw new IOException("Connection refused by security rule from " + lastMatchingRule.getLocationString());
        }

        Tracer.globalInfo(String.format("Connection for %s@%s allowed by security rule (%s)", _user, _ip, lastMatchingRule.getLocationString()));

        return lastMatchingRule;
    }
}
