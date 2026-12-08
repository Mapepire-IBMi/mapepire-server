package com.github.ibm.mapepire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Decides whether a SQL statement is a basic query: a query statement that only reads schemas, tables,
 * columns, variables, allow-listed built-in functions, allow-listed schema-qualified functions, and
 * allow-listed views, or a statement that calls an allow-listed procedure. Statements are analyzed with
 * {@code QSYS2.PARSE_STATEMENT}, and the verdict for each statement text is cached.
 *
 * <p>
 * The schema-qualified allow lists were built from the IBM i Services list at
 * https://www.ibm.com/support/pages/node/1119123. A service is allow-listed only if it does not change system
 * data or system state. The following services on that list were deliberately left out of every allow list:
 * </p>
 * <ul>
 * <li>They create, change, or delete objects or data: QSYS2.ADD_USER_INDEX_ENTRY, QSYS2.ADD_USER_INDEX_ENTRY_BINARY,
 * QSYS2.CHANGE_USER_SPACE, QSYS2.CHANGE_USER_SPACE_BINARY, QSYS2.CHANGE_USER_SPACE_ATTRIBUTES, QSYS2.CLEAR_DATA_QUEUE,
 * QSYS2.CREATE_USER_INDEX, QSYS2.CREATE_USER_SPACE, QSYS2.IFS_WRITE, QSYS2.IFS_WRITE_BINARY, QSYS2.IFS_WRITE_UTF8,
 * QSYS2.MANAGE_AUDIT_JOURNAL_DATA_MART, QSYS2.ASSOCIATE_JOURNAL_RECEIVER, SYSPROC.SET_COLUMN_ATTRIBUTE,
 * SYSTOOLS.GENERATE_PDF, SYSTOOLS.GENERATE_SPREADSHEET, SYSTOOLS.IFS_RENAME, SYSTOOLS.IFS_UNLINK,
 * SYSTOOLS.DELETE_OLD_JOURNAL_RECEIVERS, SYSTOOLS.DELETE_OLD_SPOOLED_FILES.</li>
 * <li>They remove entries while reading them: QSYS2.RECEIVE_DATA_QUEUE, QSYS2.REMOVE_USER_INDEX_ENTRY,
 * QSYS2.REMOVE_USER_INDEX_ENTRY_BINARY.</li>
 * <li>They send data or messages: QSYS2.SEND_DATA_QUEUE, QSYS2.SEND_DATA_QUEUE_BINARY, QSYS2.SEND_DATA_QUEUE_UTF8,
 * QSYS2.SEND_MESSAGE, SYSTOOLS.SEND_EMAIL, SYSTOOLS.LPRINTF (writes to the job log), SYSTOOLS.REPLY_INQUIRY_MESSAGES,
 * SYSTOOLS.LICENSE_EXPIRATION_CHECK (sends a message to QSYSOPR).</li>
 * <li>They run arbitrary commands: QSYS2.QCMDEXC (both the procedure and the scalar function).</li>
 * <li>They change system, network, storage, or hardware configuration: QSYS2.ADD_TIME_SERVER, QSYS2.REMOVE_TIME_SERVER,
 * QSYS2.CHANGE_OBJECTCONNECT, QSYS2.SET_SERVER_SBS_ROUTING, QSYS2.ADD_ISCSI_TARGET, QSYS2.CHANGE_ISCSI_TARGET,
 * QSYS2.REMOVE_ISCSI_TARGET, QSYS2.ADD_SERVICE_TOOLS_SERVER_CONFIGURATION_ENTRY,
 * QSYS2.CHANGE_SERVICE_TOOLS_SERVER_CONFIGURATION_ENTRY, QSYS2.REMOVE_SERVICE_TOOLS_SERVER_CONFIGURATION_ENTRY,
 * QSYS2.CHANGE_SERVICE_TOOLS_SERVER, QSYS2.CHANGE_IOP, QSYS2.ADD_DEVICE_LOCKING_POLICY, QSYS2.CHANGE_DEVICE_LOCKING_POLICY,
 * QSYS2.REMOVE_DEVICE_LOCKING_POLICY, QSYS2.CREATE_LOCKING_POLICY, QSYS2.DELETE_LOCKING_POLICY, QSYS2.UNLOCK_DEVICE,
 * QSYS2.CHANGE_DISK_PATH_TIMEOUTS, QSYS2.CHANGE_DISK_PATHS, QSYS2.FACTORY_RESET_DEVICE, QSYS2.SET_JVM,
 * QSYS2.SET_PASE_SHELL_INFO, QSYS2.PROCESS_SYSTEM_LIMITS_ALERTS.</li>
 * <li>They change work management state: QSYS2.ADD_TRACKED_JOB_QUEUE, QSYS2.CLEAR_TRACKED_JOB_QUEUE,
 * QSYS2.REMOVE_TRACKED_JOB_QUEUE, SYSTOOLS.END_JOBS, SYSTOOLS.PUTENV (changes the job's environment).</li>
 * <li>They change security data: QSYS2.CHANGE_TOTP_KEY, SYSTOOLS.CHANGE_USER_PROFILE, SYSTOOLS.ADD_VALIDATION_LIST_ENTRY,
 * SYSTOOLS.CHANGE_VALIDATION_LIST_ENTRY, SYSTOOLS.REMOVE_VALIDATION_LIST_ENTRY.</li>
 * <li>They validate credentials, and a failed check may count toward the profile's invalid sign-on attempts:
 * QSYS2.CHECK_PASSWORD, QSYS2.CHECK_TOTP.</li>
 * </ul>
 * <p>
 * The HTTP functions and the MQ functions that write or remove messages are excluded from the built-in
 * function list for similar reasons; see the comments in that list.
 * </p>
 * <p>
 * QSYS2.SERVICES_INFO, QSYS2.SYSTEM_OBJECT_TYPES, QSYS2.SYSLIMTBL, and SYSTOOLS.SPECIAL_AUTHORITY_DATA_MART are
 * tables, which a basic query may already read, so they are not in any allow list.
 * </p>
 * <p>
 * Some allow-listed services contact other systems while only reading: QSYS2.DNS_LOOKUP, QSYS2.DNS_LOOKUP_IP,
 * SYSTOOLS.PING, and the SYSTOOLS PTF and CVE currency services, which fetch data from IBM.
 * </p>
 * <p>
 * An instance is not thread-safe; each {@link SystemConnection} owns its own.
 * </p>
 */
public class BasicQueryVerifier {
    private static final String PROP_DISABLE_BUILTINS_IN_BASIC_QUERY = "mapepire.bqo.disablebuiltins";

    // Built-in functions from "Chapter 4. Built-in functions" of the Db2 for i SQL Reference, IBM i 7.3
    //@formatter:off
    private static final Set<String> s_builtinFunctionsAllowedInBasicQuery = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            // Aggregate functions
            "ARRAY_AGG", "AVG", "CORR", "CORRELATION", "COUNT", "COUNT_BIG", "COVARIANCE", "COVAR", "COVAR_SAMP", "COVARIANCE_SAMP",
            "GROUPING", "JSON_ARRAYAGG", "JSON_OBJECTAGG", "LISTAGG", "MAX", "MEDIAN", "MIN", "PERCENTILE_CONT", "PERCENTILE_DISC",
            "REGR_AVGX", "REGR_AVGY", "REGR_COUNT", "REGR_ICPT", "REGR_INTERCEPT", "REGR_R2", "REGR_SLOPE", "REGR_SXX", "REGR_SXY", "REGR_SYY",
            "STDDEV_POP", "STDDEV", "STDDEV_SAMP", "SUM", "VAR_POP", "VARIANCE", "VAR", "VAR_SAMP", "VARIANCE_SAMP", "XMLAGG", "XMLGROUP",
            // Scalar functions
            "ABS", "ABSVAL", "ACOS", "ADD_MONTHS", "ANTILOG", "ARRAY_MAX_CARDINALITY", "ARRAY_TRIM", "ASCII", "ASIN", "ATAN", "ATANH", "ATAN2",
            "BASE64_DECODE", "BASE64_ENCODE", "BIGINT", "BINARY", "BITAND", "BITANDNOT", "BITOR", "BITXOR", "BITNOT", "BIT_LENGTH", "BLOB",
            "BSON_TO_JSON", "CARDINALITY", "CEILING", "CEIL", "CHAR", "CHARACTER_LENGTH", "CHAR_LENGTH", "CHR", "CLOB", "COALESCE",
            "COMPARE_DECFLOAT", "CONCAT", "CONTAINS", "COS", "COSH", "COT", "CURDATE", "CURTIME", "DATABASE", "DATAPARTITIONNAME",
            "DATAPARTITIONNUM", "DATE", "DAY", "DAYNAME", "DAYOFMONTH", "DAYOFWEEK", "DAYOFWEEK_ISO", "DAYOFYEAR", "DAYS", "DBCLOB",
            "DBPARTITIONNAME", "DBPARTITIONNUM", "DECFLOAT", "DECFLOAT_FORMAT", "DECFLOAT_SORTKEY", "DECIMAL", "DEC", "DECRYPT_BIT",
            "DECRYPT_BINARY", "DECRYPT_CHAR", "DECRYPT_DB", "DEGREES", "DIFFERENCE", "DIGITS", "DLCOMMENT", "DLLINKTYPE", "DLURLCOMPLETE",
            "DLURLPATH", "DLURLPATHONLY", "DLURLSCHEME", "DLURLSERVER", "DLVALUE", "DOUBLE_PRECISION", "DOUBLE", "ENCRYPT_AES", "ENCRYPT_RC2",
            "ENCRYPT", "ENCRYPT_TDES", "EXP", "EXTRACT", "FLOAT", "FLOOR", "GENERATE_UNIQUE", "GET_BLOB_FROM_FILE", "GET_CLOB_FROM_FILE",
            "GET_DBCLOB_FROM_FILE", "GET_XML_FILE", "GETHINT", "GRAPHIC", "GREATEST", "HASH", "HASHED_VALUE", "HEX", "HEXTORAW", "HOUR",
            // Excluded: HTTP functions can send data off the system or change remote state, which read-only access does not prevent
            // "HTTP_DELETE", "HTTP_GET", "HTTP_PATCH", "HTTP_POST", "HTTP_PUT",
            "IDENTITY_VAL_LOCAL", "IFNULL", "INSERT", "INTEGER", "INT",
            "INTERPRET", "INSTR", "JSON_ARRAY", "JSON_OBJECT", "JSON_QUERY", "JSON_TO_BSON", "JSON_VALUE", "JULIAN_DAY", "LAND", "LAST_DAY",
            "LCASE", "LEAST", "LEFT", "LENGTH", "LN", "LNOT", "LOCATE", "LOCATE_IN_STRING", "LOG10", "LOR", "LOWER", "LPAD", "LTRIM",
            "MAX_CARDINALITY", "MICROSECOND", "MIDNIGHT_SECONDS", "MINUTE", "MOD", "MONTH", "MONTHNAME", "MONTHS_BETWEEN", "MQREAD",
            "MQREADCLOB",
            // Excluded: MQSEND writes a message and MQRECEIVE* removes messages from the queue, which read-only access does not prevent
            // "MQRECEIVE", "MQRECEIVECLOB", "MQSEND",
            "MULTIPLY_ALT", "NEXT_DAY", "NORMALIZE_DECFLOAT", "NOW", "NULLIF", "NVL",
            "OCTET_LENGTH", "OVERLAY", "PI", "POSITION", "POSSTR", "POWER", "POW", "QUANTIZE", "QUARTER", "RADIANS", "RAISE_ERROR", "RANDOM",
            "RAND", "REAL", "REGEXP_COUNT", "REGEXP_INSTR", "REGEXP_REPLACE", "REGEXP_SUBSTR", "REPEAT", "REPLACE", "RID", "RIGHT", "ROUND",
            "ROUND_TIMESTAMP", "ROWID", "RPAD", "RRN", "RTRIM", "SCORE", "SECOND", "SIGN", "SIN", "SINH", "SMALLINT", "SOUNDEX", "SPACE", "SQRT",
            "STRIP", "STRLEFT", "STRPOS", "STRRIGHT", "SUBSTR", "SUBSTRING", "TABLE_NAME", "TABLE_SCHEMA", "TAN", "TANH", "TIME", "TIMESTAMP",
            "TIMESTAMP_FORMAT", "TIMESTAMP_ISO", "TIMESTAMPDIFF", "TO_CHAR", "TO_CLOB", "TO_DATE", "TO_NUMBER", "TO_TIMESTAMP", "TOTALORDER",
            "TRANSLATE", "TRIM", "TRIM_ARRAY", "TRUNCATE", "TRUNC", "TRUNC_TIMESTAMP", "UCASE", "UPPER", "URL_DECODE", "URL_ENCODE", "VALUE",
            "VARBINARY", "VARBINARY_FORMAT", "VARCHAR", "VARCHAR_BIT_FORMAT", "VARCHAR_FORMAT", "VARCHAR_FORMAT_BINARY", "VARGRAPHIC",
            "VERIFY_GROUP_FOR_USER", "WEEK", "WEEK_ISO", "WRAP", "XMLATTRIBUTES", "XMLCOMMENT", "XMLCONCAT", "XMLDOCUMENT", "XMLELEMENT",
            "XMLFOREST", "XMLNAMESPACES", "XMLPARSE", "XMLPI", "XMLROW", "XMLSERIALIZE", "XMLTEXT", "XMLVALIDATE", "XOR", "XSLTRANSFORM",
            "YEAR", "ZONED",
            // Table functions
            "BASE_TABLE", "JSON_TABLE", "MQREADALL", "MQREADALLCLOB", "XMLTABLE"
            // Excluded for the same reasons as the corresponding scalar functions above
            // "HTTP_DELETE_VERBOSE", "HTTP_GET_VERBOSE", "HTTP_PATCH_VERBOSE", "HTTP_POST_VERBOSE", "HTTP_PUT_VERBOSE",
            // "MQRECEIVEALL", "MQRECEIVEALLCLOB",
        )));
    //@formatter:on

    // Schema-qualified functions allowed in a basic query, keyed by schema name. These are IBM i services that only
    // return information; see the class Javadoc for the services that were deliberately left out.
    //@formatter:off
    private static final Map<String, Set<String>> s_qualifiedFunctionsAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "ACTIVATION_GROUP_INFO" },
            { "QSYS2", "ACTIVE_DB_CONNECTIONS" },
            { "QSYS2", "ACTIVE_JOB_INFO" },
            { "QSYS2", "CERTIFICATE_INFO" },
            { "QSYS2", "COMPARE_IFS" },
            { "QSYS2", "CREATE_DATA_JOURNAL_READER" },
            { "QSYS2", "DATA_AREA_INFO" },
            { "QSYS2", "DATA_QUEUE_ENTRIES" },
            { "QSYS2", "DB_TRANSACTION_JOURNAL_INFO" },
            { "QSYS2", "DB_TRANSACTION_OBJECT_INFO" },
            { "QSYS2", "DB_TRANSACTION_RECORD_INFO" },
            { "QSYS2", "DISPLAY_JOURNAL" },
            { "QSYS2", "DNS_LOOKUP" },
            { "QSYS2", "DNS_LOOKUP_IP" },
            { "QSYS2", "EKM_INFO" },
            { "QSYS2", "GET_JOB_INFO" },
            { "QSYS2", "HARDWARE_RESOURCE_INFO" },
            { "QSYS2", "HISTORY_LOG_INFO" },
            { "QSYS2", "IFS_JOB_INFO" },
            { "QSYS2", "IFS_OBJECT_LOCK_INFO" },
            { "QSYS2", "IFS_OBJECT_PRIVILEGES" },
            { "QSYS2", "IFS_OBJECT_REFERENCES_INFO" },
            { "QSYS2", "IFS_OBJECT_STATISTICS" },
            { "QSYS2", "IFS_READ" },
            { "QSYS2", "IFS_READ_BINARY" },
            { "QSYS2", "IFS_READ_UTF8" },
            { "QSYS2", "JOBLOG_INFO" },
            { "QSYS2", "JOB_INFO" },
            { "QSYS2", "JOB_LOCK_INFO" },
            { "QSYS2", "JVM_INFO" },
            { "QSYS2", "KERBEROS_KEYTAB_ENTRIES" },
            { "QSYS2", "LIBRARY_INFO" },
            { "QSYS2", "MEMORY_POOL" },
            { "QSYS2", "MESSAGE_QUEUE_INFO" },
            { "QSYS2", "OBJECT_PRIVILEGES" },
            { "QSYS2", "OBJECT_STATISTICS" },
            { "QSYS2", "OPEN_FILES" },
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES" },
            { "QSYS2", "PARSE_STATEMENT" },
            { "QSYS2", "PRESTART_JOB_STATISTICS" },
            { "QSYS2", "PROGRAM_RESOLVED_ACTIVATIONS" },
            { "QSYS2", "PROGRAM_RESOLVED_IMPORTS" },
            { "QSYS2", "SAVE_FILE_OBJECTS" },
            { "QSYS2", "SPOOLED_FILE_INFO" },
            { "QSYS2", "SQL_CHECK_AUTHORITY" },
            { "QSYS2", "SQL_CHECK_FUNCTION_USAGE" },
            { "QSYS2", "SQL_CHECK_SPECIAL_AUTHORITY" },
            { "QSYS2", "STACK_INFO" },
            { "QSYS2", "SYSDISKSTAT" },
            { "QSYS2", "SYSTEM_ACTIVITY_INFO" },
            { "QSYS2", "SYSTEM_STATUS" },
            { "QSYS2", "TRACKED_JOB_INFO" },
            { "QSYS2", "USER_INDEX_ENTRIES" },
            { "QSYS2", "USER_SPACE" },
            { "QSYS2", "VERIFY_NAME" },
            { "QSYS2", "WATCH_DETAIL" },
            { "SYSTOOLS", "CHECK_COMMAND_SYNTAX" },
            { "SYSTOOLS", "CHECK_PRODUCT_OPTIONS" },
            { "SYSTOOLS", "CVE_CURRENCY" },
            { "SYSTOOLS", "CVE_INFO" },
            { "SYSTOOLS", "CVE_PTFS" },
            { "SYSTOOLS", "DEFECTIVE_PTF_CURRENCY_LOCAL" },
            { "SYSTOOLS", "ENDED_JOB_INFO" },
            { "SYSTOOLS", "ERRNO_INFO" },
            { "SYSTOOLS", "EVEN" },
            { "SYSTOOLS", "GETENV" },
            { "SYSTOOLS", "GROUP_PTF_CURRENCY_LOCAL" },
            { "SYSTOOLS", "IFS_ACCESS" },
            { "SYSTOOLS", "IFS_PATH" },
            { "SYSTOOLS", "JOB_NAME" },
            { "SYSTOOLS", "JOB_NAME_DETAILS" },
            { "SYSTOOLS", "JOB_NUMBER" },
            { "SYSTOOLS", "JOB_USER" },
            { "SYSTOOLS", "JOURNAL_APPLY_INFO" },
            { "SYSTOOLS", "ODD" },
            { "SYSTOOLS", "PING" },
            { "SYSTOOLS", "PTF_COVER_LETTER" },
            { "SYSTOOLS", "SPLIT" },
            { "SYSTOOLS", "SPOOLED_FILE_DATA" },
            { "SYSTOOLS", "USER_DRDA_AUTHENTICATION_ENTRIES" },
        });

    // Schema-qualified views allowed in a basic query, keyed by schema name. These are IBM i services and catalog
    // views that only return information.
    private static final Map<String, Set<String>> s_qualifiedViewsAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "ASP_INFO" },
            { "QSYS2", "ASP_JOB_INFO" },
            { "QSYS2", "ASP_VARY_INFO" },
            { "QSYS2", "AUDIT_JOURNAL_DATA_MART_INFO" },
            { "QSYS2", "AUTHORITY_COLLECTION" },
            { "QSYS2", "AUTHORITY_COLLECTION_DLO" },
            { "QSYS2", "AUTHORITY_COLLECTION_FSOBJ" },
            { "QSYS2", "AUTHORITY_COLLECTION_IFS" },
            { "QSYS2", "AUTHORITY_COLLECTION_LIBRARIES" },
            { "QSYS2", "AUTHORITY_COLLECTION_OBJECT" },
            { "QSYS2", "AUTHORIZATION_LIST_INFO" },
            { "QSYS2", "AUTHORIZATION_LIST_USER_INFO" },
            { "QSYS2", "AUTOSTART_JOB_INFO" },
            { "QSYS2", "BINDING_DIRECTORY_INFO" },
            { "QSYS2", "BOUND_MODULE_INFO" },
            { "QSYS2", "BOUND_SRVPGM_INFO" },
            { "QSYS2", "CERTIFICATE_USAGE_INFO" },
            { "QSYS2", "COLLECTION_SERVICES_INFO" },
            { "QSYS2", "COMMAND_INFO" },
            { "QSYS2", "COMMUNICATIONS_ENTRY_INFO" },
            { "QSYS2", "DATA_AREA_INFO" },
            { "QSYS2", "DATA_QUEUE_INFO" },
            { "QSYS2", "DB_TRANSACTION_INFO" },
            { "QSYS2", "DISK_PATH_TIMEOUTS_INFO" },
            { "QSYS2", "DRDA_AUTHENTICATION_ENTRY_INFO" },
            { "QSYS2", "ELECTRONIC_SERVICE_AGENT_INFO" },
            { "QSYS2", "ENVIRONMENT_VARIABLE_INFO" },
            { "QSYS2", "EXIT_POINT_INFO" },
            { "QSYS2", "EXIT_PROGRAM_INFO" },
            { "QSYS2", "FUNCTION_INFO" },
            { "QSYS2", "FUNCTION_USAGE" },
            { "QSYS2", "GEOGRAPHIC_MIRRORING_INFO" },
            { "QSYS2", "GROUP_PROFILE_ENTRIES" },
            { "QSYS2", "GROUP_PTF_INFO" },
            { "QSYS2", "HARDWARE_RESOURCE_INFO" },
            { "QSYS2", "HTTP_SERVER_INFO" },
            { "QSYS2", "ISCSI_INFO" },
            { "QSYS2", "JOB_DESCRIPTION_INFO" },
            { "QSYS2", "JOB_QUEUE_INFO" },
            { "QSYS2", "JOURNALED_OBJECTS" },
            { "QSYS2", "JOURNAL_CODE_INFO" },
            { "QSYS2", "JOURNAL_INFO" },
            { "QSYS2", "JOURNAL_INHERIT_RULES" },
            { "QSYS2", "JOURNAL_RECEIVER_INFO" },
            { "QSYS2", "JVM_INFO" },
            { "QSYS2", "LIBRARY_LIST_INFO" },
            { "QSYS2", "LICENSE_INFO" },
            { "QSYS2", "LOCKING_POLICY_INFO" },
            { "QSYS2", "MEDIA_LIBRARY_INFO" },
            { "QSYS2", "MEMORY_POOL_INFO" },
            { "QSYS2", "MESSAGE_FILE_DATA" },
            { "QSYS2", "MESSAGE_QUEUE_INFO" },
            { "QSYS2", "NETSTAT_INFO" },
            { "QSYS2", "NETSTAT_INTERFACE_INFO" },
            { "QSYS2", "NETSTAT_JOB_INFO" },
            { "QSYS2", "NETSTAT_ROUTE_INFO" },
            { "QSYS2", "NETWORK_ATTRIBUTE_INFO" },
            { "QSYS2", "NVME_INFO" },
            { "QSYS2", "OBJECTCONNECT_INFO" },
            { "QSYS2", "OBJECT_LOCK_INFO" },
            { "QSYS2", "OBJECT_OWNERSHIP" },
            { "QSYS2", "OBJECT_PRIVILEGES" },
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES" },
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES_BASIC" },
            { "QSYS2", "OUTPUT_QUEUE_INFO" },
            { "QSYS2", "PRESTART_JOB_INFO" },
            { "QSYS2", "PROGRAM_EXPORT_IMPORT_INFO" },
            { "QSYS2", "PROGRAM_INFO" },
            { "QSYS2", "PTF_INFO" },
            { "QSYS2", "RDB_ENTRY_INFO" },
            { "QSYS2", "RECORD_LOCK_INFO" },
            { "QSYS2", "REMOTE_JOURNAL_INFO" },
            { "QSYS2", "REPLY_LIST_INFO" },
            { "QSYS2", "ROUTING_ENTRY_INFO" },
            { "QSYS2", "SAVE_FILE_INFO" },
            { "QSYS2", "SAVE_FILE_OBJECTS" },
            { "QSYS2", "SCHEDULED_JOB_INFO" },
            { "QSYS2", "SECURITY_INFO" },
            { "QSYS2", "SERVER_SBS_CONFIGURATION" },
            { "QSYS2", "SERVER_SBS_ROUTING" },
            { "QSYS2", "SERVER_SHARE_INFO" },
            { "QSYS2", "SERVICE_TOOLS_SERVER_CONFIGURATION_ENTRY_INFO" },
            { "QSYS2", "SERVICE_TOOLS_SERVER_INFO" },
            { "QSYS2", "SFP_TRANSCEIVER_INFO" },
            { "QSYS2", "SMAPP_ACCESS_PATHS" },
            { "QSYS2", "SMTP_ATTRIBUTES" },
            { "QSYS2", "SOFTWARE_PRODUCT_INFO" },
            { "QSYS2", "SUBSYSTEM_INFO" },
            { "QSYS2", "SUBSYSTEM_POOL_INFO" },
            { "QSYS2", "SYSCOLUMNS" },
            { "QSYS2", "SYSDISKSTAT" },
            { "QSYS2", "SYSLIMITS" },
            { "QSYS2", "SYSLIMITS_BASIC" },
            { "QSYS2", "SYSROUTINES" },
            { "QSYS2", "SYSSCHEMAS" },
            { "QSYS2", "SYSTABLES" },
            { "QSYS2", "SYSTEM_STATUS_INFO" },
            { "QSYS2", "SYSTEM_STATUS_INFO_BASIC" },
            { "QSYS2", "SYSTEM_VALUE_INFO" },
            { "QSYS2", "SYSTMPSTG" },
            { "QSYS2", "SYSVIEWS" },
            { "QSYS2", "TAPE_CARTRIDGE_INFO" },
            { "QSYS2", "TCPIP_INFO" },
            { "QSYS2", "TELNET_SERVER_ATTRIBUTES" },
            { "QSYS2", "TIME_PROTOCOL_INFO" },
            { "QSYS2", "TRACKED_JOB_QUEUES" },
            { "QSYS2", "USER_INDEX_INFO" },
            { "QSYS2", "USER_INFO" },
            { "QSYS2", "USER_INFO_BASIC" },
            { "QSYS2", "USER_SPACE_INFO" },
            { "QSYS2", "USER_STORAGE" },
            { "QSYS2", "WATCH_INFO" },
            { "QSYS2", "WORKLOAD_GROUP_INFO" },
            { "QSYS2", "WORKSTATION_INFO" },
            { "SYSIBMADM", "ENV_SYS_INFO" },
            { "SYSTOOLS", "CONFIGURATION_STATUS" },
            { "SYSTOOLS", "CVE_CURRENCY" },
            { "SYSTOOLS", "DEFECTIVE_PTF_CURRENCY" },
            { "SYSTOOLS", "FIRMWARE_CURRENCY" },
            { "SYSTOOLS", "GROUP_PTF_CURRENCY" },
            { "SYSTOOLS", "GROUP_PTF_DETAILS" },
            { "SYSTOOLS", "JOB_QUEUE_ENTRIES" },
            { "SYSTOOLS", "OVERRIDE_INFO" },
            { "SYSTOOLS", "OVERRIDE_INFO_ALL" },
            { "SYSTOOLS", "POWER_SCHEDULE_INFO" },
            { "SYSTOOLS", "PRINTER_FILE_INFO" },
            { "SYSTOOLS", "PROBLEM_INFO" },
        });

    // Schema-qualified procedures allowed in a basic query, keyed by schema name. These are the read-only
    // catalog metadata procedures used by database drivers.
    private static final Map<String, Set<String>> s_qualifiedProceduresAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "GENERATE_SQL" },
            { "QSYS2", "GENERATE_SQL_OBJECTS" },
        });
    //@formatter:on

    private final WeakHashMap<String, Boolean> m_knownWhetherBasicQuerySql = new WeakHashMap<String, Boolean>();

    /**
     * Build an unmodifiable schema-to-object-names allow list from pairs of names.
     *
     * @param _schemaAndNamePairs
     *            pairs of {@code {schema, name}} names, in the exact (case-sensitive) form that
     *            QSYS2.PARSE_STATEMENT reports them
     * @return an unmodifiable map from each schema name to the unmodifiable set of object names allowed in it
     */
    private static Map<String, Set<String>> convertString2dArrayToMapOfSets(final String[][] _schemaAndNamePairs) {
        final Map<String, Set<String>> allowList = new HashMap<String, Set<String>>();
        for (final String[] pair : _schemaAndNamePairs) {
            Set<String> names = allowList.get(pair[0]);
            if (null == names) {
                names = new HashSet<String>();
                allowList.put(pair[0], names);
            }
            names.add(pair[1]);
        }
        for (final Map.Entry<String, Set<String>> entry : allowList.entrySet()) {
            entry.setValue(Collections.unmodifiableSet(entry.getValue()));
        }
        return Collections.unmodifiableMap(allowList);
    }

    /**
     * Returns whether the given function is an allow-listed built-in function. Only unqualified built-in
     * functions are recognized; a schema-qualified name is never treated as a built-in.
     *
     * @param _name
     *            the function name reported by QSYS2.PARSE_STATEMENT
     * @param _schema
     *            the function schema reported by QSYS2.PARSE_STATEMENT, or {@code null} if unqualified
     * @return {@code true} if the function is an unqualified, allow-listed built-in function and built-ins
     *         have not been disabled with the {@code mapepire.bqo.disablebuiltins} system property
     */
    private static boolean isFunctionAnAllowListedBuiltin(final String _name, final String _schema) {
        if (null != _schema || null == _name) {
            return false;
        }
        return Boolean.getBoolean(PROP_DISABLE_BUILTINS_IN_BASIC_QUERY) ? false : s_builtinFunctionsAllowedInBasicQuery.contains(_name.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * Returns whether the given function may be used in a basic query: either it is an allow-listed built-in
     * function, or it is a schema-qualified function on the qualified-function allow list.
     *
     * Qualified names are matched exactly, without case folding. Folding would let a delimited lower-case
     * schema such as {@code "qsys2"}, which any user could create, impersonate an allow-listed system schema.
     * An unqualified non-built-in function is never allowed, because the schema it resolves to depends on the
     * SQL path and cannot be determined here.
     *
     * @param _name
     *            the function name reported by QSYS2.PARSE_STATEMENT
     * @param _schema
     *            the function schema reported by QSYS2.PARSE_STATEMENT, or {@code null} if unqualified
     * @return {@code true} if the function may be used in a basic query
     */
    private static boolean isFunctionAllowListed(final String _name, final String _schema) {
        if (isFunctionAnAllowListedBuiltin(_name, _schema)) {
            return true;
        }
        if (null == _schema || null == _name) {
            return false;
        }
        final Set<String> functions = s_qualifiedFunctionsAllowedInBasicQuery.get(_schema.trim());
        return null != functions && functions.contains(_name.trim());
    }

    /**
     * Returns whether the given view may be used in a basic query, that is, whether it is a schema-qualified
     * view on the qualified-view allow list. Names are matched exactly, for the reason given on
     * {@link #isFunctionAllowListed(String, String)}.
     *
     * @param _name
     *            the view name reported by QSYS2.PARSE_STATEMENT
     * @param _schema
     *            the view schema reported by QSYS2.PARSE_STATEMENT, or {@code null} if unqualified
     * @return {@code true} if the view may be used in a basic query
     */
    private static boolean isViewAllowListed(final String _name, final String _schema) {
        if (null == _schema || null == _name) {
            return false;
        }
        final Set<String> views = s_qualifiedViewsAllowedInBasicQuery.get(_schema.trim());
        return null != views && views.contains(_name.trim());
    }

    /**
     * Returns whether the given procedure may be used in a basic query, that is, whether it is a
     * schema-qualified procedure on the qualified-procedure allow list. Names are matched exactly, for the
     * reason given on {@link #isFunctionAllowListed(String, String)}.
     *
     * @param _name
     *            the procedure name reported by QSYS2.PARSE_STATEMENT
     * @param _schema
     *            the procedure schema reported by QSYS2.PARSE_STATEMENT, or {@code null} if unqualified
     * @return {@code true} if the procedure may be used in a basic query
     */
    private static boolean isProcedureAllowListed(final String _name, final String _schema) {
        if (null == _schema || null == _name) {
            return false;
        }
        final Set<String> procedures = s_qualifiedProceduresAllowedInBasicQuery.get(_schema.trim());
        return null != procedures && procedures.contains(_name.trim());
    }

    /**
     * Verify that the given SQL is a basic query. A basic query is a query statement that only reads schemas,
     * tables, columns, variables, allow-listed functions, and allow-listed views, or a statement that calls an
     * allow-listed procedure.
     *
     * @param _conn
     *            the open JDBC connection used to run {@code QSYS2.PARSE_STATEMENT}
     * @param _sql
     *            the SQL statement the client wants to run
     * @throws SQLException
     *             if the statement is not a basic query, or the statement cannot be parsed
     */
    public void verify(final Connection _conn, final String _sql) throws SQLException {
        final Boolean b = m_knownWhetherBasicQuerySql.get(_sql);
        if (null != b) {
            if (b.booleanValue()) {
                return;
            } else {
                throw new SQLException(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, SystemConnection.SQLSTATE_NOT_AUTHORIZED, SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE);
            }
        }
        try (final PreparedStatement s = _conn.prepareStatement("SELECT NAME_TYPE,SCHEMA,NAME,USAGE_TYPE, SQL_STATEMENT_TYPE FROM TABLE(QSYS2.PARSE_STATEMENT(?))")) {
            s.setString(1, _sql);
            try (final ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    final String nameType = rs.getString(1);
                    final String schema = rs.getString(2);
                    final String name = rs.getString(3);
                    final String usageType = rs.getString(4);
                    final String sqlStatementType = rs.getString(5);

                    final boolean isStatementQuery = "QUERY".equals(sqlStatementType);
                    final boolean isUsageQuery = "QUERY".equals(usageType);
                    final boolean isData = "SCHEMA".equals(nameType) || "TABLE".equals(nameType) || "COLUMN".equals(nameType) || "VARIABLE".equals(nameType);
                    final boolean isFunction = "FUNCTION".equals(nameType);
                    final boolean isView = "VIEW".equals(nameType);
                    final boolean isProcedure = "PROC".equals(nameType);

                    final boolean isOk;
                    if (isFunction) {
                        isOk = isStatementQuery && isFunctionAllowListed(name, schema);
                    } else if (isView) {
                        isOk = isStatementQuery && isUsageQuery && isViewAllowListed(name, schema);
                    } else if (isProcedure) {
                        // A procedure is only referenced by a CALL statement, which is not a query, so the
                        // statement and usage types are not checked here. Every other row of the statement, such
                        // as a column or function in an argument, must still pass its own check.
                        isOk = isProcedureAllowListed(name, schema);
                    } else {
                        isOk = isStatementQuery && isUsageQuery && isData;
                    }
                    m_knownWhetherBasicQuerySql.put(_sql, Boolean.valueOf(isOk));
                    if (!isOk) {
                        throw new SQLException(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, SystemConnection.SQLSTATE_NOT_AUTHORIZED, SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE);
                    }
                }
            }
        }
    }
}
