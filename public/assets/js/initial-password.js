import { api } from './api.js';
import * as ui from './ui.js';

/** 迁移账号首次登录：邮箱验证码 + 新密码 + 确认新密码。 */
export function promptInitialPassword({ setAuth, csrfToken, email, onDone }) {
  const content = document.createElement('div');
  content.innerHTML = `
    <form class="form-stack">
      <p class="muted" style="margin:0 0 4px">这是迁移账号，首次登录必须修改初始密码，并验证账号邮箱。</p>
      <p class="field-hint" style="margin:0 0 4px">账号邮箱：<strong>${ui.escapeHtml(email || '未绑定邮箱')}</strong></p>
      <label class="field">
        <span>新密码</span>
        <input type="password" name="newPassword" autocomplete="new-password" required minlength="6" placeholder="至少 6 位，字母数字组合" />
      </label>
      <label class="field">
        <span>确认新密码</span>
        <input type="password" name="confirmPassword" autocomplete="new-password" required minlength="6" placeholder="再次输入新密码" />
      </label>
      <label class="field">
        <span>邮箱验证码</span>
        <div class="row" style="gap:8px">
          <input name="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="\\d{6}" required placeholder="6 位数字" style="flex:1" />
          <button type="button" class="btn btn-ghost btn-sm" data-send-code>发送验证码</button>
        </div>
        <small class="field-hint" data-code-hint>验证码 10 分钟内有效，120 秒后可重新发送。</small>
      </label>
      <p class="form-error" data-password-error hidden></p>
    </form>
  `;
  const form = content.querySelector('form');
  const errorBox = content.querySelector('[data-password-error]');
  const sendButton = content.querySelector('[data-send-code]');
  const codeHint = content.querySelector('[data-code-hint]');
  let timer = null;

  function showError(message) {
    errorBox.textContent = message;
    errorBox.hidden = false;
  }

  function startCooldown(seconds) {
    let remaining = Math.max(0, Number(seconds) || 0);
    if (timer) clearInterval(timer);
    const tick = () => {
      if (remaining <= 0) {
        clearInterval(timer);
        timer = null;
        sendButton.disabled = false;
        sendButton.textContent = '发送验证码';
        return;
      }
      sendButton.disabled = true;
      sendButton.textContent = `重新发送(${remaining})`;
      remaining -= 1;
    };
    tick();
    timer = setInterval(tick, 1000);
  }

  function validate(next, confirm) {
    if (next.length < 6) return '新密码长度不能少于 6 位';
    const categories =
      Number(/[a-z]/.test(next)) + Number(/[A-Z]/.test(next)) + Number(/[0-9]/.test(next));
    if (categories < 2) return '密码必须包含小写字母、大写字母、数字中的至少两类';
    if (next !== confirm) return '两次输入的新密码不一致';
    return '';
  }

  sendButton.addEventListener('click', async () => {
    errorBox.hidden = true;
    if (!email) {
      showError('账号缺少邮箱，请联系管理员');
      return;
    }
    sendButton.disabled = true;
    sendButton.textContent = '发送中…';
    try {
      const data = await api.post('/auth/change-initial-password/code', {});
      codeHint.textContent = `验证码已发送到 ${email}，10 分钟内有效。`;
      startCooldown(data.cooldown || 120);
    } catch (error) {
      sendButton.disabled = false;
      sendButton.textContent = '发送验证码';
      const retry = Number(error.details && error.details.retryAfter);
      if (retry > 0) startCooldown(retry);
      showError(error.message || '验证码发送失败');
    }
  });

  ui.openModal({
    title: '修改初始密码',
    content,
    size: 'sm',
    closable: false,
    onClose: () => { if (timer) clearInterval(timer); },
    actions: [
      {
        label: '退出登录',
        className: 'btn-ghost',
        onClick: async () => {
          try { await api.post('/auth/logout'); } catch {}
          setAuth(null, null);
          location.hash = '#/login';
          location.reload();
        },
      },
      {
        label: '保存并继续',
        className: 'btn-primary',
        onClick: async ({ button }) => {
          errorBox.hidden = true;
          const next = form.elements.newPassword.value;
          const confirm = form.elements.confirmPassword.value;
          const code = form.elements.code.value.trim();
          const message = validate(next, confirm);
          if (message) {
            showError(message);
            return false;
          }
          if (!/^\d{6}$/.test(code)) {
            showError('请输入 6 位邮箱验证码');
            return false;
          }
          ui.setButtonLoading(button, true, '保存中…');
          try {
            const data = await api.post('/auth/change-initial-password', {
              newPassword: next,
              confirmPassword: confirm,
              code,
            });
            setAuth(data.user, csrfToken);
            ui.setButtonLoading(button, false);
            onDone?.();
          } catch (error) {
            ui.setButtonLoading(button, false);
            showError(error.message || '修改失败');
            return false;
          }
          return true;
        },
      },
    ],
  });
}
