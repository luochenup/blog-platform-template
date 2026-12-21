/**
 * ui.js — 基础 UI 工具：DOM 构建、图标、Toast、确认框、抽屉、格式化。
 * 所有不可信文本一律作为文本节点插入，绝不参与 innerHTML 拼接。
 */

/* ------------------------------------------------------------------ */
/* 安全的 DOM 构建器                                                     */
/* ------------------------------------------------------------------ */

/**
 * h('div', { class: 'x', on: { click: fn }, dataset: { id: 1 } }, ...children)
 * - children 可以是 Node、字符串、数字、数组、null/false
 * - `html` 仅用于可信内容（本文件内部生成的 SVG 或服务端已清理的预览 HTML）
 */
export function h(tag, attrs, ...children) {
  const el = document.createElement(tag);
  if (attrs && typeof attrs === 'object') {
    for (const [key, value] of Object.entries(attrs)) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') {
        el.className = Array.isArray(value) ? value.filter(Boolean).join(' ') : String(value);
      } else if (key === 'text') {
        el.textContent = String(value);
      } else if (key === 'html') {
        el.innerHTML = value; // 仅在调用方确认内容可信时使用
      } else if (key === 'dataset') {
        for (const [dk, dv] of Object.entries(value)) {
          if (dv !== null && dv !== undefined) el.dataset[dk] = String(dv);
        }
      } else if (key === 'style') {
        if (typeof value === 'string') el.style.cssText = value;
        else for (const [sk, sv] of Object.entries(value)) {
          if (sv !== null && sv !== undefined) el.style.setProperty(sk, String(sv));
        }
      } else if (key === 'on') {
        for (const [evt, handler] of Object.entries(value)) {
          if (typeof handler === 'function') el.addEventListener(evt, handler);
        }
      } else if (key === 'attrs') {
        for (const [ak, av] of Object.entries(value)) {
          if (av === null || av === undefined || av === false) continue;
          el.setAttribute(ak, av === true ? '' : String(av));
        }
      } else if (key in el && key !== 'list' && key !== 'form' && key !== 'style' && typeof value !== 'object') {
        try { el[key] = value; } catch { el.setAttribute(key, String(value)); }
      } else {
        el.setAttribute(key, value === true ? '' : String(value));
      }
    }
  }
  appendChildren(el, children);
  return el;
}

export function appendChildren(el, children) {
  for (const child of children) {
    if (child === null || child === undefined || child === false || child === true) continue;
    if (Array.isArray(child)) appendChildren(el, child);
    else if (child instanceof Node) el.appendChild(child);
    else el.appendChild(document.createTextNode(String(child)));
  }
  return el;
}

/** 清空元素并替换子节点 */
export function mount(el, ...children) {
  el.replaceChildren();
  appendChildren(el, children);
  return el;
}

/* ------------------------------------------------------------------ */
/* 内联 SVG 图标（手写线性图标，无外部依赖）                                 */
/* ------------------------------------------------------------------ */

