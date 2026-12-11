const API = '/plugins/timeline';

const TYPES = {
  ARTICLE: { label: '文章', icon: 'library', short: '纪事' },
  TEXT: { label: '随笔', icon: 'moon', short: '随笔' },
  ELECTION: { label: '换届', icon: 'users', short: '换届' },
  MILESTONE: { label: '里程碑', icon: 'star', short: '里程' },
  AWARD: { label: '荣誉', icon: 'sparkles', short: '荣誉' },
};

const TYPE_OPTIONS = ['ARTICLE', 'TEXT', 'ELECTION', 'MILESTONE', 'AWARD'];

function ensureStyles() {
  if (document.getElementById('timeline-plugin-style')) return;
  const link = document.createElement('link');
  link.id = 'timeline-plugin-style';
  link.rel = 'stylesheet';
  link.href = '/plugin-assets/timeline/timeline.css';
  document.head.append(link);
}

function esc(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function typeOf(type) {
  return TYPES[type] || TYPES.ARTICLE;
}

function parseDate(value) {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(value || ''));
  if (!match) return { year: '----', month: '--', day: '--' };
  return { year: match[1], month: match[2], day: match[3] };
}

function dateText(value) {
  const date = parseDate(value);
  return `${date.year}.${date.month}.${date.day}`;
}

const TIMELINE_MEDIA_PREFIX = '/api/plugins/timeline/media?file=';
const TIMELINE_MEDIA_FILE = /^[a-f0-9]{32}\.(png|jpg|gif|webp)$/i;

function mediaUrl(value) {
  const url = String(value || '');
  if (!url.startsWith(TIMELINE_MEDIA_PREFIX)) return '';
  return TIMELINE_MEDIA_FILE.test(url.slice(TIMELINE_MEDIA_PREFIX.length)) ? url : '';
}

function safeLink(value) {
  const url = String(value || '').trim();
  if (/^https?:\/\/[^\s]+$/i.test(url) || /^\/[^\s]*$/.test(url) || /^mailto:[^\s]+$/i.test(url)) {
    return url;
  }
  return '';
}

function inlineMarkdown(value) {
  const codeSpans = [];
  let text = esc(value);
  text = text.replace(/`([^`]+)`/g, (_, code) => {
    const token = `\u0000CODE${codeSpans.length}\u0000`;
    codeSpans.push(`<code>${code}</code>`);
    return token;
  });
  text = text.replace(/!\[([^\]]*)\]\(([^)\s]+)\)/g, (_, alt, rawUrl) => {
    const url = mediaUrl(rawUrl);
    if (!url) return alt;
    return `<img src="${url}" alt="${alt}" loading="lazy" />`;
  });
  text = text.replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, (_, label, rawUrl) => {
    let url = safeLink(rawUrl);
    // 兼容从地址栏复制后只留下 [https://...](https://) 的链接。
    if (!url && /^(?:https?:\/\/|\/)[^\s]+$/i.test(label)) url = label;
    if (!url) return label;
    const external = /^https?:\/\//i.test(url) ? ' target="_blank" rel="noopener noreferrer"' : '';
    return `<a href="${url}"${external}>${label}</a>`;
  });
  // 裸链接也自动识别，避免粘贴地址后仍不可点击。
  text = text.replace(
    /(^|[\s（(：:，,。；;])(https?:\/\/[^\s<>"'）)]+)/gi,
    (match, prefix, rawUrl) => {
      let url = rawUrl;
      let suffix = '';
      const trimmed = url.replace(/[.,;:!?，。；：！？]+$/, '');
      if (trimmed !== url) {
        suffix = url.slice(trimmed.length);
        url = trimmed;
      }
      if (!/^https?:\/\/[^\s]+$/i.test(url)) return match;
      return `${prefix}<a href="${url}" target="_blank" rel="noopener noreferrer">${url}</a>${suffix}`;
    }
  );
  text = text.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  text = text.replace(/__([^_\n]+)__/g, '<strong>$1</strong>');
  text = text.replace(/~~([^~\n]+)~~/g, '<del>$1</del>');
  text = text.replace(/\*([^*\n]+)\*/g, '<em>$1</em>');
  text = text.replace(/(^|[\s(（])_([^_\n]+)_(?=$|[\s)）。，、！？])/g, '$1<em>$2</em>');
  text = text.replace(/\u0000CODE(\d+)\u0000/g, (_, index) => codeSpans[Number(index)] || '');
  return text;
}

function renderMarkdown(source) {
  const text = String(source ?? '').replace(/\r\n?/g, '\n');
  if (!text.trim()) return '';
  const lines = text.split('\n');
  const output = [];
  let index = 0;

  const isTableStart = (line, next) =>
    line.includes('|') && next !== undefined && /^\s*\|?[\s:|-]*-[\s:|-]*\|[\s:|-]*$/.test(next);

  const isBlockStart = (line) =>
    /^(#{1,6})\s+/.test(line) ||
    /^```/.test(line) ||
    /^\s*>/.test(line) ||
    /^\s*[-*+]\s+/.test(line) ||
    /^\s*\d+\.\s+/.test(line) ||
    /^\s*(---+|\*\*\*+)\s*$/.test(line);

  while (index < lines.length) {
    const line = lines[index];
    if (!line.trim()) {
      index += 1;
      continue;
    }

    if (/^```/.test(line)) {
      const language = line.slice(3).trim().split(/\s+/)[0] || '';
      const code = [];
      index += 1;
      while (index < lines.length && !/^```/.test(lines[index])) {
        code.push(lines[index]);
        index += 1;
      }
      if (index < lines.length) index += 1;
      output.push(
        `<pre><code${language ? ` class="language-${esc(language)}"` : ''}>${esc(code.join('\n'))}</code></pre>`
      );
      continue;
    }

    const heading = /^(#{1,6})\s+(.*)$/.exec(line);
    if (heading) {
      const level = heading[1].length;
      output.push(`<h${level}>${inlineMarkdown(heading[2])}</h${level}>`);
      index += 1;
      continue;
    }

    if (/^\s*(---+|\*\*\*+)\s*$/.test(line)) {
      output.push('<hr />');
      index += 1;
      continue;
    }

    if (/^\s*>/.test(line)) {
      const quote = [];
      while (index < lines.length && /^\s*>/.test(lines[index])) {
        quote.push(lines[index].replace(/^\s*>\s?/, ''));
        index += 1;
      }
      output.push(`<blockquote>${renderMarkdown(quote.join('\n'))}</blockquote>`);
      continue;
    }

    if (/^\s*[-*+]\s+/.test(line) || /^\s*\d+\.\s+/.test(line)) {
      const ordered = /^\s*\d+\.\s+/.test(line);
      const marker = ordered ? /^\s*\d+\.\s+/ : /^\s*[-*+]\s+/;
      const items = [];
      while (index < lines.length && marker.test(lines[index])) {
        items.push(lines[index].replace(marker, ''));
        index += 1;
      }
      output.push(
        `<${ordered ? 'ol' : 'ul'}>${items.map((item) => `<li>${inlineMarkdown(item)}</li>`).join('')}</${ordered ? 'ol' : 'ul'}>`
      );
      continue;
    }

    if (isTableStart(line, lines[index + 1])) {
      const headers = line.replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|').map((cell) => cell.trim());
      const separator = lines[index + 1].replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|');
      index += 2;
      const rows = [];
      while (index < lines.length && lines[index].includes('|') && lines[index].trim()) {
        rows.push(
          lines[index]
            .replace(/^\s*\|/, '')
            .replace(/\|\s*$/, '')
            .split('|')
            .map((cell) => cell.trim())
        );
        index += 1;
      }
      const align = separator.map((cell) => {
        const clean = cell.trim();
        if (clean.startsWith(':') && clean.endsWith(':')) return 'center';
        if (clean.endsWith(':')) return 'right';
        return 'left';
      });
      output.push(
        `<table><thead><tr>${headers
          .map((header, cellIndex) => `<th style="text-align:${align[cellIndex] || 'left'}">${inlineMarkdown(header)}</th>`)
          .join('')}</tr></thead><tbody>${rows
          .map(
            (row) =>
              `<tr>${headers
                .map(
                  (_, cellIndex) =>
                    `<td style="text-align:${align[cellIndex] || 'left'}">${inlineMarkdown(row[cellIndex] || '')}</td>`
                )
                .join('')}</tr>`
          )
          .join('')}</tbody></table>`
      );
      continue;
    }

    const paragraph = [line];
    index += 1;
    while (index < lines.length && lines[index].trim() && !isBlockStart(lines[index])) {
      if (isTableStart(lines[index], lines[index + 1])) break;
      paragraph.push(lines[index]);
      index += 1;
    }
    output.push(`<p>${paragraph.map(inlineMarkdown).join('<br />')}</p>`);
  }

  return output.join('\n');
}

