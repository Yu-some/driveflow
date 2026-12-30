#!/usr/bin/env node
/**
 * C 线最终提交现场安全探针（仅用于本机隔离测试环境）。
 *
 * 运行前准备：
 *   1. 用 DEMO_ENABLED=true 在全新隔离库启动最终提交的后端；
 *   2. 通过环境变量提供 PERF_PORT（或 PERF_BASE_URL）、DEMO_ADMIN_PASSWORD、
 *      MYSQL、DB_HOST/DB_PORT/DB_NAME/DB_USER/DB_PASSWORD；
 *   3. 脚本只输出脱敏摘要，不写访问令牌、测试口令或完整密码摘要。
 *
 * 示例：
 *   node --env-file=.env tests/security/c-final-security-probe.mjs --out <evidence.json>
 */
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

const apiBase = ((process.env.PERF_BASE_URL || `http://127.0.0.1:${process.env.PERF_PORT || 18239}`).replace(/\/$/, '') + '/api/v1');
const mysql = process.env.MYSQL || 'mysql';
const dbHost = process.env.DB_HOST || '127.0.0.1';
const dbPort = String(process.env.DB_PORT || '3306');
const dbName = process.env.DB_NAME || '';
const dbUser = process.env.DB_USER || '';
const dbPassword = process.env.DB_PASSWORD || '';
const adminPassword = process.env.DEMO_ADMIN_PASSWORD || '';
if (!dbName || !dbUser || !dbPassword || !adminPassword) {
  throw new Error('缺少 DB_NAME、DB_USER、DB_PASSWORD 或 DEMO_ADMIN_PASSWORD 环境变量');
}

const outIndex = process.argv.indexOf('--out');
const outPath = outIndex > 0 && process.argv[outIndex + 1] ? resolve(process.argv[outIndex + 1]) : null;
const runId = `csec${Date.now().toString(36)}${randomBytes(2).toString('hex')}`;
const secrets = [adminPassword];
const password = () => {
  const value = `T!${randomBytes(15).toString('base64url')}`;
  secrets.push(value);
  return value;
};
const accountNames = {
  alpha: `${runId}a`, beta: `${runId}b`, branchOne: `${runId}m1`, branchThree: `${runId}m3`,
};
const cases = [];
const evidence = { schema: 'driveflow-c-final-security-v1', executedAt: new Date().toISOString(), runId };

