/**
 * 设置页导航高亮：整页高度变了要重判
 *
 * 抓的用户故障：设置页上方提示条出现或收起（页底那块变高变矮一个样），页面没滚动，
 * 左边导航还亮着先前那一组——「已经滚到最底就亮最后一组」那条判定读的是整页高度，
 * 整页高度变了却不重判，亮着的那一组是按旧高度算出来的。
 *
 * 四格：① #groups 以外的内容变高、不滚动，高亮跟着重判；②顶栏长高时 --side-h 跟着
 * 重量（窄屏吸顶的目录按它让开，值停在旧高度上时目录被顶栏盖住）；阳性对照（桩真跑
 * 得起来、亮得出一组）；拆页收尾（观察器断得干净，页面切走不留着空转）。
 *
 * 场景的数：视口高 800、已滚到 500、页面高 1300（正好在最底），三个组 200-600、
 * 600-1000、1000-1300 全在视口 [500,1300] 里。提示条长高 100 后三个组整体下移 100、
 * 页面高变 1400：#groups 自己的盒子高度不变，没有任何一组进出视口，页面一格没滚。
 * 按现有判定，提示条出现前亮最后一组 g3，出现后该亮看得见的最上面那组 g1。
 *
 * 由 SettingsNavHighlightTest 拉起。量的是源码树里 settings.js 那一份，不是构建产物里的副本。
 * 顶栏的高度在这里是桩上的一个数：真布局（折行、字号、机型）要浏览器才量得出来。
 */

import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {MiniNode} from './layout-dom.mjs';
import {currentGroupId} from '../../../main/resources/config-ui/settings-model.js';

const ui = join(dirname(fileURLToPath(import.meta.url)), '../../../main/resources/config-ui');
const src = readFileSync(join(ui, 'settings.js'), 'utf8');

const failures = [];
let checks = 0;

function eq(actual, expected, what) {
  checks++;
  const a = JSON.stringify(actual);
  const b = JSON.stringify(expected);
  if (a !== b) failures.push(what + '：得到 ' + a + '，应为 ' + b);
}

/**
 * 从 marker 起，按花括号配平截到该块的闭合括号（含声明本身）
 *
 * 字符串与注释里的花括号不算层。截到块尾，不按「下一个空行」。
 */
function bracedFrom(text, marker) {
  const start = text.indexOf(marker);
  if (start < 0) return '';
  const open = text.indexOf('{', start + marker.length);
  if (open < 0) return '';
  let depth = 0;
  let quote = '';
  for (let i = open; i < text.length; i++) {
    const c = text[i];
    const prev = i > 0 ? text[i - 1] : '';
    if (quote) {
      if (c === quote && prev !== '\\') quote = '';
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      quote = c;
      continue;
    }
    if (c === '/' && text[i + 1] === '/') {
      const nl = text.indexOf('\n', i);
      i = nl < 0 ? text.length : nl;
      continue;
    }
    if (c === '/' && text[i + 1] === '*') {
      const end = text.indexOf('*/', i + 2);
      i = end < 0 ? text.length : end + 1;
      continue;
    }
    if (c === '{') depth++;
    else if (c === '}') {
      depth--;
      if (depth === 0) return text.slice(start, i + 1);
    }
  }
  return '';
}