function typeBadge(type, withIcon = true) {
  const meta = typeOf(type);
  return `<span class="tl-type-badge">${withIcon ? iconSafe(meta.icon) : ''}${meta.label}</span>`;
}

let hostIcon = () => '';

function iconSafe(name) {
  return hostIcon(name);
}

function statusBadge(published) {
  return published
    ? '<span class="tl-status published">已发布</span>'
    : '<span class="tl-status draft">草稿</span>';
}

function publicShell(events, sortOrder = 'desc') {
  const activeEvents = events.filter((event) => event.clubActive !== false);
  const activeYears = activeEvents.map((event) => Number(parseDate(event.eventDate).year)).filter(Boolean);
  const minYear = activeYears.length ? Math.min(...activeYears) : null;
  const maxYear = activeYears.length ? Math.max(...activeYears) : null;
  const range = minYear === null ? '----' : minYear === maxYear ? String(minYear) : `${minYear} — ${maxYear}`;
  const elections = activeEvents.filter((event) => event.eventType === 'ELECTION').length;
  const counts = { ALL: events.length };
  for (const type of TYPE_OPTIONS) counts[type] = events.filter((event) => event.eventType === type).length;
  const ascending = sortOrder === 'asc';

  return `
    <section class="tl-page">
      <header class="tl-hero">
        <div class="tl-hero-inner">
          <p class="tl-hero-eyebrow">SWUSTMC CHRONICLE · 大事记</p>
          <h1>社团大事记</h1>
          <p class="tl-hero-sub">从第一次相聚，到每一次并肩。这里记录星空社走过的路，也记录我们共同留下的光。</p>
          <div class="tl-hero-meta">
            <span class="tl-hero-stat"><strong>${events.length}</strong>个瞬间</span>
            <span class="tl-hero-stat"><strong>${activeEvents.length}</strong>个活跃事件</span>
            <span class="tl-hero-stat"><strong>${range}</strong>社团年轮</span>
            <span class="tl-hero-stat"><strong>${elections}</strong>次交接</span>
          </div>
        </div>
      </header>

      ${
        events.length
          ? `<div class="tl-filters">
              <button class="tl-filter is-active" type="button" data-tl-filter="ALL">全部 <span>${counts.ALL}</span></button>
              ${TYPE_OPTIONS.filter((type) => counts[type] > 0)
                .map(
                  (type) =>
                    `<button class="tl-filter" type="button" data-tl-filter="${type}">${typeOf(type).label} <span>${counts[type]}</span></button>`
                )
                .join('')}
              <button class="tl-order-toggle${ascending ? ' is-asc' : ''}" type="button" data-tl-order-toggle
                aria-label="切换时间排序，当前${ascending ? '正序' : '倒序'}" aria-pressed="${ascending}">
                <span class="tl-order-option${ascending ? '' : ' is-active'}">倒序 <span aria-hidden="true">↓</span></span>
                <span class="tl-order-option${ascending ? ' is-active' : ''}">正序 <span aria-hidden="true">↑</span></span>
              </button>
            </div>`
          : ''
      }

      <div data-tl-timeline aria-live="polite"></div>
    </section>
  `;
}

function timelineHtml(events, activeType, sortOrder, rightSideById) {
  if (!events.length) {
    return `<div class="tl-empty">${emptyStateHtml(
      '还没有大事记',
      '管理员还没有发布社团大事记，稍后再来看看。'
    )}</div>`;
  }
  const filtered = activeType === 'ALL' ? events : events.filter((event) => event.eventType === activeType);
  if (!filtered.length) {
    return `<div class="tl-empty">${emptyStateHtml('没有找到这一类记录', '换一个分类，继续看看社团走过的时间。')}</div>`;
  }

  const direction = sortOrder === 'asc' ? 1 : -1;
  const sorted = [...filtered].sort((a, b) => {
    const dateCompare = String(a.eventDate || '').localeCompare(String(b.eventDate || ''));
    if (dateCompare) return dateCompare * direction;
    const weightCompare = (Number(b.sort) || 0) - (Number(a.sort) || 0);
    if (weightCompare) return weightCompare;
    return ((Number(a.createdAt) || 0) - (Number(b.createdAt) || 0)) * direction;
  });

  const groups = new Map();
  for (const event of sorted) {
    const year = parseDate(event.eventDate).year;
    if (!groups.has(year)) groups.set(year, []);
    groups.get(year).push(event);
  }

  let html = '<div class="tl-timeline">';
  for (const [year, list] of groups) {
    html += `<div class="tl-year tl-reveal"><span class="tl-year-badge">${esc(year)}</span></div>`;
    list.forEach((event) => {
      const date = parseDate(event.eventDate);
      const meta = typeOf(event.eventType);
      const cover = mediaUrl(event.coverImage);
      const summary = event.summary ? `<p class="tl-card-summary">${esc(event.summary)}</p>` : '';
      const imageCount = Number(event.imageCount) || 0;
      const right = rightSideById?.get(event.id) ? ' is-right' : '';
      html += `
        <div class="tl-item${right}" data-type="${esc(event.eventType)}">
          <div class="tl-card-wrap tl-reveal">
            <article class="tl-card" role="button" tabindex="0" data-tl-event="${esc(event.id)}" aria-label="查看 ${esc(event.title)}">
              ${
                cover
                  ? `<div class="tl-card-cover"><img src="${cover}" alt="${esc(event.title)}" loading="lazy" /></div>`
                  : `<div class="tl-card-mark"><strong>${meta.short}</strong><span data-tl-icon="${meta.icon}"></span></div>`
              }
              <div class="tl-card-body">
                <div class="tl-card-top">
                  ${typeBadge(event.eventType)}
                  ${event.clubActive === false ? '<span class="tl-era-badge">社团前史</span>' : ''}
                  ${event.termLabel ? `<span class="tl-term-badge">${esc(event.termLabel)}</span>` : ''}
                </div>
                <h3 class="tl-card-title">${esc(event.title)}</h3>
                ${summary}
                <footer class="tl-card-foot">
                  <span><span data-tl-icon="clock"></span>${dateText(event.eventDate)}</span>
                  <span>${imageCount ? `<span data-tl-icon="image"></span>${imageCount} 张图` : ''}<b class="tl-card-more">阅读 ${'→'}</b></span>
                </footer>
              </div>
            </article>
          </div>
          <div class="tl-axis"><span class="tl-dot"></span></div>
          <div class="tl-date-wrap tl-reveal">
            <span class="tl-date-day">${esc(date.day)}</span>
            <span class="tl-date-month">${esc(date.year)} / ${esc(date.month)}</span>
            ${event.dateLabel ? `<span class="tl-date-label">${esc(event.dateLabel)}</span>` : ''}
          </div>
        </div>`;
    });
  }
  html += '</div>';
  return html;
}