const ICONS = {
  dashboard: ['M4 4h6.5v6.5H4z', 'M13.5 4H20v6.5h-6.5z', 'M4 13.5h6.5V20H4z', 'M13.5 13.5H20V20h-6.5z'],
  article: ['M6 3.5h8.5L19 8v12.5H6z', 'M14 3.5V8h5', 'M9 12.5h7', 'M9 16h5'],
  drafts: ['M4.5 7.5h15v12h-15z', 'M4.5 7.5l2-3.5h11l2 3.5', 'M9.5 12.5h5'],
  image: ['M4 5h16v14H4z', 'M4 15.5l4.5-4.5 4 4 2.5-2.5L20 17', 'M9 9.2a1.2 1.2 0 1 0 0-.01'],
  publish: ['M12 15.5V4.5', 'M7.5 9L12 4.5 16.5 9', 'M4.5 14.5v5h15v-5'],
  health: ['M3.5 12h4l2-5.5 4 11 2.5-5.5h4.5'],
  system: ['M12 8.5a3.5 3.5 0 1 0 0 7 3.5 3.5 0 0 0 0-7z', 'M12 3v2.2M12 18.8V21M3 12h2.2M18.8 12H21M5.6 5.6l1.6 1.6M16.8 16.8l1.6 1.6M18.4 5.6l-1.6 1.6M7.2 16.8l-1.6 1.6'],
  logout: ['M9.5 4.5H5v15h4.5', 'M10 12h10', 'M16.5 8.5L20 12l-3.5 3.5'],
  menu: ['M4 7h16', 'M4 12h16', 'M4 17h16'],
  plus: ['M12 5v14', 'M5 12h14'],
  search: ['M10.8 4.5a6.3 6.3 0 1 0 0 12.6 6.3 6.3 0 0 0 0-12.6z', 'M15.5 15.5L20 20'],
  chevronLeft: ['M14.5 5.5L8 12l6.5 6.5'],
  chevronRight: ['M9.5 5.5L16 12l-6.5 6.5'],
  chevronDown: ['M5.5 9l6.5 6.5L18.5 9'],
  x: ['M6 6l12 12', 'M18 6L6 18'],
  check: ['M5 12.5l4.5 4.5L19 7.5'],
  alert: ['M12 4.2L21 19.5H3z', 'M12 10v4.5', 'M12 17.1v.2'],
  info: ['M12 3.5a8.5 8.5 0 1 0 0 17 8.5 8.5 0 0 0 0-17z', 'M12 11v5', 'M12 7.8v.2'],
  trash: ['M4.5 7h15', 'M9.5 7V4.5h5V7', 'M6.5 7l.8 12.5h9.4L17.5 7', 'M10 10.5v5.5', 'M14 10.5v5.5'],
  edit: ['M4.5 19.5l1-4.5L16.2 4.3l3.5 3.5L9 18.5z', 'M14 6.5l3.5 3.5'],
  upload: ['M12 16V4.5', 'M7.5 9L12 4.5 16.5 9', 'M4.5 15v4.5h15V15'],
  copy: ['M8.5 8.5h10v11h-10z', 'M5.5 15.5v-11h10'],
  external: ['M13.5 5H19v5.5', 'M19 5l-8 8', 'M8 6.5H5v12.5h12.5V16'],
  refresh: ['M19.5 12a7.5 7.5 0 1 1-2.4-5.5', 'M19.5 4.5V9H15'],
  eye: ['M2.8 12S6.2 6 12 6s9.2 6 9.2 6-3.4 6-9.2 6-9.2-6-9.2-6z', 'M12 9.4a2.6 2.6 0 1 0 0 5.2 2.6 2.6 0 0 0 0-5.2z'],
  eyeOff: ['M4 4l16 16', 'M9.5 5.4A9.8 9.8 0 0 1 12 5.2c5.8 0 9.2 6 9.2 6a16 16 0 0 1-3 3.6', 'M6.2 7.4A16.2 16.2 0 0 0 2.8 11.2s3.4 6 9.2 6c1 0 1.9-.2 2.7-.5'],
  clock: ['M12 3.5a8.5 8.5 0 1 0 0 17 8.5 8.5 0 0 0 0-17z', 'M12 7.5V12l3 2'],
  play: ['M7.5 4.8l11 7.2-11 7.2z'],
  stop: ['M6.5 6.5h11v11h-11z'],
  folder: ['M3.5 6.5h6l2 2H20.5v10h-17z'],
  link: ['M10 14a4 4 0 0 0 5.7 0l2.8-2.8a4 4 0 0 0-5.7-5.7l-1.2 1.2', 'M14 10a4 4 0 0 0-5.7 0L5.5 12.8a4 4 0 0 0 5.7 5.7l1.2-1.2'],
  arrowRight: ['M4.5 12h15', 'M14 6.5l5.5 5.5-5.5 5.5'],
  arrowUpRight: ['M7 17L17 7', 'M8.5 7H17v8.5'],
  lock: ['M6 10.5h12v9.5H6z', 'M8.5 10.5V7.8a3.5 3.5 0 0 1 7 0v2.7'],
  imagePlus: ['M4 5h16v14H4z', 'M4 15.5l4.5-4.5 4 4 2.5-2.5L20 17', 'M15.5 7.5v3', 'M14 9h3'],
  filter: ['M4 5.5h16', 'M7 12h10', 'M10 18.5h4'],
  more: ['M5.5 12h.2', 'M12 12h.2', 'M18.5 12h.2'],
  send: ['M20.5 3.5L3.8 10.2l6.4 2.6 2.5 6.3z', 'M10.2 12.8l4.6-4.6'],
  bolt: ['M13 3L5.5 13.5H11L10 21l7.5-10.5H12z'],
  book: ['M4 5.5c2.8-.8 5.4-.4 8 1.5 2.6-1.9 5.2-2.3 8-1.5v12c-2.8-.8-5.4-.4-8 1.5-2.6-1.9-5.2-2.3-8-1.5z', 'M12 7v12'],
  cpu: ['M7 7h10v10H7z', 'M9.5 4v3M14.5 4v3M9.5 17v3M14.5 17v3M4 9.5h3M4 14.5h3M17 9.5h3M17 14.5h3'],
  terminal: ['M4 5h16v14H4z', 'M7.5 9.5l3 2.5-3 2.5', 'M12.5 15h4'],
  shield: ['M12 3.5l7.5 3v5.2c0 4.4-3 7.8-7.5 9-4.5-1.2-7.5-4.6-7.5-9V6.5z', 'M8.8 12l2.2 2.2 4.2-4.4'],
  inbox: ['M4 4.5h16v15H4z', 'M4 13.5h4.5l1.5 2.5h4l1.5-2.5H20'],
  hash: ['M9 4.5L7.5 19.5', 'M16.5 4.5L15 19.5', 'M4.5 9h16', 'M4 15h15.5'],
  quote: ['M5 6.5h5.5v5.5H7.5c0 2.2 1 3.8 3 4.5', 'M13.5 6.5H19v5.5h-3c0 2.2 1 3.8 3 4.5'],
  spark: ['M12 3.5l1.9 5.3 5.3 1.9-5.3 1.9L12 18l-1.9-5.4L4.8 10.7l5.3-1.9z'],
  grip: ['M9 6.5h.2', 'M15 6.5h.2', 'M9 12h.2', 'M15 12h.2', 'M9 17.5h.2', 'M15 17.5h.2'],
  branch: ['M6.5 4.5v10.5', 'M6.5 9a4 4 0 0 0 4 4h3a4 4 0 0 0 4-4V7', 'M6.5 18.5a2 2 0 1 0 0-.01', 'M17.5 6.5a2 2 0 1 0 0-.01'],
  layers: ['M12 3.5l8.5 4.3L12 12.2 3.5 7.8z', 'M3.5 12l8.5 4.3 8.5-4.3', 'M3.5 16.2l8.5 4.3 8.5-4.3'],
  save: ['M5 4.5h11.5L20 8v11.5H5z', 'M8 4.5v5h7v-5', 'M8 19.5v-6h8v6'],
  wand: ['M5 19l10.5-10.5', 'M13.5 5.5l2 2', 'M17.5 3.5v3M16 5h3', 'M19 11v2.5M17.75 12.25h2.5', 'M6.5 4.5v2.5M5.25 5.75h2.5'],
  uploadCloud: ['M6.5 16.5a4 4 0 0 1-.6-7.95 5.5 5.5 0 0 1 10.55-1.1A4.3 4.3 0 0 1 17.5 16.5', 'M12 12v6', 'M9 15l3-3 3 3'],
  imageOff: ['M4 5h16v14H4z', 'M4 15.5l4.5-4.5 4 4 2.5-2.5L20 17', 'M3.5 3.5l17 17'],
  sun: ['M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8z', 'M12 2.5v2.2M12 19.3v2.2M2.5 12h2.2M19.3 12h2.2M5.2 5.2l1.5 1.5M17.3 17.3l1.5 1.5M18.8 5.2l-1.5 1.5M6.7 17.3l-1.5 1.5'],
  pin: ['M12 21s7-5.6 7-11.2A7 7 0 0 0 5 9.8C5 15.4 12 21 12 21z', 'M12 11.6a1.9 1.9 0 1 0 0-3.8 1.9 1.9 0 0 0 0 3.8z'],
  download: ['M12 4.5V16', 'M7.5 11.5L12 16l4.5-4.5', 'M4.5 19.5h15'],
  undo: ['M4.5 9.5h9a4.5 4.5 0 1 1 0 9H8', 'M8 5L4.5 9.5 8 14'],
  fileText: ['M6 3.5h8.5L19 8v12.5H6z', 'M14 3.5V8h5', 'M9 12.5h6', 'M9 16h4'],
  history: ['M4 12a8 8 0 1 0 2.4-5.7', 'M4 5v5h5', 'M12 8v4.2l2.6 1.6'],
};

