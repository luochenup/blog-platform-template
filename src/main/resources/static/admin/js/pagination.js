/**
 * pagination.js — 分页控件。
 * buildPagination({ page, size, total, onChange }) → 元素
 */
import { h, icon, formatNumber } from './ui.js';

function pageList(page, totalPages) {
  // 最多 7 个位置：1 … 4 5 6 … 12
  if (totalPages <= 7) return Array.from({ length: totalPages }, (_, i) => i + 1);
  const pages = [];
  if (page <= 4) {
    pages.push(1, 2, 3, 4, 5, '…', totalPages);
  } else if (page >= totalPages - 3) {
    pages.push(1, '…', totalPages - 4, totalPages - 3, totalPages - 2, totalPages - 1, totalPages);
  } else {
    pages.push(1, '…', page - 1, page, page + 1, '…', totalPages);
  }
  return pages;
}

export function buildPagination({ page = 1, size = 10, total = 0, onChange, itemLabel = '条' } = {}) {
  const totalPages = Math.max(1, Math.ceil((Number(total) || 0) / (Number(size) || 1)));
  const safePage = Math.min(Math.max(1, Number(page) || 1), totalPages);
  const from = total > 0 ? (safePage - 1) * size + 1 : 0;
  const to = Math.min(total, safePage * size);

  const go = (p) => {
    if (p < 1 || p > totalPages || p === safePage) return;
    onChange?.(p);
  };

  const controls = h('nav', { class: 'pagination-controls', attrs: { 'aria-label': '分页' } },
    h('button', { class: 'page-btn page-nav', type: 'button', disabled: safePage <= 1, attrs: { 'aria-label': '上一页' }, on: { click: () => go(safePage - 1) } }, icon('chevronLeft', 14)),
    pageList(safePage, totalPages).map((p) => p === '…'
      ? h('span', { class: 'page-ellipsis', attrs: { 'aria-hidden': 'true' } }, '…')
      : h('button', {
        class: 'page-btn', type: 'button',
        attrs: { 'aria-current': p === safePage ? 'page' : null, 'aria-label': `第 ${p} 页` },
        on: { click: () => go(p) },
      }, String(p))),
    h('button', { class: 'page-btn page-nav', type: 'button', disabled: safePage >= totalPages, attrs: { 'aria-label': '下一页' }, on: { click: () => go(safePage + 1) } }, icon('chevronRight', 14)));

  return h('div', { class: 'pagination' },
    h('span', { class: 'pagination-info' }, total > 0
      ? `第 ${formatNumber(from)}–${formatNumber(to)} ${itemLabel}，共 ${formatNumber(total)} ${itemLabel}`
      : `共 0 ${itemLabel}`),
    controls);
}
