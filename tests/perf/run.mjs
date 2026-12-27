import { execFileSync } from 'node:child_process'
import { writeFileSync, mkdirSync, unlinkSync } from 'node:fs'
import { resolve, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import assert from 'node:assert/strict'
import { summarize } from './summary.mjs'

const env = process.env
const mode = process.argv[2]
assert(['queries','check','consistency'].includes(mode))
const port = Number(env.PERF_PORT || 18103)
const database = mode === 'queries' && env.PERF_DB === 'driveflow_perf_baseline'
  ? 'driveflow_perf_baseline' : 'driveflow_perf'
const here = fileURLToPath(new URL('.', import.meta.url))
const output = resolve(env.PERF_OUT || 'server/target/perf', mode + '-' + Date.now())
mkdirSync(output, { recursive: true })
console.log(output)
const day = n => new Date(Date.now() + (8 + n * 24)*3600000).toISOString().slice(0,10)
const period = n => ({vehicleId:'101', startDate:day(n), endDate:day(n+7)})
const sql = query => execFileSync(env.MYSQL || 'mysql', ['--no-defaults','--host=127.0.0.1',
  '--port=' + Number(env.DB_PORT || 15307), '-u',env.DB_USER || 'driveflow','-N','-B',database,'-e',query],
  {encoding:'utf8', env:{...env,MYSQL_PWD:env.DB_PASSWORD}}).trim()

async function post(path, body, token) {
  const response = await fetch('http://127.0.0.1:' + port + '/api/v1/' + path, {
    method:'POST', redirect:'error', headers:{'Content-Type':'application/json','Idempotency-Key':randomUUID(),
      ...(token ? {Authorization:'Bearer ' + token} : {})}, body:JSON.stringify(body),
  })
  const result = await response.json()
  assert.equal(result.code,'OK',path + ': ' + result.code)
  return result.data
}
const login = async (username, admin = false) =>
  (await post('auth/login',{username,password:admin ? env.DEMO_ADMIN_PASSWORD : env.DEMO_USER_PASSWORD})).accessToken

function measure(name, clients, rows, scenario, duration = 151) {
  const data = join(output,'input.tsv')
  const result = join(output,name + '.jtl')
  const plan = scenario === 'queries' ? 'queries' : 'consistency'
  writeFileSync(data,rows.map(row => row.join('\t')).join('\n') + '\n', {mode:0o600})
  try {
    execFileSync(join(env.JAVA_HOME,'bin','java'), ['-Xmx512m','-jar',join(env.JMETER_HOME,'bin','ApacheJMeter.jar'),
      '-n','-t',join(here,plan + '.jmx'),'-l',result,'-j',join(output,name + '.log'),
      '-Jdata=' + data, '-Jport=' + port,'-Jclients=' + clients,'-Jscenario=' + scenario,
      '-Jduration=' + duration, '-Jjmeter.save.saveservice.print_field_names=true'],
      {cwd:output, stdio:'inherit', timeout:(duration+120)*1000})
  } finally { unlinkSync(data) }
  const stats = summarize(result,mode === 'queries')
  console.table(stats)
  writeFileSync(join(output,name + '.json'),JSON.stringify(stats,null,2))
  for (const row of stats) assert.equal(row.failed,0,name + ' unexpected failures')
  return stats
}

assert.equal(sql('SELECT DATABASE()'),database)
if (mode !== 'consistency') {
  const dates = period(1)
  const only = process.argv[3]
  if (only) assert.match(only,/^(100|50)-[123]$/)
  for (const n of mode === 'check' ? [2] : [100,50]) {
    for (let i = 1; i <= (mode === 'check' ? 1 : 3); i++) {
      if (only && only !== n+'-'+i) continue
      const rows = [[await login('driver'),'-','-',JSON.stringify(dates),dates.startDate,dates.endDate]]
      if (mode === 'queries') assert.equal(sql('SELECT COUNT(*) FROM rental_order'),'0','use a fresh demo schema')
      const results = measure('query-' + n + '-' + i,n,rows,'queries',mode === 'check' ? 6 : 151)
      assert.equal(results.length,4)
      if (mode === 'queries') assert.equal(sql('SELECT COUNT(*) FROM rental_order'),'0','discard mixed workloads')
    }
  }
} else {
  await consistency()
}

// 每次都使用新建的专用账号和车辆。HTTP 登录也用于确认服务连接到了这个隔离库。
async function actors(base, prefix, n) {
  const names = Array.from({length:n},(_,i)=>prefix+i)
  const source = names.map(name => "SELECT '" + name + "' AS login").join(' UNION ALL ')
  sql(`INSERT INTO user_account(username,password_hash,nickname,role,status)
    SELECT login,password_hash,login,role,'ACTIVE' FROM user_account
    CROSS JOIN (${source}) AS fixtures WHERE username='${base}'`)
  const tokens = []
  for (let i=0; i<n; i+=6) {
    tokens.push(...await Promise.all(names.slice(i,i+6).map(name => login(name,base === 'admin'))))
  }
  return tokens
}

function verify(vehicle, approved) {
  const id = sql('SELECT id FROM rental_order WHERE vehicle_id=' + vehicle)
  assert.match(id,/^\d+$/, 'expected a single order')
  const actual = sql(`SELECT status,
    (SELECT COUNT(*) FROM ACT_RU_TASK WHERE PROC_INST_ID_=o.process_id),
    (SELECT COUNT(*) FROM order_event WHERE order_id=o.id AND action='SUBMIT'),
    (SELECT COUNT(*) FROM order_event WHERE order_id=o.id AND action='APPROVE'),
    (SELECT COUNT(*) FROM notification n JOIN order_event e ON e.id=n.event_id WHERE e.order_id=o.id)
    FROM rental_order o WHERE o.id=${id}`)
  console.log('DB status/tasks/submits/approvals/notifications',actual)
  assert.equal(actual,approved ? 'APPROVED\t0\t1\t1\t1' : 'PENDING\t1\t1\t0\t0')
  return id
}

async function consistency() {
  const tag = randomUUID().slice(0,8)
  const levels = [50,100,200]
  const users = await actors('driver','u'+tag,Math.max(...levels))
  const admins = await actors('admin','a'+tag,Math.max(...levels))
  for (const n of levels) {
    let winner, winnerCar
    for (const scenario of ['race','replay','decision']) {
      const rows = []
      let car
      if (scenario === 'decision') {
        for (const token of admins.slice(0,n))
          rows.push([token,randomUUID(),'admin/orders/'+winner+'/decision','{"decision":"APPROVE"}','-','-'])
      } else {
        const plate = tag + scenario[1] + n
        car = sql(`INSERT INTO vehicle(plate_no,brand,model,category,seats,daily_price,status)
          SELECT '${plate}',brand,model,category,seats,daily_price,status FROM vehicle WHERE id=101;
          SELECT LAST_INSERT_ID()`)
        assert.match(car,/^[1-9]\d*$/)
        const dates = {...period(1),vehicleId:car}
        const {quoteFingerprint} = await post('quotes',dates,users[0])
        const body = JSON.stringify({...dates,quoteFingerprint})
        const key = randomUUID()
        for (const token of users.slice(0,n))
          rows.push(scenario === 'race' ? [token,randomUUID(),'orders',body,'-','-']
            : [users[0],key,'orders',body,'-','-'])
      }
      const [stats] = measure(scenario+'-'+n,n,rows,scenario)
      assert.equal(stats.n,n)
      assert.equal(stats.success,scenario === 'replay' ? n : 1)
      assert.equal(stats.conflicts,n-stats.success)
      if (scenario === 'decision') assert.equal(verify(winnerCar,true),winner)
      else {
        const id = verify(car,false)
        if (scenario === 'race') { winner = id; winnerCar = car }
      }
    }
  }
}
