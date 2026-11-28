import assert from 'node:assert/strict';
import {register} from 'node:module';
import {readFileSync} from 'node:fs';
import {installPushDom} from './push-test-dom.mjs';

register(new URL('../../../../../../tools/alias-core-modules.mjs', import.meta.url));
const {idNode} = installPushDom();
const create = document.createElement;
document.createElement = tag => {
  const node = create(tag);
  node.dataset = {};
  Object.defineProperties(node, {
    nodeType: {get: () => tag === '#text' ? 3 : 1},
    nodeValue: {get: () => node._text},
    childNodes: {get: () => node.children.length ? node.children : node._text
      ? [{nodeType: 3, nodeValue: node._text, parentNode: node}] : []},
  });
  node.remove = () => {
    const siblings = node.parentNode?.children;
    if (siblings) siblings.splice(siblings.indexOf(node), 1);
    node.parentNode = null;
  };
  return node;
};
document.getElementById = idNode;
globalThis.window = {getSelection: () => null};
const {store} = await import('./store.js');
const {bindBotForm} = await import('../../../../../../core/nova-core/src/main/resources/config-ui/bot.js');
const push = await import('../../../main/resources/config-ui-pages/push.js');
const source = readFileSync(new URL('../../../main/resources/config-ui-pages/push.js', import.meta.url), 'utf8');
const all = root => [root, ...root.children.flatMap(all)];
const right = () => all(idNode('push-right'));
const byText = text => right().find(node => node.textContent === text);
const byClass = name => right().find(node => node.className.split(/\s+/).includes(name));
const posts = [];
let failSave = false;
let officialGroups;
let migratedUser;
let firstConnectionUser;
let napcatConnected = false;
const migrationUser = {uid: 3, platform: 'bilibili', targets: [{platform: 'qq', type: 1, num: 31, enabled: true,
  revenueVisible: true, assistantEnabled: true, messages: []}]};
const migrationResult = {success: true, targetSettings: {revenueVisible: false, assistantEnabled: false,
  quietHours: {mode: 'custom', start: '23:00', end: '07:00'}}, results: [
  '金额可见：按官方群现有设置隐藏金额，和原来不同。',
  '问数开关：关闭，和原来不同。 金额隐藏，智能助手已一并关闭。',
  '静音时段：按官方群现有设置 23:00–07:00，和原来不同。',
]};
const handler = (className, displayName) => ({className, displayName, aliases: [],
  placeholders: ['{uname}'], attachments: [], factoryParams: {message: 'factory'},
  defaultParams: {message: 'saved'}, options: []});
store.handlerList = [handler('x.LiveOn', '开播通知'), handler('x.LiveOff', '下播通知')];
store.role = 'ADMIN';
store.platforms = [];
const users = [1, 2].map(uid => ({uid, platform: 'bilibili', _uname: '主播' + uid,
  targets: [{platform: 'qq', type: 1, num: 11, messages: [{handler: 'x.LiveOn'}]},
    {platform: 'qq', type: 0, num: 21, messages: []}]}));
