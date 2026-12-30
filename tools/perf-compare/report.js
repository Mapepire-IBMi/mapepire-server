#!/usr/bin/env node
'use strict';
// Renders the results of compare.js as a single self-contained HTML file with summary tiles, bar charts
// (inline SVG) and tables. Everything in the report is computed from the results with plain code; there
// is no network access and no generated prose beyond fixed sentence templates.
//
// Use it from compare.js (--html <file>), or on a results file written with --json:
//   node report.js results.json report.html

const fs = require('fs');

const COLORS = ['#9aa4b2', '#3b82d4', '#7c5cd8', '#2f9e6e', '#d9822b', '#c2456b'];
const CHART_LEFT = 150;
const CHART_BAR_MAX = 460;
const CHART_WIDTH = 720;
const BAR_H = 16;
const BAR_PITCH = 20;

const esc = (s) => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
const fmt = (n) => Math.round(n).toLocaleString('en-US');
const x2 = (n) => n.toFixed(2) + 'x';
const pct = (n) => (n > 0 ? '+' : '') + Math.round(n) + '%';

function loadLabel(c) {
    return c.inflight === 1 ? c.conns + (c.conns === 1 ? ' connection' : ' connections') : c.conns + ' connections x ' + c.inflight + ' queries';
}

function chartLabel(c) {
    return c.inflight === 1 ? c.conns + (c.conns === 1 ? ' connection' : ' connections') : c.conns + ' conns x ' + c.inflight + ' queries';
}

/** Horizontal grouped bar chart. groups: [{label, values: [n per series]}]. */
function barChart(aria, series, groups, valueFmt, refLine) {
    const max = Math.max(refLine || 0, ...groups.map((g) => Math.max(...g.values)));
    const px = (v) => (max > 0 ? Math.max(v > 0 ? 1 : 0, Math.round((v / max) * CHART_BAR_MAX * 10) / 10) : 0);
    const groupH = series.length * BAR_PITCH + 16;
    const plotBottom = 10 + groups.length * groupH;
    const height = plotBottom + (refLine ? 24 : 4);
    let labels = '';
    let bars = '';
    groups.forEach((g, i) => {
        const top = 10 + i * groupH;
        labels += '<text x="0" y="' + (top + 14) + '">' + esc(g.label) + '</text>\n';
        g.values.forEach((v, j) => {
            const y = top + j * BAR_PITCH;
            const w = px(v);
            bars += '<rect x="' + CHART_LEFT + '" y="' + y + '" width="' + w + '" height="' + BAR_H + '" fill="' + series[j].color + '"></rect>'
                + '<text x="' + (CHART_LEFT + w + 6) + '" y="' + (y + 12) + '">' + valueFmt(v) + '</text>\n';
        });
    });
    let axis = '<line x1="' + CHART_LEFT + '" y1="4" x2="' + CHART_LEFT + '" y2="' + plotBottom + '"></line>';
    let refText = '';
    if (refLine) {
        const rx = Math.round(CHART_LEFT + (refLine / max) * CHART_BAR_MAX);
        axis += '<line x1="' + rx + '" y1="4" x2="' + rx + '" y2="' + plotBottom + '"></line>';
        refText = '<text x="' + rx + '" y="' + (plotBottom + 14) + '" text-anchor="middle">1x (no change)</text>\n';
    }
    const legend = series.map((s) => '<span class="sw" style="background:' + s.color + '"></span>' + esc(s.label)).join('');
    return '<div class="chart">\n<div class="legend">' + legend + '</div>\n'
        + '<svg width="' + CHART_WIDTH + '" height="' + height + '" viewBox="0 0 ' + CHART_WIDTH + ' ' + height + '" role="img" aria-label="' + esc(aria) + '">\n'
        + '<g font-size="12" fill="#1f2328">\n' + labels + '</g>\n'
        + '<g stroke="#e5e7eb">' + axis + '</g>\n'
        + '<g font-size="11.5" fill="#57606a">\n' + refText + bars + '</g>\n</svg>\n</div>\n';
}

function table(headers, rows) {
    return '<table>\n<tr>' + headers.map((h) => '<th>' + esc(h) + '</th>').join('') + '</tr>\n'
        + rows.map((r) => '<tr>' + r.map((c) => '<td>' + c + '</td>').join('') + '</tr>').join('\n') + '\n</table>\n';
}

function tile(value, label, bad) {
    return '<div class="card"><div class="n' + (bad ? ' bad' : '') + '">' + esc(value) + '</div><div class="l">' + esc(label) + '</div></div>\n';
}

