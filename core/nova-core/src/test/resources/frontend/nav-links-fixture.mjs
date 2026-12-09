import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {MiniNode, bracedFrom} from './layout-dom.mjs';

const ui = new URL('../../../main/resources/config-ui/', import.meta.url);
const js = readFileSync(new URL('main.js', ui), 'utf8');
const html = readFileSync(new URL('index.html', ui), 'utf8');
const slice = (from, to) => js.slice(js.indexOf(from), js.indexOf(to));
const setup = `export default function ({store, api, $, el, document, location, refreshHome, callPage}) {
  const noop = () => {};
  const holdPageHeight = noop, markDirty = noop, focusCard = noop, syncLogView = noop;
  const stopFollow = noop, leaveSettings = noop, registerPageChangeSource = noop, renderStatus = noop, refreshPages = noop;
  const shouldOpenSetup = () => false, homeStatus = null, homeLogin = null;
  const window = {scrollTo: noop}, CONSOLE = '/config';
  ${slice('const pages = [];', 'async function mountPages(')}
  ${slice('const PAGE_TAB =', 'function holdPageHeight(')}
  ${slice('const NAV_ICON_SHELL', 'function mountTopPage(')}
  ${['async function mountPages(', 'function mountTopPage(', 'function parseHash(', 'function applyRoute(']
    .map(marker => bracedFrom(js, marker)).join('\n')}
  ${slice('// 点已经选中的那一项', '// 保存栏折行')}
  return {mountPages, applyRoute, applyRoleView, applySingleStreamerView, groupTopPageLinks};
}`;
const {default: bind} = await import('data:text/javascript,' + encodeURIComponent(setup));

function el(tag, cls = '') {
  const node = new MiniNode(tag);
  node.className = cls;
  node.dataset = {};
  for (const attr of ['href', 'target', 'rel']) {
    Object.defineProperty(node, attr, {set: value => node.setAttribute(attr, value)});
  }
  node.append = text => node.appendChild(Object.assign(new MiniNode('#text'), {textContent: text}));
  node.removeAttribute = key => delete node.attributes[key];
  node.remove = () => { node.parentNode.children = node.parentNode.children.filter(child => child !== node); };
  node.replaceChildren = (...children) => {
    node.textContent = '';
    children.forEach(child => node.appendChild(child));
  };
  return node;
}

const script = 'data:text/javascript,' + encodeURIComponent(`export function detailHash(platform, uid) {
  return '#/streamers/' + platform + '/' + uid;
}`);
const pages = ['streamers', 'push'].map(id => ({id, script, slot: 'top', displayName: id}));
const views = [
  {name: '管理员', role: 'ADMIN', routes: ['home', 'streamers', 'push', 'links', 'log', 'settings']},
  {name: '成员', role: 'MEMBER', routes: ['home', 'streamers', 'push']},
  {name: '单主播成员', role: 'MEMBER', uid: '7', routes: ['streamers', 'push']},
];
const navLinks = [
  {name: '服务首页', url: 'https://example.invalid/'},
  {name: '服务状态', url: 'http://status.example.invalid:8080/'},
];

async function mount(view, navLinks) {
  const store = {role: view.role, authReady: true, singleStreamer: view.uid ? {uid: view.uid, platform: 'site'} : null};
  const nav = el('nav');
  const main = el('main');
  const navHtml = html.match(/<nav class="nav" id="nav">([\s\S]*?)<\/nav>/)[1];
  for (const [, href, id] of navHtml.matchAll(/href="([^"]+)" data-page="([^"]+)"/g)) {
    const link = el('a');
    link.href = href;
    link.dataset.page = id;
    nav.appendChild(link);
    const page = el('section', 'page');
    page.id = 'page-' + id;
    main.appendChild(page);
  }
  nav.querySelector = selector => nav.children.find(link => selector === '[data-page="' + link.dataset.page + '"]') || null;
  const nodes = {'#nav': nav, '#main': main, '.brand-name': el('div'), '.brand-mark': el('div')};
  const selections = {'.page': main.children};
  const document = {
    documentElement: el('html'),
    querySelectorAll: selector => selector === '#nav a' ? nav.children.slice() : selections[selector] || [],
  };
  const location = {hash: '#/home'};
  const refreshed = [];
  const console = bind({store, api: async () => ({pages, accessiblePages: pages.map(page => page.id), navLinks}),
    $: selector => nodes[selector], el, document, location,
    refreshHome: () => refreshed.push('home'),
    callPage: (page, action) => { if (action === 'refresh') refreshed.push(page.meta.id); },
  });
  console.applyRoleView();
  await console.mountPages({active: true, controller: new AbortController()});
  console.applySingleStreamerView();
  console.groupTopPageLinks();
  const open = hash => { location.hash = hash; console.applyRoute(); };
  return {nav, location, open, refreshed};
}

let failures = 0;
let checks = 0;
async function check(name, run) {
  checks++;
  try {
    await run();
    console.log('绿 ' + name);
  } catch (error) {
    failures++;
    console.error('红 ' + name + '：' + error.message);
  }
}

for (const view of views) {
  await check(view.name + '的导航末尾显示两条链接并在新标签页打开', async () => {
    const {nav} = await mount(view, navLinks);
    assert.deepEqual(nav.children.slice(0, view.routes.length).map(link => link.dataset.page), view.routes);
    const external = nav.children.slice(view.routes.length);
    assert.equal(external.length, 2, '导航末尾应有两条外部链接');
    external.forEach((link, index) => {
      assert.equal(link.tagName, 'a');
      assert.equal(link.textContent, navLinks[index].name);
      assert.equal(link.getAttribute('href'), navLinks[index].url);
      assert.equal(link.getAttribute('target'), '_blank');
      assert.equal(link.getAttribute('rel'), 'noopener noreferrer');
    });
  });
  await check(view.name + '未配置链接时保留原有导航', async () => {
    const {nav} = await mount(view, []);
    assert.deepEqual(nav.children.map(link => link.dataset.page), view.routes);
  });
}

await check('链接名称按纯文本显示，不生成图片元素', async () => {
  const name = '<img src=x onerror=alert(1)>';
  const {nav} = await mount(views[0], [{name, url: 'https://example.invalid/'}]);
  assert.equal(nav.children.at(-1).textContent, name);
  assert.equal(nav.querySelectorAll('img').length, 0);
});

await check('外部链接保留默认点击行为，内置页和插件页照常高亮与刷新', async () => {
  const {nav, location, open, refreshed} = await mount(views[0], navLinks);
  const external = nav.children.at(-1);
  assert.equal(external.getAttribute('href'), navLinks.at(-1).url);
  for (const id of ['home', 'push']) {
    const hash = '#/' + id;
    open(hash);
    const active = nav.children.filter(link => link.getAttribute('aria-current') === 'page');
    assert.deepEqual(active.map(link => link.dataset.page), [id]);
    active[0].click();
    assert.deepEqual(refreshed.slice(-2), [id, id]);
    const before = refreshed.length;
    external.dispatchEvent({type: 'click', preventDefault() { assert.fail('外部链接的默认点击被取消'); }});
    assert.equal(location.hash, hash);
    assert.equal(refreshed.length, before);
    assert.deepEqual(external.listeners.click || [], []);
    assert.equal(external.getAttribute('aria-current'), null);
  }
});

console.log('跑了 ' + checks + ' 格，红 ' + failures + ' 格');
process.exitCode = failures ? 1 : 0;
