/**
 * 口令框显示／隐藏
 *
 * 默认藏着，点一下揭开，再点藏回去。登录页一口、改口令三栏、设置页机密行
 * 与访问令牌签发结果共用这一份，不各写一份——抄六份的话，默认态或文案分叉时，
 * 六处在屏幕上长得不一样，而夹具永远只量得着其中一份。
 *
 * 判定是纯函数，不碰 DOM。接线那一层把算出来的 type / 文案挂到元素上。
 * 登录页不取外部资源，这份文件由服务端拼进那张页面，与设置页 import 的是同一份字节。
 */

/** 六处落点。闭集：少一处等于那一处还在各写一份 */
export const PASSWORD_REVEAL_SITES = [
  'login', 'pwd-current', 'pwd-next', 'pwd-again', 'settings', 'api-tokens',
];

/**
 * 这一刻口令框该长什么样
 * @param revealed 是否已经揭开
 * @return {{revealed: boolean, inputType: string, buttonLabel: string}}
 */
export function passwordReveal(revealed) {
  const on = !!revealed;
  return {
    revealed: on,
    inputType: on ? 'text' : 'password',
    buttonLabel: on ? '隐藏' : '显示',
  };
}

/**
 * 点一下。再点切回。
 * @param state 上一份，缺省按隐藏算
 * @return 切换后的状态
 */
export function togglePasswordReveal(state) {
  return passwordReveal(!(state && state.revealed));
}

/**
 * 把算出来的显隐挂到一对输入框与按钮上。接上之后 button.dataset.revealBound 为 '1'。
 * @param input 口令框
 * @param button 显示／隐藏按钮
 * @param noun 读屏所用的名词。访问令牌页传「令牌」，设置页机密行传该行标签名，缺省时念「密码」
 * @return {{setRevealed: function(boolean): void}} 也可从别处切换显隐，例如复制访问令牌失败后揭开明文
 */
export function bindPasswordReveal(input, button, noun) {
  if (!input || !button) {
    return {setRevealed() {}};
  }

  // 读屏要念出这一格管它叫什么。不传或传空就退回「密码」，
  // 标签缺了不许念出 undefined
  const word = noun || '密码';

  if (button.dataset) {
    button.dataset.revealBound = '1';
  }

  let state = passwordReveal(false);
  const paint = () => {
    input.type = state.inputType;
    button.textContent = state.buttonLabel;
    button.setAttribute('aria-pressed', state.revealed ? 'true' : 'false');
    button.setAttribute('aria-label', state.buttonLabel + word);
  };

  paint();
  button.addEventListener('click', () => {
    state = togglePasswordReveal(state);
    paint();
  });
  return {
    setRevealed(on) {
      state = passwordReveal(!!on);
      paint();
    },
  };
}
