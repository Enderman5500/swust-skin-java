import { API, copy, esc, formatDateTime, formatDuration, setLoading } from './util.mjs';

const DURATIONS = [10, 30, 60, 120];

export function openSftpToken(ctx, instance, onToken = null) {
  const content = document.createElement('div');
  content.innerHTML = `
    <div class="mcp-sftp-intro">
      <span class="mcp-sftp-badge">${ctx.icon('sftp')}</span>
      <div>
        <strong>临时 SFTP 令牌</strong>
        <p>令牌只允许访问「${esc(instance.name)}」的服务器目录。到期后自动失效，已连接会话也会被关闭。</p>
      </div>
    </div>
    <div class="mcp-duration-grid">
      ${DURATIONS.map(
        (minutes, index) => `
        <label class="mcp-duration">
          <input type="radio" name="minutes" value="${minutes}" ${index === 1 ? 'checked' : ''} />
          <span><strong>${minutes}</strong><small>分钟</small></span>
        </label>`
      ).join('')}
    </div>
    <p class="field-hint">如果你要下载超过 512 MB 的文件，请使用这里的 SFTP 凭证连接服务器，网页下载不会截断大文件。</p>
  `;

  ctx.ui.openModal({
    title: '开通临时 SFTP',
    content,
    size: 'sm',
    actions: [
      { label: '取消', className: 'btn-ghost' },
      {
        label: '生成令牌',
        className: 'btn-primary',
        onClick: async ({ close, button }) => {
          const minutes = Number(content.querySelector('input[name="minutes"]:checked')?.value || 30);
          setLoading(ctx, button, true, '正在启动…');
          try {
            const token = await ctx.api.post(`${API}/admin/sftp/token`, {
              instance: instance.id,
              minutes,
            });
            close();
            if (typeof onToken === 'function') onToken(token);
            else setTimeout(() => showToken(ctx, token), 120);
          } catch (error) {
            setLoading(ctx, button, false);
            ctx.toast(error.message, 'error');
            return false;
          }
          return true;
        },
      },
    ],
  });
}

export function showToken(ctx, token) {
  const content = document.createElement('div');
  content.innerHTML = `
    <div class="mcp-token-success">
      ${ctx.icon('check')}
      <div><strong>SFTP 令牌已生成</strong><span>密码只显示这一次，请立即复制。</span></div>
    </div>
    <dl class="mcp-token-list">
      <div><dt>服务器</dt><dd><code>${esc(token.host)}</code></dd></div>
      <div><dt>端口</dt><dd><code>${esc(token.port)}</code></dd></div>
      <div><dt>用户名</dt><dd><code>${esc(token.username)}</code></dd></div>
      <div><dt>密码</dt><dd><code class="mcp-token-password">${esc(token.password)}</code></dd></div>
      <div><dt>实例目录</dt><dd>${esc(token.instance)}</dd></div>
      <div><dt>有效期</dt><dd>${esc(token.minutes)} 分钟 · ${esc(formatDateTime(token.expiresAt))}</dd></div>
    </dl>
    <div class="mcp-token-command">
      <span>命令行连接</span>
      <code>${esc(token.command)}</code>
      <button class="btn btn-ghost btn-sm" data-copy-command>${ctx.icon('copy')}复制命令</button>
    </div>
    <p class="field-hint">连接后你会直接进入实例根目录。SFTP 端口需要在服务器防火墙和云安全组中放行。</p>
  `;
  content.querySelector('[data-copy-command]')?.addEventListener('click', () => {
    copy(ctx, token.command, 'SFTP 命令已复制');
  });
  ctx.ui.openModal({
    title: '临时 SFTP 凭证',
    content,
    size: 'md',
    actions: [
      { label: '复制密码', className: 'btn-ghost', onClick: () => copy(ctx, token.password, '密码已复制') },
      { label: '完成', className: 'btn-primary' },
    ],
  });
}

export async function openSftpSettings(ctx) {
  const content = document.createElement('div');
  content.innerHTML = ctx.ui.loadingBlock('正在读取 SFTP 设置…');
  const modal = ctx.ui.openModal({
    title: 'SFTP 网关设置',
    content,
    size: 'md',
    actions: [{ label: '关闭', className: 'btn-ghost' }],
  });
  await refresh();
  return modal;

  async function refresh() {
    try {
      const [settings, tokens] = await Promise.all([
        ctx.api.get(`${API}/admin/sftp`),
        ctx.api.get(`${API}/admin/sftp/tokens`),
      ]);
      content.innerHTML = `
        <form class="mcp-sftp-settings" data-settings-form>
          <div class="mcp-form-row">
            <label class="field"><span>SFTP 网关端口</span>
              <input name="port" type="number" min="1" max="65535" value="${esc(settings.port)}" required />
            </label>
            <button class="btn btn-primary" type="submit" data-save-port>保存端口</button>
          </div>
          <p class="field-hint">${esc(settings.hint || '')} 当前状态：${
            settings.running ? `运行中，监听 ${settings.boundPort}` : '未启动，生成令牌时自动启动'
          }。</p>
        </form>
        <div class="mcp-modal-section">
          <div class="mcp-modal-section-head">
            <div><strong>活动令牌</strong><span>${tokens.items?.length || 0} 个</span></div>
            <button class="btn btn-ghost btn-sm" data-refresh>${ctx.icon('refresh')}刷新</button>
          </div>
          ${
            tokens.items?.length
              ? `<div class="mcp-token-table">${tokens.items
                  .map(
                    (token) => `
                  <div class="mcp-token-row">
                    <div><strong>${esc(token.username)}</strong><span>${esc(token.instance)}</span></div>
                    <div class="mcp-token-expire">剩余 ${formatDuration(token.remainingSeconds * 1000)}<small>${esc(
                      formatDateTime(token.expiresAt)
                    )}</small></div>
                    <button class="btn btn-ghost btn-sm danger-text" data-revoke="${esc(token.id)}">${ctx.icon('close')}注销</button>
                  </div>`
                  )
                  .join('')}</div>`
              : `<div class="empty-state compact"><span class="empty-icon">${ctx.icon('sftp')}</span><p>还没有活动的 SFTP 令牌。</p></div>`
          }
        </div>
      `;
      content.querySelector('[data-settings-form]')?.addEventListener('submit', async (event) => {
        event.preventDefault();
        const button = content.querySelector('[data-save-port]');
        setLoading(ctx, button, true, '保存中…');
        try {
          await ctx.api.put(`${API}/admin/sftp/settings`, {
            port: Number(content.querySelector('input[name="port"]').value),
          });
          ctx.toast('SFTP 端口已保存', 'success');
          await refresh();
        } catch (error) {
          setLoading(ctx, button, false);
          ctx.toast(error.message, 'error');
        }
      });
      content.querySelector('[data-refresh]')?.addEventListener('click', refresh);
      content.querySelectorAll('[data-revoke]').forEach((button) => {
        button.addEventListener('click', async () => {
          const ok = await ctx.confirm({
            title: '注销 SFTP 令牌',
            message: '注销后该凭证立即失效，但不会影响实例运行。',
            confirmText: '注销',
            danger: true,
          });
          if (!ok) return;
          try {
            await ctx.api.del(`${API}/admin/sftp/token?id=${encodeURIComponent(button.dataset.revoke)}`);
            ctx.toast('令牌已注销', 'success');
            await refresh();
          } catch (error) {
            ctx.toast(error.message, 'error');
          }
        });
      });
    } catch (error) {
      content.innerHTML = `<div class="empty-state compact"><p>${esc(error.message)}</p></div>`;
    }
  }
}