export function icon(name, size = 18, className = '') {
  const paths = ICONS[name] || ICONS.info;
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '1.7');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  if (className) svg.setAttribute('class', className);
  for (const d of paths) {
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

/* ------------------------------------------------------------------ */
/* 格式化                                                               */
/* ------------------------------------------------------------------ */

export function formatBytes(bytes) {
  const n = Number(bytes);
  if (!Number.isFinite(n) || n < 0) return '—';
  if (n < 1024) return `${n} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let value = n / 1024;
  let i = 0;
  while (value >= 1024 && i < units.length - 1) { value /= 1024; i += 1; }
  return `${value >= 100 ? value.toFixed(0) : value >= 10 ? value.toFixed(1) : value.toFixed(2)} ${units[i]}`;
}

export function formatNumber(n) {
  const v = Number(n);
  if (!Number.isFinite(v)) return '—';
  return v.toLocaleString('zh-CN');
}

/** 解析 ISO / "yyyy-MM-dd HH:mm:ss" 为 Date（无效返回 null） */
export function parseDate(value) {
  if (!value) return null;
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  let s = String(value).trim();
  if (/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(s)) s = s.replace(' ', 'T');
  const d = new Date(s);
  return Number.isNaN(d.getTime()) ? null : d;
}

export function pad2(n) { return String(n).padStart(2, '0'); }

/** 2026-12-19 22:30 */
export function formatDateTime(value, { seconds = false, fallback = '—' } = {}) {
  const d = parseDate(value);
  if (!d) return fallback;
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}${seconds ? ':' + pad2(d.getSeconds()) : ''}`;
}

export function formatDate(value, fallback = '—') {
  const d = parseDate(value);
  if (!d) return fallback;
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export function relativeTime(value) {
  const d = parseDate(value);
  if (!d) return '—';
  const diff = Date.now() - d.getTime();
  if (diff < 45 * 1000) return '刚刚';
  if (diff < 3600 * 1000) return `${Math.max(1, Math.round(diff / 60000))} 分钟前`;
  if (diff < 24 * 3600 * 1000) return `${Math.round(diff / 3600000)} 小时前`;
  if (diff < 30 * 24 * 3600 * 1000) return `${Math.round(diff / 86400000)} 天前`;
  return formatDate(value);
}

/** 耗时：12.3 秒 / 4 分 05 秒 */
export function formatDuration(ms) {
  const n = Number(ms);
  if (!Number.isFinite(n) || n < 0) return '—';
  if (n < 1000) return `${Math.round(n)} ms`;
  if (n < 60000) return `${(n / 1000).toFixed(n < 10000 ? 1 : 0)} 秒`;
  const m = Math.floor(n / 60000);
  const s = Math.round((n % 60000) / 1000);
  return `${m} 分 ${pad2(s)} 秒`;
}

export function copyToClipboard(text) {
  if (navigator.clipboard && window.isSecureContext) {
    return navigator.clipboard.writeText(text).catch(() => legacyCopy(text));
  }
  return Promise.resolve(legacyCopy(text));
}
function legacyCopy(text) {
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.position = 'fixed';
  ta.style.left = '-9999px';
  ta.style.top = '0';
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try { ok = document.execCommand('copy'); } catch { ok = false; }
  ta.remove();
  if (!ok) throw new Error('复制失败，请手动选择文本复制');
}

export function debounce(fn, wait = 300) {
  let t = null;
  const wrapped = (...args) => {
    clearTimeout(t);
    t = setTimeout(() => { t = null; fn(...args); }, wait);
  };
  wrapped.cancel = () => { clearTimeout(t); t = null; };
  wrapped.flush = (...args) => { clearTimeout(t); t = null; fn(...args); };
  return wrapped;
}

export function truncate(text, max = 80) {
  const s = String(text ?? '');
  return s.length > max ? s.slice(0, max - 1) + '…' : s;
}

/** 从 ID（如 2025/ruoyi、2023/OceanBase 介绍）中取末段作为标题兜底 */
export function idLeaf(id) { return String(id || '').split('/').filter(Boolean).pop() || String(id || ''); }

/* ------------------------------------------------------------------ */
/* 通用小组件                                                           */
/* ------------------------------------------------------------------ */

export function badge(text, tone = 'neutral', { dot = false, title = '' } = {}) {
  return h('span', { class: `badge badge-${tone}`, attrs: title ? { title } : {} },
    dot ? h('span', { class: 'badge-dot', attrs: { 'aria-hidden': 'true' } }) : null,
    text);
}

export const ARTICLE_STATUS = {
  PUBLISHED: { label: '已发布', tone: 'green' },
  DRAFT: { label: '草稿', tone: 'amber' },
};

export function articleStatusBadge(status) {
  const meta = ARTICLE_STATUS[status] || { label: status || '未知', tone: 'neutral' };
  return badge(meta.label, meta.tone, { dot: true });
}

export const JOB_TYPE = {
  PUBLISH: '正式发布',
  FAST_PUBLISH: '快速发布',
  DRY_RUN: '隔离预演',
  VERIFY: '版本核验',
};
export const JOB_STATUS = {
  QUEUED: { label: '排队中', tone: 'blue' },
  RUNNING: { label: '运行中', tone: 'blue' },
  SUCCESS: { label: '成功', tone: 'green' },
  FAILED: { label: '失败', tone: 'red' },
  CANCELLED: { label: '已取消', tone: 'neutral' },
};

export function jobStatusBadge(status) {
  const meta = JOB_STATUS[status] || { label: status || '未知', tone: 'neutral' };
  return badge(meta.label, meta.tone, { dot: true });
}

export const ISSUE_SEVERITY = {
  ERROR: { label: '错误', tone: 'red' },
  WARNING: { label: '警告', tone: 'amber' },
  INFO: { label: '信息', tone: 'blue' },
};

export function spinner(size = 'sm', label = '加载中') {
  return h('span', { class: `spinner spinner-${size}`, attrs: { role: 'status', 'aria-label': label } });
}

export function skeletonLine(width = '100%', height = 12) {
  return h('span', { class: 'skeleton-line', style: { width, height: `${height}px` }, attrs: { 'aria-hidden': 'true' } });
}

export function emptyState({ iconName = 'inbox', title, description = '', action = null, compact = false }) {
  return h('div', { class: `empty-state${compact ? ' is-compact' : ''}` },
    h('span', { class: 'empty-icon' }, icon(iconName, compact ? 22 : 28)),
    h('p', { class: 'empty-title' }, title),
    description ? h('p', { class: 'empty-desc' }, description) : null,
    action || null);
}

export function errorState(message, onRetry) {
  return h('div', { class: 'error-state', attrs: { role: 'alert' } },
    h('span', { class: 'error-state-icon' }, icon('alert', 24)),
    h('div', { class: 'error-state-body' },
      h('p', { class: 'error-state-title' }, '内容加载失败'),
      h('p', { class: 'error-state-msg' }, message || '请求未成功，请稍后重试。')),
    onRetry ? h('button', { class: 'btn btn-secondary', type: 'button', on: { click: onRetry } }, icon('refresh', 16), '重试') : null);
}

export function pageHeader({ eyebrow = '', title, description = '', actions = null, back = null }) {
  return h('header', { class: 'page-header' },
    back ? h('a', { class: 'back-link', href: back.href, on: { click: back.onClick } }, icon('chevronLeft', 15), back.label || '返回') : null,
    h('div', { class: 'page-header-row' },
      h('div', { class: 'page-header-copy' },
        eyebrow ? h('p', { class: 'page-eyebrow' }, eyebrow) : null,
        h('h1', { class: 'page-title' }, title),
        description ? h('p', { class: 'page-desc' }, description) : null),
      actions ? h('div', { class: 'page-actions' }, actions) : null));
}

export function sectionHeading(title, { count = null, description = '', actions = null, level = 2 } = {}) {
  return h('div', { class: 'section-heading' },
    h('div', { class: 'section-heading-copy' },
      h(`h${level}`, { class: 'section-title' }, title,
        count !== null && count !== undefined ? h('span', { class: 'section-count' }, String(count)) : null),
      description ? h('p', { class: 'section-desc' }, description) : null),
    actions ? h('div', { class: 'section-actions' }, actions) : null);
}

/* ------------------------------------------------------------------ */
/* Toast                                                               */
/* ------------------------------------------------------------------ */

let toastSeq = 0;
export function toast(message, { type = 'info', duration = 3600 } = {}) {
  const root = document.getElementById('toast-root');
  if (!root) return;
  const id = `toast-${++toastSeq}`;
  const iconName = type === 'success' ? 'check' : type === 'error' ? 'alert' : type === 'warning' ? 'alert' : 'info';
  const el = h('div', { class: `toast toast-${type}`, attrs: { id, role: type === 'error' ? 'alert' : 'status' } },
    h('span', { class: 'toast-icon' }, icon(iconName, 17)),
    h('span', { class: 'toast-msg' }, message),
    h('button', { class: 'toast-close', type: 'button', attrs: { 'aria-label': '关闭提示' }, on: { click: () => dismiss() } }, icon('x', 14)));
  let timer = null;
  const dismiss = () => {
    if (!el.isConnected) return;
    clearTimeout(timer);
    el.classList.add('is-leaving');
    setTimeout(() => el.remove(), 180);
  };
  root.appendChild(el);
  // 最多同时保留 4 条
  while (root.children.length > 4) root.firstElementChild?.remove();
  timer = setTimeout(dismiss, Math.max(1800, duration));
  return dismiss;
}

/* ------------------------------------------------------------------ */
/* 原生 <dialog> 封装：确认框 / 抽屉 / 自定义内容                           */
/* ------------------------------------------------------------------ */

const FOCUSABLE = 'a[href], button:not([disabled]), textarea:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), [tabindex]:not([tabindex="-1"])';

/**
 * 打开一个模态框。返回 { dialog, close }。
 * options: { className, labelledBy, onClose, initialFocus }
 */
export function openDialog({ className = '', label = '', content = null, onClose = null, closeOnBackdrop = true, initialFocus = null }) {
  const root = document.getElementById('dialog-root');
  const titleId = `dlg-title-${Math.random().toString(36).slice(2, 8)}`;
  const body = h('div', { class: 'dialog-body' });
  const closeBtn = h('button', { class: 'dialog-close', type: 'button', attrs: { 'aria-label': '关闭' }, on: { click: () => close() } }, icon('x', 18));
  const dialog = h('dialog', { class: `dialog ${className}`.trim(), attrs: { 'aria-labelledby': titleId } },
    closeBtn,
    body);
  let closed = false;
  const close = (result) => {
    if (closed) return;
    closed = true;
    if (typeof onClose === 'function') {
      try { onClose(result); } catch (err) { console.error(err); }
    }
    try { dialog.close(); } catch { /* noop */ }
    dialog.remove();
  };
  dialog.addEventListener('cancel', (e) => { e.preventDefault(); close(); });
  dialog.addEventListener('click', (e) => {
    if (e.target === dialog && closeOnBackdrop) close();
    // 点击 dialog 外部（backdrop 区域）
    if (e.target === dialog && !closeOnBackdrop) e.stopPropagation();
  });
  dialog._titleId = titleId;
  if (content) body.appendChild(content);
  root.appendChild(dialog);
  try { dialog.showModal(); } catch { dialog.setAttribute('open', ''); }
  document.body.classList.add('has-dialog');
  dialog.addEventListener('close', () => { document.body.classList.remove('has-dialog'); });
  if (initialFocus) {
    requestAnimationFrame(() => { try { (typeof initialFocus === 'string' ? dialog.querySelector(initialFocus) : initialFocus)?.focus(); } catch { /* noop */ } });
  }
  return { dialog, body, close, titleId };
}

export function dialogHeader(title, { subtitle = '', iconName = '', iconTone = 'green' } = {}) {
  return h('div', { class: 'dialog-head' },
    iconName ? h('span', { class: `dialog-head-icon tone-${iconTone}` }, icon(iconName, 20)) : null,
    h('div', null,
      h('h2', { class: 'dialog-title' }, title),
      subtitle ? h('p', { class: 'dialog-subtitle' }, subtitle) : null));
}

/** 自定义确认对话框 → Promise<boolean> */
export function confirmDialog({
  title = '确认操作',
  message = '',
  detail = null,
  confirmText = '确认',
  cancelText = '取消',
  tone = 'primary', // primary | danger | warning
  iconName = 'alert',
} = {}) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      resolve(value);
    };
    const cancelBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, cancelText);
    const okBtn = h('button', { class: `btn ${tone === 'danger' ? 'btn-danger' : tone === 'warning' ? 'btn-warning' : 'btn-primary'}`, type: 'button' }, confirmText);
    const { dialog, body, close, titleId } = openDialog({
      className: 'dialog-sm confirm-dialog',
      closeOnBackdrop: false,
      onClose: () => finish(false),
      initialFocus: cancelBtn,
    });
    dialog.setAttribute('aria-labelledby', titleId);
    const msgLines = Array.isArray(message) ? message : [message];
    mount(body,
      h('div', { class: 'confirm-head' },
        h('span', { class: `confirm-icon tone-${tone === 'primary' ? 'green' : tone}` }, icon(iconName, 22)),
        h('h2', { class: 'dialog-title', attrs: { id: titleId } }, title)),
      msgLines.filter(Boolean).map((line) => h('p', { class: 'confirm-msg' }, line)),
      detail || null,
      h('div', { class: 'dialog-actions' },
        cancelBtn,
        okBtn));
    cancelBtn.addEventListener('click', () => { finish(false); close(); });
    okBtn.addEventListener('click', () => { finish(true); close(); });
    okBtn.focus();
  });
}

