import { spawn } from 'node:child_process';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';

const BASE = process.env.BASE ?? 'http://127.0.0.1:8089';
const USER = process.env.PERF_USER;
const PASS = process.env.PERF_PASS;
const ROUNDS = (process.env.ROUNDS ?? '50,100').split(',').map(Number);
const SECONDS = Number(process.env.DURATION ?? 30);
const WARMUP = Number(process.env.WARMUP ?? 0);
const PAUSE = Number(process.env.PAUSE ?? 250);
const OUT = resolve(process.env.OUT ?? 'results');
const JMETER = process.env.JMETER ?? 'D:/jmeter/apache-jmeter-5.6.3/bin/jmeter.bat';
const PLAN = resolve(process.env.PLAN ?? 'b-p01.jmx');

const SCENARIOS = [
  { key: 'search', prop: 'searchThreads', label: '检索 SUV', threshold: 500 },
  { key: 'calendar', prop: 'calendarThreads', label: '日历 30 天', threshold: 500 },
  { key: 'quote', prop: 'quoteThreads', label: '七日试算', threshold: 300 }
];

if (!USER || !PASS) {
  console.error('缺少 PERF_USER / PERF_PASS');
  process.exit(2);
}

const iso = d => d.toISOString().slice(0, 10);
const today = new Date();
const monday = new Date(today);
monday.setDate(today.getDate() + ((8 - today.getDay()) % 7 || 7));
const weekEnd = new Date(monday);
weekEnd.setDate(monday.getDate() + 7);
const monthEnd = new Date(today);
monthEnd.setDate(today.getDate() + 30);

async function json(url, init) {
  const res = await fetch(url, init);
  return { status: res.status, body: await res.json().catch(() => null) };
}

const login = await json(`${BASE}/api/v1/auth/login`, {
  method: 'POST',
  headers: { 'content-type': 'application/json' },
  body: JSON.stringify({ username: USER, password: PASS })
});
if (login.status !== 200) throw new Error(`登录失败 ${login.status}`);
const token = login.body.data.accessToken;
const auth = { authorization: `Bearer ${token}` };

const pick = await json(`${BASE}/api/v1/vehicles?size=1`, { headers: auth });
const vehicleId = pick.body?.data?.items?.[0]?.id;
if (!vehicleId) throw new Error('检索不到可用车辆，先运行 b-seed-p01.mjs');

const probes = {
  search: await json(`${BASE}/api/v1/vehicles?category=SUV&startDate=${iso(today)}&endDate=${iso(monthEnd)}&size=20`, { headers: auth }),
  calendar: await json(`${BASE}/api/v1/vehicles/${vehicleId}/calendar?startDate=${iso(today)}&endDate=${iso(monthEnd)}`, { headers: auth }),
  quote: await json(`${BASE}/api/v1/quotes`, {
    method: 'POST',
    headers: { ...auth, 'content-type': 'application/json' },
    body: JSON.stringify({ vehicleId, startDate: iso(monday), endDate: iso(weekEnd) })
  })
};

const verify = {
  search: probes.search.status === 200 && (probes.search.body?.data?.total ?? 0) >= 1,
  calendar: probes.calendar.status === 200 && probes.calendar.body?.data?.length === 30,
  quote: probes.quote.status === 200 && probes.quote.body?.data?.total != null
    && typeof probes.quote.body?.data?.quoteFingerprint === 'string'
};
if (!Object.values(verify).every(Boolean)) {
  console.error(`功能核对未通过：${JSON.stringify(verify)}，先修功能再压测`);
  process.exit(1);
}

function runJmeter(args) {
  return new Promise((resolvePromise, reject) => {
    const child = spawn(process.env.ComSpec ?? 'cmd.exe', ['/c', JMETER, ...args], { stdio: ['ignore', 'ignore', 'pipe'] });
    let err = '';
    child.stderr.on('data', chunk => { err += chunk; });
    child.on('close', code => code === 0 ? resolvePromise() : reject(new Error(`jmeter ${code}: ${err.slice(-400)}`)));
  });
}