function emptyStateHtml(title, text, action = '') {
  return `
    <div class="empty-state compact">
      <h3>${esc(title)}</h3>
      <p>${esc(text)}</p>
      ${action}
    </div>
  `;
}

function detailHtml(event) {
  const meta = typeOf(event.eventType);
  const cover = mediaUrl(event.coverImage);
  const images = Array.isArray(event.images) ? event.images.map(mediaUrl).filter(Boolean) : [];
  const outgoing = Array.isArray(event.outgoingMembers) ? event.outgoingMembers.filter(Boolean) : [];
  const incoming = Array.isArray(event.incomingMembers) ? event.incomingMembers.filter(Boolean) : [];
  const detail = renderMarkdown(event.detail);

  const roster = [];
  if (outgoing.length) {
    roster.push(`
      <section class="tl-roster">
        <h3><span data-tl-icon="logout"></span>卸任成员</h3>
        <ul>${outgoing.map((member) => `<li>${esc(member)}</li>`).join('')}</ul>
      </section>`);
  }
  if (incoming.length) {
    roster.push(`
      <section class="tl-roster">
        <h3><span data-tl-icon="users"></span>新任成员</h3>
        <ul>${incoming.map((member) => `<li>${esc(member)}</li>`).join('')}</ul>
      </section>`);
  }

  return `
    <div class="tl-detail">
      ${cover ? `<div class="tl-detail-cover"><img src="${cover}" alt="${esc(event.title)}" /></div>` : ''}
      <div class="tl-detail-meta">
        ${typeBadge(event.eventType)}
        ${event.clubActive === false ? '<span class="tl-era-badge">社团前史</span>' : ''}
        <span><span data-tl-icon="clock"></span>${dateText(event.eventDate)}${event.dateLabel ? ` · ${esc(event.dateLabel)}` : ''}</span>
        ${event.termLabel ? `<span>${esc(event.termLabel)}</span>` : ''}
        ${images.length ? `<span><span data-tl-icon="image"></span>${images.length} 张图</span>` : ''}
      </div>
      ${event.summary ? `<p class="tl-detail-summary">${esc(event.summary)}</p>` : ''}
      ${roster.length ? `<div class="tl-roster-grid">${roster.join('')}</div>` : ''}
      ${detail ? `<div class="tl-detail-markdown tl-md">${detail}</div>` : ''}
      ${
        images.length
          ? `<div class="tl-gallery">${images
              .map(
                (url, index) =>
                  `<figure data-tl-gallery="${esc(url)}" role="button" tabindex="0" aria-label="查看第 ${index + 1} 张图片"><img src="${url}" alt="${esc(event.title)} · ${index + 1}" loading="lazy" /></figure>`
              )
              .join('')}</div>`
          : ''
      }
    </div>
  `;
}

