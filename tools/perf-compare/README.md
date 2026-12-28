# perf-compare

Comparative load test for two or more Mapepire server instances (for example a released build and a
build of a feature branch), using the [mapepire-js](https://www.npmjs.com/package/@ibm/mapepire-js)
client. It drives concurrent queries that return large result sets, alternating between the servers so
that drift on a shared system affects them equally, and reports throughput and latency side by side.

## Setup

```bash
cd tools/perf-compare
npm install
```

## Usage

Credentials come from the environment only; they are never accepted on the command line or written
anywhere.

```powershell
$env:MP_USER = 'myuser'
$env:MP_PASS = 'mypassword'
node compare.js --host myibmi.example.com --ports 8076,9280 --labels old,new
```

The first port is the baseline; speedups are reported relative to it. Both servers are expected to be
TLS WebSocket servers; the certificate is not verified.

| Option | Meaning |
|---|---|
| `--host` | IBM i host name (required) |
| `--ports a,b[,...]` | Mapepire server ports (required, at least two) |
| `--labels a,b[,...]` | Display names for the ports |
| `--query generated` | Default. A recursive CTE producing `--rows` rows of about 300 bytes. No tables are read |
| `--query syscolumns` | `SELECT * FROM QSYS2.SYSCOLUMNS FETCH FIRST <rows> ROWS ONLY` (about 940 bytes per row) |
| `--query custom` | The statement given with `--sql` |
| `--sql "<statement>"` | The statement for `--query custom`; giving it alone implies `--query custom` |
| `--rows n` | Rows per query for `generated` and `syscolumns` (default 20000) |
| `--block n` | Rows per reply block (default 1000) |
| `--configs 1x1,8x1,4x4` | Load shapes, `<connections>x<queries in flight per connection>` (default `1x1,8x1,16x1,32x1,64x1,4x4`) |
| `--queries n` | Queries each lane runs in every run (default 2) |
| `--rounds n` | Repeats of every configuration, alternating servers (default 2) |
| `--no-warmup` | Skip the warm-up run |
| `--json file` | Also write the aggregated results as JSON |

## What it does

1. Runs the query once against the first server as a probe, to learn the row count and the reply size.
2. Runs a short warm-up against each server.
3. For every load shape and round, opens the connections, runs the lanes concurrently (each query
   pages with `execute` then `fetchMore` until `is_done`), and records rows per second and per-query
   latency (p50, p95).
4. Prints the mean over the rounds for each server and the speedup against the baseline. Every query
   must return the same row count as the probe, otherwise the line is flagged `ROW COUNT MISMATCH`.

## Notes

- Keep the query deterministic. A query whose row count changes between runs will be flagged.
- Use modest load on shared systems. Each connection is a separate JDBC job on the server, and
  `16x1` or `4x4` means 16 concurrent queries.
- The client logs "Error parsing response" for empty WebSocket messages. The tool counts them and
  prints the total instead; a non-zero count on one server means it sends empty messages after replies.
- Only client-side rows and latency are measured. Server heap and GC need `-verbose:gc` on the server.
