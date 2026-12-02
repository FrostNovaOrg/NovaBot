/**
 * 告警那一组：两行 ＋ 三张卡
 *
 * 告警在配置表里是十六个平铺的键，其中九个是「Webhook 的字段名叫什么」「SMTP 端口是多少」
 * 这类只有在配某一路时才有意义的东西。平铺着看，使用者分不出哪几项是一伙的，
 * 也看不出「我到底配通了几路」。于是这里把它们按路收成三张卡，每张卡自己回答两件事：
 * 这一路配好了没有（右上角的药丸），以及它现在到底通不通（底下的「发送测试告警」）。
 *
 * 「发送测试告警」按的是真的发送路径。地址填错一个字母、授权码过期、机器人被踢出那个群，
 * 三者在配置文件上都长得完全正常，而它们的共同后果是真出事那天没有人收到告警。
 */

import {$, api, el, markDirty, phrase, term} from './core.js';
import {store} from './store.js';
import {mailAlertConfigured} from './alert-model.js';

import {CLEAR, MASK} from './settings-model.js';
/**
 * 三张卡各自吃掉哪几个配置键
 *
 * 核心九键是 Webhook 与邮件那两路自己的字段。机器人那一路的键由通道申报，
 * 经 store.alertChannels 并进来——核心不写死任何一家的配置键。
 * 设置页那边据它把这几项从行里摘走，卡片这边据它把这几项摆进卡里。
 * 两处各写一份的话，摘走了却没人摆的那一项会凭空消失。
 */
export function cardFields() {
  const keys = [
    'novabot.core.alert.webhook-url', 'novabot.core.alert.webhook-method',
    'novabot.core.alert.webhook-title-field', 'novabot.core.alert.webhook-content-field',
    'novabot.core.mail.default-to',
    'spring.mail.host', 'spring.mail.port', 'spring.mail.username', 'spring.mail.password',
  ];
  for (const ch of store.alertChannels || []) {
    for (const field of ch.recipient || []) {
      if (field && field.key) keys.push(field.key);
    }
  }
  return new Set(keys);
}

/**
 * Webhook 预设：选一个就把提交方式与两个字段名一起填好
 *
 * 各服务的字段名互不相同，而「字段名填错」的表现是接收端收到一条空消息或干脆 400——
 * 都不是使用者能从界面上看出来的东西。预设把这份知识放进程序里，
 * 「自定义」那一档留给自建接口。
 */
const WEBHOOK_PRESETS = {
  'Bark': {method: 'GET', title: 'title', content: 'body'},
  'Server 酱': {method: 'POST', title: 'title', content: 'desp'},
  'PushDeer': {method: 'POST', title: 'text', content: 'desp'},
  '自建接口（JSON）': {method: 'POST', title: 'title', content: 'content'},
};

/**
 * 邮件预设：常见邮箱的 SMTP 服务器与端口
 */
const MAIL_PRESETS = {
  'QQ 邮箱': {host: 'smtp.qq.com', port: '465'},
  '163 邮箱': {host: 'smtp.163.com', port: '465'},
  'Gmail': {host: 'smtp.gmail.com', port: '587'},
};

/** 自定义那一档的名字，两处预设共用 */
const CUSTOM = '自定义';

/**
 * 每张卡开着还是收着：使用者点开、点收的那一下，以及从首页点名跳来时展开的
 *
 * 卡默认收起，标题行上的药丸先回答「这一路配好了没有」。记在这里而不是只看 DOM：
 * 保存之后设置页整体重画，卡是新建的，不按这张表就全收回去了，正在配的那张也一样。
 * 搜索临时展开不写进来，清空搜索就回到这里记着的样子。只活在这一次打开的控制台里。
 */
const cardOpen = new Map();

/**
 * 没写进配置文件时，这一栏显示成程序实际会用的那一位
 *
 * 只有「提交方式」有这一条退路：发送时不是 GET 就一律按 POST 发，空着也是 POST，
 * 屏上写空白的话使用者看不出实际用的是什么。两个字段名不跟着退——
 * 一并退回缺省值，这三格就当场凑成「自建接口（JSON）」那个预设，格子收进预设里，
 * 提交方式反倒又看不见了。
 */
const SHOWN_WHEN_UNSET = {
  'novabot.core.alert.webhook-method': 'POST',
};

/**
 * 取一项的当前值：草稿优先，其次已保存的值，最后才是程序实际会用的那一位
 * @param name 配置项名
 * @return {string} 当前值
 */