/* ------------------------------------------------------------------ */
/* 抽屉                                                                 */
/* ------------------------------------------------------------------ */

/** 右侧抽屉（DOM 结构基于 <dialog>，移动端为底部整宽）。返回 { close, dialog } */
export function openDrawer({ content, onClose = null, className = '', label = '' }) {
  let settled = false;
  const { dialog, body, close } = openDialog({
    className: `drawer ${className}`.trim(),
    onClose: () => { if (!settled) { settled = true; if (typeof onClose === 'function') onClose(); } },
  });
  dialog.setAttribute('aria-label', label || '详情');
  // Most callers open the dialog first and mount their content into `body`
  // afterwards (image picker, upload dialog, confirms…). Only append when a
  // caller actually passes ready-made content.
  if (content != null) {
    body.appendChild(content);
  }
  return { dialog, close };
}

/* ------------------------------------------------------------------ */
/* 其他小工具                                                           */
/* ------------------------------------------------------------------ */

/** 设置按钮 busy 状态，返回恢复函数 */
export function setBusy(btn, busy, busyText = null) {
  if (!btn) return () => {};
  const original = btn.innerHTML;
  const originalDisabled = btn.disabled;
  if (busy) {
    btn.disabled = true;
    btn.classList.add('is-busy');
    btn.setAttribute('aria-busy', 'true');
    btn.replaceChildren(spinner('xs', '处理中'), document.createTextNode(busyText || '处理中…'));
  } else {
    btn.disabled = originalDisabled;
    btn.classList.remove('is-busy');
    btn.removeAttribute('aria-busy');
    btn.innerHTML = original;
  }
  return () => {
    btn.disabled = false;
    btn.classList.remove('is-busy');
    btn.removeAttribute('aria-busy');
    btn.innerHTML = original;
  };
}

