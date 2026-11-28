/**
 * 访问令牌页下半「外部面板只读口令（旧方式）」那一节，以及两种凭据的签发回包迟到
 *
 * 抓的用户故障：
 *  - clear：刚签发的口令明文离开访问令牌页之后还留在页面里，切回来或别人凑过来就看得到；
 *  - late：等签发回包或等访问令牌名单重取时离开，迟到的回包把明文写进已经不在屏幕上的那一页；
 *  - member：成员打开访问令牌页，看到只给管理员的那一节，或者页上落一句「没有权限」的报错。
 *
 * 页面骨架取自 index.html 里访问令牌页那一段，脚本是 api-tokens.js 与 tokens.js 原文；
 * 「进这一页」走 main.js 里进页时调的那个函数原文，离开用 main.js 离开时调的两个清除函数。
 * 离开时 main.js 确实调了它们，由 top-page-navigation-fixture 量。
 *
 * 由 EventTokensSectionTest 拉起，参数是上面三格之一；退码 0 ＝ 全绿。
 */

import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';
import {MiniNode, bracedFrom} from './layout-dom.mjs';
import {store} from '../../../main/resources/config-ui/store.js';

const ui = new URL('../../../main/resources/config-ui/', import.meta.url);
const html = readFileSync(new URL('index.html', ui), 'utf8');
const mainJs = readFileSync(new URL('main.js', ui), 'utf8');
const encode = source => 'data:text/javascript;base64,' + Buffer.from(source).toString('base64');

// 确认弹层与连接页换成桩：前者由各格自己答，后者只在改前的 tokens.js 里被引入
const stubs = {
  'confirm.js': encode('export const ask = spec => globalThis.answerAsk(spec);'),
  'links.js': encode('export async function refreshLinks() {}'),
};
function load(name) {
  const source = readFileSync(new URL(name, ui), 'utf8').replace(/from '\.\/([^']+)'/g,
    (_, file) => 'from ' + JSON.stringify(stubs[file] || new URL(file, ui).href));
  return import(encode(source));
}