function valueOf(name) {
  if (store.dirty[name] !== undefined) return store.dirty[name];
  const saved = store.values[name];
  if (saved !== undefined && saved !== null) return String(saved);
  return SHOWN_WHEN_UNSET[name] !== undefined ? SHOWN_WHEN_UNSET[name] : '';
}

/**
 * 记一处改动
 *
 * 与设置页普通行走的是同一条记账路径（store.dirty ＋ markDirty），
 * 因此卡片里的改动同样会出现在底部改动条上，保存也是同一个按钮。
 * @param name 配置项名
 * @param value 新值
 */
function setValue(name, value) {
  // 锁住的项不进改动账。预设把值写过来也当没改，免得一点保存整批被拒
  if (store.locked && store.locked[name]) return;
  const saved = store.values[name];
  // 文件里没写这一项时，基线用屏上显示的那一位。把已经看见的值原样写回去不算改动，
  // 否则预设来回切回原样，底部仍挂着一处改动，保存还会多写出一行。
  // 文件里写过的，仍按文件里那一位比。
  const original = saved === undefined || saved === null
    ? (SHOWN_WHEN_UNSET[name] !== undefined ? SHOWN_WHEN_UNSET[name] : '')
    : String(saved);
  const text = String(value);
  // 机密项的空框是「留空＝没动」（已存的值只以遮点下发）：照提示留空保存，
  // 不再把已存的授权码删掉。真要清掉走 field 里的「清除」钮，记清除标记。
  // 非机密项照旧——清空它就是一个值
  if (original === MASK && text.trim() === '') {
    delete store.dirty[name];
    markDirty();
    return;
  }
  if (text === original) delete store.dirty[name];
  else store.dirty[name] = text;
  markDirty();
}

/**
 * 锁住的一栏：不给输入框，只读摆出读到的值，并写上读数里那句说明
 *
 * 说明与设置页同一句，来自 store.locked。照常给框的话，改完一点保存整批被拒，
 * 同批别的改动也一起没存上。返回的格子仍带 value，预设读得到，但写进去不算数。
 * @param box 容器
 * @param label 人话名
 * @param name 配置项名
 * @param reason 读数给的、为什么不能改
 * @return {HTMLElement} 只读格子
 */
function readOnlyField(box, label, name, reason) {
  const wrap = el('div', 'al-fld');
  const head = el('div', 'al-lb');
  const title = el('label');
  title.textContent = label;
  head.appendChild(title);
  wrap.appendChild(head);

  const shown = valueOf(name);
  const view = el('div', 'readonly lockedval');
  view.textContent = shown;
  if (view.dataset) view.dataset.locked = '1';
  try {
    Object.defineProperty(view, 'value', {
      configurable: true,
      enumerable: true,
      get() { return shown; },
      set() {},
    });
  } catch (e) {
    view.value = shown;
  }
  wrap.appendChild(view);

  const note = el('div', 'al-note');
  note.textContent = reason;
  wrap.appendChild(note);
  const key = el('div', 'keyname');
  key.textContent = name;
  wrap.appendChild(key);
  box.appendChild(wrap);
  return view;
}

/**
 * 卡片里的一栏
 * @param box 容器
 * @param label 人话名
 * @param name 配置项名
 * @param opt 选项：type 控件类型，opts 下拉选项，ph 占位提示，note 小字，onchange 值变了之后
 * @return {HTMLElement} 控件
 */
