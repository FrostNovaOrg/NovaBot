import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {MiniNode, bracedFrom} from './layout-dom.mjs';
import {store} from '../../../main/resources/config-ui/store.js';

const ui = new URL('../../../main/resources/config-ui/', import.meta.url);
const js = readFileSync(new URL('main.js', ui), 'utf8');
const html = readFileSync(new URL('index.html', ui), 'utf8');
const slice = (from, to) => js.slice(js.indexOf(from), js.indexOf(to));
const setup = `export default function ({store, api, $, el, document, location, window, clearIssuedApiToken,
  clearIssuedToken}) {
  const noop = () => {};
  const holdPageHeight = noop, markDirty = noop, focusCard = noop, syncLogView = noop;
  const stopFollow = noop, stopWatchingGroups = noop;
  const registerPageChangeSource = noop, callPage = noop, shouldOpenSetup = () => false;
  const homeStatus = null, homeLogin = null;
  ${slice('const pages = [];', 'async function mountPages(')}
  ${slice('const PAGE_TAB =', 'function holdPageHeight(')}
  ${slice('const NAV_ICON_SHELL', 'function mountTopPage(')}
  ${['async function mountPages(', 'function mountTopPage(', 'function parseHash(', 'function applyRoute(']
    .map(marker => bracedFrom(js, marker)).join('\n')}
  return {mountPages, applyRoute, applyRoleView, groupTopPageLinks};
}`;
const {default: bind} = await import('data:text/javascript,' + encodeURIComponent(setup));

function el(tag, cls = '') {
  const node = new MiniNode(tag);
  node.className = cls;
  node.dataset = {};
  node.append = text => node.appendChild(Object.assign(new MiniNode('#text'), {textContent: text}));
  node.removeAttribute = key => delete node.attributes[key];
  node.remove = () => { node.parentNode.children = node.parentNode.children.filter(child => child !== node); };
  return node;
}

async function mount(pages, {role = 'ADMIN', singleStreamer = null} = {}) {
  Object.assign(store, {role, singleStreamer, authReady: true, pages: []});
  const nav = el('nav');
  const main = el('main');
  const navHtml = html.match(/<nav class="nav" id="nav">([\s\S]*?)<\/nav>/)[1];
  for (const [, id] of navHtml.matchAll(/data-page="([^"]+)"/g)) {
    const link = el('a');
    link.dataset.page = id;
    nav.appendChild(link);
    const page = el('section', 'page');
    page.id = 'page-' + id;
    main.appendChild(page);
  }
  nav.querySelector = selector => nav.children.find(link => selector === '[data-page="' + link.dataset.page + '"]') || null;
  assert.ok(html.includes('id="side-api-tokens"'));
  const tokens = el('a');
  tokens.dataset.page = 'api-tokens';
  const tokensPage = el('section', 'page');
  tokensPage.id = 'page-api-tokens';
  const tokensHtml = html.match(/id="page-api-tokens">([\s\S]*?)<div class="nv-card/)[1];
  tokensPage.innerHTML = tokensHtml;
  const back = tokensPage.querySelector('#api-tokens-back');
  main.appendChild(tokensPage);
  const current = () => [...nav.children, tokens].find(link => link.getAttribute('aria-current') === 'page');
  const location = {hash: '#/home'};
  const $ = selector => ({'#nav': nav, '#main': main, '#side-api-tokens': tokens,
    '#api-tokens-back': back,
    '#nav a[aria-current="page"]': nav.children.find(link => link.getAttribute('aria-current') === 'page')})[selector];
  const selections = {'#side-api-tokens': [tokens], '.page': main.children};
  const document = {
    documentElement: el('html'),
    querySelectorAll: selector => selector === '#nav a' ? nav.children : selections[selector] || [],
  };
  let cleared = 0;
  let legacyCleared = 0;
  const {mountPages, applyRoute, applyRoleView, groupTopPageLinks} = bind({store,
    api: async () => ({pages, accessiblePages: pages.map(page => page.id)}), $, el, document,
    location, window: {scrollTo() {}}, clearIssuedApiToken: () => { cleared++; },
    clearIssuedToken: () => { legacyCleared++; }});
  applyRoleView();
  await mountPages({active: true, controller: new AbortController()});
  groupTopPageLinks();
  return {
    nav: () => nav.children.map(link => link.dataset.page),
    current: () => current()?.dataset.page,
    tokenCurrent: () => tokens.getAttribute('aria-current'),
    backHref: () => back && !back.hidden ? back.querySelector('a').getAttribute('href') : null,
    hash: () => location.hash,
    cleared: () => cleared,
    legacyCleared: () => legacyCleared,
    open(hash) {
      location.hash = hash;
      applyRoute(false);
      return main.children.find(page => page.classList.contains('on'));
    },
  };
}

const script = 'data:text/javascript,export function render(container) { container.textContent = "页面已载入"; }';
const top = (id, extra = {}) => ({id, script, slot: 'top', displayName: id, ...extra});
let failures = 0;
let checks = 0;
async function check(name, fn) {
  checks++;
  try {
    await fn();
    console.log('绿 ' + name);
  } catch (error) {
    failures++;
    console.error('红 ' + name + '：' + error.message);
  }
}