function sql(query) {
  const stdout = execFileSync(mysql, [
    '--protocol=TCP', '-h', dbHost, '-P', dbPort, '-u', dbUser, '-N', '-B', '-D', dbName, '-e', query,
  ], {
    encoding: 'utf8', windowsHide: true,
    env: { ...process.env, MYSQL_PWD: dbPassword },
  });
  return stdout.trim() ? stdout.trim().split(/\r?\n/).map((line) => line.split('\t')) : [];
}
const sqlString = (value) => `'${String(value).replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
function accountRow(username) {
  const rows = sql(`SELECT id,username,password_hash,role,status,token_version,IFNULL(store_id,'NULL') FROM user_account WHERE username=${sqlString(username)}`);
  if (rows.length !== 1) throw new Error(`账户查询应恰好一行：${username}`);
  return { id: rows[0][0], username: rows[0][1], hash: rows[0][2], role: rows[0][3], status: rows[0][4], tokenVersion: rows[0][5], storeId: rows[0][6] };
}

async function http(method, path, options = {}) {
  const headers = { Accept: 'application/json, image/png' };
  if (options.token) headers.Authorization = `Bearer ${options.token}`;
  let body;
  if (options.json !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(options.json);
  } else if (options.form !== undefined) {
    body = options.form;
  }
  const response = await fetch(apiBase + path, { method, headers, body });
  const bytes = Buffer.from(await response.arrayBuffer());
  const contentType = response.headers.get('content-type') || '';
  let parsed = null;
  if (contentType.includes('json') && bytes.length) {
    try { parsed = JSON.parse(bytes.toString('utf8')); } catch { parsed = null; }
  }
  return { status: response.status, contentType, bytes, parsed, code: parsed?.code ?? null };
}
function responseKeys(response) {
  return { envelopeKeys: response.parsed ? Object.keys(response.parsed) : [], dataKeys: response.parsed?.data && typeof response.parsed.data === 'object' ? Object.keys(response.parsed.data) : [] };
}
function forbiddenFieldsIn(response, secrets) {
  const keys = new Set();
  const visit = (value) => {
    if (!value || typeof value !== 'object') return;
    for (const [key, nested] of Object.entries(value)) { keys.add(key); visit(nested); }
  };
  visit(response.parsed);
  const raw = response.bytes.toString('utf8');
  return {
    fieldNames: [...keys].filter((key) => /password|tokenversion|password_hash/i.test(key)),
    containsPlaintext: secrets.some((secret) => raw.includes(secret)),
    containsBcryptHash: /\$2[aby]\$\d{2}\$[./A-Za-z0-9]{53}/.test(raw),
  };
}
function caseResult(id, title, actor, request, expected, actual, passed) {
  cases.push({ id, title, actor, request, expected, actual, passed });
  if (!passed) process.stderr.write(`FAIL ${id} ${title}\n`);
}
function all(checks) { return checks.every(Boolean); }
async function register(username, nickname) {
  const pwd = password();
  const response = await http('POST', '/auth/register', { json: { username, password: pwd, nickname } });
  if (response.status !== 201) throw new Error(`注册夹具失败 ${username}: HTTP ${response.status}`);
  return { username, password: pwd, id: String(response.parsed.data.id), token: null, response };
}
async function login(username, pwd) {
  const response = await http('POST', '/auth/login', { json: { username, password: pwd } });
  if (response.status !== 200) throw new Error(`登录夹具失败 ${username}: HTTP ${response.status}`);
  return { response, token: response.parsed.data.accessToken, user: response.parsed.data.user };
}

try {
  evidence.apiBase = apiBase;
  evidence.database = { name: dbName, serverVersion: sql('SELECT VERSION()')[0][0], port: dbPort };
  evidence.node = process.version;
  evidence.platform = process.platform;
  try {
    evidence.sourceCommit = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
  } catch { evidence.sourceCommit = null; }

  // ---- S01 密码存储与自授权防护 ----
  const alpha = await register(accountNames.alpha, '安全探针甲');
  alpha.token = (await login(alpha.username, alpha.password)).token;
  const alphaRow = accountRow(alpha.username);
  const alphaForbidden = forbiddenFieldsIn(alpha.response, [alpha.password]);
  const alphaDbInfo = {
    storedAsBcrypt: /^\$2[aby]\$\d{2}\$[./A-Za-z0-9]{53}$/.test(alphaRow.hash),
    bcryptPrefix: alphaRow.hash.slice(0, 7), hashLength: alphaRow.hash.length,
    equalsSubmittedPassword: alphaRow.hash === alpha.password, containsSubmittedPassword: alphaRow.hash.includes(alpha.password),
    role: alphaRow.role, status: alphaRow.status, tokenVersion: alphaRow.tokenVersion,
  };
  caseResult('S01-A', '自注册账号在数据库仅存 BCrypt 摘要，默认普通用户且不能读取明文', '匿名访客',
    { method: 'POST', path: '/api/v1/auth/register', body: { username: alpha.username, password: '[REDACTED]', nickname: '安全探针甲' } },
    { httpStatus: 201, storedAsBcrypt: true, equalsSubmittedPassword: false, containsSubmittedPassword: false, role: 'USER', status: 'ACTIVE' },
    { httpStatus: alpha.response.status, dataKeys: responseKeys(alpha.response).dataKeys, forbidden: alphaForbidden, db: alphaDbInfo },
    all([alphaForbidden.fieldNames.length === 0, !alphaForbidden.containsPlaintext, !alphaForbidden.containsBcryptHash, alphaDbInfo.storedAsBcrypt, !alphaDbInfo.equalsSubmittedPassword, !alphaDbInfo.containsSubmittedPassword, alphaRow.role === 'USER', alphaRow.status === 'ACTIVE']));

  const rejectedName = `${runId}g`;
  const rejectedPassword = password();
  const rejectedRegister = await http('POST', '/auth/register', {
    json: { username: rejectedName, password: rejectedPassword, nickname: '越权注册探针', role: 'ADMIN' },
  });
  const rejectedCount = Number(sql(`SELECT COUNT(*) FROM user_account WHERE username=${sqlString(rejectedName)}`)[0][0]);
  caseResult('S01-B', '自注册请求夹带 role=ADMIN 被请求白名单拒绝，数据库无该账号', '匿名访客',
    { method: 'POST', path: '/api/v1/auth/register', body: { username: rejectedName, password: '[REDACTED]', role: 'ADMIN' } },
    { httpStatus: 400, accountRowCreated: 0 },
    { httpStatus: rejectedRegister.status, responseCode: rejectedRegister.code, accountRowCreated: rejectedCount },
    rejectedRegister.status === 400 && rejectedCount === 0);

  // ---- S02 登录与本人资料的响应脱敏 ----
  const alphaLogin = await login(alpha.username, alpha.password);
  const me = await http('GET', '/me', { token: alphaLogin.token });
  const loginForbidden = forbiddenFieldsIn(alphaLogin.response, [alpha.password, alphaRow.hash]);
  const meForbidden = forbiddenFieldsIn(me, [alpha.password, alphaRow.hash]);
  const wrongPassword = await http('POST', '/auth/login', { json: { username: alpha.username, password: `${alpha.password}-wrong` } });
  caseResult('S02-A', '登录及 /me 不回显明文口令、密码摘要或会话版本，错误口令被拒', '普通用户甲',
    { method: 'POST', path: '/api/v1/auth/login', body: { username: alpha.username, password: '[REDACTED]' }, then: 'GET /api/v1/me' },
    { loginStatus: 200, meStatus: 200, forbiddenFields: [], plaintextOrHashInBody: false, wrongPasswordStatus: 401 },
    { loginStatus: alphaLogin.response.status, loginKeys: Object.keys(alphaLogin.response.parsed.data), userKeys: Object.keys(alphaLogin.response.parsed.data.user), loginForbidden, meStatus: me.status, meKeys: Object.keys(me.parsed.data), meForbidden, wrongPasswordStatus: wrongPassword.status },
    all([alphaLogin.response.status === 200, me.status === 200, loginForbidden.fieldNames.length === 0, meForbidden.fieldNames.length === 0, !loginForbidden.containsPlaintext, !loginForbidden.containsBcryptHash, !meForbidden.containsPlaintext, !meForbidden.containsBcryptHash, wrongPassword.status === 401]));

  // ---- 夹具：第二普通用户、总部管理员、两家门店管理员 ----
  const hq = await login('admin', adminPassword);
  const beta = await register(accountNames.beta, '安全探针乙');
  beta.token = (await login(beta.username, beta.password)).token;
  const branchOne = await register(accountNames.branchOne, '一店管理员');
  branchOne.token = (await login(branchOne.username, branchOne.password)).token; // 分配前签发，用于验证旧令牌失效
  const branchThree = await register(accountNames.branchThree, '三店管理员');
  branchThree.token = (await login(branchThree.username, branchThree.password)).token;
  const hqUsers = await http('GET', '/admin/users?page=1&size=100', { token: hq.token });
  const hqForbidden = forbiddenFieldsIn(hqUsers, [adminPassword]);
  caseResult('S02-B', '管理员账号列表不泄露密码摘要，电话不是本次虚构账号的返回字段', '总部管理员',
    { method: 'GET', path: '/api/v1/admin/users?page=1&size=100', note: '管理员响应脱敏抽查' },
    { httpStatus: 200, forbiddenFields: [], plaintextOrHashInBody: false },
    { httpStatus: hqUsers.status, forbidden: hqForbidden, itemCount: hqUsers.parsed?.data?.items?.length ?? null, returnedUserKeys: hqUsers.parsed?.data?.items?.[0] ? Object.keys(hqUsers.parsed.data.items[0]) : [] },
    all([hqUsers.status === 200, hqForbidden.fieldNames.length === 0, !hqForbidden.containsPlaintext, !hqForbidden.containsBcryptHash]));

  // ---- S03 私有文件：所属账号可读，其他账号/匿名/门店管理员不可读 ----
  const tinyPng = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=', 'base64');
  const form = new FormData();
  form.append('file', new Blob([tinyPng], { type: 'image/png' }), 'license-test.png');
  const upload = await http('POST', '/me/driver-license/files', { token: alpha.token, form });
  if (upload.status !== 201) throw new Error(`私有文件上传夹具失败: HTTP ${upload.status} ${upload.code || ''}`);
  const fileId = String(upload.parsed.data.id);
  const fileRow = sql(`SELECT uploader_id,scope,mime_type,byte_size FROM file_asset WHERE id=${fileId}`)[0];
  const ownerRead = await http('GET', `/files/${fileId}`, { token: alpha.token });
  const otherRead = await http('GET', `/files/${fileId}`, { token: beta.token });
  const anonymousRead = await http('GET', `/files/${fileId}`, {});
  caseResult('S03-A', '驾驶资格私有文件仅有本人和总部可读，其他普通账号及匿名被拒', '普通用户甲/乙、匿名',
    { steps: ['用户甲 POST /api/v1/me/driver-license/files（真实 PNG）', `用户甲/乙/匿名 GET /api/v1/files/${fileId}`] },
    { uploadStatus: 201, scope: 'LICENSE', uploaderId: alpha.id, ownerReadStatus: 200, otherReadStatus: 404, anonymousReadStatus: 401, ownerBytesEqual: true },
    { uploadStatus: upload.status, fileId, db: { uploaderId: fileRow[0], scope: fileRow[1], mimeType: fileRow[2], byteSize: Number(fileRow[3]) }, ownerReadStatus: ownerRead.status, ownerContentType: ownerRead.contentType, ownerBytesEqual: ownerRead.bytes.equals(tinyPng), otherReadStatus: otherRead.status, otherCode: otherRead.code, anonymousReadStatus: anonymousRead.status },
    all([upload.status === 201, fileRow[1] === 'LICENSE', fileRow[0] === alpha.id, Number(fileRow[3]) === tinyPng.length, ownerRead.status === 200, ownerRead.bytes.equals(tinyPng), otherRead.status === 404, anonymousRead.status === 401]));

  // ---- S04 门店分配、旧令牌失效与最小权限 ----
  const assignOne = await http('POST', '/admin/store-managers', { token: hq.token, json: { userId: Number(branchOne.id), storeId: 1 } });
  const assignThree = await http('POST', '/admin/store-managers', { token: hq.token, json: { userId: Number(branchThree.id), storeId: 3 } });
  const oldBranchToken = await http('GET', '/me', { token: branchOne.token });
  const branchOneSession = await login(branchOne.username, branchOne.password);
  const branchThreeSession = await login(branchThree.username, branchThree.password);
  branchOne.token = branchOneSession.token;
  branchThree.token = branchThreeSession.token;
  const networkOne = await http('GET', '/admin/network', { token: branchOne.token });
  const networkThree = await http('GET', '/admin/network', { token: branchThree.token });
  const idsOne = (networkOne.parsed?.data?.branches || []).map((item) => item.id);
  const idsThree = (networkThree.parsed?.data?.branches || []).map((item) => item.id);
  caseResult('S04-A', '门店管理员仅见本店网络数据；分配后旧令牌失效，须重新登录', '总部管理员、一店与三店管理员',
    { steps: ['总部 POST /api/v1/admin/store-managers 分配门店 1/3', '旧门店令牌 GET /api/v1/me', '重新登录后 GET /api/v1/admin/network'] },
    { assignStatuses: [200, 200], oldTokenStatus: 401, newRoles: ['ADMIN', 'ADMIN'], stores: [1, 3], networkOne: [1], networkThree: [3] },
    { assignStatuses: [assignOne.status, assignThree.status], oldTokenStatus: oldBranchToken.status, newRoles: [branchOneSession.user.role, branchThreeSession.user.role], stores: [branchOneSession.user.storeId, branchThreeSession.user.storeId], networkOneStatus: networkOne.status, networkOneIds: idsOne, networkThreeStatus: networkThree.status, networkThreeIds: idsThree },
    all([assignOne.status === 200, assignThree.status === 200, oldBranchToken.status === 401, branchOneSession.user.role === 'ADMIN', branchThreeSession.user.role === 'ADMIN', branchOneSession.user.storeId === 1, branchThreeSession.user.storeId === 3, idsOne.length === 1 && idsOne[0] === 1, idsThree.length === 1 && idsThree[0] === 3]));

  const branchOneHqList = await http('GET', '/admin/users?page=1&size=10', { token: branchOne.token });
  const branchOneAssign = await http('POST', '/admin/store-managers', { token: branchOne.token, json: { userId: Number(alpha.id), storeId: 3 } });
  const alphaAfterAttempt = accountRow(alpha.username);
  const branchReadFile = await http('GET', `/files/${fileId}`, { token: branchOne.token });
  const branchThreeReadFile = await http('GET', `/files/${fileId}`, { token: branchThree.token });
  const hqReadFile = await http('GET', `/files/${fileId}`, { token: hq.token });
  caseResult('S04-B', '门店管理员不能访问总部账号列表或调店接口，也不能读取其他账号私有凭证；总部按职责可读', '一店/三店管理员、总部管理员',
    { steps: ['一店管理员 GET /api/v1/admin/users', '一店管理员 POST /api/v1/admin/store-managers', `一店/三店管理员 GET /api/v1/files/${fileId}`, '总部管理员同路径回读'] },
    { branchUsersStatus: 403, branchAssignStatus: 403, alphaRoleAfter: 'USER', alphaStoreAfter: 'NULL', branch1FileStatus: 404, branch3FileStatus: 404, hqFileStatus: 200 },
    { branchUsersStatus: branchOneHqList.status, branchAssignStatus: branchOneAssign.status, alphaRoleAfter: alphaAfterAttempt.role, alphaStoreAfter: alphaAfterAttempt.storeId, branch1FileStatus: branchReadFile.status, branch3FileStatus: branchThreeReadFile.status, hqFileStatus: hqReadFile.status },
    all([branchOneHqList.status === 403, branchOneAssign.status === 403, alphaAfterAttempt.role === 'USER', alphaAfterAttempt.storeId === 'NULL', branchReadFile.status === 404, branchThreeReadFile.status === 404, hqReadFile.status === 200]));

  // ---- S05 资讯：草稿/发布/撤下的公开可见性及写入权限 ----
  const newsTitle = `最终安全探针公告-${runId}`;
  const newsCreate = await http('POST', '/admin/news', { token: hq.token, json: { title: newsTitle, body: '仅用于隔离环境自动探针的虚构内容。', category: 'NEWS' } });
  if (newsCreate.status !== 201) throw new Error(`资讯夹具创建失败: HTTP ${newsCreate.status}`);
  const newsId = String(newsCreate.parsed.data.id);
  const normalCreateNews = await http('POST', '/admin/news', { token: alpha.token, json: { title: '无权限公告', body: '不应创建', category: 'NEWS' } });
  const draftPublic = await http('GET', `/news/${newsId}`);
  caseResult('S05-A', '普通用户不能创建资讯；总部草稿对匿名访客不可见', '总部管理员、普通用户甲、匿名',
    { steps: ['总部 POST /api/v1/admin/news', '普通用户 POST /api/v1/admin/news', '匿名 GET /api/v1/news/{id}'] },
    { adminCreateStatus: 201, createdStatus: 'DRAFT', normalCreateStatus: 403, anonymousDraftStatus: 404 },
    { adminCreateStatus: newsCreate.status, createdStatus: newsCreate.parsed.data.status, normalCreateStatus: normalCreateNews.status, anonymousDraftStatus: draftPublic.status, draftCode: draftPublic.code },
    all([newsCreate.status === 201, newsCreate.parsed.data.status === 'DRAFT', normalCreateNews.status === 403, draftPublic.status === 404]));
  const publishAt = new Date(Date.now() - 60000).toISOString();
  const newsPublish = await http('PATCH', `/admin/news/${newsId}`, { token: hq.token, json: { status: 'PUBLISHED', publishAt } });
  const publishedPublic = await http('GET', `/news/${newsId}`);
  const newsWithdraw = await http('PATCH', `/admin/news/${newsId}`, { token: hq.token, json: { status: 'WITHDRAWN' } });
  const withdrawnPublic = await http('GET', `/news/${newsId}`);
  const newsFeed = await http('GET', '/news?page=1&size=100');
  caseResult('S05-B', '资讯发布生效后匿名可读、撤下后隐藏，生效窗口来自服务端状态', '总部管理员、匿名',
    { steps: ['总部 PATCH status=PUBLISHED,publishAt=当前时间前 1 分钟', '匿名 GET /api/v1/news/{id}', '总部 PATCH status=WITHDRAWN', '匿名再次 GET 与 GET /api/v1/news?page=1&size=100'] },
    { publishStatus: 200, publishState: 'PUBLISHED', publicStatus: 200, publicTitleMatches: true, withdrawStatus: 200, withdrawState: 'WITHDRAWN', withdrawnPublicStatus: 404, feedStillContains: false },
    { publishStatus: newsPublish.status, publishState: newsPublish.parsed.data.status, publicStatus: publishedPublic.status, publicTitleMatches: publishedPublic.parsed?.data?.title === newsTitle, withdrawStatus: newsWithdraw.status, withdrawState: newsWithdraw.parsed.data.status, withdrawnPublicStatus: withdrawnPublic.status, feedStillContains: (newsFeed.parsed?.data?.items || []).some((item) => String(item.id) === newsId) },
    all([newsPublish.status === 200, newsPublish.parsed.data.status === 'PUBLISHED', publishedPublic.status === 200, publishedPublic.parsed?.data?.title === newsTitle, newsWithdraw.status === 200, newsWithdraw.parsed.data.status === 'WITHDRAWN', withdrawnPublic.status === 404, !(newsFeed.parsed?.data?.items || []).some((item) => String(item.id) === newsId)]));

  evidence.cases = cases;
  evidence.summary = { total: cases.length, passed: cases.filter((item) => item.passed).length, failed: cases.filter((item) => !item.passed).length };
  evidence.passed = evidence.summary.failed === 0;
  evidence.cleanup = '本脚本只写入隔离安全探针库；测试账号、文件和公告保留供现场复核，未连接业务库。';
} catch (error) {
  let message = String(error.message || error);
  for (const secret of secrets) message = message.replaceAll(secret, '[REDACTED]');
  evidence.error = { name: error.name, message };
  evidence.cases = cases;
  evidence.passed = false;
}

const text = `${JSON.stringify(evidence, null, 2)}\n`;
if (outPath) {
  mkdirSync(dirname(outPath), { recursive: true });
  writeFileSync(outPath, text, 'utf8');
}
process.stdout.write(`${JSON.stringify({ schema: evidence.schema, passed: evidence.passed, summary: evidence.summary, error: evidence.error || null, cases: cases.map(({ id, passed }) => ({ id, passed })) })}\n`);
process.exitCode = evidence.passed ? 0 : 1;