function field(box, label, name, opt) {
  const o = opt || {};
  const locked = store.locked && store.locked[name];
  if (locked) return readOnlyField(box, label, name, locked);
  const wrap = el('div', 'al-fld');
  const head = el('div', 'al-lb');
  const title = el('label');
  title.textContent = label;
  head.appendChild(title);
  wrap.appendChild(head);

  let input;
  if (o.type === 'select') {
    input = el('select');
    for (const value of o.opts) {
      const option = el('option');
      option.value = value;
      option.textContent = value;
      input.appendChild(option);
    }
  } else {
    input = el('input');
    input.type = o.type === 'password' ? 'password' : (o.type === 'number' ? 'number' : 'text');
    if (o.ph) input.placeholder = o.ph;
  }
  // 挂着清除时直接进清除态：重画把清除标记当普通值塞回框里的话，看着像没动、
  // 一保存照样删键，要撤回还得连点两下
  let clearing = o.type === 'password' && store.dirty[name] === CLEAR;
  input.value = clearing ? '' : valueOf(name);
  input.setAttribute('aria-label', label);
  // 口令框不认 autocomplete=off，浏览器仍会填入已存的登录口令
  if (o.autocomplete) input.autocomplete = o.autocomplete;
  if (o.inputName) input.name = o.inputName;
  wrap.appendChild(input);

  if (o.note) {
    const note = el('div', 'al-note');
    note.textContent = o.note;
    wrap.appendChild(note);
  }
  const key = el('div', 'keyname');
  key.textContent = name;
  wrap.appendChild(key);

  // 机密项另给一个明确的「清除」：留空＝没动，真要清掉得按这个钮说一声，
  // 保存时才删键。只有已存了值（框里是遮点）才有得清。
  if (o.type === 'password' && store.values[name]) {
    const clear = el('button', 'lnkbtn');
    clear.type = 'button';
    clear.textContent = clearing ? '取消清除' : '清除';
    clear.title = '保存后将删除此项；如需再次使用，须重新填写';
    // 同一句话挂着清除时摆在框下：悬停提示在触屏上看不到，点了清除却不知道保存后会删
    const clearNote = el('div', 'al-note clearnote');
    const showClearNote = () => {
      clearNote.textContent = clearing ? clear.title : '';
      clearNote.classList.toggle('hide', !clearing);
    };
    showClearNote();
    if (clearing) {
      input.disabled = true;
      input.placeholder = '保存后清除';
    }
    clear.addEventListener('click', () => {
      clearing = !clearing;
      showClearNote();
      if (clearing) {
        input.value = '';
        input.disabled = true;
        input.placeholder = '保存后清除';
        clear.textContent = '取消清除';
        store.dirty[name] = CLEAR;
      } else {
        input.disabled = false;
        // 先撤账再取值：valueOf 眼里还挂着清除标记时，取回来的就是那一串而不是遮点
        delete store.dirty[name];
        input.value = valueOf(name);
        input.placeholder = o.ph || '';
        clear.textContent = '清除';
      }
      // 挂上与撤回清除都改了「保存后会怎样」，跟着这一栏说话的（Webhook 药丸）得再评一次
      if (o.onchange) o.onchange(input.value);
      markDirty();
    });
    wrap.append(clear, clearNote);
  }
  const on = () => { setValue(name, input.value); if (o.onchange) o.onchange(input.value); };
  input.addEventListener('input', on);
  input.addEventListener('change', on);

  box.appendChild(wrap);
  return input;
}

/**
 * 预设下拉
 *
 * 单独一支而不是复用上面那个 field：预设<b>不是配置项</b>，它没有键名，也不该进改动账。
 * 拿 field 传一个空键名去凑的话，store.dirty 上会多出一个键为空串的条目，
 * 保存时它会被原样送去后端。
 * @param box 容器
 * @param options 可选值
 * @return {HTMLElement} 下拉
 */
function presetField(box, options) {
  const wrap = el('div', 'al-fld');
  const label = el('label');
  label.textContent = '预设';
  wrap.appendChild(label);

  const select = el('select');
  select.setAttribute('aria-label', '预设');
  for (const value of options) {
    const option = el('option');
    option.value = value;
    option.textContent = value;
    select.appendChild(option);
  }
  wrap.appendChild(select);
  // 切预设被拦住时，说明写在这一行：哪一栏锁着、要到配置文件里改
  const note = el('div', 'al-note al-preset-note hide');
  wrap.appendChild(note);
  box.appendChild(wrap);
  return select;
}

/**
 * 一张卡的壳
 * @param id 卡片标识，也是「发送测试告警」要传给后端的通道标识
 * @param title 卡片标题
 * @param desc 一句说明
 * @return {{card: HTMLElement, head: HTMLElement, body: HTMLElement, pill: HTMLElement}} 各部位
 */
function shell(id, title, desc) {
  // 原生折叠：键盘（Enter／空格）、读屏（念出展开与否）、触屏都由浏览器管，不另写一套
  // 开合不在这里定：画完整页后 filterCards 会按开合表把每张卡摆回去（重画后也一样）
  const card = el('details', 'alcard al-fold');
  card.dataset.channel = id;

  const head = el('summary', 'al-h');
  const name = el('b');
  name.textContent = title;
  const pill = el('span', 'pill');
  pill.textContent = '未配置';
  head.append(name, pill);
  card.appendChild(head);
  // 点标题（键盘按下去也是一次 click）记下使用者要的那一态。浏览器随后才切 open，
  // 所以此刻取反就是点完的样子
  head.addEventListener('click', () => cardOpen.set(id, !card.open));

  const content = el('div', 'al-content');
  card.appendChild(content);

  const note = el('p', 'al-d');
  note.textContent = desc;
  content.appendChild(note);

  const body = el('div', 'al-b');
  content.appendChild(body);

  const foot = el('div', 'al-f');
  // 结果在按钮上方：字一长若折到按钮下面，这一张卡的按钮会被顶上去，三张卡不再齐平
  const result = el('span', 'al-r');
  const test = el('button', 'ghost sm');
  test.type = 'button';
  test.textContent = '发送测试告警';
  test.addEventListener('click', () => sendTest(id, test));
  foot.append(result, test);
  card.appendChild(foot);

  return {card, head, body, pill, result};
}