async function mountPublic(root, ctx) {
  const { api, ui, icon } = ctx;
  hostIcon = icon;
  ensureStyles();

  let events = [];
  let activeType = 'ALL';
  let sortOrder = String(ctx.query?.order || '').toLowerCase() === 'asc' ? 'asc' : 'desc';
  let destroyed = false;

  root.innerHTML = `<section class="tl-page">${ui.loadingBlock('正在翻阅社团的旧时光…')}</section>`;

  try {
    const data = await api.get(`${API}/events`);
    if (destroyed) return () => {};
    events = Array.isArray(data?.records) ? data.records : [];
  } catch (error) {
    if (destroyed) return () => {};
    root.innerHTML = `
      <section class="tl-page">
        ${emptyStateHtml(
          '大事记暂时无法读取',
          error.message || '请稍后再试。',
          '<button class="btn btn-primary btn-sm" type="button" data-tl-retry>重新加载</button>'
        )}
      </section>`;
    root.querySelector('[data-tl-retry]')?.addEventListener('click', () => mountPublic(root, ctx));
    return () => {};
  }

  root.innerHTML = publicShell(events, sortOrder);
  const timeline = root.querySelector('[data-tl-timeline]');
  const rightSideById = new Map(events.map((event) => [event.id, Math.random() < 0.5]));
  const reduceMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
  let revealTimer = 0;

  function paintIcons(scope = root) {
    scope.querySelectorAll('[data-tl-icon]').forEach((node) => {
      node.innerHTML = icon(node.dataset.tlIcon || 'star');
    });
  }

  function updateReveal() {
    const targets = timeline.querySelectorAll('.tl-reveal');
    if (reduceMotion) {
      targets.forEach((target) => target.classList.add('is-visible'));
      return;
    }
    const viewport = window.innerHeight;
    const topEdge = viewport * 1.08;
    const bottomEdge = viewport * 0.06;
    targets.forEach((target) => {
      const rect = target.getBoundingClientRect();
      target.classList.toggle('is-visible', rect.top < topEdge && rect.bottom > bottomEdge);
    });
  }

  const onRevealScroll = () => updateReveal();
  window.addEventListener('scroll', onRevealScroll, { passive: true });
  window.addEventListener('resize', onRevealScroll);

  function renderTimeline() {
    timeline.innerHTML = timelineHtml(events, activeType, sortOrder, rightSideById);
    paintIcons(timeline);
    updateReveal();
    window.clearTimeout(revealTimer);
    revealTimer = window.setTimeout(updateReveal, 220);
  }

  function selectFilter(type) {
    activeType = type;
    root.querySelectorAll('[data-tl-filter]').forEach((button) => {
      button.classList.toggle('is-active', button.dataset.tlFilter === type);
    });
    renderTimeline();
  }

  function applyOrderToggle() {
    const toggle = root.querySelector('[data-tl-order-toggle]');
    if (!toggle) return;
    const ascending = sortOrder === 'asc';
    toggle.classList.toggle('is-asc', ascending);
    toggle.setAttribute('aria-pressed', String(ascending));
    toggle.setAttribute('aria-label', `切换时间排序，当前${ascending ? '正序' : '倒序'}`);
    toggle.querySelectorAll('.tl-order-option').forEach((option, index) => {
      option.classList.toggle('is-active', index === (ascending ? 1 : 0));
    });
  }

  function toggleOrder() {
    sortOrder = sortOrder === 'asc' ? 'desc' : 'asc';
    applyOrderToggle();
    renderTimeline();
  }

  async function openEvent(id, card) {
    if (!id) return;
    card?.classList.add('is-loading');
    card?.setAttribute('aria-busy', 'true');
    try {
      const event = await api.get(`${API}/events`, { id });
      if (destroyed) return;
      const content = document.createElement('div');
      content.innerHTML = detailHtml(event);
      paintIcons(content);
      const modal = ui.openModal({
        title: event.title,
        content,
        size: 'lg',
      });
      content.querySelectorAll('[data-tl-gallery]').forEach((figure) => {
        const open = () => {
          ui.openModal({
            title: '查看图片',
            size: 'lg',
            content: `<div class="tl-lightbox"><img src="${figure.dataset.tlGallery}" alt="${esc(event.title)}" /></div>`,
          });
        };
        figure.addEventListener('click', open);
        figure.addEventListener('keydown', (eventKey) => {
          if (eventKey.key === 'Enter' || eventKey.key === ' ') {
            eventKey.preventDefault();
            open();
          }
        });
      });
      return modal;
    } catch (error) {
      ui.toast(error.message || '读取事件失败', 'error');
    } finally {
      card?.classList.remove('is-loading');
      card?.removeAttribute('aria-busy');
    }
  }

  renderTimeline();
  paintIcons(root);

  root.addEventListener('click', (event) => {
    const filter = event.target.closest('[data-tl-filter]');
    if (filter) {
      selectFilter(filter.dataset.tlFilter || 'ALL');
      return;
    }
    const order = event.target.closest('[data-tl-order-toggle]');
    if (order) {
      toggleOrder();
      return;
    }
    const card = event.target.closest('[data-tl-event]');
    if (card) openEvent(card.dataset.tlEvent, card);
  });

  root.addEventListener('keydown', (event) => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    const card = event.target.closest('[data-tl-event]');
    if (!card) return;
    event.preventDefault();
    openEvent(card.dataset.tlEvent, card);
  });

  const requestedEvent = String(ctx.query?.event || '').trim();
  if (requestedEvent) openEvent(requestedEvent, null);

  return () => {
    destroyed = true;
    window.clearTimeout(revealTimer);
    window.removeEventListener('scroll', onRevealScroll);
    window.removeEventListener('resize', onRevealScroll);
  };
}

const MD_TOOL_PATHS = {
  bold: '<path d="M7 5h6a3.8 3.8 0 0 1 0 7.6H7z"/><path d="M7 12.6h7a4.2 4.2 0 0 1 0 8.4H7z"/>',
  italic: '<path d="M10 5h8M6 19h8M14 5 10 19"/>',
  strike:
    '<path d="M5 12h14"/><path d="M8 7.5A4.5 4.5 0 0 1 12.4 5c2.6 0 4.5 1.2 5.1 3"/><path d="M8 16.5A4.5 4.5 0 0 0 12.4 19c2.6 0 4.5-1.2 5.1-3"/>',
  heading: '<path d="M6 5v14M18 5v14M6 12h12"/>',
  quote:
    '<path d="M6 7h4.5v4.5H7c0 2 1.2 3.2 3.6 4"/><path d="M14 7h4.5v4.5H15c0 2 1.2 3.2 3.6 4"/>',
  ul: '<path d="M9 6h11M9 12h11M9 18h11"/><circle cx="4.5" cy="6" r="1"/><circle cx="4.5" cy="12" r="1"/><circle cx="4.5" cy="18" r="1"/>',
  ol: '<path d="M10 6h10M10 12h10M10 18h10"/><path d="M4 5h1v4M3.5 9H6"/><path d="M3.5 13h2.5l-2.5 3H6"/>',
  code: '<path d="m9 8-4 4 4 4M15 8l4 4-4 4"/>',
  codeBlock:
    '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="m8 10-2 2 2 2M16 10l2 2-2 2"/>',
  link:
    '<path d="M10.5 13.5 8.2 15.8a3.5 3.5 0 0 1-5-5l2.3-2.3"/><path d="m13.5 10.5 2.3-2.3a3.5 3.5 0 0 1 5 5l-2.3 2.3"/><path d="m8.5 12 7-3"/>',
  table:
    '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="M3 9.5h18M3 14.5h18M9 5v14M15 5v14"/>',
  hr: '<path d="M4 12h16"/><path d="M6 7h12M6 17h12" opacity=".35"/>',
  undo: '<path d="M9 7 4 12l5 5"/><path d="M4 12h9a6 6 0 0 1 6 6v1"/>',
  redo: '<path d="m15 7 5 5-5 5"/><path d="M20 12h-9a6 6 0 0 0-6 6v1"/>',
  expand: '<path d="M9 4H4v5M15 4h5v5M9 20H4v-5M15 20h5v-5"/>',
};

function mdToolIcon(name) {
  return `<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${MD_TOOL_PATHS[name] || MD_TOOL_PATHS.code}</svg>`;
}

function mdToolbarHtml() {
  const button = (action, title, content, extra = '') =>
    `<button type="button" data-md-action="${action}" title="${title}" aria-label="${title}"${extra}>${content}</button>`;
  const sep = '<span class="tl-md-sep"></span>';
  return `
    <div class="tl-md-toolbar">
      <div class="tl-md-toolgroup">
        ${button('bold', '粗体', mdToolIcon('bold'))}
        ${button('italic', '斜体', mdToolIcon('italic'))}
        ${button('strike', '删除线', mdToolIcon('strike'))}
        ${button('heading', '标题', mdToolIcon('heading'))}
      </div>
      ${sep}
      <div class="tl-md-toolgroup">
        ${button('quote', '引用', mdToolIcon('quote'))}
        ${button('ul', '无序列表', mdToolIcon('ul'))}
        ${button('ol', '有序列表', mdToolIcon('ol'))}
        ${button('code', '行内代码', mdToolIcon('code'))}
        ${button('codeBlock', '代码块', mdToolIcon('codeBlock'))}
      </div>
      ${sep}
      <div class="tl-md-toolgroup">
        ${button('link', '链接', mdToolIcon('link'))}
        ${button('image', '上传图片', iconSafe('image'))}
        ${button('table', '表格', mdToolIcon('table'))}
        ${button('hr', '分割线', mdToolIcon('hr'))}
      </div>
      ${sep}
      <div class="tl-md-toolgroup">
        ${button('undo', '撤销', mdToolIcon('undo'))}
        ${button('redo', '重做', mdToolIcon('redo'))}
      </div>
      <div class="tl-md-toolgroup tl-md-toolgroup-end">
        ${button('preview', '切换预览', iconSafe('eye'))}
        ${button('expand', '展开编辑器', mdToolIcon('expand'))}
      </div>
    </div>`;
}