globalThis.fetch = async (url, opts = {}) => {
  let result = {success: true};
  if (url.endsWith('/templates')) {
    const body = JSON.parse(opts.body);
    posts.push(body);
    result = {success: !failSave, message: failSave ? '未保存' : '已保存'};
    if (!failSave) {
      const item = store.handlerList.find(item => item.className === body.className);
      item.defaultParams = {...item.factoryParams, ...body.params};
    }
  } else if (url.endsWith('/setup/test-bot')) result = {success: true, message: '已连通'};
  else if (url.endsWith('/setup/bot') && opts.method === 'POST') {
    napcatConnected = true;
    result = {success: true, message: '已保存'};
  } else if (url.endsWith('/status') && firstConnectionUser) {
    result = napcatConnected ? {senders: ['qq-onebot'], senderAdapters: {'qq-onebot': 'onebot'}} : {senders: []};
  } else if (url.endsWith('/handlers')) result = {handlers: store.handlerList};
  else if (url.endsWith('/datasource/users')) result = {success: true, users};
  else if (url.endsWith('/datasource/users/bilibili/3')) {
    if (opts.method === 'POST') migratedUser = JSON.parse(opts.body).user;
    result = {success: true, version: 'version', user: migrationUser};
  } else if (url.endsWith('/datasource/users/bilibili/4')) {
    if (opts.method === 'POST') firstConnectionUser = JSON.parse(opts.body).user;
    result = {success: true, version: 'version', user: firstConnectionUser};
  } else if (url.endsWith('/state/copy-to-official-group')) result = migrationResult;
  else if (url.includes('/bot/targets?type=group') && firstConnectionUser) {
    result = {items: napcatConnected ? [{sender: 'qq-onebot', num: 42, name: '直播通知群'}] : []};
  }
  else if (url.includes('/bot/targets?type=group') && officialGroups) result = await officialGroups;
  else if (url.includes('/bot/targets?type=group')) result = {items: [
    {sender: 'qq', num: 11, name: '相同群'}, {sender: 'qq', num: 12, name: '新群'}]};
  else if (url.includes('/bot/targets?type=friend')) result = {items: [
    {sender: 'qq', num: 21, nickname: '已有好友'}, {sender: 'qq', num: 22, nickname: '新好友'}]};
  return {status: 200, json: async () => result};
};
await push.reload();
await push.loadPushPage();
push.setPushEntries(users);
push.render(idNode('page-push'));
await push.showPush('default', '');

let checks = 0;
const failures = [];
async function check(name, run) {
  checks++;
  try { await run(); } catch (error) { failures.push(name + ': ' + error.message); }
}
const waitFor = async condition => {
  const deadline = Date.now() + 5000;
  while (!condition()) {
    if (Date.now() > deadline) throw new Error('等待页面状态超时');
    await new Promise(resolve => setTimeout(resolve, 0));
  }
};
const edit = () => byClass('tpl-blk').click();

// 故障：未修改就看到保存，换到未修改的通知仍能误存；保存与恢复挤在一起。
await check('保存条只随当前通知的改动出现，恢复操作独立在页底', async () => {
  const save = byText('保存默认模板');
  const bar = save.parentNode;
  assert.equal(bar.hidden, true);
  await edit();
  assert.equal(bar.hidden, false);
  await byClass('tpl-x').dispatchEvent({type: 'click', preventDefault() {}, stopPropagation() {}});
  assert.equal(bar.hidden, true, '改回原样后仍显示保存');
  await edit();
  await byText('下播通知').click();
  assert.equal(bar.hidden, true);
  await byText('开播通知').click();
  assert.equal(bar.hidden, false);
  const reset = right().find(node => node.tagName === 'button' && node.textContent.startsWith('恢复「'));
  assert.equal(reset.textContent, '恢复「开播通知」的出厂默认');
  assert.notEqual(reset.parentNode, bar);
  assert.ok(reset.className.includes('lnkbtn'));
});

// 故障：移到页底后的保存按钮丢失草稿，或失败后无法再存。
await check('保存失败保留草稿，重试只保存当前通知', async () => {
  await push.showPush('default', '');
  await edit();
  failSave = true;
  await byText('保存默认模板').click();
  assert.equal(byText('保存默认模板').disabled, false);
  assert.equal(byText('保存默认模板').parentNode.hidden, false);
  failSave = false;
  await byText('保存默认模板').click();
  await waitFor(() => byText('保存默认模板')?.disabled);
  assert.deepEqual(posts.at(-1), {className: 'x.LiveOn', params: {message: 'saved{uname}'}});
  assert.equal(byText('保存默认模板').parentNode.hidden, true);
});

