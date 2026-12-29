package com.ibm.ibmi_util;

import java.io.IOException;
import java.io.PrintStream;

import com.github.theprez.jcmdutils.StringUtils;

public class SystemNativeUtils {

    public enum JobLogEnabling {
        FOUR_ZERO_SECLVL(1), FOUR_ZERO_SECLVL_JOBEND(2);

        private final int m_val;

        JobLogEnabling(final int _val) {
            m_val = _val;
        }

        int getNativeValue() {
            return m_val;
        }
    }

    private static final boolean IS_NATIVE_LOADED;

    private static final String DEFAULT_NATIVE_PATH = "/qsys.lib/qaie.lib/qaijvantv.srvpgm";

    private static PrintStream s_verboseStream = null;

    static {
        if (System.getProperty("os.name", "").contains("400")) {
            boolean isNativeLoaded = false;
            try {
                System.load(System.getProperty("mapepire.natives", DEFAULT_NATIVE_PATH));
                System.err.println("INFO: Job logging facilities loaded");
                isNativeLoaded = true;
            } catch (final Throwable _t) {
                // _t.printStackTrace();
                isNativeLoaded = false;
            }
            IS_NATIVE_LOADED = isNativeLoaded;
        } else {
            IS_NATIVE_LOADED = false;
        }
    }

    /**
     * Write a message to the job log of the current job. If the native library is not loaded, the message is written to standard error instead.
     *
     * @param _msg
     *            the message to write
     */
    public static void writeToJobLog(final String _msg) {
        if (IS_NATIVE_LOADED) {
            try {
                writeToJobLog0(_msg.replace("\r", "").trim() + "\n");
                if (null != s_verboseStream) {
                    s_verboseStream.println(_msg);
                }
            } catch (final IOException _e) {
                // the best we can do...
                _e.printStackTrace();
            }
        } else {
            System.err.println("Unpublished job log message: " + _msg);
        }
    }

    public static void printfToJobLog(final String _fmt, final Object... _repldata) {
        writeToJobLog(String.format(_fmt, _repldata));
    }

    public static long getPid() {
        return IS_NATIVE_LOADED ? getPid0() : -1L;
    }

    public static boolean isNativeLoaded() {
        return IS_NATIVE_LOADED;
    }

    private static native int writeToJobLog0(final String _msg) throws IOException;

    private static native long getPid0();

    private static native int enableJobLogging0(final int _type);

    private static native int swapUser0();

    private static native String getCurrentUserProfile0();

    private static native String getCurrentUserHome0();

    private static native String initializeJob0();

    private static native String getSubsystem0();

    /**
     * Get the name of the subsystem the current job is running in.
     *
     * @return the subsystem name, or null if the native library is not loaded
     * @throws RuntimeException
     *             if the native layer cannot retrieve the subsystem name
     */
    public static String getSubsystem() {
        if (!IS_NATIVE_LOADED) {
            return null;
        }
        String ret = getSubsystem0();
        if (StringUtils.isNonEmpty(ret)) {
            ret = ret.trim();
        }
        return ret;
    }

    /**
     * Run the native security and license checks, then get the name of the current job.
     *
     * @return the current job name, or null if the native library is not loaded
     * @throws RuntimeException
     *             if a security or license check fails, or the job name cannot be retrieved
     */
    public static String initializeJob() {
        if (!IS_NATIVE_LOADED) {
            return null;
        }
        return initializeJob0();
    }

    /**
     * Get the user profile the current job is running under.
     *
     * @return the user profile name, or null if the native library is not loaded or the profile cannot be determined
     */
    public static String getCurrentUserProfileOrNull() {
        if (!IS_NATIVE_LOADED) {
            return null;
        }
        String ret = getCurrentUserProfile0();
        if (StringUtils.isNonEmpty(ret)) {
            ret = ret.trim();
        }
        return ret;
    }

    /**
     * Get the home directory of the user profile the current job is running under.
     *
     * @return the home directory, or null if the native library is not loaded or the directory cannot be determined
     */
    public static String getCurrentUserHomeOrNull() {
        if (!IS_NATIVE_LOADED) {
            return null;
        }
        String ret = getCurrentUserHome0();
        if (StringUtils.isNonEmpty(ret)) {
            ret = ret.trim();
        }
        return ret;
    }

    /**
     * Enable job logging for the current job. Does nothing if the native library is not loaded.
     *
     * @param _jle
     *            the job logging level to enable
     * @throws IOException
     *             if the native layer fails to enable job logging
     */
    public static void enableJobLogging(final JobLogEnabling _jle) throws IOException {
        if (!IS_NATIVE_LOADED) {
            return;
        }
        final int rc = enableJobLogging0(_jle.getNativeValue());
        if (0 != rc) {
            throw new IOException("Unable to enable job logging. rc=" + rc);
        }
    }

    /**
     * Swap the current job to the user profile chosen by the native layer, and update the user.name and user.home system properties to match. If the native
     * library is not loaded, no swap occurs.
     *
     * @return the user name after the swap, as given by the user.name system property
     * @throws IOException
     *             if the swap fails with a non-zero return code
     * @throws RuntimeException
     *             if the native layer fails to get the target profile handle or to swap to it
     */
    public static String swapUser() throws IOException {
        if (!IS_NATIVE_LOADED) {
            return System.getProperty("user.name");
        }

        final int rc = swapUser0();
        if (0 != rc) {
            throw new IOException("Unable to swap job user. rc=" + rc);
        }
        final String userProfile = getCurrentUserProfileOrNull();
        if (StringUtils.isNonEmpty(userProfile)) {
            System.setProperty("user.name", userProfile);
        }
        final String userHome = getCurrentUserHomeOrNull();
        if (StringUtils.isNonEmpty(userHome)) {
            System.setProperty("user.home", userHome);
        }
        return System.getProperty("user.name");
    }

    /**
     * Set a stream that receives a copy of each message written to the job log.
     *
     * @param _stream
     *            the stream to echo messages to, or null to stop echoing
     */
    public static void setVerbose(final PrintStream _stream) {
        s_verboseStream = _stream;
    }
}