function editorHtml(event) {
  const type = event?.eventType || 'ARTICLE';
  const cover = mediaUrl(event?.coverImage);
  const published = Boolean(event?.published);
  const clubActive = event?.clubActive !== false;
  const sort = Number.isFinite(Number(event?.sort)) ? Number(event.sort) : 0;
  const outgoing = (event?.outgoingMembers || []).join('\n');
  const incoming = (event?.incomingMembers || []).join('\n');

  return `
    <div class="tl-editor">
      <div class="tl-form-grid">
        <label class="field full">
          <span>标题 *</span>
          <input name="title" maxlength="60" value="${esc(event?.title || '')}" placeholder="给这段时光起一个名字" />
          <small class="field-hint" data-tl-title-count>${(event?.title || '').length} / 60</small>
        </label>
        <label class="field full">
          <span>简述</span>
          <textarea name="summary" maxlength="200" placeholder="一句话概括这件事，会显示在卡片上">${esc(event?.summary || '')}</textarea>
        </label>
        <label class="field">
          <span>事件时间 *</span>
          <input type="date" name="eventDate" value="${esc(event?.eventDate || new Date().toLocaleDateString('sv-SE'))}" />
        </label>
        <label class="field">
          <span>事件类型</span>
          <select name="eventType">
            ${TYPE_OPTIONS.map(
              (item) =>
                `<option value="${item}"${item === type ? ' selected' : ''}>${typeOf(item).label}</option>`
            ).join('')}
          </select>
        </label>
        <label class="field">
          <span>时间展示文案</span>
          <input name="dateLabel" maxlength="40" value="${esc(event?.dateLabel || '')}" placeholder="如：金秋十月（留空显示日期）" />
        </label>
        <label class="field">
          <span>排序权重</span>
          <input type="number" name="sort" min="-9999" max="9999" value="${sort}" />
          <small class="field-hint">同一天的事件，数值越大越靠前</small>
        </label>
      </div>

      <div data-tl-election ${type === 'ELECTION' ? '' : 'hidden'}>
        <div class="tl-form-grid">
          <label class="field full">
            <span>届次</span>
            <input name="termLabel" maxlength="20" value="${esc(event?.termLabel || '')}" placeholder="如：第九届" />
          </label>
          <label class="field">
            <span>卸任成员</span>
            <textarea name="outgoingMembers" placeholder="每行一个名字">${esc(outgoing)}</textarea>
            <small class="field-hint">每行一个，最多 30 人</small>
          </label>
          <label class="field">
            <span>新任成员</span>
            <textarea name="incomingMembers" placeholder="每行一个名字">${esc(incoming)}</textarea>
            <small class="field-hint">每行一个，最多 30 人</small>
          </label>
        </div>
      </div>

      <div data-tl-media ${type === 'TEXT' ? 'hidden' : ''}>
        <div class="tl-form-grid">
          <div class="field full">
            <span>封面图</span>
            <div class="tl-image-field">
              <div class="tl-image-preview" data-tl-cover-preview>
                ${cover ? `<img src="${cover}" alt="封面预览" />` : '未选择封面'}
              </div>
              <div class="tl-image-actions">
                <button class="btn btn-ghost btn-sm" type="button" data-tl-cover-upload>${iconSafe('upload')}上传封面</button>
                <button class="btn btn-ghost btn-sm" type="button" data-tl-cover-clear ${cover ? '' : 'hidden'}>移除</button>
                <small class="field-hint">PNG / JPG / WebP / GIF，最大 256MB</small>
              </div>
            </div>
            <input type="file" accept="image/png,image/jpeg,image/webp,image/gif" hidden data-tl-cover-input />
          </div>
          <div class="field full">
            <span>图集</span>
            <div class="tl-gallery-editor" data-tl-gallery-editor></div>
            <small class="field-hint">最多 12 张，点击缩略图右上角可移除</small>
            <input type="file" accept="image/png,image/jpeg,image/webp,image/gif" multiple hidden data-tl-gallery-input />
          </div>
        </div>
      </div>

      <div class="field full">
        <span>事件详情（Markdown）</span>
        <div class="tl-md-editor" data-tl-md-editor>
          ${mdToolbarHtml()}
          <div class="tl-md-panes">
            <textarea class="tl-md-input" name="detail" maxlength="50000" placeholder="详细介绍这个事件的背景、过程与意义，支持 Markdown 与图片上传。">${esc(
              event?.detail || ''
            )}</textarea>
            <div class="tl-md-preview" data-tl-md-preview><p class="tl-md-placeholder">在这里预览 Markdown 效果</p></div>
          </div>
          <div class="tl-md-status">
            <span data-tl-md-count>字数：0</span>
            <label class="tl-md-sync"><input type="checkbox" checked data-tl-md-sync />同步滚动</label>
          </div>
          <input type="file" accept="image/png,image/jpeg,image/webp,image/gif" hidden data-tl-md-image-input />
        </div>
        <small class="field-hint">支持标题、列表、引用、链接、表格和图片；公开页会进行安全渲染。</small>
      </div>

      <div class="tl-check-row">
        <label class="tl-check">
          <input type="checkbox" name="clubActive" ${clubActive ? 'checked' : ''} />
          计入社团活跃事件
        </label>
        <label class="tl-check">
          <input type="checkbox" name="published" ${published ? 'checked' : ''} />
          立即发布到公开时间轴
        </label>
      </div>
    </div>
  `;
}

