'use strict';
(async () => {
  const meta = document.getElementById('meta');
  const actions = document.getElementById('actions');
  const notes = document.getElementById('notes');
  if (!meta || !actions || !notes) return;
  async function loadManifest(channel) {
    const res = await fetch(`/api/plugins/launcher-update/manifest?channel=${channel}`, {
      headers: { Accept: 'application/json' },
    });
    if (!res.ok) return null;
    const json = await res.json();
    const wrapped = json && json.data ? json.data : json;
    return JSON.parse(wrapped.payload || '{}');
  }
  try {
    // 稳定版可能暂时为空（新版本先发测试版），此时展示最新的测试版供下载。
    const payload = (await loadManifest('stable')) || (await loadManifest('beta'));
    if (!payload) throw new Error('暂无已发布版本');
    const assets = Array.isArray(payload.assets) ? payload.assets : [];
    const setup = assets.find((a) => a.kind === 'setup');
    const portable = assets.find((a) => a.kind === 'portable');
    meta.innerHTML = '';
    const badge = (text) => {
      const el = document.createElement('span');
      el.className = 'badge';
      el.textContent = text;
      meta.append(el);
    };
    badge('v' + (payload.version || '?'));
    if (payload.channel === 'beta') badge('测试版');
    if (payload.publishedAt) badge(String(payload.publishedAt).slice(0, 10));
    if (payload.mandatory) badge('重要更新');
    const link = (asset, text, secondary) => {
      if (!asset) return;
      const a = document.createElement('a');
      a.className = 'btn' + (secondary ? ' secondary' : '');
      a.href = asset.url;
      a.textContent = text;
      if (asset.size) a.title = `${asset.name} · ${(asset.size / 1048576).toFixed(1)} MB`;
      actions.append(a);
    };
    link(setup, '下载安装包');
    link(portable, '下载便携包', true);
    if (!assets.length) actions.innerHTML = '<span class="empty">当前没有可下载的启动器文件。</span>';
    notes.textContent = payload.notes || '';
  } catch (e) {
    meta.innerHTML = '<span class="badge">暂无版本</span>';
    actions.innerHTML = `<span class="error">${String(e.message || e)}</span>`;
  }
})();