function testOutcomeText(base, note) {
  return note ? base + '（' + note + '）' : base;
}

/**
 * 真的发一条出去
 *
 * 结果写在按钮上方而不是顶部的状态栏：使用者的视线此刻在这张卡上，
 * 而三张卡各有各的结论，顶部只有一行位置放不下第二条。
 * 字一长也留在按钮上方，不折到按钮下面把这一张的按钮顶上去。
 * @param channel 通道标识
 * @param button 那个按钮，发送期间禁用
 */
async function sendTest(channel, button) {
  const box = button.parentElement.querySelector('.al-r');
  const note = Object.keys(store.dirty).length ? '当前有未保存的修改，本次测试使用已保存的配置。' : '';
  if (note) {
    // 发送用的是服务端此刻的配置，不是屏幕上这一份。不说清的话，
    // 使用者会以为自己刚填的地址已经被试过了
    box.textContent = note;
    box.className = 'al-r warn';
  } else {
    box.textContent = '正在发送…';
    box.className = 'al-r';
  }

  button.disabled = true;
  try {
    const res = await api('/alert/test?channel=' + encodeURIComponent(channel), {method: 'POST'});
    box.textContent = testOutcomeText(res.message || (res.success ? '已发送' : '发送失败'), note);
    box.className = 'al-r ' + (res.status === 'UNCERTAIN' ? 'warn' : (res.success ? 'ok' : 'err'));
  } catch (e) {
    box.textContent = testOutcomeText('发送失败：' + e.message, note);
    box.className = 'al-r err';
  }
  button.disabled = false;
}

/**
 * 把「已配置／未配置」写到药丸上
 * @param pill 药丸元素
 * @param configured 配好了没有
 */
function pillState(pill, configured) {
  pill.className = 'pill' + (configured ? ' ok' : '');
  pill.textContent = configured ? '已配置' : '未配置';
}

/**
 * Webhook 药丸答的是「保存后会怎样」，不只看框里有没有字
 *
 * 地址是机密项，留空＝保持原值：删光遮点保存，已存的地址照旧留着，
 * 这时药丸说「未配置」就和保存后的实际对不上。挂着清除才是真要删，
 * 那一态单独写出来，与「本来就没存」分开。
 * @param pill 药丸元素
 * @param name 地址那一项的配置键
 * @param draft 框里此刻的字
 */
function hookPillState(pill, name, draft) {
  if (store.dirty[name] === CLEAR) {
    pill.className = 'pill warn';
    pill.textContent = '保存后清除';
    return;
  }
  pillState(pill, !!String(draft).trim() || !!store.values[name]);
}

/**
 * 运行值没取到时药丸的「未知」态
 *
 * 卡片右上角标着「以运行中的配置为准」：取不到时若退回按编辑框判，药丸答的又变回了
 * 文件值，两种口径同屏比明说「没取到」更误导。样式沿用中性底色，与「未配置」同色不同字。
 * @param pill 药丸元素
 */
function pillUnknown(pill) {
  pill.className = 'pill';
  pill.textContent = '未获取到运行配置';
}

/**
 * 邮件药丸的初值问运行值，不问编辑框里的文件值
 *
 * spring.mail.host 可以被环境变量越过文件改掉，真的发信认的是启动时的那一份，
 * /api/status 的 alerts.mail 答的正是它。编辑框照旧显示文件值，所以两栏会差——
 * 初值若按文件判，「文件里明明填着」与「药丸说未配置」同屏，看起来像坏了。
 * 取不到状态时药丸说「没取到」，不退回文件判（见 pillUnknown）。
 * @param pill 药丸元素
 * @param draftTookOver 草稿回评是否已接管：status 在途时敲过键或切过预设即为真，
 *   此后落定的结果——取到没取到都一样——不再回头覆盖那次回评
 */