// 故障：恢复文字链不再确认、恢复错通知，或把尚未保存的草稿一起存下去。
await check('恢复仍先确认，只恢复当前通知，取消不写入', async () => {
  await byText('下播通知').click();
  assert.ok(byText('恢复「下播通知」的出厂默认'));
  await edit();
  const before = posts.length;
  let pending = right().find(node => node.tagName === 'button' && node.textContent.startsWith('恢复「')).click();
  const dialog = document.body.querySelector('.ask');
  await dialog.dispatchEvent({type: 'click', target: dialog.querySelector('[data-act="no"]')});
  await pending;
  assert.equal(posts.length, before);
  pending = right().find(node => node.tagName === 'button' && node.textContent.startsWith('恢复「')).click();
  await dialog.dispatchEvent({type: 'click', target: dialog.querySelector('[data-act="yes"]')});
  await pending;
  await waitFor(() => posts.length === before + 1 && byText('保存默认模板')?.disabled);
  assert.deepEqual(posts.at(-1), {className: 'x.LiveOff', params: {}});
});

// 故障：同名群的使用情况无法区分属于哪位主播，名单也无法展开。
await check('使用情况按通知汇总，展开可辨认主播和通道', async () => {
  const table = byClass('template-adoption');
  assert.ok(table, '缺少使用情况表');
  const details = table.querySelector('details');
  assert.ok(details?.querySelector('summary'), '缺少名单展开入口');
  const content = all(details).map(node => node.textContent).join(' ');
  assert.ok(content.includes('主播1 › 相同群'));
  assert.ok(content.includes('主播2 › 相同群'));
});

// 故障：群和好友混在一起，新增目标没有明确按钮，已有目标混入可添加目标。
await check('群和好友各自分组，已添加在组末；两类添加都选中正确目标', async () => {
  for (const [title, num, type] of [['群 2 个', 12, 1], ['好友 2 个', 22, 0]]) {
    await push.showPush('1', '');
    await byText('＋ 添加通道').click();
    const sections = all(idNode('push-drawer-body')).filter(node => node.tagName === 'section');
    const group = sections.find(node => node.querySelector('h4')?.textContent === title);
    assert.ok(group, '缺少分组 ' + title);
    const buttons = group.querySelectorAll('button');
    assert.equal(buttons[0].textContent, '添加');
    assert.equal(buttons[0].disabled, false);
    assert.equal(buttons.at(-1).disabled, true);
    assert.equal(buttons.at(-1).textContent, '已添加');
    await buttons[0].click();
    assert.ok(users[0].targets.some(target => target.num === num && target.type === type));
    assert.equal(location.hash, '#/push/1/qq|' + type + '|' + num);
    assert.equal(idNode('push-drawer').hidden, true);
  }
});

await check('搜索只命中好友时不保留空群标题，两组都空时显示提示', async () => {
  await push.showPush('1', '');
  await byText('＋ 添加通道').click();
  const body = idNode('push-drawer-body');
  const search = body.querySelector('input');
  search.value = '新好友';
  await search.dispatchEvent({type: 'input', target: search});
  assert.deepEqual(body.querySelectorAll('h4').map(node => node.textContent), ['好友 1 个']);
  search.value = 'missing';
  await search.dispatchEvent({type: 'input', target: search});
  assert.equal(body.querySelectorAll('h4').length, 0);
  assert.ok(all(body).some(node => node.textContent.includes('未找到匹配')));
  push.closeDrawer();
});

