# Basic query only mode

In basic query only mode, a Mapepire connection can read data but cannot change it. Every SQL statement
is checked before it runs. Statements that are not plain read queries are rejected. This page explains
when the mode applies, what you can and cannot run, and what to expect when a statement is rejected.

## When a connection is in basic query only mode

A connection is in basic query only mode if **any** of the following is true:

| Who sets it | How |
|---|---|
| The server administrator, for every connection | The server is started with `--bqo` (or `-bqo`, `--basic-queries-only`, `--basic-only`), or with the Java system property `mapepire.basiconly=true`. In this mode the server listens on port **8077** instead of 8076 by default. |
| The server administrator, for some users or addresses | The connection rule that matches your user profile and IP address is `allowbasiconly`. Rules come from the IP rules file (`/QOpenSys/etc/mapepire/iprules.conf`) or the `QAIE.IPRULES` governance table. For Kerberos sign-ons, the rule for the IBM i user profile that your principal maps to also applies. |
| You, the client | Your connection's JDBC properties include `access=read only`. |

## What you can run

Only **query** statements, such as `SELECT`, are accepted. Within a query, you
can use the following.

### Tables and columns

You can read any table or column you are authorized to, in any schema or library.

### Built-in SQL functions

You can use the standard Db2 for i built-in functions, such as `UPPER`, `SUBSTR`, `COUNT`, `SUM`,
`COALESCE`, `TIMESTAMP_FORMAT`, `JSON_TABLE` and `REGEXP_REPLACE`, as long as you call them **without** a
schema name. For example, `UPPER(NAME)` is accepted, but `SYSIBM.UPPER(NAME)` is rejected.

A few built-ins are never allowed, because they can have side effects even on a read-only connection:

- the HTTP functions (`HTTP_GET`, `HTTP_POST` and the others, including their `_VERBOSE` forms), which
  can send data to other systems;
- `MQSEND` and the `MQRECEIVE` functions, which write messages to or remove them from a queue. The
  `MQREAD` functions, which only look at messages, are allowed.

Your administrator can turn off built-in functions entirely by starting the server with the Java system
property `mapepire.bqo.disablebuiltins=true`. A query that calls any built-in function is then rejected.
This does not affect the IBM i services described below.

### IBM i services

You can use a selected set of the read-only IBM i services in `QSYS2`, `SYSTOOLS` and `SYSIBMADM`. They
cover:

- **Jobs and work management:** active jobs, job details, job logs, job queues, subsystems, memory
  pools, locks, open files and system status.
- **Objects and libraries:** object statistics, library information, the library list, programs, service
  programs, commands, data areas, data queues, user spaces and user indexes.
- **The IFS:** reading stream files, file and directory statistics, locks and authorities, and comparing
  directory trees.
- **Journals:** journal and receiver information, journaled objects, and journal entries.
- **Messages:** message queues, message files, the history log and the reply list.
- **Spooled files:** output queues, spooled file information and spooled file contents.
- **Products and PTFs:** installed products, licenses, PTFs, PTF groups, and PTF and CVE currency checks.
- **Security information:** user profiles, group profiles, object ownership and authorities, function
  usage, authorization lists, certificates and security system values.
- **Configuration, network and storage:** hardware resources, TCP/IP and NETSTAT information, server
  configuration, ASPs, disks and system limits.
- **The SQL catalog:** `QSYS2.SYSTABLES`, `SYSCOLUMNS`, `SYSSCHEMAS`, `SYSROUTINES` and `SYSVIEWS`, and the
  `QSYS2.PARSE_STATEMENT` table function.

Services that create, change or delete anything are not available. Examples are `QSYS2.QCMDEXC`, the
`IFS_WRITE` procedures, `SEND_DATA_QUEUE`, `RECEIVE_DATA_QUEUE`, `SYSTOOLS.SEND_EMAIL`, `END_JOBS`, and
every service that changes configuration or security settings. `QSYS2.CHECK_PASSWORD` and
`QSYS2.CHECK_TOTP` are also not available, because a failed check can count as an invalid sign-on attempt.

Some of the allowed services contact other systems while they run: `QSYS2.DNS_LOOKUP`,
`QSYS2.DNS_LOOKUP_IP`, `SYSTOOLS.PING`, and the SYSTOOLS PTF and CVE currency services, which fetch data
from IBM.

To use a service, follow these rules:

- **Always qualify it with its schema**, for example `TABLE(QSYS2.ACTIVE_JOB_INFO())` or
  `SELECT * FROM QSYS2.USER_INFO`. An unqualified call such as `TABLE(ACTIVE_JOB_INFO())` is rejected,
  even if the schema is on your SQL path.
- **Write the names as ordinary identifiers** (`qsys2.active_job_info` or `QSYS2.ACTIVE_JOB_INFO`). Do not
  put them in double quotes in lower case (`"qsys2"`), because that names a different schema.

### Views

You can read only the views that are on the IBM i services list above. Queries on other views, including
views in your own libraries, are rejected. To read that data, query the underlying tables directly.

### Procedures

No procedures are currently allowed, so every `CALL` statement is rejected.

### Setting the default schema

You can run `SET SCHEMA` to change the default schema, for example `SET SCHEMA MYLIB`,
`SET SCHEMA = MYLIB` or `SET SCHEMA 'MYLIB'`. The operand must be a single name or string constant.
`SET CURRENT SCHEMA` and every other `SET` statement are rejected.

### Reading a special register

You can read a single special register with `VALUES(<register>)` or `VALUES <register>`, for example
`VALUES(CURRENT USER)`, `VALUES CURRENT TIMESTAMP` or `VALUES CLIENT APPLNAME`. Every special register
listed in [Special registers in SQL statements](https://www.ibm.com/docs/en/i/7.4.0?topic=statement-special-registers-in-sql-statements)
is accepted, in any of its documented spellings. Only one register can be read this way; any other
`VALUES` statement goes through the normal check.

## Your authority still applies

Basic query only mode only narrows what you can run. It never gives you more authority. Every table,
view and service still needs your user profile's normal IBM i authority. Many services return fewer
rows, or leave some columns empty, unless you have special authorities such as `*JOBCTL`, `*IOSYSCFG`,
`*SECADM` or `*ALLOBJ`, or the matching function usage. The IBM documentation for each service lists
what it needs.

## Requests that are always rejected

These Mapepire requests are rejected in basic query only mode, whatever their content:

- running CL commands (`cl` and `rccl`);
- `dove` (Visual Explain).

For prepared statements (`prepare_sql` and `prepare_sql_execute`), the statement is checked once, when
it is prepared. Executing it again later is not checked again.

## When a statement is rejected

A rejected statement does not run. You receive an SQL error with:

- message: `Only basic queries are allowed`
- SQLSTATE: `42505`
- SQL code: `-99999`

If Db2 cannot parse the statement at all, you receive Db2's own syntax error instead.

## Examples

| Statement | Result | Why |
|---|---|---|
| `SELECT NAME, CITY FROM MYLIB.CUSTOMERS WHERE ID = 5` | Allowed | A query that only reads a table |
| `SELECT UPPER(NAME), COUNT(*) FROM MYLIB.CUSTOMERS GROUP BY NAME` | Allowed | Unqualified built-in functions |
| `SELECT * FROM TABLE(QSYS2.ACTIVE_JOB_INFO())` | Allowed | An allowed IBM i service, qualified with its schema |
| `SELECT * FROM QSYS2.USER_INFO_BASIC` | Allowed | An allowed IBM i service view |
| `SELECT * FROM TABLE(ACTIVE_JOB_INFO())` | Rejected | The service is not qualified with its schema |
| `SELECT * FROM MYLIB.CUSTOMER_VIEW` | Rejected | A view that is not on the allowed list |
| `SELECT MYLIB.MYFUNC(NAME) FROM MYLIB.CUSTOMERS` | Rejected | A user-defined function |
| `SELECT HTTP_GET('https://example.com', '') FROM SYSIBM.SYSDUMMY1` | Rejected | HTTP functions are never allowed |
| `SELECT QSYS2.QCMDEXC('DLTLIB MYLIB') FROM SYSIBM.SYSDUMMY1` | Rejected | Runs a command |
| `UPDATE MYLIB.CUSTOMERS SET CITY = 'X'` | Rejected | Not a query |
| `CALL MYLIB.MYPROC()` | Rejected | No procedures are allowed |
| `SET SCHEMA MYLIB` | Allowed | Sets the default schema |
| `VALUES(CURRENT USER)` | Allowed | Reads one special register |
| `COMMIT` | Rejected | Not a query |

## A second line of defence

The statement check is not the only protection. In basic query only mode, the database connection
itself is read-only, so Db2 refuses any change to data even if a statement got past the check.
