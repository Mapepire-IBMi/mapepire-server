package com.github.ibm.mapepire;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link BasicQueryVerifier}, using the statements listed in BASIC_QUERY_UNIT_TEST_TEMPLATE.md.
 *
 * <p>
 * The verifier asks {@code QSYS2.PARSE_STATEMENT} what each statement touches, so no real database is
 * available here. Each test instead supplies the rows that {@code PARSE_STATEMENT} is expected to report for
 * the statement, in the column order the verifier reads them: name type, schema, name, usage type, and
 * statement type. The tests check the verdict the verifier reaches from those rows.
 * </p>
 * <p>
 * The verifier caches a verdict for each statement text for the life of the JVM, so each statement text is
 * used with one set of rows only.
 * </p>
 */
public class BasicQueryVerifierTest {
    private static final String SQL_SELECT_TABLE = "select * from scott123.ttt;";
    private static final String SQL_SELECT_FROM_FINAL_TABLE_INSERT = "SELECT name, current timestamp as insert_time\n" + "  FROM FINAL TABLE (\n" + "      INSERT INTO scott123.ttt values ('joebob') \n" + "    );";
    private static final String SQL_SELECT_ALLOWED_VIEW = "select * from sysibmadm.env_sys_info;";
    private static final String SQL_CREATE_TABLE = "create table scott123.yyx (name varchar(100));";
    private static final String SQL_DROP_TABLE = "drop table scott123.ttt;";
    private static final String SQL_DELETE = "delete from scott123.ttt;";
    private static final String SQL_TRUNCATE = "truncate scott123.ttt;";
    private static final String SQL_UPDATE = "update   scott123.ttt set name = 'zzz';";
    private static final String SQL_BLOCK_UPDATE = "begin \n" + "update   scott123.ttt set name = 'zzz';\n" + "end;";
    private static final String SQL_BLOCK_EXECUTE_IMMEDIATE_UPDATE = "begin \n" + "declare stmt varchar(100);\n" + "set stmt = 'update   scott123.ttt set name = ''zzz''';\n" + "execute immediate stmt;\n" + "end;";
    private static final String SQL_BLOCK_EXECUTE_IMMEDIATE_TRUNCATE = "begin \n" + "declare stmt varchar(100);\n" + "set stmt = 'truncate scott123.ttt  ';\n" + "execute immediate stmt;\n" + "end;";
    private static final String SQL_BLOCK_UPDATABLE_CURSOR = "BEGIN\n" + "    -- 1. Variables\n" + "    DECLARE v_name  VARCHAR(128);\n" + "    DECLARE v_done  INTEGER DEFAULT 0;\n" + "\n"
            + "    -- 2. Updatable cursor (FOR UPDATE OF lists the columns the cursor may change)\n" + "    DECLARE c_ttt CURSOR FOR\n" + "        SELECT name\n" + "          FROM scott123.ttt\n" + "         WHERE name = p_old_name\n" + "           FOR UPDATE OF name;\n" + "\n"
            + "    -- 3. Handler\n" + "    DECLARE CONTINUE HANDLER FOR NOT FOUND\n" + "        SET v_done = 1;\n" + "\n" + "    -- 4. Executable statements\n" + "    SET p_rows_updated = 0;\n" + "\n" + "    OPEN c_ttt;\n" + "\n" + "    fetch_loop: LOOP\n"
            + "        FETCH c_ttt INTO v_name;\n" + "\n" + "        IF v_done = 1 THEN\n" + "            LEAVE fetch_loop;\n" + "        END IF;\n" + "\n" + "        UPDATE scott123.ttt\n" + "           SET name = p_new_name\n" + "         WHERE CURRENT OF c_ttt;\n" + "\n"
            + "        SET p_rows_updated = p_rows_updated + 1;\n" + "    END LOOP fetch_loop;\n" + "\n" + "    CLOSE c_ttt;\n" + "END;";
    private static final String SQL_CALL = "CALL scott123.update_ttt_name('OLD VALUE', 'NEW VALUE', ?);";
    private static final String SQL_SELECT_PARSE_STATEMENT = "SELECT p.schema, p.name, p.name_type\n" + "  FROM TABLE(QSYS2.PARSE_STATEMENT(\n" + "         'create table scott123.yyx (name varchar(100))',\n" + "         '*SQL', '.', 'APOSTSQL')) AS p\n"
            + " WHERE p.name_type = 'TABLE';";
    private static final String SQL_SELECT_OBJECT_STATISTICS = " select * from table(qsys2.object_statistics('QSYS      ', '*LIB'));";
    private static final String SQL_CACHED = "select * from scott123.cached_verdict;";

