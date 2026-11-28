/**
 * 访问令牌页的明文生命周期与成员视图
 *
 * 页面骨架取自 index.html，签发与离页清理调用 api-tokens.js。
 * top-page-navigation-fixture 检查离页时是否调用清理函数。
 *
 * 由 EventTokensSectionTest 拉起，参数为 late 或 member。
 */

import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {setTimeout as delay} from 'node:timers/promises';
import './layout-dom.mjs';
import {store} from '../../../main/resources/config-ui/store.js';

const ui = new URL('../../../main/resources/config-ui/', import.meta.url);
const html = readFileSync(new URL('index.html', ui), 'utf8');
// 访问令牌签发成功那一块要拼本机接口地址
globalThis.location = {origin: 'http://127.0.0.1:7827', hash: '#/api-tokens', reload() {}};

// 小桩 DOM 认不得 :checked 这类选择器；回包里不给范围，勾选的范围一律为空
document.querySelectorAll = selector => selector.includes(':') ? [] : document.body.querySelectorAll(selector);

const start = html.indexOf('<section class="page" id="page-api-tokens">');
const end = html.indexOf('<section class="page"', start + 1);
assert.ok(start >= 0 && end > start, 'index.html 里找不到访问令牌页');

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

/** 模拟访问令牌清单和签发。hold 中的请求等待 release 放行。 */
function server({admin = true} = {}) {
  const state = {
    calls: [], held: [], hold: new Set(),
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
    if (method === 'GET' && path === '/api-tokens/remote-access') {
      return reply(200, {success: true, groups: []});
    }
    return reply(404, {success: false, message: '没录这个接口：' + method + ' ' + path});
  };
  return state;
}

/** 让挂着的回包、它后面跟着的重取都走完 */
async function settle() {
  for (let i = 0; i < 20; i++) await new Promise(done => setImmediate(done));
}

const {clearIssuedApiToken, loadApiTokens} = await import(new URL('api-tokens.js', ui));

async function enter() {
  store.tab = 'api-tokens';
  await loadApiTokens();
  await settle();
}

const ISSUE_API = 'POST /api-tokens';
const LIST_API = 'GET /api-tokens';

function leave() {
  clearIssuedApiToken();
  store.tab = 'bot';
}

async function issueApi() {
  $('#at-name').value = '备份脚本';
  $('#at-issue-btn').click();
}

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
Object.assign(store, {role: 'ADMIN', singleStreamer: null, vocab: {}});

if (mode === 'late') {
  await check('访问令牌：签发回包迟到、人已离开本页时不写明文', async () => {
    freshPage();
    const srv = server();
    store.tab = 'api-tokens';
    await loadApiTokens();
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
    await loadApiTokens();
    srv.hold.add(ISSUE_API);
    await issueApi();
    await settle();
    leave();
    srv.hold = new Set();
    store.tab = 'api-tokens';
    await loadApiTokens();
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

  await check('访问令牌：签发后显示明文，离开本页时清除，回来也看不到', async () => {
    freshPage();
    server();
    store.tab = 'api-tokens';
    await loadApiTokens();
    await issueApi();
    await settle();
    assert.equal($('#at-value')?.value, API_SECRET, '没走开也没显示访问令牌明文，上面几格因此不作数');
    leave();
    assert.deepEqual(onPage(API_SECRET), [], '离开访问令牌页后明文还留在页面里');
    await enter();
    assert.deepEqual(onPage(API_SECRET), [], '回到访问令牌页又看得到上一把明文');
  });
} else if (mode === 'member') {
  for (const [label, singleStreamer] of [['成员', null], ['只管一位主播的成员', {uid: '7', detailHash: '#/streamers/site/7'}]]) {
    await check(label + '：可以签发访问令牌，只请求自己的令牌清单', async () => {
      freshPage();
      Object.assign(store, {role: 'MEMBER', singleStreamer});
      const srv = server({admin: false});
      await enter();
      assert.deepEqual(srv.calls, [LIST_API]);
      assert.equal($('#at-load').hidden, true, '访问令牌页报错了：' + $('#at-load').textContent);
      assert.equal($('#at-list-title').textContent, '我的令牌');
      assert.ok($('#at-issue-btn'), '访问令牌的签发表单不见了');

      srv.hold.add(ISSUE_API);
      await issueApi();
      assert.equal(srv.release(ISSUE_API), 1, '点击签发令牌应发出一次签发请求');
      const deadline = Date.now() + 5000;
      while ($('#at-value')?.value !== API_SECRET && Date.now() < deadline) await delay(10);
      assert.equal($('#at-value')?.value, API_SECRET, '签发回包后没有显示访问令牌明文');
      assert.deepEqual(srv.calls, [LIST_API, ISSUE_API, LIST_API], '签发后应重取一次自己的令牌清单');

      const name = $('#at-name');
      name.value = '同步脚本';
      name.dispatchEvent({type: 'keydown', key: 'Enter'});
      assert.equal(srv.release(ISSUE_API), 1, '名称框回车应发出一次签发请求');
      await settle();
    });
  }
} else {
  console.log('不认识的格子：' + mode);
  process.exit(2);
}

console.log('跑了 ' + checks + ' 格，红 ' + failures + ' 格');
process.exit(failures ? 1 : 0);
