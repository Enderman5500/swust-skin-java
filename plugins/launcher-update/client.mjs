const STYLE = `
<style>
.lu-page { display:flex; flex-direction:column; gap:18px; }
.lu-head { display:flex; align-items:flex-end; justify-content:space-between; gap:16px; flex-wrap:wrap; }
.lu-head h1 { margin:4px 0 6px; font-family:var(--font-display); font-size:30px; color:var(--navy); }
.lu-head p { margin:0; color:var(--muted); font-size:13px; }
.lu-grid { display:grid; grid-template-columns:minmax(0,1.25fr) minmax(300px,.75fr); gap:16px; align-items:start; }
.lu-card { padding:20px; border:1px solid var(--line); border-radius:18px; background:#fff; }
.lu-card h2 { margin:0 0 4px; font-size:18px; }
.lu-card > p { margin:0 0 14px; color:var(--muted); font-size:12px; }
.lu-form { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; }
.lu-form .full { grid-column:1/-1; }
.lu-asset { display:flex; align-items:center; gap:10px; padding:10px 0; border-bottom:1px solid var(--line); }
.lu-asset:last-child { border-bottom:0; }
.lu-asset-kind { width:82px; flex:none; font-size:12px; font-weight:650; color:var(--navy); }
.lu-asset input[type=file] { flex:1; min-width:0; font-size:11px; }
.lu-asset-status { width:118px; flex:none; color:var(--muted-2); font-size:10.5px; text-align:right; }
.lu-progress { height:5px; overflow:hidden; background:#eef2f6; border-radius:999px; margin-top:6px; }
.lu-progress > span { display:block; height:100%; width:0; background:linear-gradient(90deg,#2c4c66,#5f89a8); border-radius:inherit; }
.lu-actions { display:flex; flex-wrap:wrap; gap:8px; margin-top:14px; }
.lu-current { padding:14px; border-radius:14px; background:var(--paper); border:1px solid var(--line); }
.lu-current strong { display:block; font-family:var(--font-display); font-size:26px; color:var(--navy); }
.lu-current small { color:var(--muted); font-size:11px; }
.lu-list { display:flex; flex-direction:column; gap:8px; margin-top:12px; }
.lu-release { display:flex; align-items:center; justify-content:space-between; gap:10px; padding:9px 10px; border:1px solid var(--line); border-radius:10px; font-size:11px; }
.lu-release strong { font-size:12px; color:var(--text); }
.lu-release small { display:block; color:var(--muted-2); font-size:10px; }
.lu-url { font-family:var(--font-mono); font-size:10.5px; color:var(--navy); word-break:break-all; }
.lu-key { margin-top:8px; padding:10px; border-radius:9px; background:var(--paper); border:1px solid var(--line); font-size:10.5px; color:var(--muted); }
.lu-key code { color:var(--navy); }
.lu-empty { color:var(--muted); font-size:12px; padding:16px; text-align:center; }
.lu-error { padding:10px 14px; color:var(--danger); font-size:12px; border:1px solid rgba(180,75,75,.3); background:rgba(180,75,75,.06); border-radius:10px; }
@media(max-width:900px){ .lu-grid{grid-template-columns:1fr;} }
@media(max-width:560px){ .lu-form{grid-template-columns:1fr;} .lu-asset{align-items:flex-start;flex-wrap:wrap;} .lu-asset-status{width:100%;text-align:left;} }
</style>`;

const CHUNK = 8 * 1024 * 1024;

function formatBytes(bytes) {
  const value = Number(bytes) || 0;
  if (value < 1024) return `${value} B`;
  if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  if (value < 1024 ** 3) return `${(value / 1024 ** 2).toFixed(1)} MB`;
  return `${(value / 1024 ** 3).toFixed(2)} GB`;
}

function toast(ctx, message, type = 'success') {
  if (ctx.ui && ctx.ui.toast) ctx.ui.toast(message, type);
}

