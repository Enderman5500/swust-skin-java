import { api } from '../api.js';
import { icon } from '../icons.js';
import * as ui from '../ui.js';

/**
 * 启动器浏览器登录授权页。
 *
 * 启动器打开 /#/launcher-login?code=USER_CODE，本页复用当前浏览器里的皮肤站
 * 登录会话：已登录时只需点一次「确认授权」，未登录则先去登录再回到这里。
 */
export async function render(root, ctx) {
  const code = String(ctx.query.code || '').trim();
  if (!code) {
    root.innerHTML = errorCard('缺少登录码', '请回到启动器重新发起浏览器登录。');
    return;
  }

  let info;
  try {
    info = await api.get('/auth/launcher/device/info', { code });
  } catch (e) {
    root.innerHTML = errorCard('登录请求不可用', e.message || '请回到启动器重新发起浏览器登录。');
    return;
  }

  if (info.status === 'CONSUMED') {
    root.innerHTML = successCard('这个登录请求已经完成', '请回到启动器查看登录结果。');
    return;
  }
  if (info.status === 'APPROVED') {
    root.innerHTML = successCard('这个登录请求已经授权', '请回到启动器，稍等片刻即可完成登录。');
    return;
  }

  const siteName = info.siteName || ctx.settings.site_name || '皮肤站';
  const clientName = info.clientName || '星启启动器';
  const next = '/launcher-login?code=' + encodeURIComponent(code);

  if (!ctx.user) {
    root.innerHTML = `
      <section class="launcher-auth-page">
        <div class="launcher-auth-card">
          <span class="eyebrow">LAUNCHER BROWSER LOGIN</span>
          <h1>登录后授权启动器</h1>
          <p class="launcher-auth-lead">「${ui.escapeHtml(clientName)}」正在请求使用你的 ${ui.escapeHtml(siteName)} 账号登录。请先登录网页账号，授权过程不会再次输入密码。</p>
          <div class="launcher-auth-actions">
            <a class="btn btn-primary" href="#/login?next=${encodeURIComponent(next)}">${icon('user')}登录皮肤站</a>
            <a class="btn btn-ghost" href="#/">先回首页</a>
          </div>
        </div>
      </section>
    `;
    return;
  }

  const avatar = ctx.user.avatar
    ? `<img class="launcher-auth-avatar" src="${ui.escapeHtml(ctx.user.avatar)}" alt="" />`
    : `<span class="launcher-auth-avatar launcher-auth-avatar-fallback">${ui.escapeHtml((ctx.user.nickname || ctx.user.username || '?').slice(0, 1))}</span>`;

  root.innerHTML = `
    <section class="launcher-auth-page">
      <div class="launcher-auth-card">
        <span class="eyebrow">LAUNCHER BROWSER LOGIN</span>
        <h1>授权启动器登录</h1>
        <p class="launcher-auth-lead">你已经登录 ${ui.escapeHtml(siteName)}。确认后，「${ui.escapeHtml(clientName)}」将使用下面这个账号登录，并获得该账号的角色列表。</p>
        <div class="launcher-auth-user">
          ${avatar}
          <div>
            <strong>${ui.escapeHtml(ctx.user.nickname || ctx.user.username || '当前账号')}</strong>
            <span>@${ui.escapeHtml(ctx.user.username || '')}</span>
          </div>
        </div>
        <div class="launcher-auth-note">${icon('shield')}授权只在本次登录有效；密码不会发送给启动器。</div>
        <div class="launcher-auth-actions">
          <button class="btn btn-primary" type="button" data-approve>${icon('check')}确认授权</button>
          <a class="btn btn-ghost" href="#/profile">不是这个账号？去个人中心</a>
        </div>
        <div class="launcher-auth-error" data-error hidden></div>
      </div>
    </section>
  `;

  const btn = root.querySelector('[data-approve]');
  const errorEl = root.querySelector('[data-error]');
  btn?.addEventListener('click', async () => {
    btn.disabled = true;
    btn.textContent = '授权中…';
    errorEl.hidden = true;
    try {
      await api.post('/auth/launcher/device/approve', { code });
      root.innerHTML = successCard('已授权，请回到启动器', '启动器会自动完成登录，这个页面可以关闭了。');
    } catch (e) {
      btn.disabled = false;
      btn.innerHTML = icon('check') + '确认授权';
      errorEl.textContent = e.message || '授权失败，请稍后再试';
      errorEl.hidden = false;
    }
  });
}

function successCard(title, text) {
  return `
    <section class="launcher-auth-page">
      <div class="launcher-auth-card launcher-auth-done">
        <span class="launcher-auth-mark">${icon('check')}</span>
        <h1>${ui.escapeHtml(title)}</h1>
        <p class="launcher-auth-lead">${ui.escapeHtml(text)}</p>
        <a class="btn btn-ghost" href="#/">回到首页</a>
      </div>
    </section>
  `;
}

function errorCard(title, text) {
  return `
    <section class="launcher-auth-page">
      <div class="launcher-auth-card">
        <span class="launcher-auth-mark launcher-auth-mark-error">${icon('close')}</span>
        <h1>${ui.escapeHtml(title)}</h1>
        <p class="launcher-auth-lead">${ui.escapeHtml(text)}</p>
        <a class="btn btn-primary" href="#/">回到首页</a>
      </div>
    </section>
  `;
}