function loadFn(text, marker, params, args) {
  const body = bracedFrom(text, marker);
  if (!body) throw new Error('no ' + marker);
  return new Function(...params,
    body + '\nreturn ' + marker.slice(marker.indexOf(' ') + 1).replace(/\(.*/, '') + ';')(...args);
}

// ---------- 页面的数 ----------
// 提示条在 #groups 之外。它长高 100，整页变高、三个组下移，#groups 自己的盒子高度不变
const layout = {
  scroll: 500,
  viewport: 800,
  page: 1300,
  groupsTop: 200,
  groupsHeight: 1100,
  // 窄屏顶栏（#side）此刻的高：内容落地、折行都会改它，量出来的数进 --side-h
  sideHeight: 64,
  // 窄屏吸顶的组目录（#grp-nav）此刻的高。它与顶栏一起构成「吸在视口顶上那几块」，
  // 判「哪一组算当前」时一并让开
  navHeight: 40,
  groups: [
    {id: 'g1', top: 200, bottom: 600},
    {id: 'g2', top: 600, bottom: 1000},
    {id: 'g3', top: 1000, bottom: 1300},
  ],
};

function bannerAppears() {
  layout.page += 100;
  layout.groupsTop += 100;
  for (const g of layout.groups) {
    g.top += 100;
    g.bottom += 100;
  }
}

// ---------- 最小 DOM 桩 ----------
// 每个桩带 boxHeight()：被观察的那一层尺寸变了才对应回调，与真的 ResizeObserver 同规矩。
// 「提示条长高」只改整页高度与各组坐标，#groups 的盒子高度不动。

function sectionStub(g) {
  return {
    tag: 'div',
    dataset: {grp: g.id},
    isConnected: true,
    classList: {contains: () => false},
    getBoundingClientRect() {
      return {top: g.top - layout.scroll, height: g.bottom - g.top};
    },
    boxHeight() {
      return g.bottom - g.top;
    },
  };
}

function linkStub(id) {
  const set = new Set();
  return {
    tag: 'a',
    attrs: {'data-grp-link': id},
    classList: {
      toggle(name, force) {
        if (force) set.add(name); else set.delete(name);
      },
      contains(name) {
        return set.has(name);
      },
    },
    getAttribute(key) {
      return key in this.attrs ? this.attrs[key] : null;
    },
  };
}

const sections = layout.groups.map(sectionStub);
const links = layout.groups.map(g => linkStub(g.id));
const groupsHost = {
  tag: 'div',
  id: 'groups',
  getBoundingClientRect() {
    return {top: layout.groupsTop - layout.scroll, height: layout.groupsHeight};
  },
  boxHeight() {
    return layout.groupsHeight;
  },
};
// 窄屏顶栏：高度随内容变，一变 --side-h 就得重新量
const sideHost = {
  tag: 'div',
  id: 'side',
  get offsetHeight() {
    return layout.sideHeight;
  },
  boxHeight() {
    return layout.sideHeight;
  },
};
// 窄屏吸顶的组目录：与顶栏同为吸在视口顶上的那几块
const navHost = {
  tag: 'div',
  id: 'grp-nav',
  get offsetHeight() {
    return layout.navHeight;
  },
  boxHeight() {
    return layout.navHeight;
  },
};
const fake$ = sel => (sel === '#side' ? sideHost : sel === '#grp-nav' ? navHost : null);
const documentElement = {
  get scrollHeight() {
    return layout.page;
  },
  boxHeight() {
    return layout.page;
  },
  // syncSideHeight 往根上写 --side-h（窄屏顶栏的实测高度，样式那边吸顶用）。
  // 吸顶那一段是纯样式叠层，真布局（折行、字号）要浏览器才量得出来；
  // 这里判的是「顶栏一变高，这个数有没有跟着重量」
  style: {
    setProperty(name, value) {
      this[name] = value;
    },
  },
};
const body = {
  get scrollHeight() {
    return layout.page;
  },
  boxHeight() {
    return layout.page;
  },
};
const fakeDocument = {
  documentElement,
  body,
  getElementById(id) {
    if (id === 'groups') return groupsHost;
    if (id === 'side') return sideHost;
    return null;
  },
  querySelectorAll(selector) {
    if (selector === '.setgrp[data-grp]') return sections;
    if (selector === '#grp-nav [data-grp-link]') return links;
    return [];
  },
};

const winListeners = new Map();
const fakeWindow = {
  get scrollY() {
    return layout.scroll;
  },
  get innerHeight() {
    return layout.viewport;
  },
  // 本尺的场景是窄屏（顶栏与目录都吸顶），headerHeight 量屏走这一支
  matchMedia: () => ({matches: true}),
  addEventListener(type, fn) {
    const list = winListeners.get(type) || [];
    list.push(fn);
    winListeners.set(type, list);
  },
  removeEventListener(type, fn) {
    const list = winListeners.get(type) || [];
    const at = list.indexOf(fn);
    if (at >= 0) list.splice(at, 1);
  },
};

// ---------- 观察器与帧 ----------
// 两个观察器的实例都收着，断没断开由拆页那格看
const roInstances = [];
const ioInstances = [];

function ResizeObserver(callback) {
  this.callback = callback;
  this.targets = new Set();
  this.sizes = new Map();
  this.disconnected = false;
  roInstances.push(this);
}
ResizeObserver.prototype.observe = function (el) {
  this.targets.add(el);
  this.sizes.set(el, el.boxHeight());
};
ResizeObserver.prototype.unobserve = function (el) {
  this.targets.delete(el);
  this.sizes.delete(el);
};
ResizeObserver.prototype.disconnect = function () {
  this.disconnected = true;
  this.targets.clear();
  this.sizes.clear();
};

function IntersectionObserver(callback, options) {
  this.callback = callback;
  this.options = options;
  this.targets = new Set();
  this.disconnected = false;
  ioInstances.push(this);
}
IntersectionObserver.prototype.observe = function (el) {
  this.targets.add(el);
};
IntersectionObserver.prototype.disconnect = function () {
  this.disconnected = true;
  this.targets.clear();
};

/** 尺寸变了的那几层对应回调（页面布局变了之后调，跟真观察器同规矩） */
function notifyResizeObservers() {
  for (const inst of roInstances) {
    if (inst.disconnected) continue;
    let changed = false;
    for (const el of inst.targets) {
      const now = el.boxHeight();
      if (inst.sizes.get(el) !== now) {
        inst.sizes.set(el, now);
        changed = true;
      }
    }
    if (changed) inst.callback();
  }
}

let rafSeq = 0;
const rafPending = new Map();

function requestAnimationFrame(fn) {
  const id = ++rafSeq;
  rafPending.set(id, fn);
  return id;
}

function cancelAnimationFrame(id) {
  rafPending.delete(id);
}

function flushRaf() {
  for (let round = 0; round < 10 && rafPending.size > 0; round++) {
    const batch = [...rafPending.values()];
    rafPending.clear();
    for (const fn of batch) fn();
  }
}

// ---------- 抽出真函数跑 ----------
// 观察器那几个名字是模块里的共有状态，抽出的函数读写的是全局那几格
globalThis.groupWatcher = null;
globalThis.groupSizer = null;
globalThis.groupMarkFrame = 0;
globalThis.groupScroll = null;
globalThis.groupResize = null;

const stopWatchingGroups = loadFn(src, 'function stopWatchingGroups(',
  ['window', 'cancelAnimationFrame'], [fakeWindow, cancelAnimationFrame]);
const headerHeight = loadFn(src, 'function headerHeight(',
  ['window', '$'], [fakeWindow, fake$]);
const pageHeight = loadFn(src, 'function pageHeight(', ['document'], [fakeDocument]);
// watchCurrentGroup 顺手还会量一次窄屏顶栏的高度（syncSideHeight）。改前还没有
// 这一句，槽位先占上、给 null
let syncSideHeight = null;
try {
  syncSideHeight = loadFn(src, 'function syncSideHeight(', ['$', 'document'],
    [fake$, fakeDocument]);
} catch (e) {
  syncSideHeight = null;
}
const watchCurrentGroup = loadFn(src, 'function watchCurrentGroup(',
  ['stopWatchingGroups', 'document', 'window', 'IntersectionObserver', 'ResizeObserver',
    'requestAnimationFrame', 'currentGroupId', 'headerHeight', 'pageHeight', 'syncSideHeight'],
  [stopWatchingGroups, fakeDocument, fakeWindow, IntersectionObserver, ResizeObserver,
    requestAnimationFrame, currentGroupId, headerHeight, pageHeight, syncSideHeight]);

/** 左边导航此刻亮着哪一组 */
function highlight() {
  for (const link of links) {
    if (link.classList.contains('cur')) return link.getAttribute('data-grp-link');
  }
  return '';
}

// ---------- 走一遍 ----------
let initial = 'missing';
let afterBanner = 'missing';
let sideAtMount = 'missing';
let afterSideGrew = 'missing';
let teardown = 'missing';
try {
  watchCurrentGroup();
  flushRaf();
  initial = highlight();
  sideAtMount = documentElement.style['--side-h'];

  bannerAppears();
  notifyResizeObservers();
  flushRaf();
  afterBanner = highlight();

  // 顶栏长高（更新按钮、退出块落地，或折行）：窗口没改大小，走的不是 resize 那条路
  layout.sideHeight = 96;
  notifyResizeObservers();
  flushRaf();
  afterSideGrew = documentElement.style['--side-h'];

  stopWatchingGroups();
  const roLeft = roInstances.filter(inst => !inst.disconnected).length;
  const ioLeft = ioInstances.filter(inst => !inst.disconnected).length;
  teardown = roInstances.length > 0 && roLeft === 0 && ioLeft === 0
    ? true
    : '尺寸观察器 ' + roInstances.length + ' 个没断 ' + roLeft
      + '，交集观察器 ' + ioInstances.length + ' 个没断 ' + ioLeft;
} catch (e) {
  initial = 'error:' + e.message;
  afterBanner = 'error:' + e.message;
  sideAtMount = 'error:' + e.message;
  afterSideGrew = 'error:' + e.message;
  teardown = 'error:' + e.message;
}

// 阳性对照：桩真跑得起来，亮得出一组（没夹具空跑）
eq(initial, 'g3', '阳性对照：滚到最底时亮最后一组');

// ---------- ① #groups 以外的内容变高、不滚动，高亮跟着重判 ----------
// 病：提示条出现或收起、页面一格没滚，左边导航还亮着先前那一组
eq(afterBanner, 'g1', '① #groups 以外的内容变高、页面没滚动，高亮跟着重判');

// ---------- ② 顶栏长高时 --side-h 跟着重量 ----------
// 病：窄屏上顶栏一变高（按钮落地、折行），目录吸顶的位置还停在旧高度上，被顶栏盖住。
// 量的是「顶栏变高有没有人重新量」——真布局（折行几行、字号）要浏览器才量得出来
eq(JSON.stringify({'挂上时量的': sideAtMount, '顶栏长高之后量的': afterSideGrew}),
  JSON.stringify({'挂上时量的': '64px', '顶栏长高之后量的': '96px'}),
  '② 顶栏长高（窗口没改大小）时 --side-h 跟着重量，目录照旧让开');

// 拆页收尾：观察器断得干净（页面切走不留着空转）
eq(teardown, true, '拆页时观察器断得干净');

const nav = new MiniNode('nav');
const el = (tag, className) => Object.assign(new MiniNode(tag), {className});
const buildNav = loadFn(src, 'function buildNav(',
  ['$', 'document', 'el', 'buildNavLink', 'ADVANCED_EYE', 'toggleAdvanced'], [
    () => nav, {querySelector: selector => selector === '[data-grp="members"]'}, el, group => {
      const button = el('button', 'pill');
      button.setAttribute('data-grp-link', group.group);
      return button;
    }, '', () => {},
  ]);
buildNav([{group: 'g1', title: '常用'}], [{group: 'g2', title: '高级组'}]);
const regularEntries = nav.children.slice(0, nav.children.findIndex(node => node.id === 'adv-nav'));
const tokens = regularEntries.at(-1);
eq({afterMembers: regularEntries.at(-2)?.getAttribute('data-grp-link') === 'members',
  tag: tokens?.tagName, text: tokens?.textContent, href: tokens?.getAttribute('href'),
  group: tokens?.getAttribute('data-grp-link')},
{afterMembers: true, tag: 'a', text: '访问令牌 →', href: '#/api-tokens', group: null},
'常用目录末项紧跟成员，直达访问令牌页且不参与组高亮');

console.log('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
for (const line of failures) console.log('  红：' + line);
process.exit(failures.length ? 1 : 0);
