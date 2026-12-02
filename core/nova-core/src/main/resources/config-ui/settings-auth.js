/**
 * 「登录与安全」那一组：改密码、二次验证开关、通行密钥、设置引导
 *
 * 这一组里有三个配置键<b>不走普通的设置保存</b>（密码、二次验证开关、二次验证密钥）：
 * 它们改的时候要先过一道门——改密码要旧密码，关二次验证要现在的验证码，开二次验证
 * 要先绑上验证器。摊成普通行交给底部保存的话，那三道门就只剩「填个格子按保存」，
 * 而底部那个保存按钮既不知道要问什么，也没地方问。
 *
 * 于是这四项仍走自己的流程与端点，只是版式和其他设置项同一套横行；改完<b>当场生效</b>，不进改动条。
 */

import {ask, showDoc} from './confirm.js';
import {$, api, CONSOLE, el, esc, phrase, say, switchControl} from './core.js';
import {bindPasswordReveal} from './password-reveal.js';
import {loadPasskeys, registerPasskey} from './passkeys.js';
import {store} from './store.js';

/**
 * 这张卡吃掉哪几个配置键
 *
 * 设置页那边据它把这几项从普通行里摘走，卡片这边据它把这几件事摆进来。
 * 两处各写一份的话，摘走了却没人摆的那一项会凭空消失。
 */
export const AUTH_CARD_FIELDS = new Set([
  'novabot.core.config-ui.auth.password',
  'novabot.core.config-ui.auth.totp',
  'novabot.core.config-ui.auth.totp-secret',
  // 同意记录由程序写、由「使用协议」那张卡读。摊成普通输入框的话，
  // 使用者改得动「我是什么时候同意的」——那不是一个填得出来的值
  'novabot.core.config-ui.agreement.accepted-version',
  'novabot.core.config-ui.agreement.accepted-at',
  'novabot.core.config-ui.agreement.accepted-by',
  'novabot.core.config-ui.agreement.accepted-actor',
  'novabot.core.config-ui.agreement.accepted-actor-record',
]);

/** 同意记录的配置键，卡片按它们显示，设置页按它们摘走 */
const AGREEMENT_VERSION_KEY = 'novabot.core.config-ui.agreement.accepted-version';

const AGREEMENT_TIME_KEY = 'novabot.core.config-ui.agreement.accepted-at';

const AGREEMENT_BY_KEY = 'novabot.core.config-ui.agreement.accepted-by';

const AGREEMENT_ACTOR_KEY = 'novabot.core.config-ui.agreement.accepted-actor';

/**
 * 登录状态里与这张卡有关的那几位，由 main.js 在取到 /auth/state 之后交进来
 *
 * {@code needCode} 答的是「这次登录要不要输动态验证码」——也就是「开着<b>且</b>已绑」，
 * 与配置里 auth.totp 那一位是两件事，别当成同一位。
 */
const authState = {enabled: false, totpEnabled: false, needCode: false, operatorSession: false};

/**
 * 设置页那颗开关的当场重画
 *
 * 「建议绑定」卡里绑成之后要让屏幕上那颗开关立刻跟上——它跟开关不在同一段代码里，
 * 由画开关那一段把这一手登记上来。没画过开关（设置页还没进过）就没有这一手：
 * 状态照样写对，下次画出来就是新那一档。
 */
let repaintTotpSwitch = null;

/**
 * 记下登录状态
 *
 * 行按这几位决定弹窗里摆哪一版：令牌会话不要求现在的密码（他拿不出旧的），
 * 其余要填现在的密码。
 *
 * 「建议绑定」那张卡跟着这一趟一起出：上锁那一步也会重取登录状态，只在页面载入时
 * 判一次的话，设完口令要整页重载才看得见它。
 * @param state /auth/state 的响应
 */
export function setAuthState(state) {
  authState.enabled = !!state.enabled;
  authState.totpEnabled = !!state.totpEnabled;
  authState.needCode = !!state.totpRequired;
  authState.operatorSession = !!state.operatorSession;
  if (state.totpSetupNeeded) renderTotpSetup();
}

