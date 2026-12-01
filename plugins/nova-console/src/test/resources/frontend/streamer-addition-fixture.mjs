import assert from 'node:assert/strict';
import {register} from 'node:module';
import {setImmediate} from 'node:timers/promises';
import {installDom, MiniNode} from './console-select-dom.mjs';

register(new URL('../../../../../../tools/alias-core-modules.mjs', import.meta.url));

const pushEntry = process.env.PUSH_ENTRY === 'true';
const {html, section} = installDom(pushEntry ? 'page-push' : 'page-streamers');
document.querySelector = selector => html.querySelector(selector);
MiniNode.prototype.append = function (...nodes) { nodes.forEach(node => this.appendChild(node)); };
MiniNode.prototype.replaceChildren = function () { this.innerHTML = ''; };
MiniNode.prototype.contains = function (node) {
  for (let at = node; at; at = at.parentNode) if (at === this) return true;
  return false;
};
MiniNode.prototype.showModal = function () { this.open = true; this.openedWith = 'showModal'; };
MiniNode.prototype.show = function () { this.open = true; this.openedWith = 'show'; };
MiniNode.prototype.close = function () { this.open = false; this.dispatchEvent({type: 'close'}); };
Object.defineProperty(MiniNode.prototype, 'lastChild', {get() { return this.children.at(-1); }});

const query = selector => html.querySelector(selector);
for (const id of ['status-text', 'save', 'discard', 'change-count']) {
  const node = document.createElement('div');
  node.id = id;
  document.body.appendChild(node);
}

const {store} = await import('./store.js');
const response = (body, status = 200) => ({status, json: async () => structuredClone(body)});
const ok = {success: true};
const calls = [];
const failures = [];
let checks = 0;
const record = (url, options) => {
  const call = {path: url.replace('/config/api', ''), method: options.method || 'GET',
    body: options.body && JSON.parse(options.body)};
  calls.push(call);
  return call;
};
async function check(name, run) {
  checks++;
  try { await run(); console.log('PASS ' + name); }
  catch (error) { failures.push(name); console.log('FAIL ' + name + '\n' + error.stack); }
}
async function waitFor(fact, message) {
  const deadline = Date.now() + 10000;
  while (!fact()) {
    assert.ok(Date.now() < deadline, message);
    await setImmediate();
  }
}