/** 给按钮加 loading 的轻量封装 */
export function withButtonBusy(btn, fn, busyText) {
  let restore = null;
  const start = () => {
    if (btn) {
      btn.disabled = true;
      btn.classList.add('is-busy');
      btn.setAttribute('aria-busy', 'true');
      if (busyText) {
        btn.dataset.originalHtml = btn.dataset.originalHtml || btn.innerHTML;
        btn.replaceChildren(spinner('xs', '处理中'), document.createTextNode(busyText));
      }
    }
  };
  const end = () => {
    if (btn) {
      btn.disabled = false;
      btn.classList.remove('is-busy');
      btn.removeAttribute('aria-busy');
      if (btn.dataset.originalHtml) {
        btn.innerHTML = btn.dataset.originalHtml;
        delete btn.dataset.originalHtml;
      }
    }
  };
  return Promise.resolve().then(async () => {
    start();
    try { return await fn(); } finally { end(); }
  }).catch((err) => {
    if (btn) {
      btn.disabled = false;
      btn.classList.remove('is-busy');
      btn.removeAttribute('aria-busy');
      if (btn.dataset.originalHtml) {
        btn.innerHTML = btn.dataset.originalHtml;
        delete btn.dataset.originalHtml;
      }
    }
    throw err;
  });
}