/**
 * 开关这一档怎么说
 *
 * 说的是「登录要不要输动态验证码」，不是配置里 auth.totp 那一位：配置要开、还没绑上
 * 验证器时，登录照样只要口令，写成「已启用」会让人以为已经要输码了。
 * 关着分两种：还没绑过（配置仍要开，写「未绑定」）与真关掉了（密钥已清，写「已关闭」）。
 * @param state 登录状态里那几位
 * @return 开关画在哪一档、旁注写哪几个字
 */
export function totpSwitchView(state) {
  if (state.needCode) return {on: true, label: '已启用'};
  if (state.totpEnabled) return {on: false, label: '未绑定'};
  return {on: false, label: '已关闭'};
}

/**
 * 给密码框接上共用的显示／隐藏按钮。按钮先建出来再赋 id，id 必须是字面量——
 * 闭集那一格按源码里的 `.id = '…'` 认落点。
 * @param input 密码框
 * @return 那颗按钮，调用方赋 id
 */
function attachEye(input) {
  const wrap = el('div', 'secret');
  const eye = el('button', 'ghost sm');
  eye.type = 'button';
  input.parentNode.insertBefore(wrap, input);
  wrap.append(input, eye);
  bindPasswordReveal(input, eye);
  return eye;
}

/** 行里那行键名，「显示键名」打开时才露出来 */
function keyLine(box, name) {
  const line = el('div', 'keyname');
  line.textContent = name;
  box.appendChild(line);
}

/**
 * 和其他设置项同一套横行：左标题＋说明，右一颗控件
 */
function authRow(id, title, desc) {
  const row = el('div', 'field setitem');
  row.id = id;

  const meta = el('div', 'meta');
  const head = el('div', 'si-hd');
  const name = el('b');
  name.textContent = title;
  head.appendChild(name);
  meta.appendChild(head);
  if (desc) {
    const note = el('div', 'desc');
    note.textContent = desc;
    meta.appendChild(note);
  }
  row.appendChild(meta);

  const cell = el('div');
  row.appendChild(cell);
  return {row, meta, cell};
}

function report(box, res) {
  box.textContent = res.message || (res.success ? '操作成功' : '操作失败');
  box.className = 'al-r ' + (res.success ? 'ok' : 'err');
}

/**
 * 改密码那一行
 *
 * 用启动令牌进来的人摆的是另一版：他拿不出现在的密码，那正是他走这条路的原因。
 * 两版分别打到 password/change 与 password/reset —— 后者只认令牌会话，
 * 合成一条「现在的密码可以不填」的路子就等于给每一枚会话都开了免旧密码改密码的口子。
 */
function passwordCard() {
  const operator = authState.operatorSession;
  const box = authRow('auth-password', '密码',
    operator
      ? '当前通过启动令牌登录，可直接设置新密码。设置后，启动令牌登录通道将自动关闭。'
      : '修改后，其他设备上的登录将被注销，当前设备保持登录。');
  keyLine(box.meta, 'novabot.core.config-ui.auth.password');

  const button = el('button', 'ghost');
  button.type = 'button';
  button.id = 'pwd-save';
  button.textContent = '修改密码';
  box.cell.appendChild(button);

  button.addEventListener('click', async () => {
    const fields = [];
    if (!operator) fields.push({label: '当前密码', id: 'pwd-current', type: 'password'});
    fields.push({label: '新密码', id: 'pwd-next', type: 'password'});
    fields.push({label: '确认新密码', id: 'pwd-again', type: 'password'});

    const pending = ask({
      title: '修改密码',
      body: operator
        ? '设置新密码后，启动令牌登录通道将自动关闭。'
        : phrase('bot.program',
          v => '新密码至少 8 个字符。此处设置的是控制台密码，不是 ' + v + ' 的界面口令。',
          '新密码至少 8 个字符。此处设置的是控制台密码，不是机器人程序的界面口令。'),
      fields,
      danger: false,
    });
    const host = document.querySelector('.ask-fields');
    const current = host && host.querySelector('#pwd-current');
    if (current) {
      const currentEye = attachEye(current);
      currentEye.id = 'pwd-current-reveal';
    }
    const next = host && host.querySelector('#pwd-next');
    const nextEye = attachEye(next);
    nextEye.id = 'pwd-next-reveal';
    const again = host && host.querySelector('#pwd-again');
    const againEye = attachEye(again);
    againEye.id = 'pwd-again-reveal';

    const filled = await pending;
    if (!filled) return;
    if (filled['pwd-next'] !== filled['pwd-again']) {
      say('两次输入的新密码不一致', 'err');
      return;
    }

    button.disabled = true;
    try {
      const body = operator ? {next: filled['pwd-next']} : {current: filled['pwd-current'], next: filled['pwd-next']};
      const res = await api(operator ? '/auth/password/reset' : '/auth/password/change', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
      });
      say(res.message || (res.success ? '密码已修改' : '密码修改失败'), res.success ? 'ok' : 'err');
    } catch (e) {
      say('密码修改失败：' + e.message, 'err');
    }
    button.disabled = false;
  });

  return box.row;
}

