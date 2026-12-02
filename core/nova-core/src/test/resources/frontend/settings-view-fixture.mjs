// 用真实的设置页渲染、路由和筛选逻辑操作一份小字段表。布局与远端卡片各有独立夹具。
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {MiniNode, bracedFrom} from './layout-dom.mjs';
import * as model from '../../../main/resources/config-ui/settings-model.js';

const source = name => readFileSync(new URL('../../../main/resources/config-ui/' + name, import.meta.url), 'utf8');
const noop = () => {};
const el = (tag, cls = '') => Object.assign(new MiniNode(tag), {className: cls, dataset: {}});
const walk = root => root.children.flatMap(child => [child, ...walk(child)]);
const attr = (node, name) => node.getAttribute(name) ?? node.dataset?.[name.slice(5).replace(/-(\w)/g, (_, c) => c.toUpperCase())];
function matches(node, selector) {
  const parts = /^([\w-]+)?(?:#([\w-]+))?(?:\.([\w-]+))?(?:\[([\w-]+)(?:="([^"]*)")?\])?(?::not\((.+)\))?$/.exec(selector);
  if (!parts) throw new Error('未知选择器 ' + selector);
  const [, tag, id, cls, key, value, exclude] = parts;
  return (!tag || node.tagName === tag) && (!id || node.id === id) && (!cls || node.classList.contains(cls))
    && (!key || (value === undefined ? attr(node, key) != null : attr(node, key) === value))
    && (!exclude || !matches(node, exclude));
}
MiniNode.prototype.querySelectorAll = function (selector) {
  const lists = selector.split(',').map(part => part.trim().split(/\s+/));
  return walk(this).filter(node => lists.some(parts => {
    let ancestor = node;
    for (let i = parts.length - 1; i >= 0; i--) {
      if (i < parts.length - 1) while (ancestor && !matches(ancestor, parts[i])) ancestor = ancestor.parentNode;
      if (!ancestor || !matches(ancestor, parts[i])) return false;
      ancestor = ancestor.parentNode;
    }
    return true;
  }));
};
MiniNode.prototype.querySelector = function (selector) { return this.querySelectorAll(selector)[0] || null; };
MiniNode.prototype.append = function (...nodes) { nodes.forEach(node => this.appendChild(node)); };
MiniNode.prototype.removeAttribute = function (name) { delete this.attributes[name]; };
MiniNode.prototype.getBoundingClientRect = () => ({top: 0, height: 10});
document.querySelectorAll = selector => document.body.querySelectorAll(selector);
document.getElementById = id => document.querySelector('#' + id);
const $ = selector => document.querySelector(selector);
document.body.innerHTML = source('index.html').match(/<section class="page" id="page-settings">[\s\S]*?\n  <\/section>/)[0]
  .replace(/<!--[\s\S]*?-->/g, '');
$('#only-changed').checked = false;
$('#page-settings').classList.add('on');
const field = (name, level = 'COMMON') => ({name, label: name, level, widget: 'text', defaultValue: ''});
const store = {schema: [
  {group: 'push', title: '推送', fields: [field('push.match'), field('push.match-extra', 'ADVANCED')]},
  {group: 'auth', title: '登录与安全', fields: [field('auth.base'), field('auth.match-extra', 'ADVANCED')]},
  {group: 'service', title: '服务', advanced: true, fields: [field('service.port', 'ADVANCED')]},
  {group: 'archive', title: '归档', fields: [field('archive.format', 'ADVANCED')]},
], ungrouped: [field('orphan')], values: {'auth.match-extra': 'changed'}, dirty: {}, legacy: {}, pages: [], tab: 'settings'};
const env = {...model, $, el, store, document, location: {hash: '#/settings'},
  window: {scrollY: 0, matchMedia: () => ({matches: false}), scrollTo: noop, addEventListener: noop, removeEventListener: noop},
  IntersectionObserver: class {observe() {} disconnect() {}}, requestAnimationFrame: () => 1, cancelAnimationFrame: noop,
  subscribeTheme: noop, subscribePalette: noop, readTheme: noop, readPalette: noop,
  THEME_AUTO: 'auto', THEME_LIGHT: 'light', THEME_DARK: 'dark',
  PALETTE_CLASSIC: 'classic', PALETTE_PINK_BLUE: 'pink-blue', PALETTE_WARM: 'warm',
  cardFields: () => new Set(), AUTH_CARD_FIELDS: new Set(), authCards: () => el('div', 'auth-cards'),
  agreementDangerZone: () => Object.assign(el('div'), {id: 'settings-danger'}),
  memberGroup: () => { const box = el('div', 'setgrp'); box.dataset.grp = 'members'; return box; },
  filterCards: () => 0, filterAuthCards: () => 0, filterAssistantCards: () => 0,
  filterMembers: (q, changed) => $('[data-grp="members"]').classList.toggle('hide', !!q || changed),
  openCards: noop, recordDirty: noop,
};
const settings = source('settings.js').replace(/^import [\s\S]*?;$/gm, '').replace(/^export /gm, '');
const module = new Function(...Object.keys(env), settings + '\nreturn {renderGeneral, filterSettings, focusGroup, leaveSettings, clearFilters};')(...Object.values(env));
const main = source('main.js');
const pageMeta = {id: 'example-page', displayName: '归档工具', slot: 'settings'};
const routeEnv = {...env, ...module, focusStation: noop, PAGE_TAB: {home: 'overview', settings: 'settings'}, TAB_HASH: {},
  pages: [{meta: pageMeta}], SLOT_SETTINGS: 'settings', SLOT_TOP: 'top', topPageIds: new Set(),
  shouldOpenSetup: () => false, homeStatus: null, homeLogin: null, later: false,
  holdPageHeight: noop, markDirty: noop, callPage: noop, api: async () => ({}), renderStatus: noop,
  refreshHome: noop, refreshPages: noop,
};
const router = new Function(...Object.keys(routeEnv), "let route = '', routeIdentity = '';\n"
  + ['mountSettingsPage', 'parseHash', 'focusCard', 'applyRoute'].map(name => bracedFrom(main, 'function ' + name + '(')).join('\n')
  + '\nreturn {mountSettingsPage, applyRoute};')(...Object.values(routeEnv));
router.mountSettingsPage(pageMeta, $('#page-tabs'));
function navigate(hash) {
  env.location.hash = hash;
  router.applyRoute();
}

function visible(node) {
  if (!node) return false;
  for (let parent = node; parent; parent = parent.parentNode) {
    if (parent.hidden || parent.classList.contains('hide') || parent.classList.contains('solo-hide')) return false;
    if (parent.tagName === 'details' && !parent.open && !parent.querySelector('summary')?.contains(node)) return false;
  }
  return true;
}
const sections = () => document.querySelectorAll('.setgrp').filter(visible).map(group => group.dataset.grp);
const link = id => $('[data-grp-link="' + id + '"]');
const group = id => $('[data-grp="' + id + '"]');
const row = name => $('[data-name="' + name + '"]');
const more = id => walk(group(id)).find(n => /^(button|summary)$/.test(n.tagName) && n.textContent.startsWith('更多设置'));
function search(text, changed = false) {
  $('#set-search').value = text;
  $('#only-changed').checked = changed;
  module.filterSettings();
}
function check(actual, expected, label) {
  assert.equal(JSON.stringify(actual), JSON.stringify(expected), label + '，实际 ' + JSON.stringify(actual));
}
navigate('#/settings');
const cases = {
  single() {
    check(sections(), ['push'], '进入设置页只显示首组');
    check(link('push').classList.contains('cur'), true, '首组选中');
    check($('#set-count').textContent, '共 7 项', '总数含未分组字段');
    for (let i = 0; i < 2; i++) {
      link('auth').click();
      check(sections(), ['auth'], '再次点击仍选中同一组');
    }
    check(visible($('#settings-danger')), true, '危险区在登录与安全里');
    module.renderGeneral();
    check(sections(), ['auth'], '重画保留选择');
    store.schema = store.schema.filter(g => g.group !== 'auth');
    module.renderGeneral();
    check(sections(), ['push'], '所选组消失后回到首组');
  },
  more() {
    link('push').click();
    check(group('push').contains(row('push.match-extra')), true, '高级项属于原组');
    check(more('push')?.textContent, '更多设置（1 项）', '组末折叠条显示项数');
    check(visible(row('push.match-extra')), false, '默认收起');
    more('push').click();
    check(visible(row('push.match-extra')), true, '点开后高级项可见');
    link('auth').click();
    check(visible(row('auth.match-extra')), false, '其他组独立收起');
    link('push').click();
    module.renderGeneral();
    check(visible(row('push.match-extra')), true, '切组和重画后保留展开');
    more('push').click();
    check(visible(row('push.match-extra')), false, '可以再次收起');
    more('push').click();
    navigate('#/home');
    navigate('#/settings');
    check(visible(row('push.match-extra')), false, '重新进设置页时收起');
    for (const [id, name] of [['service', 'service.port'], ['archive', 'archive.format']]) {
      link(id).click();
      check(visible(row(name)) && !more(id), true, '整组高级或只有高级字段时直接显示');
    }
  },
  restart() {
    store.schema = [{group: 'push', title: '推送', allRestart: false, fields: [
      {...field('push.enabled'), effect: 'IMMEDIATE'},
      {...field('push.limit'), effect: 'RESTART'},
      {...field('push.retry', 'ADVANCED'), effect: 'RESTART'},
      {...field('push.timeout', 'ADVANCED'), effect: 'RESTART'},
    ]}];
    module.renderGeneral();
    more('push').click();
    const fields = group('push').querySelector('.more-fields');
    const badges = () => fields.querySelectorAll('.restart').filter(visible).length;
    const note = fields.children[0];
    check(badges(), 0, '展开后折叠项的逐行重启徽章数');
    check(visible(note) && note.textContent, '以下设置修改后均需重启生效', '折叠区顶部的重启提示');
    check(visible(row('push.limit').querySelector('.restart')), true, '普通行保留自己的重启徽章');
    search('push.retry');
    check(badges(), 1, '筛选时命中行显示自己的重启徽章');
    check(visible(note), false, '筛选时隐藏折叠区提示');
    search('');
    check([visible(note), badges()], [true, 0], '清空筛选后恢复折叠区提示');
  },
  search() {
    link('service').click();
    search('match');
    check(sections(), ['push', 'auth'], '搜索时每个命中的组只出现一次');
    check(['push.match', 'push.match-extra', 'auth.match-extra'].every(key => visible(row(key))), true, '各组中命中的折叠项直接可见');
    check($('#set-count').textContent, '匹配 3 项', '匹配数');
    check(visible(link('service')), false, '无命中的目录项隐藏');
    link('auth').click();
    search('', true);
    check(sections(), ['auth'], '仅显示已修改项可找到折叠项');
    check(visible(row('auth.match-extra')), true, '已修改的折叠项直接可见');
    search('粉蓝');
    check(sections(), ['ui'], '配色文字能搜到界面组');
    search('');
    check(sections(), ['service'], '结束筛选后恢复之前选中的组');
  },
  jump() {
    for (const [id, expected] of [['auth-advanced', 'auth'], ['service', 'service'], ['ui', 'ui'],
      ['members', 'members'], ['ungrouped', 'ungrouped'], ['bad-id', 'push'], ['members-advanced', 'push'], ['adv', 'push']]) {
      search('absent', true);
      navigate('#/home');
      navigate('#/settings?card=' + id);
      check(sections(), [expected], '从 ' + id + ' 跳来应选中 ' + expected);
      check([$('#set-search').value, $('#only-changed').checked], ['', false], '清掉旧筛选');
      if (id === 'auth-advanced') check(visible(row('auth.match-extra')), true, '旧链接展开本组更多设置');
    }
    search('absent', true);
    navigate('#/settings/' + pageMeta.id);
    check(sections(), [], '插件子页单独显示');
    check($('#page-tabs .on')?.textContent, pageMeta.displayName, '插件目录高亮');
    check($('#example-page').classList.contains('on'), true, '插件子页已打开');
    search('match');
    check(sections(), ['push', 'auth'], '插件子页中也可跨组搜索');
    search('');
    check(sections(), [], '结束搜索回到插件子页');
    navigate('#/settings');
    check(sections(), ['push'], '从插件子页返回设置首页时选中首组');
  },
};
cases[process.argv[2]]();
console.log('跑了 1 格，红 0 格');