async function mailPillFromStatus(pill, draftTookOver) {
  try {
    const st = await api('/status');
    if (!draftTookOver()) pillState(pill, !!(st.alerts && st.alerts.mail));
  } catch (e) {
    if (!draftTookOver()) pillUnknown(pill);
  }
}

/**
 * 机器人那一路的收件人栏：按通道申报的表来画
 *
 * 从机器人自己知道的群与好友里挑，<b>没有手填号码的格子</b>：填错一位数不会有任何报错，
 * 只是告警发去了别处，或者哪儿也没去——而这件事只有真出事那天才会被发现。
 *
 * 取不到名单时（没装推送适配器，或它此刻连不上）不退回手填，而是把已配好的那一项
 * 原样显示出来并说明为什么挑不了：退回手填等于把上面那个失败形态又请回来。
 * @param box 卡片内容区
 * @param pill 药丸
 * @param fields 通道申报的收件人栏
 */
async function recipientPicker(box, pill, fields) {
  const listed = fields || [];
  const byFill = fill => listed.find(f => f.fill === fill) || {key: '', pattern: '', label: ''};
  const senderField = byFill('sender');
  const kindField = byFill('kind');
  const numField = byFill('num');
  const pattern = numField.pattern || '';
  const numOk = v => {
    if (!v) return false;
    if (!pattern) return true;
    try { return new RegExp(pattern).test(v); } catch (e) { return false; }
  };

  for (const item of listed) {
    if (item.type === 'hidden' || item.type === 'select') continue;
    if (item.type === 'text') {
      field(box, item.label || '', item.key, {ph: item.placeholder || ''});
    }
  }

  // 这一栏是一个下拉，一次改三个键。其中有锁住的，就不给下拉：
  // 改一个会把锁住的那一个一起写掉，一点保存整批被拒
  const whyLocked = key => (store.locked && store.locked[key]) || '';
  if (whyLocked(senderField.key) || whyLocked(kindField.key) || whyLocked(numField.key)) {
    for (const item of [senderField, kindField]) {
      const reason = whyLocked(item.key);
      if (reason) readOnlyField(box, item.label || '', item.key, reason);
    }
    const numReason = whyLocked(numField.key);
    if (numReason) {
      readOnlyField(box, numField.label || '接收目标', numField.key, numReason);
    } else {
      const row = el('div', 'al-fld');
      const lab = el('label');
      lab.textContent = numField.label || '接收目标';
      row.appendChild(lab);
      const view = el('div', 'readonly lockedval');
      view.textContent = valueOf(numField.key);
      row.appendChild(view);
      const keyEl = el('div', 'keyname');
      keyEl.textContent = numField.key;
      row.appendChild(keyEl);
      box.appendChild(row);
    }
    pillState(pill, numOk(valueOf(numField.key)));
    return;
  }

  const wrap = el('div', 'al-fld');
  const label = el('label');
  label.textContent = numField.label || '接收目标';
  wrap.appendChild(label);

  const select = el('select');
  select.id = 'alert-bot-target';
  select.setAttribute('aria-label', '告警接收目标');
  wrap.appendChild(select);
  const hint = el('div', 'al-note');
  wrap.appendChild(hint);
  const key = el('div', 'keyname');
  key.textContent = numField.key;
  wrap.appendChild(key);
  box.appendChild(wrap);

  const platform = valueOf(senderField.key);
  const type = valueOf(kindField.key);
  const num = valueOf(numField.key);
  const currentKey = num ? platform + '|' + type + '|' + num : '';

  const options = [];
  // 空档要能选回来：配过之后想撤掉这一路，除了选「不通过机器人发送」没有别的路
  options.push({key: '', text: phrase('bot.platform', v => '不通过 ' + v + ' 发送', '不通过机器人发送')});
  if (currentKey) {
    const channel = store.botChannel;
    const name = channel?.name && channel.platforms?.includes(platform)
      ? channel.name + (channel.platforms.length > 1 ? '（' + platform + '）' : '')
      : platform || '未知平台';
    options.push({key: currentKey, text: '当前：' + name + ' '
      + (String(type) === '1' ? '群' : '好友') + ' ' + num});
  }

  let reachable = true;
  try {
    const [groups, friends] = await Promise.all([
      api('/bot/targets?type=group'), api('/bot/targets?type=friend')]);
    for (const row of (groups.items || [])) {
      options.push({key: row.sender + '|1|' + row.num, text: '群 · ' + (row.name || row.num) + '（' + row.num + '）'});
    }
    for (const row of (friends.items || [])) {
      options.push({key: row.sender + '|0|' + row.num,
        text: '好友 · ' + (row.remark || row.nickname || row.num) + '（' + row.num + '）'});
    }
  } catch (e) {
    reachable = false;
  }

  // 「当前」那一条与名单里的同一个目标会重复，按 key 去重后仍保留先出现的那一条
  const seen = new Set();
  for (const item of options) {
    if (seen.has(item.key)) continue;
    seen.add(item.key);
    const option = el('option');
    option.value = item.key;
    option.textContent = item.text;
    select.appendChild(option);
  }
  select.value = currentKey;

  hint.textContent = reachable
    ? (seen.size <= 2 ? '机器人尚未加入任何群，也没有好友。请先将机器人拉入一个群，再返回此处选择。' : '')
    : '暂时无法获取机器人的群与好友列表，仅显示已配置的接收目标。请在连接页确认机器人是否已连接。';

  select.addEventListener('change', () => {
    const parts = select.value ? select.value.split('|') : ['', '0', ''];
    setValue(senderField.key, parts[0]);
    setValue(kindField.key, parts[1]);
    setValue(numField.key, parts[2]);
    pillState(pill, numOk(parts[2]));
  });

  pillState(pill, numOk(num));
}

