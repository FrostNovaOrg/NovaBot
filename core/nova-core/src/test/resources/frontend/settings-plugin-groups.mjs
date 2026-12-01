import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {MiniNode, bracedFrom} from './layout-dom.mjs';
import * as model from '../../../main/resources/config-ui/settings-model.js';

const source = readFileSync(new URL('../../../main/resources/config-ui/settings.js', import.meta.url), 'utf8');
const $ = selector => document.querySelector(selector);
function el(tag, className = '') {
  return Object.assign(new MiniNode(tag), {className, dataset: {}});
}
document.body.innerHTML = '<div id="groups"></div><nav id="grp-nav"></nav>';

function group(id, title, advanced, label) {
  return {group: id, title, advanced, description: title + '设置', fields: [
    {group: id, name: 'example.' + id + '.format', level: 'COMMON', label, widget: 'text'},
  ]};
}
const schema = [group('archive', '归档', false, '归档格式'), group('export', '导出', true, '导出格式')];
const noop = () => {};
const env = {...model, $, el, store: {schema, ungrouped: [], values: {}, dirty: {}, legacy: {}},
  ALERT_GROUP: 'alert', AUTH_GROUP: 'auth', ADVANCED_EYE: '',
  closeHelp: noop, stopWatchingGroups: noop, filterSettings: noop, recountChanged: noop, toggleAdvanced: noop,
  buildThemeGroup: () => el('div'), memberGroup: () => null,
};
const functions = ['valuesOf', 'buildControl', 'buildRow', 'buildGroup', 'buildUngrouped',
  'buildNavLink', 'buildNav', 'renderGeneral'].map(name => bracedFrom(source, 'function ' + name + '('));
const render = new Function(...Object.keys(env), 'let arranged;\n' + functions.join('\n') + '\nreturn renderGeneral;');
render(...Object.values(env))();

for (const group of schema) {
  const link = $('#grp-nav').querySelector('[data-grp-link="' + group.group + '"]');
  assert.equal(link.textContent, group.title);
  assert.equal($('#adv-nav').contains(link), group.advanced);
  const section = $('#groups').querySelectorAll('.setgrp').find(node => node.dataset.grp === group.group);
  assert.equal(section.querySelector('.grp-head').querySelector('span').textContent, group.title);
  assert.equal($('#adv-groups').contains(section), group.advanced);
  const row = section.querySelector('.setitem');
  assert.equal(row.dataset.name, group.fields[0].name);
  assert.equal(row.querySelector('input').getAttribute('aria-label'), group.fields[0].label);
}
console.log('跑了 ' + schema.length + ' 格，红 0 格');