const child = top('history', {parent: 'push'});
const linked = await mount([child, top('push')]);
await check('父页在场时，子页在共享清单里且省去独立入口', () => {
  assert.ok(!linked.nav().includes('history'), '子页独立入口仍存在');
  assert.deepEqual(store.pages.map(page => page.id), ['history', 'push']);
});
await check('直达子页时显示子页内容并点亮父页', () => {
  const page = linked.open('#/history');
  assert.equal(page.id, 'page-history');
  assert.equal(page.textContent, '页面已载入');
  assert.equal(linked.current(), 'push');
});
await check('父页排在子页前面时也收起子页入口并点亮父页', async () => {
  const parentFirst = await mount([top('push'), child]);
  assert.deepEqual(parentFirst.nav(), linked.nav());
  assert.equal(parentFirst.open('#/history').id, 'page-history');
  assert.equal(parentFirst.current(), 'push');
});

const fallback = await mount([child]);
await check('父页缺席时，子页保有入口和高亮', () => {
  assert.ok(fallback.nav().includes('history'));
  assert.equal(fallback.open('#/history').id, 'page-history');
  assert.equal(fallback.current(), 'history');
});

const builtin = await mount([top('history', {parent: 'links'})]);
await check('归在内置页下的子页点亮该内置页', () => {
  assert.ok(!builtin.nav().includes('history'), '子页独立入口仍存在');
  assert.equal(builtin.open('#/history').id, 'page-history');
  assert.equal(builtin.current(), 'links');
});

await check('成员侧栏访问令牌仍可用作父入口', async () => {
  const sidebar = await mount([top('history', {parent: 'api-tokens'})], {role: 'MEMBER'});
  assert.ok(!sidebar.nav().includes('history'), '子页独立入口仍存在');
  assert.equal(sidebar.open('#/history').id, 'page-history');
  assert.equal(sidebar.current(), 'api-tokens');
});

for (const [label, role] of [['管理员', 'ADMIN'], ['未设密码的本机', null]]) {
  await check(label + '直达访问令牌页，导航亮设置', async () => {
    const console = await mount([], {role});
    assert.equal(console.open('#/api-tokens')?.id, 'page-api-tokens');
    assert.equal(console.current(), 'settings');
    assert.equal(console.tokenCurrent(), null);
  });
}

await check('访问令牌页可返回设置，离开时清掉刚签发的明文', async () => {
  const console = await mount([]);
  console.open('#/api-tokens');
  assert.equal(console.backHref(), '#/settings');
  assert.equal(console.open(console.backHref())?.id, 'page-settings');
  assert.equal(console.cleared(), 1);
  assert.equal(console.legacyCleared(), 1, '离开访问令牌页时没清掉只读口令的明文');
});

await check('旧地址 #/tokens 转到访问令牌页', async () => {
  const console = await mount([]);
  console.open('#/tokens');
  assert.equal(console.hash(), '#/api-tokens');
});

for (const [label, singleStreamer] of [['多主播成员', null],
  ['单主播成员', {uid: '7', detailHash: '#/streamers/site/7'}]]) {
  await check(label + '访问令牌亮侧栏入口，设置不可进入', async () => {
    const console = await mount([], {role: 'MEMBER', singleStreamer});
    assert.equal(console.open('#/api-tokens')?.id, 'page-api-tokens');
    assert.equal(console.tokenCurrent(), 'page');
    assert.equal(console.backHref(), null);
    console.open('#/settings');
    assert.equal(console.hash(), singleStreamer?.detailHash || '#/home');
  });
}

await check('普通插件整页排在首页和连接之间', async () => {
  const standalone = await mount([top('history')]);
  assert.deepEqual(standalone.nav(), ['home', 'history', 'links', 'log', 'settings']);
});

await check('内置父路由没有入口时，子页保有入口和高亮', async () => {
  const setup = await mount([top('history', {parent: 'setup'})]);
  assert.ok(setup.nav().includes('history'), '初始设置没有入口，子页应保留独立入口');
  assert.equal(setup.open('#/history').id, 'page-history');
  assert.equal(setup.current(), 'history');
});

await check('父页并入另一页时，子页保有入口和高亮', async () => {
  const chain = await mount([top('history', {parent: 'archive'}), top('archive', {parent: 'push'}), top('push')]);
  assert.ok(chain.nav().includes('history'), '父页已并入推送，子页应保留独立入口');
  assert.ok(!chain.nav().includes('archive'));
  assert.equal(chain.open('#/history').id, 'page-history');
  assert.equal(chain.current(), 'history');
  assert.equal(chain.open('#/archive').id, 'page-archive');
  assert.equal(chain.current(), 'push');
});

await check('两个插件页互指时，各自保有入口和高亮', async () => {
  const cycle = await mount([top('history', {parent: 'archive'}), top('archive', {parent: 'history'})]);
  for (const id of ['history', 'archive']) {
    assert.ok(cycle.nav().includes(id), id + ' 应保留独立入口');
    assert.equal(cycle.open('#/' + id).id, 'page-' + id);
    assert.equal(cycle.current(), id);
  }
});

const installed = await mount([top('streamers'), top('push'), top('outbox', {parent: 'push'}),
  top('live-interact', {parent: 'streamers'})]);
await check('装齐插件时管理员导航六项，子页可直达并点亮父页', () => {
  assert.deepEqual(installed.nav(), ['home', 'streamers', 'push', 'links', 'log', 'settings']);
  for (const id of installed.nav()) {
    assert.equal(installed.open('#/' + id).id, 'page-' + id);
    assert.equal(installed.current(), id);
  }
  assert.equal(installed.open('#/outbox').id, 'page-outbox');
  assert.equal(installed.current(), 'push');
  for (const hash of ['#/live-interact', '#/live-interact/bilibili/501']) {
    assert.equal(installed.open(hash).id, 'page-live-interact');
    assert.equal(installed.current(), 'streamers');
  }
});

console.log('跑了 ' + checks + ' 格，红 ' + failures + ' 格');
process.exitCode = failures ? 1 : 0;