/**
 * 建出三张卡
 * @return {HTMLElement} 卡片容器
 */
export function alertCards(fields = []) {
  const wrap = el('div', 'alcards');
  wrap.id = 'alert-cards';

  // ---- 申报了收件人栏的通道（机器人那一路）----
  for (const ch of store.alertChannels || []) {
    if (!ch.recipient || ch.recipient.length === 0) continue;
    const x = shell(ch.id, ch.name || term('bot.platform', '机器人'), '通过机器人自身的推送链路发送。'
      + phrase('bot.platform', v => v + ' 掉线时，此通道同时失效，', '机器人掉线时，此通道同时失效，')
      + '而那正是最需要收到告警的时刻，因此请勿只配置此通道。');
    recipientPicker(x.body, x.pill, ch.recipient);
    wrap.appendChild(x.card);
  }

  // ---- Webhook ----
  const hook = shell('webhook', 'Webhook', '推送到手机上的通知类应用。不依赖机器人连接，机器人掉线时仍可送达。');
  const hookCustom = el('div', 'al-cus');
  const preset = presetField(hook.body, Object.keys(WEBHOOK_PRESETS).concat(CUSTOM));
  // Bark、Server 酱把推送密钥拼在地址里，地址本身就是凭据：照口令框处理，
  // 不明文摆在画面上（面板可能正开在直播画面里），也别让浏览器往里填已存的登录口令。
  // 后端回的是遮罩串，原样保存即「这一项没动」；要换就整个填新的。
  const url = field(hook.body, '地址', 'novabot.core.alert.webhook-url',
    {type: 'password', ph: 'https://……', autocomplete: 'new-password', inputName: 'webhook-address',
      onchange: v => hookPillState(hook.pill, 'novabot.core.alert.webhook-url', v)});
  hook.body.appendChild(hookCustom);
  const method = field(hookCustom, '提交方式', 'novabot.core.alert.webhook-method',
    {type: 'select', opts: ['POST', 'GET']});
  const titleField = field(hookCustom, '标题字段名', 'novabot.core.alert.webhook-title-field', {ph: 'title'});
  const contentField = field(hookCustom, '内容字段名', 'novabot.core.alert.webhook-content-field',
    {ph: 'content', note: '各服务的字段名不同：Bark 使用 body，Server 酱使用 desp。'});

  const rowLocked = el => !!(el && el.dataset && el.dataset.locked);
  // 预设本身不是配置项，不进 store.dirty；它改的是下面那三栏，改完照常记账。
  // 要改的那一栏锁着、而且和预设要的不一样：这次整个不换，下拉回到原来那一档，别的栏也不动。
  // 锁着的值本来就是预设要的，照常换，只跳过那一栏。
  const applyWebhook = () => {
    const picked = preset.value;
    const shape = WEBHOOK_PRESETS[picked];
    const held = el => !!(el && el.dataset && el.dataset.locked);
    const blocked = [];
    if (shape) {
      if (held(method) && String(method.value) !== String(shape.method)) blocked.push('提交方式');
      if (held(titleField) && String(titleField.value) !== String(shape.title)) blocked.push('标题字段名');
      if (held(contentField) && String(contentField.value) !== String(shape.content)) blocked.push('内容字段名');
    }
    const noteOf = () => {
      const parent = preset.parentElement;
      if (!parent || typeof parent.querySelector !== 'function') return null;
      return parent.querySelector('.al-preset-note');
    };
    const showNote = (text) => {
      const noteEl = noteOf();
      if (!noteEl) return;
      noteEl.textContent = text;
      if (noteEl.classList) noteEl.classList.toggle('hide', !text);
    };
    if (blocked.length) {
      const back = preset.dataset && preset.dataset.accepted;
      if (back) preset.value = back;
      showNote(blocked.join('、') + ' 为只读项，因此未切换为「' + picked + '」。'
        + '如需切换，请在配置文件中修改。');
      return;
    }
    showNote('');
    const keepOpen = held(method) || held(titleField) || held(contentField);
    // 锁住的栏若收进预设里，说明跟着被藏掉。有锁就摊开
    hookCustom.classList.toggle('hide', !!shape && !keepOpen);
    if (!shape) {
      if (preset.dataset) preset.dataset.accepted = picked;
      return;
    }
    if (!held(method)) {
      method.value = shape.method;
      setValue('novabot.core.alert.webhook-method', shape.method);
    }
    if (!held(titleField)) {
      titleField.value = shape.title;
      setValue('novabot.core.alert.webhook-title-field', shape.title);
    }
    if (!held(contentField)) {
      contentField.value = shape.content;
      setValue('novabot.core.alert.webhook-content-field', shape.content);
    }
    if (preset.dataset) preset.dataset.accepted = picked;
  };
  preset.addEventListener('change', applyWebhook);
  // 现有配置匹配哪个预设，就显示哪个；对不上就是「自定义」，那几栏摊开。
  // 这一组里有锁着的栏，即使对上了预设也摊开，锁和说明才看得见
  preset.value = Object.keys(WEBHOOK_PRESETS).find(k => {
    const s = WEBHOOK_PRESETS[k];
    return s.method === valueOf('novabot.core.alert.webhook-method')
      && s.title === valueOf('novabot.core.alert.webhook-title-field')
      && s.content === valueOf('novabot.core.alert.webhook-content-field');
  }) || CUSTOM;
  hookCustom.classList.toggle('hide', !!WEBHOOK_PRESETS[preset.value]
    && !(rowLocked(method) || rowLocked(titleField) || rowLocked(contentField)));
  if (preset.dataset) preset.dataset.accepted = preset.value;
  hookPillState(hook.pill, 'novabot.core.alert.webhook-url', url.value);
  wrap.appendChild(hook.card);

  // ---- 邮件 ----
  const mail = shell('mail', '邮件', phrase('bot.platform', v => '送达较慢，但不受 ' + v + ' 掉线影响。', '送达较慢，但不受机器人掉线影响。')
    + '发件授权码须填写邮箱授权码，而非登录密码。');
  // 药丸说的是运行值，编辑框显示的是文件值，两栏会差：不注明的话，
  // 「文件里明明填着」与「药丸说未配置」同屏，看起来像坏了
  const runtimeNote = el('span', 'hint');
  runtimeNote.textContent = '以运行中的配置为准';
  runtimeNote.style.margin = '0';
  mail.head.appendChild(runtimeNote);
  const mailCustom = el('div', 'al-cus');
  const mailPreset = presetField(mail.body, Object.keys(MAIL_PRESETS).concat(CUSTOM));
  const recipientKey = 'novabot.core.mail.default-to';
  const to = field(mail.body, '收件邮箱', recipientKey, {
    ph: '接收告警的邮箱', note: fields.find(field => field.name === recipientKey)?.summary,
  });
  field(mail.body, '发件账号', 'spring.mail.username',
    {ph: '用于发信的邮箱', autocomplete: 'off', inputName: 'sender-account'});
  field(mail.body, '发件授权码', 'spring.mail.password',
    {type: 'password', ph: '留空＝保持原值', note: '多数邮箱要求使用授权码，可在邮箱设置中单独生成。',
      autocomplete: 'new-password', inputName: 'sender-code'});
  mail.body.appendChild(mailCustom);
  const host = field(mailCustom, '服务器', 'spring.mail.host', {ph: '例如 smtp.qq.com'});
  const port = field(mailCustom, '端口', 'spring.mail.port', {type: 'number', ph: '465'});

  const applyMail = () => {
    const picked = mailPreset.value;
    const shape = MAIL_PRESETS[picked];
    const held = el => !!(el && el.dataset && el.dataset.locked);
    const blocked = [];
    if (shape) {
      if (held(host) && String(host.value) !== String(shape.host)) blocked.push('服务器');
      if (held(port) && String(port.value) !== String(shape.port)) blocked.push('端口');
    }
    const noteOf = () => {
      const parent = mailPreset.parentElement;
      if (!parent || typeof parent.querySelector !== 'function') return null;
      return parent.querySelector('.al-preset-note');
    };
    const showNote = (text) => {
      const noteEl = noteOf();
      if (!noteEl) return;
      noteEl.textContent = text;
      if (noteEl.classList) noteEl.classList.toggle('hide', !text);
    };
    if (blocked.length) {
      const back = mailPreset.dataset && mailPreset.dataset.accepted;
      if (back) mailPreset.value = back;
      showNote(blocked.join('、') + ' 为只读项，因此未切换为「' + picked + '」。'
        + '如需切换，请在配置文件中修改。');
      return;
    }
    showNote('');
    const keepOpen = held(host) || held(port);
    mailCustom.classList.toggle('hide', !!shape && !keepOpen);
    if (!shape) {
      if (mailPreset.dataset) mailPreset.dataset.accepted = picked;
      return;
    }
    if (!held(host)) {
      host.value = shape.host;
      setValue('spring.mail.host', shape.host);
    }
    if (!held(port)) {
      port.value = shape.port;
      setValue('spring.mail.port', shape.port);
    }
    if (mailPreset.dataset) mailPreset.dataset.accepted = picked;
    mailReady();
  };
  mailPreset.addEventListener('change', applyMail);
  mailPreset.value = Object.keys(MAIL_PRESETS).find(k => MAIL_PRESETS[k].host === valueOf('spring.mail.host')
    && (!valueOf('spring.mail.port') || String(MAIL_PRESETS[k].port) === String(valueOf('spring.mail.port'))))
    || CUSTOM;
  mailCustom.classList.toggle('hide', !!MAIL_PRESETS[mailPreset.value]
    && !(rowLocked(host) || rowLocked(port)));
  if (mailPreset.dataset) mailPreset.dataset.accepted = mailPreset.value;

  // status 落定前敲过键（或切过预设），草稿回评即接管药丸：后到的运行值不再回头覆盖
  let draftTookOver = false;
  const mailReady = () => {
    draftTookOver = true;
    pillState(mail.pill, mailAlertConfigured(to.value, host.value));
  };
  to.addEventListener('input', mailReady);
  host.addEventListener('input', mailReady);
  // 初值问运行值；敲键盘时按草稿即时回评，保存写文件不改运行值——重刷后仍以运行值为准
  mailPillFromStatus(mail.pill, () => draftTookOver);
  wrap.appendChild(mail.card);

  return wrap;
}