function summarize(file) {
  return readFile(file, 'utf8').then(text => {
    const [header, ...lines] = text.trim().split(/\r?\n/);
    const keys = header.split(',');
    const all = lines.filter(Boolean).map(line => {
      const fields = line.split(',');
      const get = key => fields[keys.indexOf(key)];
      return { start: +get('timeStamp'), ms: +get('elapsed'), code: get('responseCode'), ok: get('success') === 'true' };
    });
    if (!all.length) return null;
    const begin = Math.min(...all.map(r => r.start));
    const cutoff = begin + WARMUP * 1000;
    const rows = all.filter(r => r.start >= cutoff);
    if (!rows.length) return null;
    const times = rows.map(r => r.ms).sort((a, b) => a - b);
    const n = times.length;
    const seconds = Math.max(1, Math.max(...rows.map(r => r.start + r.ms)) - cutoff) / 1000;
    return {
      n,
      mean: +(times.reduce((a, b) => a + b, 0) / n).toFixed(2),
      p50: times[Math.ceil(.5 * n) - 1],
      p90: times[Math.ceil(.9 * n) - 1],
      p99: times[Math.ceil(.99 * n) - 1],
      max: times[n - 1],
      tps: +(n / seconds).toFixed(2),
      failed: rows.filter(r => !r.ok).length,
      server5xx: rows.filter(r => /^5/.test(r.code)).length,
      errorPct: +(100 * rows.filter(r => !r.ok).length / n).toFixed(3)
    };
  });
}

await mkdir(OUT, { recursive: true });
const runId = new Date().toISOString().replace(/[:.]/g, '-');
const commit = process.env.COMMIT ?? '';
const table = [];

for (const round of ROUNDS) {
  for (const scenario of SCENARIOS) {
    const jtl = join(OUT, `${runId}-${scenario.key}-c${round}.jtl`);
    const log = join(OUT, `${runId}-${scenario.key}-c${round}.log`);
    const props = SCENARIOS.map(s => `-J${s.prop}=${s.key === scenario.key ? round : 0}`).join(' ');
    const args = [
      '-n', '-t', PLAN, '-l', jtl, '-j', log,
      `-Jhost=127.0.0.1`, `-Jport=${new URL(BASE).port || 80}`,
      `-Jseconds=${WARMUP + SECONDS}`, `-Jpause=${PAUSE}`,
      `-Jtoken=${token}`, `-JvehicleId=${vehicleId}`,
      `-Jfrom=${iso(today)}`, `-Jto=${iso(monthEnd)}`,
      `-Jmonday=${iso(monday)}`, `-JweekEnd=${iso(weekEnd)}`,
      ...props.split(' ')
    ];
    process.stdout.write(`运行 ${scenario.key} 并发 ${round} ... `);
    await runJmeter(args);
    const stats = await summarize(jtl);
    if (!stats) throw new Error(`${scenario.key} 无样本，检查服务是否可用`);
    const pass = stats.p90 <= scenario.threshold && stats.errorPct < 1;
    table.push({ scenario: scenario.key, concurrency: round, ...stats, threshold: scenario.threshold, pass });
    console.log(`P90 ${stats.p90}ms 错误率 ${stats.errorPct}% ${pass ? '通过' : '未达标'}`);
  }
}

const md = [
  '# P01 基线实测（JMeter）',
  '',
  `- 服务：${BASE}`,
  `- 样本车 id：${vehicleId}`,
  `- 计划：${PLAN}`,
  `- 每轮预热 ${WARMUP}s、采样 ${SECONDS}s，每次请求前暂停 ${PAUSE}ms，JMeter 5.6.3`,
  `- commit：${commit || '未记录'}`,
  `- 功能核对：检索 ${verify.search}、日历 ${verify.calendar}、试算 ${verify.quote}`,
  '',
  '| 场景 | 并发 | 样本 | 平均 | P50 | P90 | P99 | 最大 | TPS | 错误率 | 5xx | 阈值 | 判定 |',
  '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |',
  ...table.map(r => `| ${r.scenario} | ${r.concurrency} | ${r.n} | ${r.mean} | ${r.p50} | ${r.p90} | ${r.p99} | ${r.max} | ${r.tps} | ${r.errorPct}% | ${r.server5xx} | ${r.threshold} ms | ${r.pass ? '通过' : '未达标'} |`)
].join('\n');

await writeFile(join(OUT, `${runId}.json`), JSON.stringify({ base: BASE, vehicleId, plan: PLAN, seconds: SECONDS, pause: PAUSE, commit, verify, rows: table }, null, 2));
await writeFile(join(OUT, `${runId}.md`), md);
console.log(`\n${md}`);
