export const API = '/plugins/mc-server-panel';

export function ensureStyles(ctx) {
  if (document.getElementById('mc-panel-style')) return;
  const link = document.createElement('link');
  link.id = 'mc-panel-style';
  link.rel = 'stylesheet';
  const version = encodeURIComponent(ctx?.plugin?.version || '1.0.2');
  link.href = `/plugin-assets/mc-server-panel/panel.css?v=${version}`;
  document.head.append(link);
}

export function esc(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

export function num(value, fallback = 0) {
  const parsed = Number(value);
  return Number.isFinite(parsed) ? parsed : fallback;
}

export function formatBytes(value) {
  const bytes = Math.max(0, num(value));
  if (bytes < 1024) return `${bytes} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let size = bytes;
  let index = -1;
  while (size >= 1024 && index < units.length - 1) {
    size /= 1024;
    index += 1;
  }
  return `${size.toFixed(size >= 100 ? 0 : size >= 10 ? 1 : 2)} ${units[index]}`;
}

export function formatDuration(ms) {
  const total = Math.max(0, Math.floor(num(ms) / 1000));
  const days = Math.floor(total / 86400);
  const hours = Math.floor((total % 86400) / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  const seconds = total % 60;
  if (days) return `${days} 天 ${hours} 小时`;
  if (hours) return `${hours} 小时 ${minutes} 分`;
  if (minutes) return `${minutes} 分 ${seconds} 秒`;
  return `${seconds} 秒`;
}

export function formatDateTime(value) {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  return date.toLocaleString('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  });
}

export function pad(value) {
  return String(value).padStart(2, '0');
}

export function statusText(runtime) {
  return runtime?.running ? '运行中' : '已停止';
}

export function javaName(item) {
  return `Java ${item.major} · ${item.version}`;
}

export function instanceSelect(instances, selected, { includeEmpty = false, emptyLabel = '不修改' } = {}) {
  return `
    ${includeEmpty ? `<option value="">${esc(emptyLabel)}</option>` : ''}
    ${instances
      .map(
        (item) =>
          `<option value="${esc(item.id)}" ${item.id === selected ? 'selected' : ''}>${esc(
            item.name
          )} · ${item.port}</option>`
      )
      .join('')}`;
}

export function inputValue(value) {
  return esc(value ?? '');
}

export function copy(ctx, value, label = '已复制') {
  if (ctx.ui?.copyText) return ctx.ui.copyText(value, label);
  if (navigator.clipboard?.writeText) {
    navigator.clipboard.writeText(String(value));
    ctx.toast?.(label, 'success');
  }
  return true;
}

export function setLoading(ctx, button, loading, text = '处理中…') {
  if (ctx.ui?.setButtonLoading) ctx.ui.setButtonLoading(button, loading, text);
  else if (button) button.disabled = loading;
}

export const LOG_LIMIT = 2200;
