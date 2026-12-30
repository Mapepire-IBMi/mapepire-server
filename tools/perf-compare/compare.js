#!/usr/bin/env node
'use strict';
// Comparative load test for two (or more) Mapepire servers, using the mapepire-js client.
// See README.md. Credentials are read from the MP_USER / MP_PASS environment variables only.

const fs = require('fs');
const { SQLJob } = require('@ibm/mapepire-js');
const { renderReport } = require('./report');

// The client logs "Error parsing response" for every empty WebSocket message. Count them instead of
// printing them, so that servers are not penalised for console noise.
let parseErrors = 0;
const origConsoleError = console.error;
console.error = (...a) => {
    if (String(a[0]).startsWith('Error parsing response')) {
        parseErrors++;
        return;
    }
    origConsoleError(...a);
};

function usage(msg) {
    if (msg) {
        origConsoleError('Error: ' + msg + '\n');
    }
    origConsoleError(`Usage: node compare.js --host <host> --ports <portA,portB[,...]> [options]

Required
  --host <host>            IBM i host name
  --ports <a,b[,...]>      Mapepire server ports; the first is the baseline

Options
  --labels <a,b[,...]>     Names for the ports (default: the port numbers)
  --query <name>           Which SQL to run (default generated):
                             generated   a recursive CTE producing --rows rows of about 300 bytes
                             syscolumns  SELECT * FROM QSYS2.SYSCOLUMNS, limited to --rows rows
                             custom      the statement given with --sql
  --sql <statement>        The statement for --query custom (implies --query custom)
  --rows <n>               Rows per query for generated and syscolumns (default 20000)
  --block <n>              Rows per reply block (default 1000)
  --configs <list>         Load shapes as <connections>x<queries in flight per connection>,
                           comma separated (default 1x1,8x1,16x1,32x1,64x1,4x4)
  --queries <n>            Queries per lane in every run (default 2)
  --rounds <n>             Repeats of every configuration, alternating ports (default 2)
  --no-warmup              Skip the warm-up run
  --json <file>            Also write the aggregated results as JSON
  --html <file>            Also write a self-contained HTML report (summary tiles, charts, tables)

Environment
  MP_USER, MP_PASS         Credentials (never passed on the command line)
`);
    process.exit(msg ? 2 : 0);
}

function parseArgs(argv) {
    const o = { configs: '1x1,8x1,16x1,32x1,64x1,4x4', queries: 2, rounds: 2, rows: 20000, block: 1000, query: null, warmup: true };
    for (let i = 0; i < argv.length; i++) {
        const a = argv[i];
        const next = () => {
            if (i + 1 >= argv.length) {
                usage('missing value for ' + a);
            }
            return argv[++i];
        };
        switch (a) {
            case '--host': o.host = next(); break;
            case '--ports': o.ports = next().split(',').map((p) => parseInt(p, 10)); break;
            case '--labels': o.labels = next().split(','); break;
            case '--query': o.query = next(); break;
            case '--sql': o.sql = next(); break;
            case '--rows': o.rows = parseInt(next(), 10); break;
            case '--block': o.block = parseInt(next(), 10); break;
            case '--configs': o.configs = next(); break;
            case '--queries': o.queries = parseInt(next(), 10); break;
            case '--rounds': o.rounds = parseInt(next(), 10); break;
            case '--no-warmup': o.warmup = false; break;
            case '--json': o.json = next(); break;
            case '--html': o.html = next(); break;
            case '-h': case '--help': usage(); break;
            default: usage('unknown option ' + a);
        }
    }
    if (!o.host) { usage('--host is required'); }
    if (!o.ports || o.ports.length < 2 || o.ports.some(isNaN)) { usage('--ports needs at least two port numbers'); }
    if (o.labels && o.labels.length !== o.ports.length) { usage('--labels must have one entry per port'); }
    if (!o.labels) { o.labels = o.ports.map(String); }
    if (!process.env.MP_USER || !process.env.MP_PASS) { usage('set MP_USER and MP_PASS in the environment'); }
    o.configList = o.configs.split(',').map((c) => {
        const m = /^(\d+)x(\d+)$/.exec(c.trim());
        if (!m) { usage('bad config "' + c + '", expected <connections>x<inflight>'); }
        return { conns: parseInt(m[1], 10), inflight: parseInt(m[2], 10) };
    });
    if (!o.query) {
        o.query = o.sql ? 'custom' : 'generated';
    }
    if (o.query === 'custom') {
        if (!o.sql) { usage('--query custom needs --sql'); }
    } else if (o.sql) {
        usage('--sql can only be used with --query custom');
    } else if (o.query === 'generated') {
        o.sql = 'WITH T(N) AS (SELECT 1 FROM SYSIBM.SYSDUMMY1 UNION ALL SELECT N+1 FROM T WHERE N < ' + o.rows + ') '
            + "SELECT N, CHAR(N) C1, REPEAT('abcdefghij', 10) C2, REPEAT('x', 50) C3, N * 1.5 D1, CURRENT TIMESTAMP TS FROM T";
    } else if (o.query === 'syscolumns') {
        o.sql = 'SELECT * FROM QSYS2.SYSCOLUMNS FETCH FIRST ' + o.rows + ' ROWS ONLY';
    } else {
        usage('unknown query "' + o.query + '", expected generated, syscolumns or custom');
    }
    return o;
}

function server(o, port) {
    return { host: o.host, port, user: process.env.MP_USER, password: process.env.MP_PASS, rejectUnauthorized: false };
}