function renderReport(data) {
    const rows = data.summary;
    if (!rows || rows.length === 0) {
        throw new Error('no results to report');
    }
    const servers = rows[0].servers.map((s, i) => ({ label: s.label, port: s.port, color: COLORS[i % COLORS.length] }));
    const baseName = servers[0].label;
    const others = servers.slice(1).map((s, k) => ({ ...s, idx: k + 1 }));
    const serverSeries = servers.map((s) => ({ label: s.label + ' (' + s.port + ')', color: s.color }));
    const bad = (cell) => (cell.rowsOk ? '' : ' <span class="warn" title="row count differed from the probe">!</span>');
    const speedup = (row, i) => row.servers[i].rowsPerSec / row.servers[0].rowsPerSec;
    const p50Change = (row, i) => (row.servers[i].p50 / row.servers[0].p50 - 1) * 100;

    // Summary tiles, per non-baseline server.
    let tiles = '';
    for (const s of others) {
        let bestUp = rows[0];
        let bestCut = rows[0];
        let peak = rows[0];
        for (const r of rows) {
            if (speedup(r, s.idx) > speedup(bestUp, s.idx)) { bestUp = r; }
            if (p50Change(r, s.idx) < p50Change(bestCut, s.idx)) { bestCut = r; }
            if (r.servers[s.idx].rowsPerSec > peak.servers[s.idx].rowsPerSec) { peak = r; }
        }
        tiles += tile(speedup(bestUp, s.idx).toFixed(1) + 'x', s.label + ': peak throughput gain over ' + baseName + ' (' + chartLabel(bestUp) + ')', speedup(bestUp, s.idx) < 1);
        tiles += tile(pct(p50Change(bestCut, s.idx)), s.label + ': best median latency change vs ' + baseName + ' (' + chartLabel(bestCut) + ')', p50Change(bestCut, s.idx) > 0);
        tiles += tile(fmt(peak.servers[s.idx].rowsPerSec), s.label + ': peak rows/s (' + baseName + ' peak ' + fmt(Math.max(...rows.map((r) => r.servers[0].rowsPerSec))) + ')', false);
    }

    // Summary sentences, fixed templates filled with computed numbers.
    let summary = '';
    for (const s of others) {
        const ups = rows.map((r) => speedup(r, s.idx));
        const faster = ups.filter((u) => u > 1).length;
        const lower = rows.filter((r) => p50Change(r, s.idx) < 0).length;
        summary += '<p><strong>' + esc(s.label) + '</strong> against <strong>' + esc(baseName) + '</strong>: throughput was higher in ' + faster + ' of ' + rows.length
            + ' load shapes (speedup ' + x2(Math.min(...ups)) + ' to ' + x2(Math.max(...ups)) + '), and median latency was lower in ' + lower + ' of ' + rows.length + '.</p>\n';
        const single = rows.find((r) => r.conns === 1 && r.inflight === 1);
        if (single) {
            summary += '<p class="muted">With a single connection and a single query, the throughput of ' + esc(s.label) + ' was ' + x2(speedup(single, s.idx)) + ' that of ' + esc(baseName) + '.</p>\n';
        }
    }
    const mismatched = rows.some((r) => r.servers.some((s) => !s.rowsOk));
    if (mismatched) {
        summary += '<div class="note warnbox"><strong>Row count mismatch.</strong> At least one run returned a different number of rows than the probe query (marked with !). '
            + 'Throughput for those runs is not comparable.</div>\n';
    }

    // Charts.
    const loadGroups = (valueOf) => rows.map((r) => ({ label: chartLabel(r), values: r.servers.map((s, i) => valueOf(r, i)) }));
    const throughputChart = barChart('Throughput in rows per second', serverSeries, loadGroups((r, i) => r.servers[i].rowsPerSec), fmt);
    const latencyChart = barChart('Median query latency in milliseconds', serverSeries, loadGroups((r, i) => r.servers[i].p50), fmt);
    const speedupChart = barChart('Throughput speedup over ' + baseName,
        others.map((s) => ({ label: s.label, color: s.color })),
        rows.map((r) => ({ label: chartLabel(r), values: others.map((s) => speedup(r, s.idx)) })), x2, 1);

    // Tables.
    const queriesIn = (r) => r.conns * r.inflight * data.queriesPerLane;
    const tpTable = table(['Load'].concat(servers.map((s) => s.label + ' rows/s'), others.map((s) => s.label + ' speedup')),
        rows.map((r) => [esc(loadLabel(r))].concat(r.servers.map((s) => fmt(s.rowsPerSec) + bad(s)), others.map((s) => x2(speedup(r, s.idx))))));
    const latTable = table(['Load'].concat(servers.map((s) => s.label + ' p50 ms'), servers.map((s) => s.label + ' p95 ms'), others.map((s) => s.label + ' p50 change')),
        rows.map((r) => [esc(loadLabel(r))].concat(r.servers.map((s) => fmt(s.p50)), r.servers.map((s) => fmt(s.p95)), others.map((s) => pct(p50Change(r, s.idx))))));
    const wallTable = table(['Wall time for the whole run'].concat(servers.map((s) => s.label)),
        rows.map((r) => [esc(loadLabel(r)) + ' (' + queriesIn(r) + ' queries)'].concat(r.servers.map((s) => s.wallSec.toFixed(1) + ' s'))));

    const generated = data.generatedAt ? new Date(data.generatedAt).toISOString().replace('T', ' ').replace(/\.\d+Z$/, ' UTC') : '';
    const probeLine = data.expectedRows
        ? 'Each query returned ' + fmt(data.expectedRows) + ' rows of about ' + fmt(data.bytesPerRow) + ' bytes each as JSON data, paged in blocks of ' + fmt(data.block) + ' rows.'
        : '';
    const notes = [
        'Every configuration ran ' + data.rounds + ' time(s), alternating between the servers; values are the mean of the rounds. Each connection lane ran ' + data.queriesPerLane + ' queries.',
        'Only the client-side row rate and per-query latency were measured. Server heap and garbage collection were not captured.',
        'Results come from one client machine over a network, usually against a shared system. Other load and the network path affect the absolute numbers.'
    ];
    if (data.rounds < 3) {
        notes.push('Fewer than three rounds per configuration is a small sample; treat small differences as noise.');
    }
    if (data.emptyMessages) {
        notes.push('The client received ' + fmt(data.emptyMessages) + ' empty WebSocket messages during the whole run (not attributed to a server). A server that sends an empty message after each reply pays a cost for it.');
    }

    return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<title>Mapepire performance comparison</title>
<style>
body{margin:0;background:#ffffff;color:#1f2328;font-family:-apple-system,"Segoe UI",system-ui,sans-serif;font-size:14.5px;line-height:1.6}
main{max-width:860px;margin:0 auto;padding:40px 20px 24px}
h1{font-size:26px;margin:0 0 4px}
h2{font-size:18px;margin:34px 0 10px;padding-bottom:6px;border-bottom:1px solid #e5e7eb}
h3{font-size:15px;margin:22px 0 6px}
p{margin:8px 0}
.sub{color:#57606a;margin:0 0 20px}
.cards{display:flex;flex-wrap:wrap;gap:12px;margin:18px 0}
.card{flex:1 1 220px;background:#f7f8fa;border:1px solid #e5e7eb;border-radius:6px;padding:12px 14px}
.card .n{font-size:26px;font-weight:600;color:#3b82d4;line-height:1.2}
.card .n.bad{color:#c0392b}
.card .l{color:#57606a;font-size:12.5px}
table{width:100%;border-collapse:collapse;margin:10px 0;font-size:13.5px}
th,td{padding:7px 9px;border-bottom:1px solid #e5e7eb;text-align:right}
th:first-child,td:first-child{text-align:left}
th{background:#f7f8fa;font-weight:600}
.chart{background:#f7f8fa;border:1px solid #e5e7eb;border-radius:6px;padding:12px 8px 14px;margin:10px 0;overflow:visible}
.chart svg{display:block;max-width:100%;height:auto;overflow:visible}
.legend{font-size:12.5px;color:#57606a;margin:0 0 6px 8px}
.sw{display:inline-block;width:10px;height:10px;margin:0 4px 0 12px;vertical-align:baseline}
.sw:first-child{margin-left:0}
.note{background:#f7f8fa;border-left:3px solid #7c5cd8;padding:8px 12px;margin:12px 0}
.warnbox{border-left-color:#c0392b}
.warn{color:#c0392b;font-weight:700}
.muted{color:#57606a}
pre{background:#f7f8fa;border:1px solid #e5e7eb;border-radius:6px;padding:10px 12px;overflow-x:auto;font-size:12.5px;line-height:1.5;margin:10px 0;white-space:pre-wrap;word-break:break-word}
ul{padding-left:20px;margin:8px 0}
li{margin:4px 0}
code{background:#f7f8fa;border:1px solid #e5e7eb;border-radius:3px;padding:0 4px;font-size:13px}
pre code{background:none;border:none;padding:0}
</style>
</head>
<body>
<main>
<h1>Mapepire performance comparison</h1>
<p class="sub">${esc(servers.map((s) => s.label + ' (port ' + s.port + ')').join(' vs '))} on ${esc(data.host)}, driven by the mapepire-js client under concurrent load. ${esc(baseName)} is the baseline.${generated ? ' Generated ' + esc(generated) + '.' : ''}</p>

<div class="cards">
${tiles}</div>

<h2>Summary</h2>
${summary}
<h2>Query</h2>
<pre><code>${esc(data.sql)}</code></pre>
<p>${esc(probeLine)}</p>

<h2>Throughput</h2>
<h3>Rows per second (higher is better)</h3>
${throughputChart}${tpTable}
<h3>Speedup over ${esc(baseName)}</h3>
${speedupChart}
<h2>Latency</h2>
<h3>Median query latency, milliseconds (lower is better)</h3>
${latencyChart}${latTable}
<h2>Wall time</h2>
${wallTable}
<h2>Notes</h2>
<ul>
${notes.map((n) => '<li>' + esc(n) + '</li>').join('\n')}
</ul>

<p style="text-align:center;color:#57606a;font-size:12px;border-top:1px solid #e5e7eb;margin-top:32px;padding-top:12px">Generated by tools/perf-compare</p>
</main>
</body>
</html>
`;
}

module.exports = { renderReport };

if (require.main === module) {
    const [input, output] = process.argv.slice(2);
    if (!input || !output) {
        console.error('Usage: node report.js <results.json> <report.html>');
        process.exit(2);
    }
    fs.writeFileSync(output, renderReport(JSON.parse(fs.readFileSync(input, 'utf8'))));
    console.log('Wrote ' + output);
}