function bindEditor(form, ctx, event) {
  const { api, ui } = ctx;
  const typeSelect = form.querySelector('[name="eventType"]');
  const election = form.querySelector('[data-tl-election]');
  const media = form.querySelector('[data-tl-media]');
  const detailInput = form.querySelector('[name="detail"]');
  const preview = form.querySelector('[data-tl-md-preview]');
  const mdEditor = form.querySelector('[data-tl-md-editor]');
  const mdCount = form.querySelector('[data-tl-md-count]');
  const mdSync = form.querySelector('[data-tl-md-sync]');
  const mdImageInput = form.querySelector('[data-tl-md-image-input]');
  const titleInput = form.querySelector('[name="title"]');
  const titleCount = form.querySelector('[data-tl-title-count]');
  const coverInput = form.querySelector('[data-tl-cover-input]');
  const coverPreview = form.querySelector('[data-tl-cover-preview]');
  const coverClear = form.querySelector('[data-tl-cover-clear]');
  const coverUpload = form.querySelector('[data-tl-cover-upload]');
  const galleryInput = form.querySelector('[data-tl-gallery-input]');
  const galleryEditor = form.querySelector('[data-tl-gallery-editor]');

  let cover = mediaUrl(event?.coverImage);
  let images = Array.isArray(event?.images) ? event.images.map(mediaUrl).filter(Boolean) : [];

  function syncTypeFields() {
    const type = typeSelect.value;
    election.hidden = type !== 'ELECTION';
    media.hidden = type === 'TEXT';
  }

  function syncCover() {
    coverPreview.innerHTML = cover ? `<img src="${cover}" alt="封面预览" />` : '未选择封面';
    coverClear.hidden = !cover;
  }

  function syncGallery() {
    galleryEditor.innerHTML = `${images
      .map(
        (url, index) =>
          `<div class="tl-gallery-thumb"><img src="${url}" alt="图集 ${index + 1}" /><button type="button" data-tl-remove-image="${index}" aria-label="移除图片">${ctx.icon('close')}</button></div>`
      )
      .join('')}<button class="tl-gallery-add" type="button" data-tl-add-image>${ctx.icon('plus')}添加图片</button>`;
  }

  function updateCount() {
    const count = detailInput.value.replace(/\s/g, '').length;
    if (mdCount) mdCount.textContent = `字数：${count}`;
  }

  function updatePreview() {
    const value = detailInput.value.trim();
    preview.innerHTML = value
      ? `<div class="tl-md">${renderMarkdown(value)}</div>`
      : '<p class="tl-md-placeholder">在这里预览 Markdown 效果</p>';
    updateCount();
  }

  async function upload(file) {
    if (!file) return '';
    if (file.size > 256 * 1024 * 1024) throw new Error('图片不能超过 256MB');
    const buffer = await file.arrayBuffer();
    const result = await api.upload(`${API}/admin/upload`, buffer, file.type || 'application/octet-stream');
    const url = mediaUrl(result?.url);
    if (!url) throw new Error('图片上传失败');
    return url;
  }

  function insertAtCursor(text) {
    const start = detailInput.selectionStart;
    const end = detailInput.selectionEnd;
    detailInput.setRangeText(text, start, end, 'end');
    updatePreview();
    detailInput.focus();
  }

  function wrapSelection(before, after = before, placeholder = '') {
    const start = detailInput.selectionStart;
    const end = detailInput.selectionEnd;
    const selected = detailInput.value.slice(start, end);
    const body = selected || placeholder;
    detailInput.setRangeText(before + body + after, start, end, 'end');
    if (!selected) {
      detailInput.setSelectionRange(start + before.length, start + before.length + body.length);
    }
    updatePreview();
    detailInput.focus();
  }

  function prefixSelectedLines(prefix, ordered = false) {
    const value = detailInput.value;
    const start = detailInput.selectionStart;
    const end = detailInput.selectionEnd;
    const lineStart = value.lastIndexOf('\n', Math.max(0, start - 1)) + 1;
    let lineEnd = value.indexOf('\n', end);
    if (lineEnd === -1) lineEnd = value.length;
    const lines = value.slice(lineStart, lineEnd).split('\n');
    const replaced = lines
      .map((line, index) => `${ordered ? `${index + 1}. ` : prefix}${line}`)
      .join('\n');
    detailInput.setRangeText(replaced, lineStart, lineEnd, 'end');
    updatePreview();
    detailInput.focus();
  }

  function runMdAction(action) {
    if (action === 'bold') return wrapSelection('**', '**', '加粗文字');
    if (action === 'italic') return wrapSelection('*', '*', '斜体文字');
    if (action === 'strike') return wrapSelection('~~', '~~', '删除文字');
    if (action === 'heading') return prefixSelectedLines('## ');
    if (action === 'quote') return prefixSelectedLines('> ');
    if (action === 'ul') return prefixSelectedLines('- ');
    if (action === 'ol') return prefixSelectedLines('', true);
    if (action === 'code') return wrapSelection('`', '`', '代码');
    if (action === 'codeBlock') {
      const start = detailInput.selectionStart;
      const end = detailInput.selectionEnd;
      const selected = detailInput.value.slice(start, end) || '代码';
      insertAtCursor(`\n\`\`\`\n${selected}\n\`\`\`\n`);
      return;
    }
    if (action === 'link') {
      const start = detailInput.selectionStart;
      const end = detailInput.selectionEnd;
      const selected = detailInput.value.slice(start, end).trim();
      if (/^https?:\/\/\S+$/i.test(selected)) {
        detailInput.setRangeText(`[${selected}](${selected})`, start, end, 'end');
        updatePreview();
        detailInput.focus();
        return;
      }
      const label = selected || '链接文字';
      const markdown = `[${label}](https://)`;
      detailInput.setRangeText(markdown, start, end, 'end');
      const urlStart = start + `[${label}](`.length;
      detailInput.setSelectionRange(urlStart, urlStart + 'https://'.length);
      updatePreview();
      detailInput.focus();
      return;
    }
    if (action === 'table') {
      insertAtCursor('\n| 表头 | 表头 |\n| --- | --- |\n| 内容 | 内容 |\n');
      return;
    }
    if (action === 'hr') {
      insertAtCursor('\n\n---\n\n');
      return;
    }
    if (action === 'image') {
      mdImageInput.click();
      return;
    }
    if (action === 'preview') {
      mdEditor.classList.toggle('is-preview-hidden');
      return;
    }
    if (action === 'expand') {
      mdEditor.classList.toggle('is-expanded');
      return;
    }
    if (action === 'undo' || action === 'redo') {
      detailInput.focus();
      document.execCommand(action);
      window.setTimeout(updatePreview, 0);
    }
  }

  mdEditor.addEventListener('click', (eventClick) => {
    const button = eventClick.target.closest('[data-md-action]');
    if (!button) return;
    runMdAction(button.dataset.mdAction);
  });

  mdSync?.addEventListener('change', () => {
    if (mdSync.checked) mdEditor.classList.remove('is-sync-off');
    else mdEditor.classList.add('is-sync-off');
  });

  let syncingScroll = false;
  const syncScroll = (source, target) => {
    if (!mdSync?.checked || syncingScroll) return;
    const sourceMax = source.scrollHeight - source.clientHeight;
    const targetMax = target.scrollHeight - target.clientHeight;
    if (sourceMax <= 0 || targetMax <= 0) return;
    syncingScroll = true;
    target.scrollTop = (source.scrollTop / sourceMax) * targetMax;
    window.requestAnimationFrame(() => {
      syncingScroll = false;
    });
  };
  detailInput.addEventListener('scroll', () => syncScroll(detailInput, preview));
  preview.addEventListener('scroll', () => syncScroll(preview, detailInput));

  mdImageInput.addEventListener('change', async () => {
    const file = mdImageInput.files?.[0];
    mdImageInput.value = '';
    if (!file) return;
    const button = form.querySelector('[data-md-action="image"]');
    if (button) button.disabled = true;
    try {
      const url = await upload(file);
      insertAtCursor(`![图片](${url})`);
      ui.toast('图片已插入详情', 'success');
    } catch (error) {
      ui.toast(error.message || '图片上传失败', 'error');
    } finally {
      if (button) button.disabled = false;
    }
  });

  typeSelect.addEventListener('change', syncTypeFields);
  titleInput.addEventListener('input', () => {
    titleCount.textContent = `${titleInput.value.length} / 60`;
  });
  detailInput.addEventListener('input', updatePreview);
  coverClear.addEventListener('click', () => {
    cover = '';
    syncCover();
  });
  coverUpload.addEventListener('click', () => coverInput.click());
  coverInput.addEventListener('change', async () => {
    const file = coverInput.files?.[0];
    coverInput.value = '';
    if (!file) return;
    ui.setButtonLoading(coverUpload, true, '上传中…');
    try {
      cover = await upload(file);
      syncCover();
      ui.toast('封面已上传', 'success');
    } catch (error) {
      ui.toast(error.message || '封面图上传失败', 'error');
    } finally {
      ui.setButtonLoading(coverUpload, false);
    }
  });

  galleryEditor.addEventListener('click', (eventClick) => {
    const remove = eventClick.target.closest('[data-tl-remove-image]');
    if (remove) {
      images.splice(Number(remove.dataset.tlRemoveImage), 1);
      syncGallery();
      return;
    }
    if (eventClick.target.closest('[data-tl-add-image]')) galleryInput.click();
  });
  galleryInput.addEventListener('change', async () => {
    const files = Array.from(galleryInput.files || []);
    galleryInput.value = '';
    if (!files.length) return;
    const room = 12 - images.length;
    if (room <= 0) {
      ui.toast('图集最多 12 张图片', 'error');
      return;
    }
    const addButton = galleryEditor.querySelector('[data-tl-add-image]');
    ui.setButtonLoading(addButton, true, '上传中…');
    try {
      for (const file of files.slice(0, room)) {
        const url = await upload(file);
        images.push(url);
      }
      if (files.length > room) ui.toast(`图集最多 12 张，已忽略多余的 ${files.length - room} 张`, 'info');
      syncGallery();
      ui.toast('图片已上传', 'success');
    } catch (error) {
      syncGallery();
      ui.toast(error.message || '图片上传失败', 'error');
    }
  });

  function collect() {
    const formData = new FormData(form);
    const type = String(formData.get('eventType') || 'ARTICLE');
    const title = String(formData.get('title') || '').trim();
    const eventDate = String(formData.get('eventDate') || '').trim();
    if (!title) throw new Error('请填写标题');
    if (!eventDate) throw new Error('请选择事件时间');
    const lines = (name) =>
      String(formData.get(name) || '')
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean);

    return {
      title,
      summary: String(formData.get('summary') || '').trim(),
      eventDate,
      dateLabel: String(formData.get('dateLabel') || '').trim(),
      eventType: type,
      termLabel: type === 'ELECTION' ? String(formData.get('termLabel') || '').trim() : '',
      outgoingMembers: type === 'ELECTION' ? lines('outgoingMembers') : [],
      incomingMembers: type === 'ELECTION' ? lines('incomingMembers') : [],
      coverImage: type === 'TEXT' ? '' : cover,
      images: type === 'TEXT' ? [] : images,
      detail: String(formData.get('detail') || ''),
      published: form.querySelector('[name="published"]').checked,
      clubActive: form.querySelector('[name="clubActive"]').checked,
      sort: Number(formData.get('sort')) || 0,
    };
  }

  syncTypeFields();
  syncCover();
  syncGallery();
  updatePreview();
  return { collect };
}