/**
 * 二次验证那张卡
 *
 * 开与关各有一道门：开要先扫码绑定并输一次码（少了这一步，扫码没扫上的人会以为绑好了，
 * 下次登录被自己的二次验证挡在门外）；关要输一次现在的码（少了这一步，
 * 一枚被偷走的会话 Cookie 就能把这道防线卸掉）。
 *
 * 没绑验证器时开关是<b>关着</b>的，旁边写「未绑定」：那一档登录只要口令，写成「已启用」
 * 会让人以为已经要输码了。这一档也就没有「拨关」可按——拨开直接进绑定流程。
 */
function totpCard() {
  const box = authRow('auth-totp', '二次验证',
    '密码登录时增加动态验证码。启用前需绑定验证器；通行密钥登录不受影响。');
  box.cell.className = 'boolcell';
  const first = totpSwitchView(authState);
  const {label, input, text} = switchControl('totp-switch', first.on, '二次验证');
  box.cell.appendChild(label);
  keyLine(box.meta, 'novabot.core.config-ui.auth.totp');
  keyLine(box.meta, 'novabot.core.config-ui.auth.totp-secret');
  text.textContent = first.label;
  // 每次重画都换一份：旧那份牵着已经拆掉的节点，再调它画的是屏幕上没有的东西
  repaintTotpSwitch = () => {
    const view = totpSwitchView(authState);
    input.checked = view.on;
    text.textContent = view.label;
  };

  // 开与关各自要问的那一段，另起整行摆在开关下面，不套进输入栏容器
  const flow = el('div', 'totp-flow');
  flow.id = 'totp-flow';
  box.row.appendChild(flow);

  const result = el('div', 'al-r');
  box.row.appendChild(result);

  const settle = state => {
    // 关着那一档收下来有两种：没绑上（配置仍要开，旁注写「未绑定」）与真关掉了
    // （密钥已清，写「已关闭」）。分得清的是收下来之前那一档——从开着收下来的是真关掉了，
    // 从关着退回来的（绑定没办成、取消）什么也没发生，配置里那一位仍按原样
    const wasOn = authState.needCode;
    authState.needCode = state;
    if (state) authState.totpEnabled = true;
    else if (wasOn) authState.totpEnabled = false;
    input.checked = state;
    text.textContent = state ? '已启用' : (authState.totpEnabled ? '未绑定' : '已关闭');
    store.totpRequired = state;
    flow.innerHTML = '';
  };

  input.addEventListener('change', () => {
    flow.innerHTML = '';
    result.textContent = '';
    if (input.checked) enrollFlow(flow, result, settle);
    // 没绑的时候没有「关掉」这一档：要么不给拨，要么干净退回原样。
    // 走进关断流程的话，那一段问的是密码加验证器上的码，走到底是「二次验证本来就没开着」
    else if (authState.needCode) disableFlow(flow, result, settle);
    else settle(false);
  });

  return box.row;
}

function recoverToggle(result, settle, prev, e) {
  report(result, {success: false, message: '请求失败：' + e.message});
  settle(prev);
}

/**
 * 从关拨到开：先绑定，再算开
 */