export async function mount(root, ctx) {
  const { api, ui, icon, escapeHtml } = ctx;
  let data = null;
  let disposed = false;
  const uploadedNames = {};

  async function load() {
    data = await api.get('/plugins/launcher-update/admin/overview');
    if (!disposed) paint();
  }

  function paint() {
    const current = data && data.current ? data.current : {};
    const stable = current.stable;
    const beta = current.beta;
    const releases = (data && data.releases) || [];
    const fingerprint = (data && data.keyFingerprint) || '';
    const latest = stable || beta;
    root.innerHTML = `${STYLE}
      <section class="lu-page">
        <header class="lu-head">
          <div>
            <p class="eyebrow">LAUNCHER UPDATE</p>
            <h1>启动器更新</h1>
            <p>上传 app / Setup / 便携包，发布后由启动器从 <strong>${escapeHtml(location.host)}</strong> 检查并下载。</p>
          </div>
          <button class="btn btn-ghost btn-sm" data-refresh>${icon('refresh')}刷新</button>
        </header>
        ${fingerprint ? '' : '<div class="lu-error">未找到签名私钥（signing/ed25519-private.pem），当前无法发布。请先上传私钥。</div>'}
        <div class="lu-grid">
          <section class="lu-card">
            <h2>上传更新包</h2>
            <p>分片上传，支持 200MB+ 文件。上传完成后填写版本并发布。</p>
            <div data-assets>
              ${['app', 'setup', 'portable'].map((kind) => `
                <div class="lu-asset" data-asset="${kind}">
                  <span class="lu-asset-kind">${kind === 'app' ? '更新包' : kind === 'setup' ? '安装包' : '便携包'}</span>
                  <input type="file" data-file="${kind}" accept=".zip,.exe" />
                  <span class="lu-asset-status" data-status="${kind}">未选择</span>
                </div>
                <div class="lu-progress" hidden data-progress-wrap="${kind}"><span data-progress="${kind}"></span></div>
              `).join('')}
            </div>
            <div class="lu-actions">
              <button class="btn btn-primary btn-sm" data-upload>开始上传</button>
              <span class="faint" data-upload-hint>app 必选，Setup/便携包可选</span>
            </div>
          </section>

          <section class="lu-card">
            <h2>发布版本</h2>
            <p>发布后会生成 signed manifest。新版本默认进入测试版通道，测试通过后再切换到稳定版发布。</p>
            <div class="lu-form">
              <label class="field"><span>版本号</span><input class="input" data-version placeholder="1.2.17" /></label>
              <label class="field"><span>发布通道</span><select class="input" data-channel><option value="beta" selected>测试版</option><option value="stable">稳定版</option></select></label>
              <label class="field full"><span>最低启动器版本</span><input class="input" data-minversion placeholder="可留空，例如 1.2.0" /></label>
              <label class="field full"><span>更新说明</span><textarea class="input" data-notes rows="5" placeholder="支持多行文本"></textarea></label>
              <label class="row full" style="gap:8px"><input type="checkbox" data-mandatory /> <span>强制更新</span></label>
            </div>
            <div class="lu-actions">
              <button class="btn btn-primary btn-sm" data-publish>发布</button>
              <span class="faint" data-publish-hint>需要先上传 app 更新包</span>
            </div>
          </section>
        </div>

        <div class="lu-grid">
          <section class="lu-card">
            <h2>当前版本</h2>
            <div class="lu-current">
              ${latest
                ? `<strong>v${escapeHtml(latest.version)}</strong><small>${escapeHtml(latest.channel || '')} · ${escapeHtml((latest.assets || []).map((x) => x.kind).join(' / '))}</small><div class="faint mt-8">${escapeHtml(latest.notes || '无更新说明')}</div>`
                : '<div class="lu-empty">尚未发布任何版本</div>'}
            </div>
            <div class="lu-key">
              manifest：<span class="lu-url">${escapeHtml((data && data.manifestUrl) || '/api/plugins/launcher-update/manifest')}</span><br />
              下载目录：<span class="lu-url">${escapeHtml((data && data.downloadBase) || '/launcher-updates/')}</span><br />
              签名指纹：<code>${escapeHtml(fingerprint || '未配置私钥')}</code>
            </div>
          </section>
          <section class="lu-card">
            <h2>历史版本</h2>
            <p>保留发布记录，可回滚；回滚不会删除文件。</p>
            <div class="lu-list">
              ${releases.length ? releases.map((item) => `
                <div class="lu-release">
                  <div><strong>v${escapeHtml(item.version || '')}</strong><small>${escapeHtml(item.channel || '')} · ${escapeHtml(item.publishedAt || '')}</small></div>
                  <div class="row" style="gap:6px">
                    <button class="btn btn-ghost btn-xs" data-rollback="${escapeHtml(item.version || '')}">设为当前</button>
                    <button class="btn btn-ghost btn-xs" data-delete="${escapeHtml(item.version || '')}" style="color:#b44b4b">删除</button>
                  </div>
                </div>
              `).join('') : '<div class="lu-empty">暂无历史版本</div>'}
            </div>
          </section>
        </div>
      </section>
    `;
    bind();
  }

  function bind() {
    root.querySelector('[data-refresh]')?.addEventListener('click', () => load().catch((e) => toast(ctx, e.message, 'error')));
    root.querySelector('[data-upload]')?.addEventListener('click', uploadAll);
    root.querySelector('[data-publish]')?.addEventListener('click', publish);
    root.querySelectorAll('[data-file]').forEach((input) => {
      input.addEventListener('change', () => {
        const kind = input.dataset.file;
        const file = input.files && input.files[0];
        const status = root.querySelector(`[data-status="${kind}"]`);
        if (status) status.textContent = file ? `${file.name} · ${formatBytes(file.size)}` : '未选择';
      });
    });
    root.querySelectorAll('[data-rollback]').forEach((button) => {
      button.addEventListener('click', async () => {
        const version = button.dataset.rollback;
        if (!version) return;
        if (!window.confirm(`将 ${version} 设为当前发布版本？`)) return;
        try {
          await api.post('/plugins/launcher-update/admin/rollback', { version, channel: currentChannel() });
          toast(ctx, '已切换当前版本');
          await load();
        } catch (e) { toast(ctx, e.message, 'error'); }
      });
    });
    root.querySelectorAll('[data-delete]').forEach((button) => {
      button.addEventListener('click', async () => {
        const version = button.dataset.delete;
        if (!version) return;
        if (!window.confirm(`删除版本 ${version} 的文件？`)) return;
        try {
          await api.post('/plugins/launcher-update/admin/delete', { version });
          toast(ctx, '已删除');
          await load();
        } catch (e) { toast(ctx, e.message, 'error'); }
      });
    });
  }

  function currentChannel() {
    return root.querySelector('[data-channel]')?.value === 'beta' ? 'beta' : 'stable';
  }

  async function uploadOne(kind, file) {
    const status = root.querySelector(`[data-status="${kind}"]`);
    const wrap = root.querySelector(`[data-progress-wrap="${kind}"]`);
    const bar = root.querySelector(`[data-progress="${kind}"]`);
    if (wrap) wrap.hidden = false;
    let offset = 0;
    let result = null;
    while (offset < file.size) {
      const end = Math.min(file.size, offset + CHUNK);
      const chunk = file.slice(offset, end);
      result = await api.request(
        `/plugins/launcher-update/admin/upload?name=${encodeURIComponent(file.name)}&offset=${offset}&total=${file.size}`,
        { method: 'PUT', raw: true, body: chunk, headers: { 'Content-Type': 'application/octet-stream' } }
      );
      offset = end;
      if (bar) bar.style.width = `${Math.round((offset / file.size) * 100)}%`;
      if (status) status.textContent = `上传中 ${Math.round((offset / file.size) * 100)}%`;
    }
    if (status) status.textContent = `已上传 · ${formatBytes(file.size)}`;
    uploadedNames[kind] = file.name;
    return result;
  }

  async function uploadAll() {
    const selected = ['app', 'setup', 'portable']
      .map((kind) => ({ kind, input: root.querySelector(`[data-file="${kind}"]`) }))
      .filter((item) => item.input && item.input.files && item.input.files[0]);
    if (!selected.length) return toast(ctx, '请先选择更新包', 'warn');
    const button = root.querySelector('[data-upload]');
    if (button) button.disabled = true;
    try {
      for (const item of selected) await uploadOne(item.kind, item.input.files[0]);
      toast(ctx, '更新包上传完成，可以发布');
    } catch (e) {
      toast(ctx, e.message, 'error');
    } finally {
      if (button) button.disabled = false;
    }
  }

  async function publish() {
    const version = String(root.querySelector('[data-version]')?.value || '').trim();
    const channel = currentChannel();
    const notes = String(root.querySelector('[data-notes]')?.value || '');
    const minVersion = String(root.querySelector('[data-minversion]')?.value || '').trim();
    const mandatory = Boolean(root.querySelector('[data-mandatory]')?.checked);
    if (!/^\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?$/.test(version)) return toast(ctx, '版本号格式不正确', 'warn');
    const assets = {};
    for (const kind of ['app', 'setup', 'portable']) {
      const input = root.querySelector(`[data-file="${kind}"]`);
      const name = uploadedNames[kind] || (input && input.files && input.files[0] ? input.files[0].name : '');
      if (name) assets[kind] = name;
    }
    if (!assets.app) return toast(ctx, '请先上传 app 更新包', 'warn');
    const button = root.querySelector('[data-publish]');
    if (button) button.disabled = true;
    try {
      await api.post('/plugins/launcher-update/admin/publish', {
        version, channel, notes, minVersion, mandatory, assets,
      });
      toast(ctx, `已发布 v${version}`);
      await load();
    } catch (e) {
      toast(ctx, e.message, 'error');
    } finally {
      if (button) button.disabled = false;
    }
  }

  await load();
  return () => { disposed = true; };
}