/** 表单字段错误提示：field 内 [data-error-for] 容器 */
export function setFieldError(form, name, message) {
  const el = form.querySelector(`[data-error-for="${name}"]`);
  if (el) {
    el.textContent = message || '';
    el.hidden = !message;
  }
  const input = form.elements?.[name];
  if (input && input.setAttribute) {
    if (message) input.setAttribute('aria-invalid', 'true');
    else input.removeAttribute('aria-invalid');
  }
}

/** 显示表单顶部错误摘要 */
export function showFormAlert(container, message) {
  let alert = container.querySelector(':scope > .form-alert');
  if (!message) { alert?.remove(); return; }
  if (!alert) {
    alert = h('div', { class: 'form-alert', attrs: { role: 'alert' } }, icon('alert', 17), h('span', { class: 'form-alert-text' }));
    container.prepend(alert);
  }
  alert.querySelector('.form-alert-text').textContent = message;
}

/** 状态色映射：git 状态徽标 */
export function gitStatusBadge(status) {
  if (!status) return null;
  const map = { 'M': ['修改', 'amber'], '??': ['新增', 'green'], 'A': ['新增', 'green'], 'D': ['删除', 'red'], 'R': ['重命名', 'blue'], 'MM': ['修改', 'amber'], 'AM': ['新增', 'green'] };
  const [label, tone] = map[status] || [status, 'neutral'];
  return badge(label, tone);
}

export function changeKindLabel(kind) {
  return ({ article: '文章', moment: '说说', image: '图片', other: '其他' })[kind] || '其他';
}

export function changeKindTone(kind) {
  return ({ article: 'green', moment: 'amber', image: 'blue', other: 'neutral' })[kind] || 'neutral';
}