async function mountAdmin(root, ctx) {
  const { api, ui, icon } = ctx;
  hostIcon = icon;
  ensureStyles();

  const state = {
    items: [],
    total: 0,
    page: 1,
    size: 20,
    keyword: '',
    status: '',
    type: '',
  };
  let destroyed = false;

  root.innerHTML = `
    <section class="tl-admin">
      <header class="tl-admin-head">
        <div>
          <p class="eyebrow">CHRONICLE ADMIN</p>
          <h1>大事记管理</h1>
          <p>整理社团的历史节点，发布后会自动出现在公开时间轴。</p>
        </div>
        <div class="tl-admin-actions">
          <a class="btn btn-ghost btn-sm" href="#/plugin/timeline">${icon('external')}查看公开页</a>
          <button class="btn btn-primary btn-sm" type="button" data-tl-action="new">${icon('plus')}新建事件</button>
        </div>
      </header>
      <section class="tl-admin-panel">
        <div class="tl-toolbar">
          <label class="tl-search">
            ${icon('search')}
            <input type="search" data-tl-search placeholder="搜索标题、简述或时间文案" aria-label="搜索大事记" autocomplete="off" />
          </label>
          <select data-tl-status aria-label="发布状态">
            <option value="">全部状态</option>
            <option value="published">已发布</option>
            <option value="draft">草稿</option>
          </select>
          <select data-tl-type aria-label="事件类型">
            <option value="">全部类型</option>
            ${TYPE_OPTIONS.map((type) => `<option value="${type}">${typeOf(type).label}</option>`).join('')}
          </select>
          <button class="btn btn-ghost btn-sm" type="button" data-tl-action="refresh">${icon('refresh')}刷新</button>
        </div>
        <div data-tl-list>${ui.loadingBlock('正在读取大事记…')}</div>
        <div data-tl-pager></div>
      </section>
    </section>
  `;

  const listHost = root.querySelector('[data-tl-list]');
  const pagerHost = root.querySelector('[data-tl-pager]');
  const searchInput = root.querySelector('[data-tl-search]');
  const statusSelect = root.querySelector('[data-tl-status]');
  const typeSelect = root.querySelector('[data-tl-type]');

  function rowHtml(event) {
    const meta = typeOf(event.eventType);
    const cover = mediaUrl(event.coverImage);
    return `
      <tr>
        <td>
          <div class="tl-event-cell">
            <span class="tl-event-thumb">${cover ? `<img src="${cover}" alt="" />` : icon(meta.icon)}</span>
            <span class="tl-event-name">
              <strong title="${esc(event.title)}">${esc(event.title)}</strong>
              <small>${esc(event.summary || '暂无简述')}${event.imageCount ? ` · ${event.imageCount} 张图` : ''}</small>
            </span>
          </div>
        </td>
        <td>${typeBadge(event.eventType, false)}</td>
        <td>
          <span>${dateText(event.eventDate)}</span>
          ${event.dateLabel ? `<br /><small class="muted-text">${esc(event.dateLabel)}</small>` : ''}
        </td>
        <td>${statusBadge(event.published)}${event.clubActive === false ? ' <span class="tl-era-badge">不计入活跃</span>' : ''}</td>
        <td>${Number(event.sort) || 0}</td>
        <td>
          <div class="tl-row-actions">
            <button class="btn btn-ghost" type="button" data-tl-action="edit" data-id="${esc(event.id)}" title="编辑">${icon('edit')}编辑</button>
            <button class="btn btn-ghost" type="button" data-tl-action="toggle" data-id="${esc(event.id)}" title="${event.published ? '转为草稿' : '发布'}">${icon(event.published ? 'eyeOff' : 'eye')}${event.published ? '下架' : '发布'}</button>
            <button class="btn btn-ghost danger-text" type="button" data-tl-action="delete" data-id="${esc(event.id)}" title="删除">${icon('trash')}</button>
          </div>
        </td>
      </tr>`;
  }

  function renderList() {
    if (!state.items.length) {
      listHost.innerHTML = `
        <div class="tl-admin-empty">
          <span>${icon('clock')}</span>
          <h3>${state.keyword || state.status || state.type ? '没有符合条件的事件' : '还没有大事记'}</h3>
          <p>${state.keyword || state.status || state.type ? '调整搜索条件或筛选状态后再试。' : '从第一个值得记住的瞬间开始吧。'}</p>
          <button class="btn btn-primary btn-sm" type="button" data-tl-action="new">${icon('plus')}新建事件</button>
        </div>`;
      pagerHost.innerHTML = '';
      return;
    }

    listHost.innerHTML = `
      <div class="tl-table-wrap">
        <table class="tl-admin-table">
          <thead>
            <tr>
              <th>事件</th>
              <th>类型</th>
              <th>时间</th>
              <th>状态</th>
              <th>排序</th>
              <th class="table-actions-col">操作</th>
            </tr>
          </thead>
          <tbody>${state.items.map(rowHtml).join('')}</tbody>
        </table>
      </div>`;

    const pages = Math.max(1, Math.ceil(state.total / state.size));
    pagerHost.innerHTML = `
      <div class="tl-pager">
        <span>共 ${state.total} 条 · 第 ${state.page} / ${pages} 页</span>
        <div class="tl-pager-buttons">
          <button class="btn btn-ghost" type="button" data-tl-action="prev" ${state.page <= 1 ? 'disabled' : ''}>上一页</button>
          <button class="btn btn-ghost" type="button" data-tl-action="next" ${state.page >= pages ? 'disabled' : ''}>下一页</button>
        </div>
      </div>`;
  }

  async function load() {
    listHost.innerHTML = ui.loadingBlock('正在读取大事记…');
    pagerHost.innerHTML = '';
    try {
      const data = await api.get(`${API}/admin/events`, {
        keyword: state.keyword,
        status: state.status,
        type: state.type,
        page: state.page,
        size: state.size,
      });
      if (destroyed) return;
      state.items = Array.isArray(data?.records) ? data.records : [];
      state.total = Number(data?.total) || 0;
      if (!state.items.length && state.page > 1 && state.total > 0) {
        state.page = 1;
        return load();
      }
      if (!state.total) state.page = 1;
      renderList();
    } catch (error) {
      if (destroyed) return;
      listHost.innerHTML = `
        <div class="tl-admin-empty">
          <span>${icon('close')}</span>
          <h3>读取失败</h3>
          <p>${esc(error.message || '请稍后重试')}</p>
          <button class="btn btn-ghost btn-sm" type="button" data-tl-action="refresh">重新加载</button>
        </div>`;
      pagerHost.innerHTML = '';
    }
  }

  async function openEditor(id) {
    let event = null;
    if (id) {
      try {
        event = await api.get(`${API}/admin/events`, { id });
      } catch (error) {
        ui.toast(error.message || '读取事件失败', 'error');
        return;
      }
    }

    const form = document.createElement('form');
    form.innerHTML = editorHtml(event);
    form.addEventListener('submit', (eventSubmit) => eventSubmit.preventDefault());
    const editor = bindEditor(form, ctx, event);

    ui.openModal({
      title: id ? '编辑大事记' : '新建大事记',
      content: form,
      size: 'lg',
      actions: [
        { label: '取消', className: 'btn-ghost' },
        {
          label: '保存',
          className: 'btn-primary',
          onClick: async ({ button }) => {
            let payload;
            try {
              payload = editor.collect();
            } catch (error) {
              ui.toast(error.message, 'error');
              return false;
            }
            ui.setButtonLoading(button, true, '保存中…');
            try {
              if (id) await api.put(`${API}/admin/events?id=${encodeURIComponent(id)}`, payload);
              else await api.post(`${API}/admin/events`, payload);
              ui.toast(id ? '大事记已更新' : '大事记已创建', 'success');
              state.page = 1;
              await load();
              return true;
            } catch (error) {
              ui.toast(error.message || '保存失败', 'error');
              return false;
            } finally {
              ui.setButtonLoading(button, false);
            }
          },
        },
      ],
    });
  }

  async function togglePublish(id) {
    const event = state.items.find((item) => item.id === id);
    if (!event) return;
    try {
      await api.post(`${API}/admin/events/publish?id=${encodeURIComponent(id)}`, {
        published: !event.published,
      });
      ui.toast(event.published ? '已转为草稿' : '已发布到公开页', 'success');
      await load();
    } catch (error) {
      ui.toast(error.message || '操作失败', 'error');
    }
  }

  async function removeEvent(id) {
    const event = state.items.find((item) => item.id === id);
    if (!event) return;
    const confirmed = await ui.confirmDialog({
      title: '删除大事记',
      message: `确定删除「${event.title}」吗？事件和已上传的图片文件会保留，但记录将不可恢复。`,
      confirmText: '删除',
      danger: true,
    });
    if (!confirmed) return;
    try {
      await api.del(`${API}/admin/events?id=${encodeURIComponent(id)}`);
      ui.toast('大事记已删除', 'success');
      if (state.items.length === 1 && state.page > 1) state.page -= 1;
      await load();
    } catch (error) {
      ui.toast(error.message || '删除失败', 'error');
    }
  }

  let searchTimer = null;
  searchInput.addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => {
      state.keyword = searchInput.value.trim();
      state.page = 1;
      load();
    }, 280);
  });
  statusSelect.addEventListener('change', () => {
    state.status = statusSelect.value;
    state.page = 1;
    load();
  });
  typeSelect.addEventListener('change', () => {
    state.type = typeSelect.value;
    state.page = 1;
    load();
  });

  root.addEventListener('click', async (eventClick) => {
    const action = eventClick.target.closest('[data-tl-action]');
    if (!action) return;
    const name = action.dataset.tlAction;
    const id = action.dataset.id;
    if (name === 'new') openEditor(null);
    else if (name === 'refresh') load();
    else if (name === 'edit') openEditor(id);
    else if (name === 'toggle') togglePublish(id);
    else if (name === 'delete') removeEvent(id);
    else if (name === 'prev' && state.page > 1) {
      state.page -= 1;
      load();
    } else if (name === 'next') {
      state.page += 1;
      load();
    }
  });

  load();

  return () => {
    destroyed = true;
    clearTimeout(searchTimer);
  };
}

export async function mount(root, ctx) {
  ensureStyles();
  if (ctx.admin || ctx.query?.tab === 'admin') return mountAdmin(root, ctx);
  return mountPublic(root, ctx);
}
