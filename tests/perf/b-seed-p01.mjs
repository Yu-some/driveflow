const BASE = process.env.BASE ?? 'http://127.0.0.1:8089';
const USER = process.env.ADMIN_USER;
const PASS = process.env.ADMIN_PASS;
const COUNT = Number(process.env.COUNT ?? 1000);
const PREFIX = process.env.PREFIX ?? 'PERF';
const CONCURRENCY = Number(process.env.SEED_CONCURRENCY ?? 8);

const BRANDS = ['远山', '逐光', '青野', '长风', '浮岛', '星桥'];
const CATEGORIES = ['SUV', '舒适型', '经济型', '豪华型'];

if (!USER || !PASS) {
  console.error('缺少 ADMIN_USER / ADMIN_PASS');
  process.exit(2);
}

async function login() {
  const res = await fetch(`${BASE}/api/v1/auth/login`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ username: USER, password: PASS })
  });
  const body = await res.json();
  if (!res.ok) throw new Error(`登录失败 ${res.status} ${JSON.stringify(body)}`);
  return body.data.accessToken;
}

// 车辆必须归属一个营业中的门店，默认取第一家；也可用 STORE_ID 指定。
async function storeId(token) {
  if (process.env.STORE_ID) return process.env.STORE_ID;
  const res = await fetch(`${BASE}/api/v1/stores`, {
    headers: { authorization: `Bearer ${token}` }
  });
  const body = await res.json();
  const store = Array.isArray(body?.data) ? body.data[0] : body?.data?.items?.[0];
  if (!res.ok || !store) throw new Error(`取不到门店 ${res.status} ${JSON.stringify(body).slice(0, 200)}`);
  return String(store.id);
}

function vehicle(i, store) {
  const status = i % 20 === 0 ? 'MAINTENANCE' : i % 20 === 1 ? 'OFFLINE' : 'LISTED';
  return {
    plateNo: `${PREFIX}${String(i).padStart(6, '0')}`,
    brand: BRANDS[i % BRANDS.length],
    model: `${BRANDS[i % BRANDS.length]} ${String.fromCharCode(65 + (i % 6))}${(i % 9) + 1}`,
    category: CATEGORIES[i % CATEGORIES.length],
    seats: i % 5 === 0 ? 7 : 5,
    dailyPrice: (180 + (i * 7) % 500).toFixed(2),
    status,
    storeId: store,
    imageIds: []
  };
}

async function create(token, body) {
  const res = await fetch(`${BASE}/api/v1/admin/vehicles`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', authorization: `Bearer ${token}` },
    body: JSON.stringify(body)
  });
  if (res.status === 201) return 'created';
  if (res.status === 409) return 'exists';
  const text = await res.text();
  throw new Error(`创建失败 ${res.status} ${body.plateNo} ${text.slice(0, 200)}`);
}

const token = await login();
const store = await storeId(token);
const tally = { created: 0, exists: 0, failed: 0 };
let cursor = 0;

async function worker() {
  while (cursor < COUNT) {
    const i = cursor++;
    try {
      tally[await create(token, vehicle(i, store))]++;
    } catch (err) {
      tally.failed++;
      if (tally.failed <= 3) console.error(String(err.message ?? err));
    }
  }
}

await Promise.all(Array.from({ length: CONCURRENCY }, worker));

const listed = await fetch(`${BASE}/api/v1/admin/vehicles?status=LISTED&size=1`, {
  headers: { authorization: `Bearer ${token}` }
}).then(r => r.json());

console.log(JSON.stringify({
  base: BASE,
  target: COUNT,
  storeId: store,
  ...tally,
  listedTotal: listed?.data?.total ?? null
}, null, 2));
