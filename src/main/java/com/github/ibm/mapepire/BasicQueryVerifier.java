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
 * columns, variables, allow-listed built-in functions, and allow-listed schema-qualified functions. Statements are analyzed with
 * {@code QSYS2.PARSE_STATEMENT}, and the verdict for each statement text is cached.
 *
 * An instance is not thread-safe; each {@link SystemConnection} owns its own.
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

    // Schema-qualified functions allowed in a basic query, keyed by schema name. These are read-only IBM i
    // services that only return information.
    //@formatter:off
    private static final Map<String, Set<String>> s_qualifiedFunctionsAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "ACTIVE_JOB_INFO" },
            { "QSYS2", "GET_JOB_INFO" },
            { "QSYS2", "JOBLOG_INFO" },
            { "QSYS2", "OBJECT_STATISTICS" },
            { "QSYS2", "PARSE_STATEMENT" },
        });

    // Schema-qualified views allowed in a basic query, keyed by schema name. These are read-only catalog views.
    private static final Map<String, Set<String>> s_qualifiedViewsAllowedInBasicQuery = convertString2dArrayToMapOfSets(new String[][] {
            { "QSYS2", "SYSCOLUMNS" },
            { "QSYS2", "SYSROUTINES" },
            { "QSYS2", "SYSSCHEMAS" },
            { "QSYS2", "SYSTABLES" },
            { "QSYS2", "SYSVIEWS" },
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
