const API = '/plugins/failover-mail';

const STYLE = `
.fm-page { display: flex; flex-direction: column; gap: 18px; }
.fm-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.fm-head h2 { margin: 4px 0 8px; font-size: 24px; }
.fm-head p { margin: 0; color: var(--text-dim); max-width: 720px; line-height: 1.8; }
.fm-grid { display: grid; grid-template-columns: minmax(0, 1fr) 280px; gap: 16px; align-items: start; }
.fm-card { padding: 20px; border: 1px solid var(--card-border); border-radius: 14px; background: var(--card-bg); }
.fm-card h3 { margin: 0 0 14px; font-size: 16px; }
.fm-switch { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 0 16px; border-bottom: 1px solid var(--line); margin-bottom: 16px; }
.fm-switch span { color: var(--text-dim); font-size: 12px; line-height: 1.7; }
.fm-switch input { width: 40px; height: 22px; accent-color: var(--accent); }
.fm-label { display: block; margin-bottom: 8px; font-size: 13px; font-weight: 650; }
.fm-textarea { width: 100%; min-height: 180px; resize: vertical; padding: 12px 14px; border-radius: 10px; border: 1px solid var(--line); background: var(--input-bg); color: var(--text); font: inherit; line-height: 1.8; }
.fm-hint { margin: 8px 0 0; color: var(--text-dim); font-size: 12px; line-height: 1.8; }
.fm-actions { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 16px; }
.fm-meta { display: flex; flex-direction: column; gap: 10px; }
.fm-meta-row { display: flex; justify-content: space-between; gap: 10px; padding: 8px 0; border-bottom: 1px dashed var(--line); font-size: 12px; }
.fm-meta-row:last-child { border-bottom: 0; }
.fm-meta-row b { font-weight: 650; text-align: right; }
.fm-empty { color: var(--text-dim); }
@media (max-width: 900px) { .fm-grid { grid-template-columns: 1fr; } }
`;

export async function mount(root, ctx) {
  const { api, ui, icon } = ctx;
  if (!ctx.admin) {
    root.innerHTML = '<div class="empty">故障邮件通知仅在管理后台可用。</div>';
    return;
  }
  if (!document.getElementById('failover-mail-style')) {
    const style = document.createElement('style');
    style.id = 'failover-mail-style';
    style.textContent = STYLE;
    document.head.append(style);
  }

  let config = null;
  let disposed = false;

  root.innerHTML = `
    <section class="fm-page">
      <header class="fm-head">
        <div>
          <p class="eyebrow">FAILOVER NOTIFICATION</p>
          <h2>故障邮件通知</h2>
          <p>生产站被切换到阿里云备用站时发送一次告警，生产站恢复并切回时再发送一次恢复通知。收件人可填写多个邮箱，通知由皮肤站现有 SMTP 发送。</p>
        </div>
        <button class="btn btn-ghost btn-sm" data-fm-action="reload" type="button">${icon('refresh')}刷新</button>
      </header>
      <div data-fm-body>${ui.loadingBlock('正在读取通知配置…')}</div>
    </section>
  `;

  const body = root.querySelector('[data-fm-body]');

  function eventText(event) {
    if (event === 'failover') return '已发送故障切换通知';
    if (event === 'recovered') return '已发送恢复通知';
    return '暂无记录';
  }

  function render() {
    if (!config) return;
    const recipients = Array.isArray(config.recipients) ? config.recipients : [];
    body.innerHTML = `
      <div class="fm-grid">
        <section class="fm-card">
          <h3>通知设置</h3>
          <label class="fm-switch">
            <span><b>启用故障邮件</b><br />关闭后切换服务器也不会发送邮件。</span>
            <input type="checkbox" data-fm-enabled ${config.enabled ? 'checked' : ''} />
          </label>
          <label class="fm-label" for="fm-recipients">收件邮箱</label>
          <textarea id="fm-recipients" class="fm-textarea" data-fm-recipients spellcheck="false" placeholder="每行一个邮箱，例如：&#10;admin@example.com&#10;ops@example.com">${(recipients || []).map((e) => String(e).replace(/&/g, '&amp;').replace(/</g, '&lt;')).join('\n')}</textarea>
          <p class="fm-hint">最多 ${20} 个邮箱，支持换行、逗号或分号分隔。收件人配置会随站点数据同步到阿里云备用站。</p>
          <div class="fm-actions">
            <button class="btn btn-primary btn-sm" data-fm-action="save" type="button">${icon('check')}保存设置</button>
            <button class="btn btn-ghost btn-sm" data-fm-action="test" type="button">${icon('archive')}发送测试邮件</button>
          </div>
        </section>
        <aside class="fm-card">
          <h3>最近状态</h3>
          <div class="fm-meta">
            <div class="fm-meta-row"><span>最近通知</span><b>${eventText(config.lastEvent)}</b></div>
            <div class="fm-meta-row"><span>发送时间</span><b>${esc(config.lastEventAt || '—')}</b></div>
            <div class="fm-meta-row"><span>收件人数</span><b>${recipients.length}</b></div>
            <div class="fm-meta-row"><span>SMTP</span><b>使用站点现有配置</b></div>
          </div>
          <p class="fm-hint">故障切换后备用站最多 5 分钟同步一次收件人配置。生产站恢复并切回时发送恢复通知。</p>
        </aside>
      </div>
    `;
  }

  function esc(value) {
    return String(value == null ? '' : value)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  async function load() {
    try {
      config = await api.get(`${API}/admin/config`);
      if (!disposed) render();
    } catch (error) {
      body.innerHTML = `<div class="fm-empty">读取配置失败：${esc(error.message || error)}</div>`;
    }
  }

  async function save() {
    const enabled = body.querySelector('[data-fm-enabled]')?.checked === true;
    const recipients = String(body.querySelector('[data-fm-recipients]')?.value || '')
      .split(/[\s,;，；]+/).map((v) => v.trim()).filter(Boolean);
    try {
      config = await api.put(`${API}/admin/config`, { enabled, recipients });
      render();
      ui.toast('通知设置已保存', 'success');
    } catch (error) {
      ui.toast(error.message || '保存失败', 'error');
    }
  }

  async function test() {
    try {
      const result = await api.post(`${API}/admin/test`, {});
      const sent = Array.isArray(result.sent) ? result.sent.length : 0;
      const failed = Array.isArray(result.failed) ? result.failed.length : 0;
      ui.toast(`测试邮件：成功 ${sent}，失败 ${failed}`, failed ? 'error' : 'success');
    } catch (error) {
      ui.toast(error.message || '测试邮件发送失败', 'error');
    }
  }

  root.addEventListener('click', (event) => {
    if (disposed) return;
    const button = event.target.closest('[data-fm-action]');
    if (!button) return;
    const action = button.dataset.fmAction;
    if (action === 'reload') load();
    else if (action === 'save') save();
    else if (action === 'test') test();
  });

  await load();
  return () => { disposed = true; };
}
