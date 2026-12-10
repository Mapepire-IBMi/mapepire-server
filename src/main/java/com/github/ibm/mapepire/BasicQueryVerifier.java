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
import java.util.regex.Pattern;

import com.github.theprez.jcmdutils.StringUtils;

/**
 * Decides whether a SQL statement is a basic query: a query statement that only reads schemas, tables,
 * columns, variables, allow-listed built-in functions, allow-listed schema-qualified functions, and
 * allow-listed views. Statements are analyzed with {@code QSYS2.PARSE_STATEMENT}, and the verdict for each
 * statement text is cached. No procedure may be called.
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
 * QSYS2.MANAGE_AUDIT_JOURNAL_DATA_MART, QSYS2.ASSOCIATE_JOURNAL_RECEIVER, QSYS2.CREATE_DATA_JOURNAL_READER (creates an SQL table function), SYSPROC.SET_COLUMN_ATTRIBUTE,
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
 * The cache of verdicts is shared by all connections and is thread-safe, so instances may be used from any thread.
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
            { "QSYS2", "ACTIVATION_GROUP_INFO" },                         // Authorization needed: None for the caller's own jobs; else *JOBCTL
            { "QSYS2", "ACTIVE_DB_CONNECTIONS" },                         // Authorization needed: None for the caller's own jobs; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "ACTIVE_JOB_INFO" },                               // Authorization needed: None for own jobs; *JOBCTL for QTEMP and full detail; QIBM_DB_SQLADM or QIBM_DB_SYSMON for SQL columns
            { "QSYS2", "CERTIFICATE_INFO" },                              // Authorization needed: *ALLOBJ and *SECADM, plus the certificate store password
            { "QSYS2", "COMPARE_IFS" },                                   // Authorization needed: *X on the start path, *RX and *OBJMGT on directories, *OBJMGT on objects; *ALLOBJ or *AUDIT for audit attributes
            { "QSYS2", "DATA_AREA_INFO" },                                // Authorization needed: *EXECUTE on the library and *USE on the data area
            { "QSYS2", "DATA_QUEUE_ENTRIES" },                            // Authorization needed: *EXECUTE on the library and *OBJOPR and *READ on the data queue
            { "QSYS2", "DB_TRANSACTION_JOURNAL_INFO" },                   // Authorization needed: None for the caller's own commitment definitions; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "DB_TRANSACTION_OBJECT_INFO" },                    // Authorization needed: None for the caller's own commitment definitions; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "DB_TRANSACTION_RECORD_INFO" },                    // Authorization needed: None for the caller's own commitment definitions; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "DISPLAY_JOURNAL" },                               // Authorization needed: *USE on the journal, its library, and each receiver; *OBJEXIST if no object is given
            { "QSYS2", "DNS_LOOKUP" },                                    // Authorization needed: None, unless HOSTALIASES is set: then *X on the path and *R on the aliases file
            { "QSYS2", "DNS_LOOKUP_IP" },                                 // Authorization needed: None
            { "QSYS2", "EKM_INFO" },                                      // Authorization needed: *X on each directory in the path and *R on the stream file
            { "QSYS2", "GET_JOB_INFO" },                                  // Authorization needed: None for the caller's own jobs; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "HARDWARE_RESOURCE_INFO" },                        // Authorization needed: None
            { "QSYS2", "HISTORY_LOG_INFO" },                              // Authorization needed: None
            { "QSYS2", "IFS_JOB_INFO" },                                  // Authorization needed: None for the caller's own jobs; else *JOBCTL
            { "QSYS2", "IFS_OBJECT_LOCK_INFO" },                          // Authorization needed: *X on each directory in the path and *R on the object
            { "QSYS2", "IFS_OBJECT_PRIVILEGES" },                         // Authorization needed: *X on each directory in the path and *OBJMGT on the object (*RX too for a *MBR)
            { "QSYS2", "IFS_OBJECT_REFERENCES_INFO" },                    // Authorization needed: *X on each directory in the path and *R on the object
            { "QSYS2", "IFS_OBJECT_STATISTICS" },                         // Authorization needed: *X on the start directories and *RX on subdirectories; more for QDLS; *USE under QSYS.LIB
            { "QSYS2", "IFS_READ" },                                      // Authorization needed: *X on each directory in the path and *R on the stream file (*RWX for a *SAVF under QSYS.LIB)
            { "QSYS2", "IFS_READ_BINARY" },                               // Authorization needed: *X on each directory in the path and *R on the stream file (*RWX for a *SAVF under QSYS.LIB)
            { "QSYS2", "IFS_READ_UTF8" },                                 // Authorization needed: *X on each directory in the path and *R on the stream file (*RWX for a *SAVF under QSYS.LIB)
            { "QSYS2", "JOBLOG_INFO" },                                   // Authorization needed: None for own jobs, else *JOBCTL; a job running with *ALLOBJ also needs *ALLOBJ or QIBM_ACCESS_ALLOBJ_JOBLOG
            { "QSYS2", "JOB_INFO" },                                      // Authorization needed: None
            { "QSYS2", "JOB_LOCK_INFO" },                                 // Authorization needed: None for the caller's own jobs; else *JOBCTL
            { "QSYS2", "JVM_INFO" },                                      // Authorization needed: None for the job name columns and PROCESS_ID; *JOBCTL for the rest
            { "QSYS2", "KERBEROS_KEYTAB_ENTRIES" },                       // Authorization needed: *X on each directory in the path and *R on the key table
            { "QSYS2", "LIBRARY_INFO" },                                  // Authorization needed: *READ on the library; OBJECT_AUDIT_CREATE needs *ALLOBJ or *AUDIT
            { "QSYS2", "MEMORY_POOL" },                                   // Authorization needed: None
            { "QSYS2", "MESSAGE_QUEUE_INFO" },                            // Authorization needed: *EXECUTE on the library and *USE on the message queue
            { "QSYS2", "OBJECT_PRIVILEGES" },                             // Authorization needed: Full list with *OBJMGT, *AUTLMGT (for *AUTL), ownership or QIBM_DB_SECADM; else the caller's own entry only
            { "QSYS2", "OBJECT_STATISTICS" },                             // Authorization needed: *EXECUTE on the library; *OBJOPR for full detail (plus *READ for *PGM/*SRVPGM); some types differ
            { "QSYS2", "OPEN_FILES" },                                    // Authorization needed: None for the caller's own jobs; else *JOBCTL
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES" },                          // Authorization needed: *EXECUTE on the output queue library plus *READ on the queue, or *SPLCTL, or *JOBCTL with OPRCTL(*YES)
            { "QSYS2", "PARSE_STATEMENT" },                               // Authorization needed: None
            { "QSYS2", "PRESTART_JOB_STATISTICS" },                       // Authorization needed: *EXECUTE on the prestart job program library; *USE on the ASP device description if the subsystem has an ASP group
            { "QSYS2", "PROGRAM_RESOLVED_ACTIVATIONS" },                  // Authorization needed: *EXECUTE on the library and *READ on the program and each service program it activates
            { "QSYS2", "PROGRAM_RESOLVED_IMPORTS" },                      // Authorization needed: *EXECUTE on the library and *READ on the program and each exporting service program
            { "QSYS2", "SAVE_FILE_OBJECTS" },                             // Authorization needed: *USE on the library and *USE on the save file
            { "QSYS2", "SPOOLED_FILE_INFO" },                             // Authorization needed: *EXECUTE on the output queue library and *USE on the output queue
            { "QSYS2", "SQL_CHECK_AUTHORITY" },                           // Authorization needed: None
            { "QSYS2", "SQL_CHECK_FUNCTION_USAGE" },                      // Authorization needed: None
            { "QSYS2", "SQL_CHECK_SPECIAL_AUTHORITY" },                   // Authorization needed: None
            { "QSYS2", "STACK_INFO" },                                    // Authorization needed: None for the caller's own jobs; else *JOBCTL or QIBM_SERVICE_THREAD; *SERVICE adds LIC entries
            { "QSYS2", "SYSDISKSTAT" },                                   // Authorization needed: None
            { "QSYS2", "SYSTEM_ACTIVITY_INFO" },                          // Authorization needed: *JOBCTL
            { "QSYS2", "SYSTEM_STATUS" },                                 // Authorization needed: *USE on QSYS/QPMLPMGT for partition columns; *JOBCTL plus *USE on QSYS/QWTCTJBS for job structures; *JOBCTL for SMAPP columns
            { "QSYS2", "TRACKED_JOB_INFO" },                              // Authorization needed: *JOBCTL
            { "QSYS2", "USER_INDEX_ENTRIES" },                            // Authorization needed: *EXECUTE on the library and *USE on the user index
            { "QSYS2", "USER_SPACE" },                                    // Authorization needed: *EXECUTE on the library and *USE on the user space
            { "QSYS2", "VERIFY_NAME" },                                   // Authorization needed: None
            { "QSYS2", "WATCH_DETAIL" },                                  // Authorization needed: *USE on QSYS/QSCRWCHI, plus *SERVICE or QIBM_SERVICE_WATCH and QIBM_SERVICE_TRACE function usage
            { "SYSTOOLS", "CHECK_COMMAND_SYNTAX" },                       // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "CHECK_PRODUCT_OPTIONS" },                      // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "CVE_CURRENCY" },                               // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "CVE_INFO" },                                   // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "CVE_PTFS" },                                   // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "DEFECTIVE_PTF_CURRENCY_LOCAL" },               // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "ENDED_JOB_INFO" },                             // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "ERRNO_INFO" },                                 // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "EVEN" },                                       // Authorization needed: None
            { "SYSTOOLS", "GETENV" },                                     // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "GROUP_PTF_CURRENCY_LOCAL" },                   // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "IFS_ACCESS" },                                 // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "IFS_PATH" },                                   // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "JOB_NAME" },                                   // Authorization needed: None
            { "SYSTOOLS", "JOB_NAME_DETAILS" },                           // Authorization needed: None
            { "SYSTOOLS", "JOB_NUMBER" },                                 // Authorization needed: None
            { "SYSTOOLS", "JOB_USER" },                                   // Authorization needed: None
            { "SYSTOOLS", "JOURNAL_APPLY_INFO" },                         // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "ODD" },                                        // Authorization needed: None
            { "SYSTOOLS", "PING" },                                       // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "PTF_COVER_LETTER" },                           // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "SPLIT" },                                      // Authorization needed: None
            { "SYSTOOLS", "SPOOLED_FILE_DATA" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "USER_DRDA_AUTHENTICATION_ENTRIES" },           // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
        });

    // Schema-qualified views allowed in a basic query, keyed by schema name. These are IBM i services and catalog
    // views that only return information.
    private static final Map<String, Set<String>> s_qualifiedViewsAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "ASP_INFO" },                                      // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage; rows only for device descriptions with *USE; *JOBCTL for SMAPP columns
            { "QSYS2", "ASP_JOB_INFO" },                                  // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage; other users' jobs also need *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "ASP_VARY_INFO" },                                 // Authorization needed: Rows only for device descriptions with *USE
            { "QSYS2", "AUDIT_JOURNAL_DATA_MART_INFO" },                  // Authorization needed: *AUDIT
            { "QSYS2", "AUTHORITY_COLLECTION" },                          // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORITY_COLLECTION_DLO" },                      // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORITY_COLLECTION_FSOBJ" },                    // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORITY_COLLECTION_IFS" },                      // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORITY_COLLECTION_LIBRARIES" },                // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORITY_COLLECTION_OBJECT" },                   // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "AUTHORIZATION_LIST_INFO" },                       // Authorization needed: *AUTLMGT on the authorization list, ownership, or QIBM_DB_SECADM function usage
            { "QSYS2", "AUTHORIZATION_LIST_USER_INFO" },                  // Authorization needed: All rows with *AUTLMGT, ownership or QIBM_DB_SECADM; else the caller's own entries only
            { "QSYS2", "AUTOSTART_JOB_INFO" },                            // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "BINDING_DIRECTORY_INFO" },                        // Authorization needed: *USE on the library and *OBJOPR and *READ on the binding directory
            { "QSYS2", "BOUND_MODULE_INFO" },                             // Authorization needed: *EXECUTE on the library and *USE on the program or service program
            { "QSYS2", "BOUND_SRVPGM_INFO" },                             // Authorization needed: *EXECUTE on the program library and *READ on the program or service program
            { "QSYS2", "CERTIFICATE_USAGE_INFO" },                        // Authorization needed: *ALLOBJ and *SECADM
            { "QSYS2", "COLLECTION_SERVICES_INFO" },                      // Authorization needed: *USE on QSYS/QYPSCOLL, or authorized through the QPMCCFCN authorization list
            { "QSYS2", "COMMAND_INFO" },                                  // Authorization needed: *EXECUTE on the library and *USE on the command
            { "QSYS2", "COMMUNICATIONS_ENTRY_INFO" },                     // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "DATA_AREA_INFO" },                                // Authorization needed: *EXECUTE on the library and *USE on the data area
            { "QSYS2", "DATA_QUEUE_INFO" },                               // Authorization needed: *EXECUTE on the library and *OBJOPR and *READ on the data queue
            { "QSYS2", "DB_TRANSACTION_INFO" },                           // Authorization needed: None for the caller's own commitment definitions; else *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON
            { "QSYS2", "DISK_PATH_TIMEOUTS_INFO" },                       // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "DRDA_AUTHENTICATION_ENTRY_INFO" },                // Authorization needed: *OBJOPR and *READ on the *USRPRF
            { "QSYS2", "ELECTRONIC_SERVICE_AGENT_INFO" },                 // Authorization needed: *ALLOBJ
            { "QSYS2", "ENVIRONMENT_VARIABLE_INFO" },                     // Authorization needed: None
            { "QSYS2", "EXIT_POINT_INFO" },                               // Authorization needed: None
            { "QSYS2", "EXIT_PROGRAM_INFO" },                             // Authorization needed: None
            { "QSYS2", "FUNCTION_INFO" },                                 // Authorization needed: None
            { "QSYS2", "FUNCTION_USAGE" },                                // Authorization needed: *SECADM
            { "QSYS2", "GEOGRAPHIC_MIRRORING_INFO" },                     // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage; rows only for device descriptions with *USE
            { "QSYS2", "GROUP_PROFILE_ENTRIES" },                         // Authorization needed: *READ on the user profile
            { "QSYS2", "GROUP_PTF_INFO" },                                // Authorization needed: *USE on the WRKPTFGRP command
            { "QSYS2", "HARDWARE_RESOURCE_INFO" },                        // Authorization needed: None
            { "QSYS2", "HTTP_SERVER_INFO" },                              // Authorization needed: None
            { "QSYS2", "ISCSI_INFO" },                                    // Authorization needed: *IOSYSCFG (IBM i 7.5 docs)
            { "QSYS2", "JOB_DESCRIPTION_INFO" },                          // Authorization needed: *EXECUTE on the library and *OBJOPR and *READ on the job description
            { "QSYS2", "JOB_QUEUE_INFO" },                                // Authorization needed: *EXECUTE on the library plus *READ on the job queue, or *SPLCTL, or *JOBCTL with OPRCTL(*YES)
            { "QSYS2", "JOURNALED_OBJECTS" },                             // Authorization needed: *EXECUTE on the journal library; *OBJOPR plus a data authority other than *EXECUTE on the journal
            { "QSYS2", "JOURNAL_CODE_INFO" },                             // Authorization needed: None
            { "QSYS2", "JOURNAL_INFO" },                                  // Authorization needed: *EXECUTE on the journal library; *OBJOPR plus a data authority other than *EXECUTE on the journal
            { "QSYS2", "JOURNAL_INHERIT_RULES" },                         // Authorization needed: *READ on the library
            { "QSYS2", "JOURNAL_RECEIVER_INFO" },                         // Authorization needed: *EXECUTE on the receiver library; *OBJOPR plus a data authority on the receiver (and journal, if attached)
            { "QSYS2", "JVM_INFO" },                                      // Authorization needed: None for the job name columns and PROCESS_ID; *JOBCTL for the rest
            { "QSYS2", "LIBRARY_LIST_INFO" },                             // Authorization needed: None
            { "QSYS2", "LICENSE_INFO" },                                  // Authorization needed: None
            { "QSYS2", "LOCKING_POLICY_INFO" },                           // Authorization needed: *IOSYSCFG and *SERVICE
            { "QSYS2", "MEDIA_LIBRARY_INFO" },                            // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage; rows only for device descriptions with *USE
            { "QSYS2", "MEMORY_POOL_INFO" },                              // Authorization needed: None
            { "QSYS2", "MESSAGE_FILE_DATA" },                             // Authorization needed: *EXECUTE on the library and *USE on the message file
            { "QSYS2", "MESSAGE_QUEUE_INFO" },                            // Authorization needed: *EXECUTE on the library and *USE on the message queue
            { "QSYS2", "NETSTAT_INFO" },                                  // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "NETSTAT_INTERFACE_INFO" },                        // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "NETSTAT_JOB_INFO" },                              // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "NETSTAT_ROUTE_INFO" },                            // Authorization needed: None (IBM i 7.5 docs)
            { "QSYS2", "NETWORK_ATTRIBUTE_INFO" },                        // Authorization needed: None; *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage for the access-control columns
            { "QSYS2", "NVME_INFO" },                                     // Authorization needed: None
            { "QSYS2", "OBJECTCONNECT_INFO" },                            // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "OBJECT_LOCK_INFO" },                              // Authorization needed: *EXECUTE on the library plus some authority to the object; varies by object type
            { "QSYS2", "OBJECT_OWNERSHIP" },                              // Authorization needed: *READ on the owning user profile
            { "QSYS2", "OBJECT_PRIVILEGES" },                             // Authorization needed: Full list with *OBJMGT, *AUTLMGT (for *AUTL), or QIBM_DB_SECADM (plus QIBM_LIST_ALL_OBJS_SQL for non-*AUTL); else the caller's own entry only
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES" },                          // Authorization needed: *EXECUTE on the output queue library plus *READ on the queue, or *SPLCTL, or *JOBCTL with OPRCTL(*YES)
            { "QSYS2", "OUTPUT_QUEUE_ENTRIES_BASIC" },                    // Authorization needed: *EXECUTE on the output queue library plus *READ on the queue, or *SPLCTL, or *JOBCTL with OPRCTL(*YES)
            { "QSYS2", "OUTPUT_QUEUE_INFO" },                             // Authorization needed: Rows only where: *EXECUTE on the output queue library plus *READ on the queue, or *SPLCTL, or *JOBCTL with OPRCTL(*YES)
            { "QSYS2", "PRESTART_JOB_INFO" },                             // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "PROGRAM_EXPORT_IMPORT_INFO" },                    // Authorization needed: *EXECUTE on the program library and *READ on the program or service program
            { "QSYS2", "PROGRAM_INFO" },                                  // Authorization needed: *EXECUTE on the program library and *READ on the program or service program
            { "QSYS2", "PTF_INFO" },                                      // Authorization needed: *USE on the DSPPTF command
            { "QSYS2", "RDB_ENTRY_INFO" },                                // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "RECORD_LOCK_INFO" },                              // Authorization needed: *EXECUTE on the library and *OBJOPR and *READ on the database file
            { "QSYS2", "REMOTE_JOURNAL_INFO" },                           // Authorization needed: *EXECUTE on the journal library; *OBJOPR plus a data authority other than *EXECUTE on the journal
            { "QSYS2", "REPLY_LIST_INFO" },                               // Authorization needed: None
            { "QSYS2", "ROUTING_ENTRY_INFO" },                            // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "SAVE_FILE_INFO" },                                // Authorization needed: *USE on the library and *USE on the save file
            { "QSYS2", "SAVE_FILE_OBJECTS" },                             // Authorization needed: *USE on the library and *USE on the save file
            { "QSYS2", "SCHEDULED_JOB_INFO" },                            // Authorization needed: None; some columns are null without *JOBCTL unless the caller scheduled the job
            { "QSYS2", "SECURITY_INFO" },                                 // Authorization needed: *SECADM or *AUDIT; *ALLOBJ or *AUDIT for the audit system values
            { "QSYS2", "SERVER_SBS_CONFIGURATION" },                      // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "SERVER_SBS_ROUTING" },                            // Authorization needed: *OBJOPR and *READ on the *USRPRF
            { "QSYS2", "SERVER_SHARE_INFO" },                             // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "SERVICE_TOOLS_SERVER_CONFIGURATION_ENTRY_INFO" }, // Authorization needed: *IOSYSCFG, and a linked service tools user ID with Display/Alter/Dump privilege
            { "QSYS2", "SERVICE_TOOLS_SERVER_INFO" },                     // Authorization needed: *IOSYSCFG, and a linked service tools user ID with Display/Alter/Dump privilege
            { "QSYS2", "SFP_TRANSCEIVER_INFO" },                          // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "SMAPP_ACCESS_PATHS" },                            // Authorization needed: *JOBCTL
            { "QSYS2", "SMTP_ATTRIBUTES" },                               // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "SOFTWARE_PRODUCT_INFO" },                         // Authorization needed: None
            { "QSYS2", "SUBSYSTEM_INFO" },                                // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "SUBSYSTEM_POOL_INFO" },                           // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "QSYS2", "SYSCOLUMNS" },                                    // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "SYSDISKSTAT" },                                   // Authorization needed: None
            { "QSYS2", "SYSLIMITS" },                                     // Authorization needed: Job rows: own jobs, *JOBCTL, QIBM_DB_SQLADM or QIBM_DB_SYSMON; object rows: *OBJOPR and *READ on the object
            { "QSYS2", "SYSLIMITS_BASIC" },                               // Authorization needed: None
            { "QSYS2", "SYSROUTINES" },                                   // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "SYSSCHEMAS" },                                    // Authorization needed: Some authority to the schema, or QIBM_LIST_ALL_OBJS_SQL function usage
            { "QSYS2", "SYSTABLES" },                                     // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "SYSTEM_STATUS_INFO" },                            // Authorization needed: *USE on QSYS/QPMLPMGT for partition columns; *JOBCTL plus *USE on QSYS/QWTCTJBS for job structures; *JOBCTL for SMAPP columns
            { "QSYS2", "SYSTEM_STATUS_INFO_BASIC" },                      // Authorization needed: *USE on QSYS/QPMLPMGT for partition columns; *JOBCTL plus *USE on QSYS/QWTCTJBS for job structures
            { "QSYS2", "SYSTEM_VALUE_INFO" },                             // Authorization needed: None; *ALLOBJ or *AUDIT for QAUD* values; *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage for QCFGMSGQ and QSSL* values
            { "QSYS2", "SYSTMPSTG" },                                     // Authorization needed: None
            { "QSYS2", "SYSVIEWS" },                                      // Authorization needed: Not stated (IBM docs page has no Authorization section)
            { "QSYS2", "TAPE_CARTRIDGE_INFO" },                           // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage; rows only for device descriptions with *USE
            { "QSYS2", "TCPIP_INFO" },                                    // Authorization needed: None (IBM i 7.5 docs)
            { "QSYS2", "TELNET_SERVER_ATTRIBUTES" },                      // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "TIME_PROTOCOL_INFO" },                            // Authorization needed: *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage
            { "QSYS2", "TRACKED_JOB_QUEUES" },                            // Authorization needed: *JOBCTL
            { "QSYS2", "USER_INDEX_INFO" },                               // Authorization needed: *EXECUTE on the library and *USE on the user index
            { "QSYS2", "USER_INFO" },                                     // Authorization needed: *OBJOPR and *READ on the *USRPRF; *ALLOBJ and *SECADM for USER_DEFAULT_PASSWORD
            { "QSYS2", "USER_INFO_BASIC" },                               // Authorization needed: *OBJOPR and *READ on the *USRPRF; *IOSYSCFG or QIBM_IOSYSCFG_VIEW function usage for NETSERVER_DISABLED
            { "QSYS2", "USER_SPACE_INFO" },                               // Authorization needed: *EXECUTE on the library and *USE on the user space
            { "QSYS2", "USER_STORAGE" },                                  // Authorization needed: *OBJOPR and *READ on the *USRPRF
            { "QSYS2", "WATCH_INFO" },                                    // Authorization needed: *USE on QSYS/QSCRWCHL and QSCRWCHI, plus *SERVICE or QIBM_SERVICE_WATCH and QIBM_SERVICE_TRACE function usage
            { "QSYS2", "WORKLOAD_GROUP_INFO" },                           // Authorization needed: *USE on the QSYS/QLZRTVWC program
            { "QSYS2", "WORKSTATION_INFO" },                              // Authorization needed: *EXECUTE on the subsystem description library and *USE on the subsystem description
            { "SYSIBMADM", "ENV_SYS_INFO" },                              // Authorization needed: None
            { "SYSTOOLS", "CONFIGURATION_STATUS" },                       // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "CVE_CURRENCY" },                               // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "DEFECTIVE_PTF_CURRENCY" },                     // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "FIRMWARE_CURRENCY" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "GROUP_PTF_CURRENCY" },                         // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "GROUP_PTF_DETAILS" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "JOB_QUEUE_ENTRIES" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "OVERRIDE_INFO" },                              // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "OVERRIDE_INFO_ALL" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "POWER_SCHEDULE_INFO" },                        // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "PRINTER_FILE_INFO" },                          // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
            { "SYSTOOLS", "PROBLEM_INFO" },                               // Authorization needed: SYSTOOLS: depends on the interfaces its SQL source uses (IBM docs give no fixed list)
        });
    //@formatter:on

    // TODO: Consider allowing calls to QSYS2.GENERATE_SQL and QSYS2.GENERATE_SQL_OBJECTS, but only in a fixed
    // format that is matched as text before the statement is analyzed with QSYS2.PARSE_STATEMENT:
    //
    //   CALL QSYS2.GENERATE_SQL(DATABASE_OBJECT_NAME => '<name>', DATABASE_OBJECT_LIBRARY_NAME => '<name>',
    //                           DATABASE_OBJECT_TYPE => '<type>' <options>)
    //   CALL QSYS2.GENERATE_SQL_OBJECTS(SYSTEM_TABLE_NAME => '<name>', SYSTEM_TABLE_SCHEMA => '<name>' <options>)
    //
    // Each <name> and <type> matches [^',]+ inside its quotes. <options> is zero or more parameters, each preceded
    // by a comma, that match \s*[A-Z_]+_OPTION\s*=>\s*'[^',]*'. Whitespace between tokens is ignored, keywords
    // and parameter names are matched without regard to case, and parameters must appear in the order shown. As
    // Java regular expressions (compiled with Pattern.CASE_INSENSITIVE, and matched with Matcher.matches()):
    //
    //   \s*CALL\s+QSYS2\s*\.\s*GENERATE_SQL\s*\(\s*DATABASE_OBJECT_NAME\s*=>\s*'[^',]+'
    //     \s*,\s*DATABASE_OBJECT_LIBRARY_NAME\s*=>\s*'[^',]+'\s*,\s*DATABASE_OBJECT_TYPE\s*=>\s*'[^',]+'
    //     (?:\s*,\s*[A-Z_]+_OPTION\s*=>\s*'[^',]*')*\s*\)\s*
    //
    //   \s*CALL\s+QSYS2\s*\.\s*GENERATE_SQL_OBJECTS\s*\(\s*SYSTEM_TABLE_NAME\s*=>\s*'[^',]+'
    //     \s*,\s*SYSTEM_TABLE_SCHEMA\s*=>\s*'[^',]+'(?:\s*,\s*[A-Z_]+_OPTION\s*=>\s*'[^',]*')*\s*\)\s*
    //
    // (each written as one line, without the line breaks shown here). Why this format is safe:
    //  - Values are string literals with no quote, so they cannot end the literal early. Nothing but literals can
    //    appear, so no expression, function, subquery, comment, or second statement can be hidden in the call,
    //    and PARSE_STATEMENT is not needed for a matching call.
    //  - The output location parameters (DATABASE_SOURCE_FILE_NAME, SOURCE_STREAM_FILE, and the others) do not
    //    end in _OPTION, so they cannot be given. The generated DDL always goes to the default output in QTEMP
    //    (Q_GENSQL or Q_GENSQOBJ), which may be cleared first (REPLACE_OPTION defaults to 1).
    //  - Authorization needed: per-object-type authority to each object (and, for GENERATE_SQL_OBJECTS, to read
    //    the input table), plus the authority to write the default output member.
    // Blocker: a basic query only connection is opened with the JDBC property "access=read only", which makes the
    // driver reject every CALL. Allowing these calls also requires "access=read call", and a replacement for the
    // CALL-based probe in SystemConnection.verifyReadOnlyAtDriver, which expects every CALL to fail.

    // Verdicts for statement texts, shared by every connection. A verdict depends only on the statement text, the
    // allow lists, and the mapepire.bqo.disablebuiltins property, never on the connection that checked it. The map
    // is synchronized because connections run on separate threads. Because its keys are weak, an entry can be
    // dropped once nothing else refers to the statement string. A verdict lasts until then, so changing
    // mapepire.bqo.disablebuiltins while the server is running does not affect statements already cached.
    private static final Map<String, Boolean> s_knownWhetherBasicQuerySql = Collections.synchronizedMap(new WeakHashMap<String, Boolean>());

    // A SET SCHEMA statement whose operand is a single ordinary identifier, delimited identifier, or string
    // constant. The operand cannot contain an expression, a function, a subquery, a comment, or a second
    // statement: a delimited identifier or string constant can only contain its own quote character doubled, so
    // it cannot end early. A statement that matches is allowed without QSYS2.PARSE_STATEMENT, which reports no
    // names for it.
    // Db2 for i accepts other forms of this statement that are deliberately not matched, so they fall through to
    // PARSE_STATEMENT and are rejected: SET CURRENT SCHEMA (a synonym), a host variable (?) or the two-word
    // special register CURRENT USER as the operand, a trailing semicolon, and comments. The single-word operands
    // USER, SESSION_USER, SYSTEM_USER, CURRENT_USER, and DEFAULT do match, but only because they look like
    // ordinary identifiers. TODO: Consider matching SET CURRENT SCHEMA too; it is equally safe, but was left out
    // to keep the pattern minimal.
    private static final Pattern s_setSchemaPattern = Pattern.compile("\\s*SET\\s+SCHEMA(?:\\s*=\\s*|\\s+)(?:[A-Z_#@$][A-Z0-9_#@$]*|\"(?:[^\"]|\"\")+\"|'(?:[^']|'')+')\\s*", Pattern.CASE_INSENSITIVE);

    // A VALUES statement that only reads one special register, written as VALUES(<register>) or VALUES <register>.
    // Reading a special register has no side effects, and nothing else can appear in a matching statement, so it
    // is allowed without QSYS2.PARSE_STATEMENT. The registers, with every spelling that is accepted for each, are
    // from "Special registers in SQL statements" in the IBM i 7.4 Db2 for i SQL Reference.
    //@formatter:off
    private static final Pattern s_valuesSpecialRegisterPattern = compileValuesSpecialRegisterPattern(
            "CURRENT CLIENT_ACCTNG", "CLIENT ACCTNG",
            "CURRENT CLIENT_APPLNAME", "CLIENT APPLNAME",
            "CURRENT CLIENT_PROGRAMID", "CLIENT PROGRAMID",
            "CURRENT CLIENT_USERID", "CLIENT USERID",
            "CURRENT CLIENT_WRKSTNNAME", "CLIENT WRKSTNNAME",
            "CURRENT DATE", "CURRENT_DATE",
            "CURRENT DEBUG MODE",
            "CURRENT DECFLOAT ROUNDING MODE",
            "CURRENT DEGREE",
            "CURRENT IMPLICIT XMLPARSE OPTION",
            "CURRENT PATH", "CURRENT_PATH", "CURRENT FUNCTION PATH",
            "CURRENT SCHEMA",
            "CURRENT SERVER", "CURRENT_SERVER",
            "CURRENT TEMPORAL SYSTEM_TIME",
            "CURRENT TIME", "CURRENT_TIME",
            "CURRENT TIMESTAMP", "CURRENT_TIMESTAMP",
            "CURRENT TIMEZONE", "CURRENT_TIMEZONE",
            "CURRENT USER", "CURRENT_USER",
            "SESSION_USER", "USER",
            "SYSTEM_USER");
    //@formatter:on

    /**
     * Compile a pattern that matches {@code VALUES(<register>)} or {@code VALUES <register>} for any one of the
     * given special registers, ignoring case. Any amount of whitespace is allowed around the statement, around
     * the parentheses, and between the words of a register name; at least one whitespace character must
     * separate {@code VALUES} from a register written without parentheses.
     *
     * @param _registers
     *            the special register names, with words separated by single spaces
     * @return the compiled pattern, to be used with {@link java.util.regex.Matcher#matches()}
     */
    private static Pattern compileValuesSpecialRegisterPattern(final String... _registers) {
        final StringBuilder registerAlternatives = new StringBuilder();
        for (final String register : _registers) {
            if (0 < registerAlternatives.length()) {
                registerAlternatives.append('|');
            }
            final String[] words = register.split(" ");
            for (int i = 0; i < words.length; ++i) {
                if (0 < i) {
                    registerAlternatives.append("\\s+");
                }
                registerAlternatives.append(Pattern.quote(words[i]));
            }
        }
        final String register = "(?:" + registerAlternatives + ")";
        return Pattern.compile("\\s*VALUES(?:\\s*\\(\\s*" + register + "\\s*\\)|\\s+" + register + ")\\s*", Pattern.CASE_INSENSITIVE);
    }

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
     * Verify that the given SQL is a basic query. A basic query is a query statement that only reads schemas,
     * tables, columns, variables, allow-listed functions, and allow-listed views. A {@code SET SCHEMA} statement
     * with a single name or string constant as its operand is also allowed, as is a {@code VALUES} statement that
     * only reads one special register, such as {@code VALUES(CURRENT USER)}. A statement for which
     * {@code QSYS2.PARSE_STATEMENT} reports nothing is rejected, because nothing about it could be checked.
     *
     * @param _conn
     *            the open JDBC connection used to run {@code QSYS2.PARSE_STATEMENT}
     * @param _sql
     *            the SQL statement the client wants to run
     * @throws SQLException
     *             if the statement is null or empty, is not a basic query, or cannot be parsed
     */
    public void verify(final Connection _conn, final String _sql) throws SQLException {
        if (StringUtils.isEmpty(_sql)) {
            throw new SQLException(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, SystemConnection.SQLSTATE_NOT_AUTHORIZED, SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE);
        }
        if (s_setSchemaPattern.matcher(_sql).matches()) {
            return;
        }
        if (s_valuesSpecialRegisterPattern.matcher(_sql).matches()) {
            return;
        }
        final Boolean b = s_knownWhetherBasicQuerySql.get(_sql);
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
                boolean hasRows = false;
                while (rs.next()) {
                    hasRows = true;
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

                    final boolean isOk;
                    if (isFunction) {
                        isOk = isStatementQuery && isFunctionAllowListed(name, schema);
                    } else if (isView) {
                        isOk = isStatementQuery && isUsageQuery && isViewAllowListed(name, schema);
                    } else {
                        // Any other name type fails, including a procedure: no procedure may be called
                        isOk = isStatementQuery && isUsageQuery && isData;
                    }
                    if (!isOk) {
                        // One failing row is enough to reject the statement, so the verdict is final
                        s_knownWhetherBasicQuerySql.put(_sql, Boolean.FALSE);
                        throw new SQLException(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, SystemConnection.SQLSTATE_NOT_AUTHORIZED, SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE);
                    }
                }
                if (!hasRows) {
                    // PARSE_STATEMENT reports nothing for a statement that names no objects (such as COMMIT) or
                    // that it cannot parse, so there is no evidence that the statement is a query
                    s_knownWhetherBasicQuerySql.put(_sql, Boolean.FALSE);
                    throw new SQLException(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, SystemConnection.SQLSTATE_NOT_AUTHORIZED, SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE);
                }
                // Only cache an allowed verdict once every row has been checked. Caching it row by row would leave
                // the statement marked as allowed if reading a later row failed.
                s_knownWhetherBasicQuerySql.put(_sql, Boolean.TRUE);
            }
        }
    }
}