if (pushEntry) {
  const push = await import('../../../main/resources/config-ui-pages/push.js');
  const {markDirty, registerChangeSource, reloadChangeSources, say} = await import('./core.js');
  const user = uid => ({platform: 'bilibili', uid, enabled: true, targets: []});
  const disk = [user(1), user(2)];
  let indexUnavailable = false;
  store.role = 'ADMIN';
  store.tab = 'push';
  store.platforms = [];
  registerChangeSource('push', push);
  globalThis.fetch = async (url, options = {}) => {
    const {path, body} = record(url, options);
    if (path === '/datasource/users') {
      if (typeof indexUnavailable === 'string') return response({success: false, message: indexUnavailable}, 503);
      if (indexUnavailable) throw new TypeError('Failed to fetch');
      return response({...ok, users: disk});
    }
    const entry = disk.find(item => path === '/datasource/users/bilibili/' + item.uid);
    if (entry) return response({...ok, user: entry, version: 'v' + entry.uid});
    if (path === '/streamer/lookup') return response({...ok, uid: Number(body.uid), uname: '主播' + body.uid});
    return response(ok);
  };

  const indexReads = () => calls.filter(({path, method}) => path === '/datasource/users' && method === 'GET').length;
  push.render(section);
  location.hash = '#/push/1';
  await push.refresh({sub: '1', tail: ''});
  const readsBeforeHostLoad = indexReads();
  const canEditBeforeHostLoad = query('#push-right').querySelectorAll('button')
    .some(node => node.textContent.includes('添加通道'));
  await push.reload();
  await push.refresh();
  await waitFor(() => push.pushEntries()[0] && !push.pushEntries()[0]._summary, '宿主载入后没有显示选中的主播');
  await check('直达推送页等宿主整份载入后才可编辑，首次打开只取一次索引', async () => {
    assert.deepEqual({indexReads: readsBeforeHostLoad, canEdit: canEditBeforeHostLoad},
      {indexReads: 0, canEdit: false}, '宿主载入前推送页已提前加载');
    assert.equal(indexReads(), 1, '直达推送页重复请求索引');
    assert.ok(query('#push-right').querySelectorAll('button').some(node => node.textContent.includes('添加通道')));
  });

  await check('回到推送页时主播清单没读到，页面却看不出来（没有草稿）', async () => {
    push.leave();
    indexUnavailable = '清单暂不可用';
    await push.refresh({sub: '1', tail: ''});
    const status = query('#status-text').textContent;
    assert.equal(push.changeCount(), 0);
    assert.ok(query('#push-right').querySelectorAll('button').some(node => node.textContent.includes('添加通道')));
    push.leave();
    indexUnavailable = false;
    disk.push(user(5));
    await push.refresh({sub: '1', tail: ''});
    assert.equal(query('#status-text').textContent, '');
    assert.ok(query('#push-tree').querySelectorAll('.tn-nm').some(node => /\b5\b/.test(node.textContent)));
    assert.match(status, /^主播清单没能更新，页面上是上次读到的内容。.*清单暂不可用/);
  });

  await check('离开推送页后别的页面上还挂着主播清单没更新的提示', async () => {
    const status = query('#status-text');
    const route = {sub: '1', tail: ''};
    function goHome() {
      location.hash = '#/home';
      store.tab = 'home';
      push.leave();
    }
    async function enterPush() {
      location.hash = '#/push/1';
      store.tab = 'push';
      await push.refresh(route);
    }
    try {
      goHome();
      indexUnavailable = '清单暂不可用';
      await enterPush();
      assert.match(status.textContent, /主播清单没能更新.*清单暂不可用/);
      goHome();
      assert.equal(status.textContent, '', '回到首页后，公共状态栏仍显示推送页的警告');

      await enterPush();
      assert.match(status.textContent, /主播清单没能更新.*清单暂不可用/);
      say('运行状态加载失败', 'err');
      goHome();
      assert.equal(status.textContent, '运行状态加载失败', '离开推送页清除了别的提示');
    } finally {
      say('');
      indexUnavailable = false;
      await enterPush();
    }
  });

  const draft = push.pushEntries()[0];
  draft.enabled = false;
  const removed = push.pushEntries().pop();
  markDirty();
  const changeText = query('#change-count').textContent;
  assert.equal(push.changeCount(), 2);

  await check('带着草稿进推送页，新主播在左树，原草稿与改动数保留', async () => {
    push.leave();
    location.hash = '#/streamers';
    disk.push(user(3));
    const reads = indexReads();
    location.hash = '#/push/3';
    await push.refresh({sub: '3', tail: ''});

    const nav = query('#push-nav');
    assert.ok(nav.children.some(node => node.value === 's:3'), '新主播没有出现在推送页导航');
    assert.match(query('#push-tree').querySelector('.on')?.querySelector('.tn-nm')?.textContent ?? '', /\b3\b/);
    assert.ok(query('#push-right').querySelectorAll('button').some(node => node.textContent.includes('添加通道')));
    assert.equal(indexReads(), reads + 1, '每次进页只取一份索引');
    assert.equal(push.pushEntries()[0], draft, '已有草稿对象被替换');
    assert.equal(draft.enabled, false);
    assert.ok(!push.pushEntries().some(item => item.uid === removed.uid), '已删除的草稿被还原');
    assert.equal(push.changeCount(), 2);
    markDirty();
    assert.equal(query('#change-count').textContent, changeText);
  });

  await check('回到推送页时主播清单没读到，页面却看不出来（有草稿，索引请求失败仍能打开推送页）', async () => {
    push.leave();
    indexUnavailable = true;
    const reads = indexReads();
    location.hash = '#/push/1';
    await push.refresh({sub: '1', tail: ''});
    const status = query('#status-text').textContent;
    assert.equal(indexReads(), reads + 1, '进页未请求索引');
    assert.ok(query('#push-right').querySelectorAll('button').some(node => node.textContent.includes('添加通道')));
    assert.equal(push.changeCount(), 2);
    assert.equal(push.pushEntries()[0], draft);
    assert.equal(draft.enabled, false);
    assert.equal(query('#change-count').textContent, changeText);

    push.leave();
    indexUnavailable = false;
    disk.push(user(4));
    await push.refresh({sub: '1', tail: ''});
    assert.equal(query('#status-text').textContent, '');
    assert.ok(query('#push-tree').querySelectorAll('.tn-nm').some(node => /\b4\b/.test(node.textContent)));
    assert.equal(push.changeCount(), 2);
    assert.match(status, /^主播清单没能更新，页面上是上次读到的内容；你没保存的改动还在。.*无法连接到服务器/);
  });
  push.leave();

  await check('首次读取主播清单失败仍显示通道一览，再次进页后恢复', async () => {
    const freshPush = await import('../../../main/resources/config-ui-pages/push.js?initial-load-failure');
    registerChangeSource('push', {...freshPush, displayName: '推送'});
    freshPush.render(section);
    indexUnavailable = true;
    const reads = indexReads();
    location.hash = '#/push';
    await freshPush.refresh({sub: '', tail: ''});
    assert.equal(indexReads(), reads, '宿主载入前不应请求主播清单');
    assert.equal(await reloadChangeSources(), false);
    await freshPush.refresh();
    assert.equal(indexReads(), reads + 1, '首次打开只尝试读取一次主播清单');
    assert.match(query('#status-text').textContent, /推送.*数据加载失败.*无法连接到服务器/);
    assert.ok(query('#push-right').querySelectorAll('h3').some(node => node.textContent === '通道一览'),
      '首次读取失败后没有显示通道一览');

    freshPush.leave();
    location.hash = '#/streamers';
    indexUnavailable = false;
    location.hash = '#/push';
    await freshPush.refresh({sub: '', tail: ''});
    assert.equal(indexReads(), reads + 2, '恢复连接后再次进页没有读取主播清单');
    assert.ok(query('#push-tree').querySelectorAll('.tn-nm').some(node => /\b1\b/.test(node.textContent)),
      '读到清单后左树没有显示主播');
    assert.equal(freshPush.changeCount(), 0);
    assert.equal(query('#status-text').textContent, '');
    freshPush.leave();
  });

  await check('首次读取失败后有本地草稿，再进推送页保留草稿和改动数并补齐服务端主播', async () => {
    const freshPush = await import('../../../main/resources/config-ui-pages/push.js?draft-after-failure');
    registerChangeSource('push', {...freshPush, displayName: '推送'});
    freshPush.render(section);
    store.platforms = ['bilibili'];
    indexUnavailable = true;
    location.hash = '#/push';
    const route = {sub: '', tail: ''};
    await freshPush.refresh(route);
    assert.equal(await reloadChangeSources(), false);
    await freshPush.refresh();
    assert.match(query('#status-text').textContent, /无法连接到服务器/);

    freshPush.setPushEntries([{...user(42), _uname: '主播42'}]);
    markDirty();
    await freshPush.refresh({sub: '42', tail: ''});
    const treeNames = () => query('#push-tree').querySelectorAll('.tn-nm').map(node => node.textContent).sort();
    assert.deepEqual(treeNames(), ['主播42']);
    assert.equal(freshPush.changeCount(), 1);
    assert.equal(query('#change-count').textContent, '1 处改动');

    freshPush.leave();
    location.hash = '#/push/42';
    await freshPush.refresh({sub: '42', tail: ''});
    const status = query('#status-text').textContent;
    assert.deepEqual(treeNames(), ['主播42']);
    assert.equal(query('#change-count').textContent, '1 处改动');
    freshPush.leave();
    location.hash = '#/streamers';
    indexUnavailable = false;
    location.hash = '#/push';
    await freshPush.refresh(route);
    assert.deepEqual(treeNames(), [...disk.map(user => '主播' + user.uid), '主播42'].sort(),
      '重进推送页后，左树应同时保留草稿和服务端主播');
    assert.equal(freshPush.changeCount(), 1);
    assert.equal(query('#change-count').textContent, '1 处改动');
    assert.ok(!calls.some(({method, path}) => method === 'POST' && path === '/datasource/users'));
    assert.equal(query('#status-text').textContent, '');
    freshPush.leave();
    assert.match(status, /^主播清单没能更新，页面上是上次读到的内容；你没保存的改动还在。.*无法连接到服务器/);
  });
} else {
  const page = await import('../../../main/resources/config-ui-pages/streamers.js');
  const {STREAMER_INPUT_HINT} = await import('../../../main/resources/config-ui-pages/streamer-add.js');
  const found = {success: true, uid: 42, uname: '样例主播', roomId: 123};
  const inputValue = ' https://live.bilibili.com/123 ';
  let saved = [];
  let rejectLookup = false;
  let pendingLookup;
  let saveResponse;
  let pendingSave;
  let pendingPlatforms;
  globalThis.fetch = async (url, options = {}) => {
    const {path, method, body} = record(url, options);
    if (path === '/streamers') return response({streamers: saved, statuses: []});
    if (path === '/platforms') return response(await pendingPlatforms);
    if (path === '/streamer/lookup') {
      if (pendingLookup) await pendingLookup;
      if (rejectLookup === 'offline') throw new TypeError('Failed to fetch');
      return response(rejectLookup ? {success: false, message: '找不到这位主播'} : found);
    }
    if (path === '/datasource/users' && method === 'POST') {
      if (pendingSave) await pendingSave;
      if (saveResponse === 'offline') throw new TypeError('Failed to fetch');
      if (saveResponse) return saveResponse;
      saved = [{...body.user, ...found, status: 'OFFLINE'}];
      return response(ok);
    }
    throw new Error('未处理的请求 ' + path);
  };
  const button = (host, text) => host?.querySelectorAll('button').find(node => node.textContent.includes(text));
  const addButton = () => button(section, '添加主播');
  const drawer = () => query('dialog');
  const saves = () => calls.filter(({path, method}) => path === '/datasource/users' && method === 'POST');
  const message = () => drawer().querySelectorAll('p').map(node => node.textContent).join('\n');
  const submitLookup = () => drawer().querySelector('form').dispatchEvent({type: 'submit', preventDefault() {}});
  async function render(role, platforms) {
    page.leave();
    store.role = role;
    store.platforms = platforms;
    location.hash = '#/streamers';
    page.render(section);
    await page.refresh();
  }
  function open() {
    const opener = addButton();
    assert.ok(opener, '主播列表没有「添加主播」按钮');
    opener.focus();
    opener.dispatchEvent({type: 'click', target: opener, currentTarget: opener});
    assert.ok(drawer()?.open, '添加主播抽屉没有打开');
    return drawer();
  }
  function pressKey(target, key, shiftKey = false) {
    target.focus();
    const event = {
      type: 'keydown', target, key, shiftKey, bubbles: true, cancelable: true,
      defaultPrevented: false, cancelBubble: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this.cancelBubble = true; },
    };
    for (let node = target; node && !event.cancelBubble; node = node.parentNode) {
      event.currentTarget = node;
      node.dispatchEvent(event);
    }
    return event;
  }
  async function lookup() {
    drawer().querySelector('input').value = inputValue;
    submitLookup();
    await waitFor(() => button(drawer(), '确认添加'), '查到主播后没有显示确认按钮');
    assert.match(drawer().querySelector('b').textContent, /样例主播/);
    return button(drawer(), '确认添加');
  }

  await check('管理员确认即保存，列表加入新主播并跳转详情，连点只保存一次', async () => {
    await render('ADMIN', ['bilibili', 'sample']);
    const opener = addButton();
    const dialog = open();
    const pick = dialog.querySelector('select');
    assert.equal(pick.children.length, 2);
    pick.value = 'sample';
    const confirm = await lookup();
    assert.deepEqual(calls.find(({path}) => path === '/streamer/lookup')?.body,
      {platform: 'sample', uid: inputValue.trim()});
    let finish;
    pendingSave = new Promise(resolve => { finish = resolve; });
    confirm.click();
    confirm.click();
    finish();
    pendingSave = null;
    await waitFor(() => location.hash === '#/streamers/sample/42', '保存后没有进到主播详情');
    assert.deepEqual(saves(), [{path: '/datasource/users', method: 'POST',
      body: {user: {uid: 42, platform: 'sample', enabled: true, targets: []}}}]);
    assert.equal(drawer(), null);
    assert.equal(document.activeElement, opener);
    assert.match(query('#status-text').textContent, /已添加 样例主播/);
    assert.equal(query('#st-list').querySelector('a').href, '#/streamers/sample/42');
  });

  await check('本机可添加，刷新保留抽屉和输入，断网和重复添加都留在抽屉', async () => {
    await render(null, ['bilibili']);
    const dialog = open();
    const confirm = await lookup();
    await page.refresh();
    assert.equal(drawer(), dialog, '列表刷新关掉了添加抽屉');
    assert.equal(dialog.querySelector('input').value, inputValue);

    saveResponse = 'offline';
    confirm.click();
    await waitFor(() => message().includes('无法连接到服务器'), '抽屉没有显示断网原因');
    assert.equal(confirm.disabled, false);
    saveResponse = response({success: false, message: '这位主播已经添加过了'}, 409);
    confirm.click();
    await waitFor(() => message().includes('这位主播已经添加过了'), '抽屉没有显示服务端拒绝原因');
    assert.equal(button(dialog, '查询').disabled, false);
    assert.equal(dialog.querySelector('input').disabled, false);
    assert.equal(confirm.disabled, false);
    assert.equal(drawer(), dialog);
    assert.equal(dialog.querySelector('input').value, inputValue);
    assert.equal(location.hash, '#/streamers');
  });

  await check('缺插件和空输入会提示原因，输入框与空值提示使用同一常量', async () => {
    const before = saves().length;
    await render('ADMIN', []);
    open();
    assert.match(message(), /未加载任何直播平台插件/);
    await render('ADMIN', ['bilibili']);
    const dialog = open();
    assert.equal(dialog.querySelector('input').placeholder, '输入 ' + STREAMER_INPUT_HINT);
    dialog.querySelector('input').value = '';
    submitLookup();
    assert.ok(message().includes(STREAMER_INPUT_HINT));
    assert.equal(saves().length, before);
  });

  await check('查不到或断网后可直接再查，显示原因且不拿旧昵称当查询结果', async () => {
    await render('ADMIN', ['bilibili', 'sample']);
    const dialog = open();
    const input = dialog.querySelector('input');
    const controls = [input, dialog.querySelector('select'), button(dialog, '查询')];
    const before = saves().length;
    for (const [failure, expected] of [[true, '找不到这位主播'], ['offline', '无法连接到服务器']]) {
      rejectLookup = failure;
      let finish;
      pendingLookup = new Promise(resolve => { finish = resolve; });
      input.value = inputValue;
      const start = calls.length;
      submitLookup();
      try {
        assert.ok(controls.every(control => control.disabled), '查询中不允许重复提交或改输入');
      } finally {
        pendingLookup = null;
        finish();
      }
      await waitFor(() => message().includes(expected), '没有显示查询失败原因');
      assert.ok(controls.every(control => !control.disabled), '查询失败后可修改并重试');
      assert.equal(button(dialog, '确认添加'), undefined);
      assert.deepEqual(calls.slice(start).map(call => call.path), ['/streamer/lookup']);
    }
    assert.equal(saves().length, before);
    rejectLookup = false;
    await lookup();
  });

  await check('添加主播使用原生模态和可用回车提交的表单，关闭后恢复焦点', async () => {
    await render('ADMIN', ['bilibili']);
    const opener = addButton();
    let dialog = open();
    const heading = dialog.querySelector('h2');
    assert.equal(dialog.getAttribute('aria-labelledby'), heading.id);
    assert.equal(document.activeElement, heading);
    const form = dialog.querySelector('form');
    assert.ok(form.querySelector('input'));
    assert.equal(button(form, '查询').type, 'submit');
    dialog.dispatchEvent({type: 'cancel', preventDefault() {}});
    assert.equal(drawer(), null);
    assert.equal(document.activeElement, opener);

    dialog = open();
    button(dialog, '关闭').click();
    assert.equal(drawer(), null);
    assert.equal(document.activeElement, opener);
  });

  await check('只用键盘添加主播时，抽屉以模态方式打开', async () => {
    await render('ADMIN', ['bilibili']);
    assert.equal(open().openedWith, 'showModal', '添加主播抽屉未调用 showModal()');
  });

  await check('只用键盘填写添加主播表单时，Tab 和 Shift+Tab 不被拦截', async () => {
    await render('ADMIN', ['bilibili', 'sample']);
    const dialog = open();
    const controls = [
      ['输入框', dialog.querySelector('input')],
      ['查询按钮', button(dialog, '查询')],
      ['关闭按钮', button(dialog, '关闭')],
    ];
    const platform = dialog.querySelector('select');
    if (platform) controls.push(['平台下拉', platform]);
    for (const [label, control] of controls) {
      assert.ok(control, '抽屉缺少' + label);
      for (const shiftKey of [false, true]) {
        const event = pressKey(control, 'Tab', shiftKey);
        assert.equal(event.defaultPrevented, false, `${label}拦截了 ${shiftKey ? 'Shift+Tab' : 'Tab'}`);
      }
    }
  });

  await check('只用键盘查询主播时，输入框按 Enter 等同点查询', async () => {
    await render('ADMIN', ['bilibili']);
    const dialog = open();
    const form = dialog.querySelector('form');
    const input = form.querySelector('input');
    assert.equal(button(form, '查询').type, 'submit');
    const before = calls.length;
    const lookupCalls = () => calls.slice(before).filter(call => call.path === '/streamer/lookup');
    const submitWithEnter = () => {
      assert.equal(pressKey(input, 'Enter').defaultPrevented, false, '输入框拦截了 Enter');
      // 模拟浏览器在输入框按下 Enter 后提交表单。
      submitLookup();
    };

    input.value = '';
    submitWithEnter();
    assert.match(message(), /请先输入/);
    assert.equal(lookupCalls().length, 0, '空输入时发出了查询请求');

    input.value = inputValue;
    submitWithEnter();
    await waitFor(() => button(dialog, '确认添加'), '输入后按 Enter 没有显示查询结果');
    assert.deepEqual(lookupCalls(), [{path: '/streamer/lookup', method: 'POST',
      body: {platform: 'bilibili', uid: inputValue.trim()}}]);
  });

  await check('平台清单迟到时同一个抽屉先等待，随后显示表单', async () => {
    await render('ADMIN', null);
    let finish;
    pendingPlatforms = new Promise(resolve => { finish = resolve; });
    const dialog = open();
    const initialMessage = message();
    assert.equal(dialog.querySelector('input'), null);
    finish({platforms: ['bilibili', 'sample']});
    assert.match(initialMessage, /正在加载直播平台列表/, '平台清单未到就说没有插件');
    await waitFor(() => dialog.querySelector('input'), '平台清单到了还没有显示表单');
    assert.equal(drawer(), dialog);
    assert.equal(dialog.querySelector('select').children.length, 2);
    assert.doesNotMatch(message(), /未加载任何直播平台插件/);
  });

  for (const succeeds of [true, false]) {
    await check(succeeds ? '保存途中关抽屉，成功后刷新列表并提示' : '保存途中关抽屉，失败后底栏显示原因', async () => {
      saved = [];
      await render('ADMIN', ['bilibili']);
      query('#status-text').textContent = '';
      saveResponse = succeeds ? null : response({success: false, message: '主播人数已达到上限'}, 400);
      const dialog = open();
      const confirm = await lookup();
      let finish;
      pendingSave = new Promise(resolve => { finish = resolve; });
      const before = saves().length;
      confirm.click();
      await waitFor(() => saves().length === before + 1, '没有发出保存请求');
      button(dialog, '关闭').click();
      assert.equal(drawer(), null);
      finish();
      pendingSave = null;
      const expected = succeeds ? /已添加 样例主播/ : /主播人数已达到上限/;
      await waitFor(() => expected.test(query('#status-text').textContent), '关闭后底栏没有显示保存结果');
      if (succeeds) {
        await waitFor(() => query('#st-list').querySelector('a')?.href === '#/streamers/bilibili/42',
          '成功保存的主播没有出现在列表里');
      }
      assert.equal(drawer(), null);
      assert.equal(location.hash, '#/streamers');
    });
  }

  await check('成员看不到添加按钮，空列表提示联系管理员', async () => {
    saved = [];
    await render('MEMBER', ['bilibili']);
    assert.equal(addButton(), undefined);
    assert.match(query('#st-list').querySelector('.empty').textContent, /还没有分配给你的主播.*请联系管理员/);
  });
  page.leave();
}

console.log(`跑了 ${checks} 格，红 ${failures.length} 格`);
process.exit(failures.length ? 1 : 0);