/**
 * 展开某一块里的全部告警卡，并记成使用者要开着
 *
 * 从首页「告警有死角 → 去配」跳来时走这里：落到一排收着的卡上，看起来像点了没反应。
 * 记进开合表，保存后重画也照旧开着。
 * @param root 要展开的那一块（通常是告警那一组）
 */
export function openCards(root) {
  if (!root || typeof root.querySelectorAll !== 'function') return;
  for (const card of root.querySelectorAll('.alcard')) {
    if (card.dataset && card.dataset.channel) cardOpen.set(card.dataset.channel, true);
    card.open = true;
  }
}

/**
 * 搜索与「只看改过的」也要能筛到卡片
 *
 * 卡片里装的同样是配置项。搜「邮箱」时只剩一张邮件卡，比三张卡原样立着有用得多。
 * 筛出来的卡展开：搜到了却收着，与没搜到长得一样。不筛的时候回到开合表里记着的样子。
 * @param query 搜索词
 * @param onlyChanged 是否只看改过的
 * @return {number} 显示出来的卡片里一共有几项配置
 */
export function filterCards(query, onlyChanged) {
  const box = $('#alert-cards');
  if (!box) return 0;

  const q = String(query || '').trim().toLowerCase();
  let shown = 0;

  for (const card of box.querySelectorAll('.alcard')) {
    const keys = [...card.querySelectorAll('.keyname')].map(k => k.textContent);
    const text = (card.textContent || '').toLowerCase();
    const changed = keys.some(k => store.dirty[k] !== undefined
      || (store.values[k] !== undefined && String(store.values[k]) !== ''));
    const hit = (!q || text.includes(q)) && (!onlyChanged || changed);
    card.classList.toggle('hide', !hit);
    if (hit) card.open = !!q || onlyChanged || cardOpen.get(card.dataset.channel) === true;
    if (hit) shown += keys.length;
  }

  box.classList.toggle('hide', !box.querySelector('.alcard:not(.hide)'));
  return shown;
}