async function enrollFlow(flow, result, settle) {
  try {
    const setup = await api('/auth/totp/setup');
    if (!setup.success) {
      report(result, setup);
      settle(false);
      return;
    }

    flow.innerHTML =
      '<p class="al-note">请使用任意验证器应用扫描二维码，并填写其生成的 6 位数字。点击「取消」将恢复原状态。</p>'
      + '<div class="totp-body">'
      + (setup.qrCode ? '<img src="data:image/png;base64,' + esc(setup.qrCode) + '" alt="二维码">' : '')
      + '<div class="totp-side">'
      + '<label for="totp-enroll-code">无法扫码时，可手动输入以下密钥</label>'
      + '<code>' + esc(setup.secret) + '</code>'
      + '<div class="totp-confirm">'
      + '<input id="totp-enroll-pwd" type="password" placeholder="当前密码" autocomplete="current-password">'
      + '<input id="totp-enroll-code" inputmode="numeric" pattern="[0-9]*" maxlength="6" placeholder="6 位数字">'
      + '<button type="button" class="primary sm" id="totp-enroll-ok">确认启用</button>'
      + '<button type="button" class="ghost sm" id="totp-enroll-no">取消</button>'
      + '</div></div></div>';

    $('#totp-enroll-no').addEventListener('click', () => settle(false));
    $('#totp-enroll-ok').addEventListener('click', async () => {
      try {
        const res = await api('/auth/totp/enroll', {
          method: 'POST', headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({current: $('#totp-enroll-pwd').value, code: $('#totp-enroll-code').value}),
        });
        report(result, res);
        // 没绑上就把开关拨回去：留在「已启用」上会让人以为绑好了，而下次登录他进不来
        if (res.success) settle(true);
      } catch (e) { recoverToggle(result, settle, false, e); }
    });
  } catch (e) { recoverToggle(result, settle, false, e); }
}

/**
 * 从开拨到关：先核密码，再要一次现在的码
 */
function disableFlow(flow, result, settle) {
  flow.innerHTML =
    '<p class="al-note">关闭后，密码登录将不再要求动态验证码。请输入当前密码与验证器当前显示的 6 位数字以确认操作。'
    + '关闭后，已绑定的密钥将被清除，验证器中的对应条目可以删除。</p>'
    + '<div class="totp-confirm">'
    + '<input id="totp-off-pwd" type="password" placeholder="当前密码" autocomplete="current-password">'
    + '<input id="totp-off-code" inputmode="numeric" pattern="[0-9]*" maxlength="6" placeholder="6 位数字">'
    + '<button type="button" class="primary sm" id="totp-off-ok">确认关闭</button>'
    + '<button type="button" class="ghost sm" id="totp-off-no">取消</button>'
    + '</div>';

  $('#totp-off-no').addEventListener('click', () => settle(true));
  $('#totp-off-ok').addEventListener('click', async () => {
    try {
      const res = await api('/auth/totp/disable', {
        method: 'POST', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({current: $('#totp-off-pwd').value, code: $('#totp-off-code').value}),
      });
      report(result, res);
      settle(!res.success);
    } catch (e) { recoverToggle(result, settle, true, e); }
  });
}

/**
 * 未绑定验证器时的引导卡片
 *
 * 必须让用户先输一次验证码才算绑定成功——少了这一步，扫码没扫上的人会以为绑好了，
 * 下次登录被自己的二次验证挡在门外，而那时已经没有界面可以撤销了。
 *
 * 摆在首页那一块里（#totp-setup），但它跟着登录状态出，不跟着页面载入出：
 * 上锁那一步也会重取登录状态，只在载入时判一次的话，设完口令要整页重载才看得见它。
 * 这一页一直都在文档里，只是先前没往里画东西。
 */