    @Test
    void allowsSelectFromTable() {
        assertAllowed(SQL_SELECT_TABLE, row("SCHEMA", null, "SCOTT123", "QUERY", "QUERY"), row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("COLUMN", null, "*", "QUERY", "QUERY"));
    }

    @Test
    void rejectsSelectFromFinalTableInsert() {
        // The statement is a query, but the table is being inserted into rather than read
        assertRejected(SQL_SELECT_FROM_FINAL_TABLE_INSERT, row("SCHEMA", null, "SCOTT123", "INSERT", "QUERY"), row("TABLE", "SCOTT123", "TTT", "INSERT", "QUERY"), row("COLUMN", null, "NAME", "QUERY", "QUERY"));
    }

    @Test
    void allowsSelectFromAllowListedView() {
        assertAllowed(SQL_SELECT_ALLOWED_VIEW, row("SCHEMA", null, "SYSIBMADM", "QUERY", "QUERY"), row("VIEW", "SYSIBMADM", "ENV_SYS_INFO", "QUERY", "QUERY"));
    }

    @Test
    void rejectsCreateTable() {
        assertRejected(SQL_CREATE_TABLE, row("TABLE", "SCOTT123", "YYX", "CREATE", "CREATE"));
    }

    @Test
    void rejectsDropTable() {
        assertRejected(SQL_DROP_TABLE, row("TABLE", "SCOTT123", "TTT", "DROP", "DROP"));
    }

    @Test
    void rejectsDelete() {
        assertRejected(SQL_DELETE, row("TABLE", "SCOTT123", "TTT", "DELETE", "DELETE"));
    }

    @Test
    void rejectsTruncate() {
        assertRejected(SQL_TRUNCATE, row("TABLE", "SCOTT123", "TTT", "TRUNCATE", "TRUNCATE"));
    }

    @Test
    void rejectsUpdate() {
        assertRejected(SQL_UPDATE, row("TABLE", "SCOTT123", "TTT", "UPDATE", "UPDATE"));
    }

    @Test
    void rejectsCompoundStatementThatUpdates() {
        assertRejected(SQL_BLOCK_UPDATE, row("TABLE", "SCOTT123", "TTT", "UPDATE", "COMPOUND"));
    }

    @Test
    void rejectsCompoundStatementWithUpdatableCursor() {
        assertRejected(SQL_BLOCK_UPDATABLE_CURSOR, row("TABLE", "SCOTT123", "TTT", "QUERY", "COMPOUND"), row("TABLE", "SCOTT123", "TTT", "UPDATE", "COMPOUND"));
    }

    @Test
    void rejectsExecuteImmediateUpdateHiddenInStringConstant() {
        // PARSE_STATEMENT does not look inside the string, so it reports nothing and there is no evidence of a query
        assertRejected(SQL_BLOCK_EXECUTE_IMMEDIATE_UPDATE);
    }

    @Test
    void rejectsExecuteImmediateTruncateHiddenInStringConstant() {
        assertRejected(SQL_BLOCK_EXECUTE_IMMEDIATE_TRUNCATE);
    }

    @Test
    void rejectsCallOfProcedure() {
        assertRejected(SQL_CALL, row("PROCEDURE", "SCOTT123", "UPDATE_TTT_NAME", "CALL", "CALL"));
    }

    @Test
    void allowsSelectFromAllowListedFunctionWithCreateTableOnlyInStringConstant() {
        assertAllowed(SQL_SELECT_PARSE_STATEMENT, row("FUNCTION", "QSYS2", "PARSE_STATEMENT", "QUERY", "QUERY"), row("COLUMN", null, "SCHEMA", "QUERY", "QUERY"), row("COLUMN", null, "NAME", "QUERY", "QUERY"), row("COLUMN", null, "NAME_TYPE", "QUERY", "QUERY"));
    }

