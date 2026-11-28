import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {MiniNode, bracedFrom} from './layout-dom.mjs';
import {store} from '../../../main/resources/config-ui/store.js';

const ui = new URL('../../../main/resources/config-ui/', import.meta.url);
const js = readFileSync(new URL('main.js', ui), 'utf8');
const html = readFileSync(new URL('index.html', ui), 'utf8');
const slice = (from, to) => js.slice(js.indexOf(from), js.indexOf(to));
const setup = `export default function ({store, api, $, el, document, location, window}) {
  const noop = () => {};
  const holdPageHeight = noop, markDirty = noop, focusCard = noop, syncLogView = noop;
  const clearIssuedToken = noop, stopFollow = noop, stopWatchingGroups = noop;
  const registerPageChangeSource = noop, callPage = noop, shouldOpenSetup = () => false;
  const homeStatus = null, homeLogin = null;
  ${slice('const pages = [];', 'async function mountPages(')}
  ${slice('const PAGE_TAB =', 'function holdPageHeight(')}
  ${slice('const NAV_ICON_SHELL', 'function mountTopPage(')}
  ${['async function mountPages(', 'function mountTopPage(', 'function parseHash(', 'function applyRoute(']
    .map(marker => bracedFrom(js, marker)).join('\n')}
  return {mountPages, applyRoute};
}`;
const {default: bind} = await import('data:text/javascript,' + encodeURIComponent(setup));

function el(tag, cls = '') {
  const node = new MiniNode(tag);
  node.className = cls;
  node.dataset = {};
  node.append = text => node.appendChild(Object.assign(new MiniNode('#text'), {textContent: text}));
  node.removeAttribute = key => delete node.attributes[key];
  Object.defineProperty(node, 'nextElementSibling', {get() {
    const children = node.parentNode.children;
    return children[children.indexOf(node) + 1] || null;
  }});
  return node;
}

async function mount(pages) {
  Object.assign(store, {role: 'ADMIN', authReady: true, pages: []});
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
  const current = () => nav.children.find(link => link.getAttribute('aria-current') === 'page');
  const location = {hash: '#/home'};
  const $ = selector => ({'#nav': nav, '#main': main, '#nav a[aria-current="page"]': current()})[selector];
  const document = {
    documentElement: el('html'),
    querySelectorAll: selector => selector === '#nav a' ? nav.children : selector === '.page' ? main.children : [],
  };
  const {mountPages, applyRoute} = bind({store, api: async () => ({pages}), $, el, document,
    location, window: {scrollTo() {}}});
  await mountPages({active: true, controller: new AbortController()});
  return {
    nav: () => nav.children.map(link => link.dataset.page),
    current: () => current()?.dataset.page,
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

const installed = await mount(['streamers', 'push', 'outbox', 'live-interact'].map(id => top(id)));
await check('管理员导航八项按新顺序且均可打开', () => {
  assert.deepEqual(installed.nav(), ['home', 'streamers', 'push', 'links', 'log', 'outbox', 'live-interact', 'settings']);
  for (const id of installed.nav()) {
    assert.equal(installed.open('#/' + id).id, 'page-' + id);
    assert.equal(installed.current(), id);
  }
});

console.log('跑了 ' + checks + ' 格，红 ' + failures + ' 格');
process.exitCode = failures ? 1 : 0;