async function renderTotpSetup() {
  const box = $('#totp-setup');
  const setup = await api('/auth/totp/setup');
  if (!setup.success) return;

  box.style.display = '';
  box.innerHTML =
    '<h3>建议绑定验证器</h3>'
    + '<p>控制台开放到公网后，密码将是唯一的防护。请使用任意验证器应用扫码，并输入其生成的 6 位数字完成绑定。</p>'
    + '<div class="totp-body">'
    + (setup.qrCode ? '<img src="data:image/png;base64,' + esc(setup.qrCode) + '" alt="二维码">' : '')
    + '<div class="totp-side">'
    + '<label>无法扫码时，可手动输入以下密钥</label>'
    + '<code>' + esc(setup.secret) + '</code>'
    + '<div class="totp-confirm">'
    + '<input id="totp-pwd" type="password" placeholder="当前密码" autocomplete="current-password">'
    + '<input id="totp-code" inputmode="numeric" pattern="[0-9]*" maxlength="6" placeholder="6 位数字">'
    + '<button type="button" class="primary sm" id="totp-enroll">确认绑定</button>'
    + '<button type="button" class="ghost sm" id="totp-skip">暂不绑定</button>'
    + '</div><span class="status" id="totp-msg"></span>'
    + '</div></div>';

  $('#totp-enroll').addEventListener('click', async () => {
    const r = await api('/auth/totp/enroll', {
      method: 'POST', headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({current: $('#totp-pwd').value, code: $('#totp-code').value})
    });
    if (r.success) {
      // 绑成了，开关那几位当场跟上。这张卡摆在所有页之上，设置页那颗开关多半已经画好
      // 摆在下面——只藏卡不写这几位的话，进设置页那次画出来的还是「未绑定」，
      // 而登录已经要输码了；这时去拨它还会被回「无需绑定验证器」，看起来像没绑上
      authState.needCode = true;
      authState.totpEnabled = true;
      store.totpRequired = true;
      if (repaintTotpSwitch) repaintTotpSwitch();
      box.style.display = 'none';
      say(r.message, 'ok');
      return;
    }
    $('#totp-msg').textContent = r.message;
    $('#totp-msg').className = 'status err';
  });

  $('#totp-skip').addEventListener('click', async () => {
    await api('/auth/totp/skip', {method: 'POST'});
    box.style.display = 'none';
    // 只跳过这一次登录。要永久关掉得去改 novabot.core.config-ui.auth.totp，
    // 那是个该显式做出的决定，不该由一次「等会儿再说」代劳
    say('本次登录期间不再提示。如需永久关闭，请修改配置项 auth.totp。');
  });
}

/**
 * 通行密钥那张卡
 *
 * <b>每次重画都重新建出来</b>，不是把 index.html 里那一块搬进来：设置页会整体重绘
 * （保存过一次、放弃一次改动都会），而重绘的第一步是把组容器清空——搬进去的那一块
 * 会跟着一起没掉，此后按 id 取到的是 null，那一块就<b>安静地从页面上消失</b>了。
 *
 * 登记与列表的实现仍在 passkeys.js，这里只管它长在哪儿、什么时候建出来。
 */
function passkeyCard() {
  const box = authRow('auth-passkey', '通行密钥',
    '使用指纹、面容或设备解锁登录。更换控制台访问地址后需重新登记。');

  const add = el('button', 'ghost');
  add.type = 'button';
  add.id = 'passkey-add';
  add.textContent = '登记当前设备';
  box.cell.appendChild(add);
  // 把按钮本身传进去，不靠那边按 id 取：初始设置页第 1 步也要登记一把，
  // 两处按 id 取就得共用一个 id，而重复 id 取到的永远是靠前的那一个
  add.addEventListener('click', () => registerPasskey(add));

  const wrap = el('div', 'tblwrap');
  const list = el('div');
  list.id = 'passkey-list';
  wrap.appendChild(list);
  box.row.appendChild(wrap);

  loadPasskeys(list, add);
  return box.row;
}

/**
 * 设置引导：从第一步起再走一遍初始那几步
 *
 * 只落一个标记再跳过去，<b>不清任何东西</b>：使用者按这个按钮是想再走一遍流程，
 * 不是想把机器人清空。确认框里写的也是这个意思。
 */
function rerunCard() {
  const box = authRow('auth-rerun', '设置引导',
    // 第 3 步在定稿里写的是平台名。核心界面不出现平台名（格1 契约），
    // 而装了哪个直播平台是运行期才知道的事——写死一个，没装它的人会看见一步他走不到的流程
    '检查或调整连接、登录与推送配置。已配置的项目会自动填入。');

  const button = el('button', 'ghost');
  button.type = 'button';
  button.id = 'setup-rerun';
  button.textContent = '打开设置引导';
  box.cell.appendChild(button);

  const result = el('div', 'al-r');
  box.row.appendChild(result);

  button.addEventListener('click', async () => {
    if (!await ask({title: '打开设置引导？',
      body: '将从第一步开始检查。现有配置会保留；勾选表示已配置，并不代表本次已重新验证。'})) return;

    button.disabled = true;
    try {
      const res = await api('/setup/rerun', {method: 'POST'});
      if (res.success) {
        say(res.message, 'ok');
        location.hash = '#/setup';
      } else {
        report(result, res);
      }
    } catch (e) {
      report(result, {success: false, message: '无法打开设置引导：' + e.message});
    }
    button.disabled = false;
  });

  return box.row;
}