    @Test
    void allowsSelectFromAllowListedTableFunction() {
        assertAllowed(SQL_SELECT_OBJECT_STATISTICS, row("FUNCTION", "QSYS2", "OBJECT_STATISTICS", "QUERY", "QUERY"));
    }

    @Test
    void rejectsNullAndEmptyStatements() {
        assertRejected(null);
        assertRejected("");
    }

    @Test
    void parsesAStatementOnlyOnceBecauseTheVerdictIsCached() throws SQLException {
        final AtomicInteger prepareCount = new AtomicInteger();
        final Connection conn = newConnection(new String[][] { row("TABLE", "SCOTT123", "CACHED_VERDICT", "QUERY", "QUERY") }, prepareCount);
        final BasicQueryVerifier verifier = new BasicQueryVerifier();
        verifier.verify(conn, SQL_CACHED);
        verifier.verify(conn, SQL_CACHED);
        assertEquals(1, prepareCount.get());
    }

    @Test
    void rejectsStatementThatNamesNoObjects() {
        assertRejected("commit;");
    }

    @Test
    void rejectsAnyStatementWhenOneRowFails() {
        assertRejected("select * from scott123.ttt where name = scott123.some_proc();", row("SCHEMA", null, "SCOTT123", "QUERY", "QUERY"), row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("PROCEDURE", "SCOTT123", "SOME_PROC", "QUERY", "QUERY"));
    }

    @Test
    void rejectsTableThatIsNotOnlyRead() {
        assertRejected("select * from scott123.ttt for update;", row("TABLE", "SCOTT123", "TTT", "UPDATE", "QUERY"));
    }

    @Test
    void rejectsNameTypesThatAreNotData() {
        assertRejected("select * from scott123.some_index;", row("INDEX", "SCOTT123", "SOME_INDEX", "QUERY", "QUERY"));
    }

    @Test
    void allowsVariable() {
        assertAllowed("select scott123.some_var from scott123.ttt;", row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("VARIABLE", "SCOTT123", "SOME_VAR", "QUERY", "QUERY"));
    }

    @Test
    void allowsAllowListedBuiltinFunctionWhatEverTheCase() {
        assertAllowed("select count(*), max(name) from scott123.ttt;", row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("FUNCTION", null, "count", "QUERY", "QUERY"), row("FUNCTION", null, "MAX", "QUERY", "QUERY"));
    }

    @Test
    void rejectsBuiltinFunctionWhenBuiltinsAreDisabled() {
        final String property = "mapepire.bqo.disablebuiltins";
        System.setProperty(property, "true");
        try {
            assertRejected("select upper(name) from scott123.ttt;", row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("FUNCTION", null, "UPPER", "QUERY", "QUERY"));
        } finally {
            System.clearProperty(property);
        }
    }

    @Test
    void rejectsUnqualifiedFunctionThatIsNotABuiltin() {
        assertRejected("select my_func(name) from scott123.ttt;", row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("FUNCTION", null, "MY_FUNC", "QUERY", "QUERY"));
    }

    @Test
    void rejectsQualifiedFunctionNamedLikeABuiltin() {
        assertRejected("select scott123.count(name) from scott123.ttt;", row("TABLE", "SCOTT123", "TTT", "QUERY", "QUERY"), row("FUNCTION", "SCOTT123", "COUNT", "QUERY", "QUERY"));
    }

    @Test
    void rejectsQualifiedFunctionThatIsNotAllowListed() {
        assertRejected("values qsys2.qcmdexc('DLTLIB LIB(SCOTT123)');", row("FUNCTION", "QSYS2", "QCMDEXC", "QUERY", "QUERY"));
    }

    @Test
    void matchesQualifiedFunctionNamesExactlyWithoutFoldingCase() {
        // A user can create a delimited lower-case schema, so it must not be mistaken for the system schema
        assertRejected("select * from table(\"qsys2\".parse_statement('x'));", row("FUNCTION", "qsys2", "PARSE_STATEMENT", "QUERY", "QUERY"));
        assertRejected("select * from table(qsys2.\"parse_statement\"('x'));", row("FUNCTION", "QSYS2", "parse_statement", "QUERY", "QUERY"));
    }