// 故障：小窗口左树消失后无法辨认并切换主播和通道。
await check('900px 以上保留左树，手机选择器写明主播且能切换', async () => {
  const breakpoint = /@media\s*\(max-width:(\d+)px\)\s*\{\s*\.pushwrap/.exec(source);
  assert.equal(Number(breakpoint?.[1]), 900);
  const nav = idNode('push-nav');
  const channels = nav.children.filter(node => node.value === 'c:2:qq|1|11');
  assert.equal(channels[0]?.textContent, '主播2 › 相同群');
  nav.value = 'c:2:qq|1|11';
  await nav.dispatchEvent({type: 'change', target: nav});
  assert.equal(location.hash, '#/push/2/qq|1|11');
  nav.value = 's:1';
  await nav.dispatchEvent({type: 'change', target: nav});
  assert.equal(location.hash, '#/push/1');
  await push.showPush('2', '');
  const group = idNode('push-tree').children[1];
  await group.querySelector('.tnode').click();
  assert.equal(location.hash, '#/push/2');
  await group.querySelector('.tchan').click();
  assert.equal(location.hash, '#/push/2/qq|1|11');
});

// 故障：读取名单时误报无官方群，返回后抽屉一直是空的。
await check('官方群名单到达后原地更新切换面板', async () => {
  push.acceptAddedPushUser(migrationUser, 'version');
  await push.showPush('3', 'qq|1|31');
  let release;
  officialGroups = new Promise(resolve => { release = resolve; });
  const loading = push.loadPushPage();
  const body = idNode('push-drawer-body');
  try {
    await byText('换成官方机器人').click();
    assert.ok(all(body).some(node => node.textContent.includes('正在读取群列表')));
    assert.ok(!all(body).some(node => node.textContent.includes('还没有官方机器人的群')));
    assert.ok(!all(body).some(node => node.textContent === '选择'));
  } finally {
    release({items: [{sender: 'qq-official', num: 81, name: '官方群'}]});
    await loading;
  }
  assert.ok(all(body).some(node => node.innerHTML.includes('官方群')));
  const choose = all(body).find(node => node.textContent === '选择');
  assert.ok(choose && !choose.disabled);
});

// 故障：两条都叫「未命名群」的记录，在选目标时分不清。
await check('可用备注找出同名的官方群', async () => {
  const name = '未命名群（11-17 01:05 加入）';
  officialGroups = {items: [
    {sender: 'qq-official', num: 1234567890123456, name, remark: '节目组'},
    {sender: 'qq-official', num: 1234567890123457, name, remark: '观众群'},
  ]};
  try {
    await push.loadPushPage();
    await byText('换成官方机器人').click();
    const body = idNode('push-drawer-body');
    const search = body.querySelector('input');
    assert.ok(all(body).some(node => node.innerHTML.includes(name + '（节目组）')), '选群名单缺少备注');
    search.value = '节目组';
    await search.dispatchEvent({type: 'input', target: search});
    const rows = all(body).filter(node => node.className.includes('dw-target-row'));
    assert.equal(rows.length, 1);
    assert.match(rows[0].children[0].innerHTML, /编号 1234567890123456/);
    assert.match(search.placeholder, /编号.*备注/);
  } finally {
    push.closeDrawer();
    officialGroups = {items: [{sender: 'qq-official', num: 81, name: '官方群'}]};
  }
});

// 故障：主播通道列表和通道页都看不出推送走个人 QQ 号还是官方机器人。
await check('通道列表和通道页标出各自的机器人', async () => {
  const group = {platform: 'qq-official', type: 1, num: 1234567890123456, messages: []};
  const user = {...users[0], targets: [users[0].targets[0], group]};
  officialGroups = {items: [
    {sender: 'qq', num: 11, name: '观众群'},
    {sender: 'qq-official', num: group.num, name: '直播间', remark: '节目组'},
  ]};
  store.senderList = ['qq', 'qq-backup', 'qq-official'];
  store.senderAdapters = {qq: 'onebot', 'qq-backup': 'onebot'};
  push.setPushEntries([user]);
  try {
    await push.loadPushPage();
    await push.showPush('1', '');
    const rows = right().filter(node => node.className === 'rowcard');
    for (const [index, label, numberLabel, tail] of [
      [0, 'NapCat 机器人（qq）', '群号 11', 'qq|1|11'],
      [1, '官方机器人', '编号 ' + group.num, 'qq-official|1|' + group.num],
    ]) {
      assert.ok(all(rows[index]).some(node => node.className.includes('nv-pill') && node.textContent === label),
        '通道列表缺少 ' + label);
      assert.ok(all(rows[index]).some(node => node.textContent === numberLabel));
      await push.showPush('1', tail);
      const head = all(byClass('chead'));
      assert.ok(head.some(node => node.className.includes('nv-pill') && node.textContent === label),
        '通道页缺少 ' + label);
      assert.ok(head.some(node => node.textContent === numberLabel));
      if (index === 1) assert.ok(head.some(node => node.textContent === '直播间（节目组）'));
    }
  } finally {
    push.setPushEntries(users);
    push.acceptAddedPushUser(migrationUser, 'version');
    officialGroups = {items: [{sender: 'qq-official', num: 81, name: '官方群'}]};
    await push.loadPushPage();
  }
});

// 故障：完成提示漏报生效差异，或新通道的保存内容仍采用另一份设置。
await check('切换保存并显示实际金额与静音时段', async () => {
  location.hash = '#/push/3/qq|1|31';
  await push.refresh({sub: '3', tail: 'qq|1|31'});
  await byText('换成官方机器人').click();
  const body = idNode('push-drawer-body');
  const choose = all(body).find(node => node.textContent === '选择');
  assert.ok(choose);
  await choose.click();
  const dialog = document.body.querySelector('.ask');
  await dialog.dispatchEvent({type: 'click', target: dialog.querySelector('[data-act="yes"]')});
  await waitFor(() => idNode('status-text').textContent.includes('已启用官方群目标'));
  const [old, added] = migratedUser.targets;
  assert.equal(old.enabled, false);
  assert.equal(old.assistantEnabled, true);
  assert.equal(added.enabled, true);
  assert.equal(added.revenueVisible, false);
  assert.equal(added.assistantEnabled, false);
  assert.deepEqual(added.quietHours, migrationResult.targetSettings.quietHours);
  assert.equal(idNode('push-drawer').hidden, false);
  const completion = body.querySelectorAll('li').map(item => item.textContent).join('\n');
  assert.match(completion, /金额可见.+隐藏金额.+和原来不同/);
  assert.match(completion, /金额隐藏，智能助手已一并关闭/);
  assert.match(completion, /静音时段.+23:00–07:00.+和原来不同/);
});

// 故障：管理员首次接通 NapCat 后仍看不到新通道的机器人标签，必须刷新浏览器。
await check('首次保存 NapCat 后同一页标明新通道的机器人', async () => {
  store.senderList = [];
  store.senderAdapters = {};
  firstConnectionUser = {uid: 4, platform: 'bilibili', _uname: '主播4', targets: []};
  push.setPushEntries([]);
  push.acceptAddedPushUser(firstConnectionUser, 'version');
  push.leave();
  location.hash = '#/push/4';
  await push.refresh({sub: '4', tail: ''});
  await waitFor(() => byText('＋ 添加通道'));
  await byText('＋ 添加通道').click();
  assert.ok(!all(idNode('push-drawer-body')).some(node => node.innerHTML.includes('直播通知群')));
  push.leave();
  location.hash = '#/links';
  bindBotForm('bot');
  idNode('bot-addr').value = '127.0.0.1';
  idNode('bot-hport').value = '3000';
  await idNode('bot-test').click();
  assert.equal(idNode('bot-save').disabled, false);
  await idNode('bot-save').click();
  assert.equal(napcatConnected, true);

  location.hash = '#/push/4';
  await push.refresh({sub: '4', tail: ''});
  await byText('＋ 添加通道').click();
  const add = all(idNode('push-drawer-body')).find(node => node.textContent === '添加');
  assert.ok(add, '接通后应能选择 NapCat 群');
  await add.click();
  await push.save();
  assert.equal(firstConnectionUser.targets[0]?.platform, 'qq-onebot');

  await push.showPush('4', '');
  const hasNapCat = root => all(root).some(node => node.className.includes('nv-pill') && node.textContent === 'NapCat 机器人');
  assert.ok(hasNapCat(byClass('rowcard')), '首次接通后通道列表缺少 NapCat 机器人');
  await push.showPush('4', 'qq-onebot|1|42');
  assert.ok(hasNapCat(byClass('chead')), '首次接通后通道页缺少 NapCat 机器人');
});

console.log('跑了 ' + checks + ' 格，红 ' + failures.length + ' 格');
failures.forEach(failure => console.log('红：' + failure));
process.exitCode = failures.length ? 1 : 0;