/**
 * 同意时间只显示到分钟，和同一屏通行密钥表同一种写法
 *
 * 配置里那一行带 T、带秒，还可能带时区尾。读不懂的原值照原样留在句子里，不报错。
 */
function agreementTime(value) {
  const at = new Date(value);
  if (isNaN(at)) return String(value);
  return at.toLocaleString('zh-CN', {hour12: false}).replace(/:\d\d$/, '');
}

/** 同意记录里那个通道名的人话版。认不出来的原样显示，不猜 */
function channelText(wire) {
  if (wire === 'password') return '密码登录';
  if (wire === 'operator-token') return '启动令牌';
  if (wire === 'passkey') return '通行密钥';
  if (wire === 'oidc') return '统一登录';
  return wire;
}

/**
 * 这台机器上那笔同意记录读出来是什么样
 *
 * 取的是配置里那三行本身，而不是另攒一份：界面上写着「9 月 2 日同意的」而盘上是别的日子，
 * 这种不一致没有任何现象。三项缺一就照实说不出来——半行记录比没有记录更容易被人当真。
 */
function acceptedLine() {
  const version = store.values[AGREEMENT_VERSION_KEY];
  const at = store.values[AGREEMENT_TIME_KEY];
  const by = store.values[AGREEMENT_BY_KEY];
  const actor = store.values[AGREEMENT_ACTOR_KEY];

  if (!version || !at || !by) return '本机尚无完整的协议同意记录。';
  return '已同意第 ' + version + ' 版 · ' + agreementTime(at) + ' · 确认方式：' + channelText(by)
    + (actor ? ' · 确认人：' + actor : '');
}

/**
 * 使用协议那张卡
 *
 * 正文<b>只有服务端那一份</b>，点「查看全文」才去向 /auth/agreement 要，页面里不留副本。
 * 抄一份进来的话，改了 agreement.txt 而没改这里，卡片上显示的就不是使用者当初签的那一份，
 * 而这件事从界面上完全看不出来。整篇平铺在设置页上也不行：要翻过它才看得见下面的设置，
 * 而真正想读协议的人本来就是专程来的——给一颗按钮，点开在弹层里读。
 *
 * 撤回那颗按钮不在这一行：它在登录与安全组底部的「危险操作」区（见 agreementDangerZone）。
 */
function agreementCard() {
  const box = authRow('auth-agreement', '使用协议',
    '本机已同意的协议版本与时间。撤回同意在本组底部的「危险操作」里。');
  box.cell.className = 'agreement-actions';
  keyLine(box.meta, AGREEMENT_VERSION_KEY);
  keyLine(box.meta, AGREEMENT_TIME_KEY);
  keyLine(box.meta, AGREEMENT_BY_KEY);

  const view = el('button', 'ghost');
  view.type = 'button';
  view.id = 'agreement-view';
  view.textContent = '查看全文';
  view.addEventListener('click', () => showDoc({
    title: '使用协议',
    trigger: view,
    load: () => api('/auth/agreement'),
  }));
  box.cell.appendChild(view);

  const record = el('div', 'desc');
  record.id = 'agreement-record';
  record.textContent = acceptedLine();
  box.row.appendChild(record);
  return box.row;
}

/**
 * 登录与安全组底部的「危险操作」区：撤回对使用协议的同意
 *
 * 单独放在登录与安全组底部，不和「查看全文」这类常用动作挨着，也不在页上压过别的操作。
 * 按钮是危险按钮（红字红描边），且要过一次确认：撤回把整台机器打回未签态，所有人都要重新同意
 * 才进得了控制台。一次误点之后<b>什么也没坏</b>，只是全体被关在门外——那看起来像面板故障，
 * 没人会想到是自己刚才碰了一下。搜索或「只看改过的」时整块收起（filterSettings 里切）。
 * @return {HTMLElement} 那一块
 */