    @Test
    void rejectsAllowListedFunctionInAStatementThatIsNotAQuery() {
        assertRejected("update scott123.ttt set name = upper(name);", row("FUNCTION", null, "UPPER", "UPDATE", "UPDATE"));
    }

    @Test
    void rejectsViewThatIsNotAllowListed() {
        assertRejected("select * from scott123.some_view;", row("VIEW", "SCOTT123", "SOME_VIEW", "QUERY", "QUERY"));
    }

    @Test
    void rejectsUnqualifiedView() {
        assertRejected("select * from env_sys_info;", row("VIEW", null, "ENV_SYS_INFO", "QUERY", "QUERY"));
    }

    @Test
    void matchesViewNamesExactlyWithoutFoldingCase() {
        assertRejected("select * from \"sysibmadm\".env_sys_info;", row("VIEW", "sysibmadm", "ENV_SYS_INFO", "QUERY", "QUERY"));
    }

    @Test
    void rejectsAllowListedViewThatIsNotOnlyRead() {
        assertRejected("insert into sysibmadm.env_sys_info values (1);", row("VIEW", "SYSIBMADM", "ENV_SYS_INFO", "INSERT", "QUERY"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "SET SCHEMA scott123", "set schema scott123", "SET CURRENT SCHEMA scott123", "set   current   schema   scott123", "SET SCHEMA = scott123", "SET SCHEMA=scott123", "  SET SCHEMA scott123  ", "SET SCHEMA \"Scott 123\"", "SET SCHEMA \"A\"\"B\"", "SET SCHEMA 'scott123'",
            "SET SCHEMA 'it''s'", "SET SCHEMA #scott@123$" })
    void allowsSetSchemaWithASingleNameWithoutParsingIt(final String _sql) {
        // No rows are supplied, so a statement that was parsed would be rejected
        assertAllowed(_sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "SET SCHEMA", "SET SCHEMA scott123; DROP TABLE scott123.ttt", "SET SCHEMA scott123 -- comment", "SET SCHEMA scott123.other", "SET SCHEMA scott123 other", "SET SCHEMA UPPER('scott123')", "SET SCHEMA (SELECT 1 FROM sysibm.sysdummy1)", "SET SCHEMA 'a' 'b'",
            "SET SCHEMA \"a\" \"b\"", "SET SCHEMA ''", "SET SCHEMA 'unterminated", "SET SCHEMA scott123 /* comment */" })
    void rejectsSetSchemaThatIsNotASingleName(final String _sql) {
        assertRejected(_sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "VALUES(CURRENT USER)", "values(current user)", "VALUES CURRENT USER", "VALUES ( CURRENT   TIMESTAMP )", "VALUES USER", "VALUES(SESSION_USER)", "VALUES SYSTEM_USER", "VALUES(CURRENT SCHEMA)", "VALUES(CURRENT PATH)", "VALUES CURRENT_PATH",
            "VALUES(CURRENT CLIENT_USERID)", "VALUES(CLIENT USERID)", "VALUES(CURRENT TIMEZONE)", "  VALUES CURRENT DATE  " })
    void allowsValuesOfASingleSpecialRegisterWithoutParsingIt(final String _sql) {
        // No rows are supplied, so a statement that was parsed would be rejected
        assertAllowed(_sql);
    }

    @ParameterizedTest
    @ValueSource(strings = { "VALUES(1)", "VALUES 1", "VALUES(CURRENT USER, 1)", "VALUES(CURRENT USER, CURRENT DATE)", "VALUES(CURRENT_SCHEMA)", "VALUESUSER", "VALUES(CURRENT USER", "VALUES CURRENT USER) ", "VALUES(UPPER(USER))", "VALUES((SELECT 1 FROM sysibm.sysdummy1))",
            "VALUES(CURRENT USER) UNION ALL VALUES(CURRENT DATE)", "VALUES(CURRENT USER); DROP TABLE scott123.ttt" })
    void rejectsValuesThatIsNotASingleSpecialRegister(final String _sql) {
        assertRejected(_sql);
    }

    @Test
    void parsesARejectedStatementOnlyOnceBecauseTheVerdictIsCached() throws SQLException {
        final AtomicInteger prepareCount = new AtomicInteger();
        final Connection conn = newConnection(new String[][] { row("PROCEDURE", "SCOTT123", "CACHED_REJECTION", "CALL", "CALL") }, prepareCount);
        final BasicQueryVerifier verifier = new BasicQueryVerifier();
        assertThrows(SQLException.class, () -> verifier.verify(conn, "call scott123.cached_rejection();"));
        assertThrows(SQLException.class, () -> verifier.verify(conn, "call scott123.cached_rejection();"));
        assertEquals(1, prepareCount.get());
    }

    @Test
    void sharesVerdictsBetweenVerifierInstances() throws SQLException {
        final AtomicInteger prepareCount = new AtomicInteger();
        final Connection conn = newConnection(new String[][] { row("TABLE", "SCOTT123", "SHARED_VERDICT", "QUERY", "QUERY") }, prepareCount);
        new BasicQueryVerifier().verify(conn, "select * from scott123.shared_verdict;");
        new BasicQueryVerifier().verify(conn, "select * from scott123.shared_verdict;");
        assertEquals(1, prepareCount.get());
    }

    private static void assertAllowed(final String _sql, final String[]... _parseStatementRows) {
        assertDoesNotThrow(() -> new BasicQueryVerifier().verify(newConnection(_parseStatementRows, new AtomicInteger()), _sql));
    }

    private static void assertRejected(final String _sql, final String[]... _parseStatementRows) {
        final SQLException e = assertThrows(SQLException.class, () -> new BasicQueryVerifier().verify(newConnection(_parseStatementRows, new AtomicInteger()), _sql));
        assertEquals(SystemConnection.BASIC_QUERY_ONLY_MESSAGE, e.getMessage());
        assertEquals(SystemConnection.SQLSTATE_NOT_AUTHORIZED, e.getSQLState());
        assertEquals(SystemConnection.BASIC_QUERY_ONLY_VENDOR_CODE, e.getErrorCode());
    }

    private static String[] row(final String... _columns) {
        return _columns;
    }

    /**
     * Build a connection whose only supported operation is preparing the PARSE_STATEMENT query, which returns
     * the given rows no matter what statement text is bound to it.
     *
     * @param _rows
     *            the rows to report, each holding the five columns the verifier reads
     * @param _prepareCount
     *            incremented each time a statement is prepared
     * @return the stand-in connection
     */
    private static Connection newConnection(final String[][] _rows, final AtomicInteger _prepareCount) {
        final InvocationHandler resultSetHandler = new InvocationHandler() {
            private int m_nextRow = 0;

            @Override
            public Object invoke(final Object _proxy, final Method _method, final Object[] _args) {
                final String name = _method.getName();
                if ("next".equals(name)) {
                    return Boolean.valueOf(m_nextRow++ < _rows.length);
                }
                if ("getString".equals(name)) {
                    return _rows[m_nextRow - 1][((Integer) _args[0]).intValue() - 1];
                }
                if ("close".equals(name)) {
                    return null;
                }
                throw new UnsupportedOperationException(name);
            }
        };
        final InvocationHandler statementHandler = new InvocationHandler() {
            @Override
            public Object invoke(final Object _proxy, final Method _method, final Object[] _args) {
                final String name = _method.getName();
                if ("setString".equals(name) || "close".equals(name)) {
                    return null;
                }
                if ("executeQuery".equals(name)) {
                    return Proxy.newProxyInstance(BasicQueryVerifierTest.class.getClassLoader(), new Class<?>[] { ResultSet.class }, resultSetHandler);
                }
                throw new UnsupportedOperationException(name);
            }
        };
        return (Connection) Proxy.newProxyInstance(BasicQueryVerifierTest.class.getClassLoader(), new Class<?>[] { Connection.class }, new InvocationHandler() {
            @Override
            public Object invoke(final Object _proxy, final Method _method, final Object[] _args) {
                if ("prepareStatement".equals(_method.getName())) {
                    _prepareCount.incrementAndGet();
                    return Proxy.newProxyInstance(BasicQueryVerifierTest.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, statementHandler);
                }
                throw new UnsupportedOperationException(_method.getName());
            }
        });
    }
}