/** Run one query to completion, paging with fetchMore. */
async function runQuery(o, job, sizeProbe) {
    const t0 = process.hrtime.bigint();
    const query = job.query(o.sql);
    let res = await query.execute(o.block);
    let rows = 0;
    let bytes = 0;
    for (;;) {
        if (!res.success) {
            throw new Error('query failed: ' + res.error);
        }
        const data = res.data || [];
        rows += data.length;
        if (sizeProbe) {
            bytes += JSON.stringify(data).length;
        }
        if (res.is_done) {
            break;
        }
        res = await query.fetchMore(o.block);
    }
    await query.close();
    return { ms: Number(process.hrtime.bigint() - t0) / 1e6, rows, bytes };
}

async function runOnce(o, port, cfg, queriesPerLane) {
    const jobs = [];
    try {
        for (let i = 0; i < cfg.conns; i++) {
            const job = new SQLJob();
            await job.connect(server(o, port));
            jobs.push(job);
        }
        const results = [];
        const wall0 = process.hrtime.bigint();
        await Promise.all(jobs.map((j) => Promise.all(Array.from({ length: cfg.inflight }, async () => {
            for (let q = 0; q < queriesPerLane; q++) {
                results.push(await runQuery(o, j, false));
            }
        }))));
        const wallSec = Number(process.hrtime.bigint() - wall0) / 1e9;
        const lat = results.map((r) => r.ms).sort((a, b) => a - b);
        const pct = (p) => lat[Math.min(lat.length - 1, Math.floor(p * lat.length))];
        const totRows = results.reduce((a, r) => a + r.rows, 0);
        return { wallSec, rowsPerSec: totRows / wallSec, p50: pct(0.5), p95: pct(0.95), max: lat[lat.length - 1], rowCounts: results.map((r) => r.rows) };
    } finally {
        await Promise.all(jobs.map((j) => j.close().catch(() => undefined)));
    }
}

const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const fmt = (n) => Math.round(n).toLocaleString('en-US');

async function main() {
    const o = parseArgs(process.argv.slice(2));
    console.log('Query: ' + o.sql);
    console.log('Servers: ' + o.labels.map((l, i) => l + '=' + o.host + ':' + o.ports[i]).join('  '));

    // Size probe on the baseline server: establishes the expected row count and the reply size.
    const probeJob = new SQLJob();
    await probeJob.connect(server(o, o.ports[0]));
    const probe = await runQuery(o, probeJob, true);
    await probeJob.close();
    const expectedRows = probe.rows;
    console.log('Probe: ' + fmt(expectedRows) + ' rows, ' + fmt(probe.bytes / Math.max(1, expectedRows)) + ' bytes/row as JSON data, '
        + fmt(probe.bytes / Math.max(1, Math.ceil(expectedRows / o.block)) / 1024) + ' KB per ' + o.block + '-row block, probe took ' + fmt(probe.ms) + ' ms');

    if (o.warmup) {
        for (const port of o.ports) {
            await runOnce(o, port, { conns: 2, inflight: 1 }, 1);
        }
        console.log('Warm-up done');
    }

    const summary = [];
    for (const cfg of o.configList) {
        const runs = o.ports.map(() => []);
        for (let r = 0; r < o.rounds; r++) {
            for (let p = 0; p < o.ports.length; p++) {
                const res = await runOnce(o, o.ports[p], cfg, o.queries);
                res.rowsOk = res.rowCounts.every((n) => n === expectedRows);
                runs[p].push(res);
            }
        }
        const row = { conns: cfg.conns, inflight: cfg.inflight, servers: o.ports.map((port, p) => ({
            label: o.labels[p], port,
            rowsPerSec: mean(runs[p].map((x) => x.rowsPerSec)), p50: mean(runs[p].map((x) => x.p50)), p95: mean(runs[p].map((x) => x.p95)),
            wallSec: mean(runs[p].map((x) => x.wallSec)), rowsOk: runs[p].every((x) => x.rowsOk)
        })) };
        summary.push(row);
        const base = row.servers[0];
        console.log('\n== ' + cfg.conns + ' connection(s) x ' + cfg.inflight + ' query lane(s), ' + (cfg.conns * cfg.inflight * o.queries) + ' queries, mean of ' + o.rounds + ' round(s)');
        for (const s of row.servers) {
            console.log('  ' + s.label.padEnd(10) + fmt(s.rowsPerSec).padStart(10) + ' rows/s  p50 ' + fmt(s.p50).padStart(7) + ' ms  p95 ' + fmt(s.p95).padStart(7)
                + ' ms  wall ' + s.wallSec.toFixed(1).padStart(5) + ' s' + (s.rowsOk ? '' : '  ROW COUNT MISMATCH')
                + (s === base ? '' : '  speedup x' + (s.rowsPerSec / base.rowsPerSec).toFixed(2) + ', p50 ' + Math.round((s.p50 / base.p50 - 1) * 100) + '%'));
        }
    }
    console.log('\nEmpty-message parse errors counted (suppressed): ' + parseErrors);
    const results = {
        generatedAt: new Date().toISOString(), host: o.host, query: o.query, sql: o.sql, block: o.block, queriesPerLane: o.queries, rounds: o.rounds,
        expectedRows, bytesPerRow: probe.bytes / Math.max(1, expectedRows), emptyMessages: parseErrors, summary
    };
    if (o.json) {
        fs.writeFileSync(o.json, JSON.stringify(results, null, 2));
        console.log('Wrote ' + o.json);
    }
    if (o.html) {
        fs.writeFileSync(o.html, renderReport(results));
        console.log('Wrote ' + o.html);
    }
    process.exit(0);
}

main().catch((e) => {
    origConsoleError('ERROR', e && e.message ? e.message : e);
    process.exit(1);
});