// 小桩 DOM 没有 dataset，按 data-* 属性读出来
Object.defineProperty(MiniNode.prototype, 'dataset', {configurable: true, get() {
  const out = {};
  for (const [key, value] of Object.entries(this.attributes)) {
    if (key.startsWith('data-')) out[key.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = value;
  }
  return out;
}});

// 访问令牌签发成功那一块要拼本机接口地址
globalThis.location = {origin: 'http://127.0.0.1:7827', hash: '#/api-tokens', reload() {}};

// 小桩 DOM 认不得 :checked 这类选择器；回包里不给范围，勾选的范围一律为空
document.querySelectorAll = selector => selector.includes(':') ? [] : document.body.querySelectorAll(selector);

const start = html.indexOf('<section class="page" id="page-api-tokens">');
const end = html.indexOf('<section class="page"', start + 1);
assert.ok(start >= 0 && end > start, 'index.html 里找不到访问令牌页');

const LEGACY_SECRET = 'nvro_legacy_secret_7f3a';
const API_SECRET = 'nvb_api_secret_91c2';

/** 每一格从一张新页开始 */
function freshPage() {
  document.body.children = [];
  document.body.innerHTML = html.slice(start, end);
}

/** 页上任何一处（输入框的值、文字、拼进去的标记）带着这串明文 */
function onPage(secret) {
  const hits = [];
  const walk = node => {
    if (String(node.value ?? '').includes(secret) || String(node._text ?? '').includes(secret)
      || String(node._html ?? '').includes(secret)) hits.push(node.id || node.tagName);
    for (const child of node.children || []) walk(child);
  };
  walk(document.body);
  return hits;
}

const $ = selector => document.querySelector(selector);

/** 服务端：两种凭据的清单与签发；hold 里列着的请求先挂住，等格子用 release 放行 */
function server({admin = true} = {}) {
  const state = {
    calls: [], held: [], hold: new Set(), issueReply: null,
    legacy: [{fingerprint: 'fp-old', label: '客厅的电脑', issuedAt: 1700000000000, active: true}],
    release(key) {
      const due = state.held.filter(item => item.key === key);
      state.held = state.held.filter(item => item.key !== key);
      due.forEach(item => item.go());
      return due.length;
    },
  };
  const reply = (status, body) => ({status, ok: status >= 200 && status < 300, json: async () => body});
  const later = (key, make) => state.hold.has(key)
    ? new Promise(done => state.held.push({key, go: () => done(make())})) : make();
  globalThis.fetch = async (url, opts = {}) => {
    const method = (opts.method || 'GET').toUpperCase();
    const path = String(url).replace(/^\/config\/api/, '');
    const key = method + ' ' + path;
    state.calls.push(key);
    if (method === 'GET' && path === '/api-tokens') {
      return later(key, () => reply(200, {success: true, admin, accountId: 'a1', limit: 20, active: 0, scopes: [], tokens: []}));
    }
    if (method === 'POST' && path === '/api-tokens') {
      return later(key, () => reply(200, {success: true, token: API_SECRET}));
    }
    if (method === 'GET' && path === '/event-tokens') {
      if (!admin) return reply(403, {success: false, message: '只有管理员能用这一项'});
      return reply(200, {success: true, tokens: state.legacy.slice(), stream: {state: 'running'}});
    }
    if (method === 'POST' && path === '/nova/readonly-token') {
      state.lastIssueBody = JSON.parse(opts.body);
      return later(key, () => {
        if (state.issueReply) return reply(state.issueReply.status, state.issueReply.body);
        state.legacy.push({fingerprint: 'fp-new', label: state.lastIssueBody.label, issuedAt: 1800000000000, active: true});
        return reply(200, {token: LEGACY_SECRET});
      });
    }
    const revoke = /^\/event-tokens\/([^/]+)\/revoke$/.exec(path);
    if (method === 'POST' && revoke) {
      const token = state.legacy.find(t => t.fingerprint === decodeURIComponent(revoke[1]));
      if (token) Object.assign(token, {active: false, revokedAt: 1800000001000});
      return reply(200, {success: !!token, message: '已吊销，当前没有用它连着的连接'});
    }
    return reply(404, {success: false, message: '没录这个接口：' + method + ' ' + path});
  };
  return state;
}

/** 让挂着的回包、它后面跟着的重取都走完 */
async function settle() {
  for (let i = 0; i < 20; i++) await new Promise(done => setImmediate(done));
}

const apiTokens = await load('api-tokens.js');
const tokens = await load('tokens.js');

// main.js 进访问令牌页时调的那个函数，原文取出来接上两个真模块
const enterSource = bracedFrom(mainJs, 'async function openApiTokensPage(');
const openApiTokensPage = enterSource
  ? new Function('loadApiTokens', 'loadTokens', enterSource + '\nreturn openApiTokensPage;')(
    apiTokens.loadApiTokens, tokens.loadTokens)
  : async () => { throw new Error('main.js 里没有进访问令牌页时调的 openApiTokensPage'); };

async function enter() {
  store.tab = 'api-tokens';
  await openApiTokensPage();
  await settle();
}

/** 进页但不等它载完：回来的路上，访问令牌清单还没回来的那一段 */
function startEnter() {
  store.tab = 'api-tokens';
  return openApiTokensPage();
}

const ISSUE_LEGACY = 'POST /nova/readonly-token';
const ISSUE_API = 'POST /api-tokens';
const LIST_API = 'GET /api-tokens';

/** 照 main.js 离开访问令牌页时那两句 */
function leave() {
  apiTokens.clearIssuedApiToken?.();
  tokens.clearIssuedToken?.();
  store.tab = 'bot';
}

async function issueLegacy() {
  $('#tk-label').value = '书房的平板';
  $('#tk-pass').value = 'console-password';
  if ($('#tk-code')) $('#tk-code').value = '123456';
  $('#tk-issue').click();
}

async function issueApi() {
  $('#at-name').value = '备份脚本';
  $('#at-issue-btn').click();
}

const section = () => $('#card-readonly-tokens');
const rows = () => $('#token-list')?.querySelectorAll('tr').length - 1;

let checks = 0;
let failures = 0;
async function check(name, fn) {
  checks++;
  try {
    await fn();
    console.log('绿 ' + name);
  } catch (error) {
    failures++;
    console.log('红 ' + name + '：' + error.message);
  }
}

const mode = process.argv[2] || '';
Object.assign(store, {role: 'ADMIN', singleStreamer: null, totpRequired: true, vocab: {}});
globalThis.answerAsk = async () => true;

if (mode === 'clear') {
  await check('管理员进页：下半有只读口令一节，签发要密码和验证码，名单照旧', async () => {
    freshPage();
    const srv = server();
    await enter();
    assert.ok(section(), '访问令牌页上没有只读口令那一节');
    assert.equal(section().hidden, false, '管理员看不到只读口令那一节');
    assert.ok($('#tk-pass') && $('#tk-code'), '签发表单缺密码或验证码');
    assert.equal(rows(), 1, '名单没画出已有的那一把');
    assert.equal(srv.calls.filter(c => c === 'GET /event-tokens').length, 1, '这一节没有自己去取名单');
    assert.ok($('#at-issue-btn'), '上半访问令牌的签发表单不见了');
  });

  await check('签发成功：明文只显示这一次，名单立刻多一条；离开本页后页面里不再有明文，回来也没有', async () => {
    freshPage();
    const srv = server();
    await enter();
    await issueLegacy();
    await settle();
    assert.deepEqual(srv.lastIssueBody, {label: '书房的平板', password: 'console-password', code: '123456'});
    assert.equal($('#tk-value')?.value, LEGACY_SECRET, '签发成功后没把明文显示出来');
    assert.equal(rows(), 2, '签发之后名单没多出那一条');
    assert.equal($('#tk-pass').value, '', '密码框没清空');

    leave();
    assert.deepEqual(onPage(LEGACY_SECRET), [], '离开访问令牌页后明文还留在页面里');
    await enter();
    assert.deepEqual(onPage(LEGACY_SECRET), [], '回到访问令牌页又看得到上一把明文');
  });

  await check('吊销先确认：取消不发请求；确认后名单更新', async () => {
    freshPage();
    const srv = server();
    await enter();
    const questions = [];
    globalThis.answerAsk = async spec => { questions.push(spec); return false; };
    $('#token-list').querySelector('button').click();
    await settle();
    assert.equal(questions.length, 1, '吊销之前没问一句');
    assert.ok(!srv.calls.some(c => c.endsWith('/revoke')), '取消了还是发了吊销请求');

    globalThis.answerAsk = async () => true;
    const before = srv.calls.filter(c => c === 'GET /event-tokens').length;
    $('#token-list').querySelector('button').click();
    await settle();
    assert.ok(srv.calls.includes('POST /event-tokens/fp-old/revoke'), '确认后没发吊销请求');
    assert.equal(srv.calls.filter(c => c === 'GET /event-tokens').length, before + 1, '吊销后没重取名单');
    assert.match($('#token-list').textContent, /已吊销/, '名单没跟着变成已吊销');
    assert.equal($('#token-list').querySelector('button'), null, '已吊销的那一把还留着吊销按钮');
  });

  await check('没设登录密码的机器：签发处说明要先设控制台密码，不抛错', async () => {
    freshPage();
    const srv = server();
    store.totpRequired = false;
    await enter();
    srv.issueReply = {status: 400, body: {reason: 'auth_disabled', message: '这台机器没有设置控制台登录密码，没有可校验的凭据'}};
    await issueLegacy();
    await settle();
    assert.match($('#tk-msg').textContent, /控制台密码/, '没说要先设控制台密码');
    assert.equal($('#tk-msg').hidden, false);
    assert.equal($('#tk-value'), null);
    store.totpRequired = true;
  });
} else if (mode === 'late') {
  await check('只读口令：签发回包迟到、人已离开本页时不写明文', async () => {
    freshPage();
    const srv = server();
    await enter();
    srv.hold.add(ISSUE_LEGACY);
    await issueLegacy();
    await settle();
    leave();
    assert.equal(srv.release(ISSUE_LEGACY), 1, '签发请求没发出去，这一格量不到东西');
    await settle();
    assert.deepEqual(onPage(LEGACY_SECRET), [], '人走了，迟到的回包还是把明文写进了页面');
  });

  await check('只读口令：离开又回来、页面还在载入时才到的回包，回来的页上看不到明文', async () => {
    freshPage();
    const srv = server();
    await enter();
    srv.hold.add(ISSUE_LEGACY);
    await issueLegacy();
    await settle();
    leave();
    srv.hold = new Set([LIST_API]);
    const entering = startEnter();
    await settle();
    assert.equal(srv.release(ISSUE_LEGACY), 1, '签发请求没发出去，这一格量不到东西');
    await settle();
    assert.deepEqual(onPage(LEGACY_SECRET), [], '回到本页、清单还没取回时，上一趟迟到的回包把明文写了上来');
    srv.release(LIST_API);
    await entering;
    await settle();
    assert.deepEqual(onPage(LEGACY_SECRET), [], '回到本页后，上一趟迟到的回包把明文写了上来');
  });

  await check('访问令牌：签发回包迟到、人已离开本页时不写明文', async () => {
    freshPage();
    const srv = server();
    store.tab = 'api-tokens';
    await apiTokens.loadApiTokens();
    srv.hold.add(ISSUE_API);
    await issueApi();
    await settle();
    leave();
    assert.equal(srv.release(ISSUE_API), 1, '签发请求没发出去，这一格量不到东西');
    await settle();
    assert.deepEqual(onPage(API_SECRET), [], '人走了，迟到的回包还是把访问令牌明文写进了页面');
  });

  await check('访问令牌：离开又回来之后才到的回包，回来的页上也看不到明文', async () => {
    freshPage();
    const srv = server();
    store.tab = 'api-tokens';
    await apiTokens.loadApiTokens();
    srv.hold.add(ISSUE_API);
    await issueApi();
    await settle();
    leave();
    srv.hold = new Set();
    store.tab = 'api-tokens';
    await apiTokens.loadApiTokens();
    assert.equal(srv.release(ISSUE_API), 1, '签发请求没发出去，这一格量不到东西');
    await settle();
    assert.deepEqual(onPage(API_SECRET), [], '回到本页后，上一趟迟到的回包把访问令牌明文写了上来');
  });

  await check('访问令牌：签发成功、重取名单时离开，名单回来后不写明文', async () => {
    freshPage();
    const srv = server();
    await enter();
    srv.hold.add(LIST_API);
    $('#at-name').value = '备份脚本';
    // 小桩的 click 不返回监听函数的结果，直接调用已绑定的处理函数以等到签发流程结束。
    const issuing = $('#at-issue-btn').listeners.click[0]();
    const deadline = Date.now() + 5000;
    const listHeld = () => srv.held.some(item => item.key === LIST_API);
    while (!listHeld() && Date.now() < deadline) await delay(10);
    assert.ok(listHeld(), '签发成功后没有发出重取名单的请求');

    leave();
    assert.equal(srv.release(LIST_API), 1, '应放行一次重取名单的请求');
    await issuing;
    assert.deepEqual(onPage(API_SECRET), [], '人走了，名单回来后还是把访问令牌明文写进了页面');
  });

  await check('访问令牌：人一直在本页时照常显示明文（阳性对照）', async () => {
    freshPage();
    server();
    store.tab = 'api-tokens';
    await apiTokens.loadApiTokens();
    await issueApi();
    await settle();
    assert.equal($('#at-value')?.value, API_SECRET, '没走开也没显示访问令牌明文，上面几格因此不作数');
  });
} else if (mode === 'member') {
  for (const [label, singleStreamer] of [['成员', null], ['只管一位主播的成员', {uid: '7', detailHash: '#/streamers/site/7'}]]) {
    await check(label + '：看不到只读口令那一节，不请求 /event-tokens，上半照旧', async () => {
      freshPage();
      Object.assign(store, {role: 'MEMBER', singleStreamer});
      const srv = server({admin: false});
      await enter();
      assert.ok(section(), '访问令牌页上没有只读口令那一节，这一格量不到东西');
      assert.equal(section().hidden, true, label + '看得到只给管理员的那一节');
      assert.ok(!srv.calls.includes('GET /event-tokens'), label + '打开访问令牌页时请求了 /event-tokens');
      assert.equal($('#token-issue').innerHTML, '', label + '的页上建出了只读口令签发表单');
      assert.equal($('#token-load')?.hidden ?? true, true, label + '的页上落了一句报错');
      assert.equal($('#at-load').hidden, true, '上半访问令牌报错了：' + $('#at-load').textContent);
      assert.ok($('#at-issue-btn'), '上半访问令牌的签发表单不见了');
    });
  }
} else {
  console.log('不认识的格子：' + mode);
  process.exit(2);
}

console.log('跑了 ' + checks + ' 格，红 ' + failures + ' 格');
process.exit(failures ? 1 : 0);
