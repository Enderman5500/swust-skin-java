'use strict';
(async () => {
  const meta = document.getElementById('meta');
  const actions = document.getElementById('actions');
  const notes = document.getElementById('notes');
  if (!meta || !actions || !notes) return;
  try {
    const res = await fetch('/api/plugins/launcher-update/manifest?channel=stable', {
      headers: { Accept: 'application/json' },
    });
    if (!res.ok) throw new Error('暂无已发布版本');
    const json = await res.json();
    const wrapped = json && json.data ? json.data : json;
    const payload = JSON.parse(wrapped.payload || '{}');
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