export function agreementDangerZone() {
  const zone = el('section', 'group danger-zone');
  zone.id = 'settings-danger';
  const head = el('h2');
  head.textContent = '危险操作';
  zone.appendChild(head);

  const box = authRow('agreement-danger', '撤回对使用协议的同意',
    '撤回后，所有用户需重新同意协议才能进入控制台，当前登录会话将立即结束。');
  box.row.className = 'field';
  const button = el('button', 'danger');
  button.type = 'button';
  button.id = 'agreement-revoke';
  button.textContent = '撤回同意';
  box.cell.appendChild(button);

  const result = el('div', 'al-r');
  box.row.appendChild(result);
  button.addEventListener('click', () => revokeAgreement(button, result));
  zone.appendChild(box.row);
  return zone;
}

/**
 * 撤回对使用协议的同意：先问一次，确认了才发请求
 *
 * 确认之前<b>一个请求也不发</b>。反过来（先发再问、或问的同时已经发出去）的话，
 * 点了「取消」的人其实已经把自己锁在门外了。
 */
async function revokeAgreement(button, result) {
  if (!await ask({
    title: '撤回对使用协议的同意？',
    body: '撤回后，本机将恢复为未同意协议的状态：所有用户须重新同意协议才能进入控制台，'
      + '当前登录会话将立即结束。现有配置不会被清除。',
    danger: true,
  })) return;

  button.disabled = true;
  try {
    const res = await api('/auth/agreement/revoke', {method: 'POST'});
    if (res.success) {
      // 撤回之后这一页什么也读不到了（协议闸把控制台整个关上）。整页回到面板地址，
      // 由服务端给出该给的那一屏——留在原地只会看见一片接连失败的请求
      location.assign(CONSOLE);
      return;
    }
    report(result, res);
  } catch (e) {
    report(result, {success: false, message: '撤回失败：' + e.message});
  }
  button.disabled = false;
}

/**
 * 建出「登录与安全」组里那几行
 *
 * 通行密钥那一块原本写在 index.html 里，这里把它挪进来——它讲的同样是
 * 「这台机器怎么被访问」，与改密码、二次验证是一件事的三个面。
 * @return {HTMLElement} 行容器
 */
export function authCards() {
  const wrap = el('div');
  wrap.id = 'auth-cards';

  // 没配密码的那一形态里没有会话可言，改密码、二次验证与通行密钥全都无从谈起——
  // 摆一个改不了任何东西的表单，比不摆更让人费解。上锁那一步归初始设置页
  if (!authState.enabled) {
    const note = el('p', 'hint');
    note.id = 'auth-unlocked';
    note.textContent = '本机尚未设置控制台密码，因此不显示登录页，打开即进入控制台。'
      + '如需设置密码，请在设置引导中完成第 1 步。';
    wrap.appendChild(note);
    // 协议这张卡与「上没上锁」无关：没配口令的那一形态里，同意也是凭令牌进来的人点下的，
    // 撤回同样要有地方点——只摆在上过锁的机器上，等于这一形态的使用者一辈子撤不回来
    wrap.appendChild(agreementCard());
    return wrap;
  }

  wrap.appendChild(passwordCard());
  wrap.appendChild(totpCard());
  wrap.appendChild(passkeyCard());
  wrap.appendChild(rerunCard());
  wrap.appendChild(agreementCard());
  return wrap;
}

/**
 * 搜索与「只看改过的」也要能筛到这几行
 *
 * 行里装的同样是配置项。搜「密码」时只剩这一块，比整组原样立着有用得多。
 * @param query 搜索词
 * @param onlyChanged 是否只看改过的
 * @return {number} 显示出来的行里一共有几项配置
 */
export function filterAuthCards(query, onlyChanged) {
  const box = $('#auth-cards');
  if (!box) return 0;

  const q = String(query || '').trim().toLowerCase();
  let shown = 0;

  for (const card of box.querySelectorAll('.setitem, .hint')) {
    const keys = [...card.querySelectorAll('.keyname')].map(k => k.textContent);
    const text = (card.textContent || '').toLowerCase();
    // 这几项不进改动条（改完当场生效），因此「改过」问的只能是「与出厂设定不同」
    const changed = keys.some(k => store.values[k] !== undefined && String(store.values[k]) !== '');
    const hit = (!q || text.includes(q)) && (!onlyChanged || changed);
    card.classList.toggle('hide', !hit);
    if (hit) shown += keys.length;
  }

  box.classList.toggle('hide', !box.querySelector('.setitem:not(.hide), .hint:not(.hide)'));
  return shown;
}
