/**
 * image-picker.js — 图床选择器（供文章编辑器选择封面图 URL）。
 * openImagePicker({ currentUrl }) → Promise<string | null>
 */
import * as api from './api.js';
import { h, icon, openDialog, dialogHeader, debounce } from './ui.js';

export function openImagePicker({ currentUrl = null } = {}) {
  return new Promise((resolve) => {
    let settled = false;
    let seq = 0;
    let page = 1;
    let q = '';
    let total = 0;
    let items = [];
    let selected = null;
    const size = 18;

    const { dialog, body, close, titleId } = openDialog({
      className: 'dialog-lg picker-dialog',
      onClose: () => { if (!settled) { settled = true; resolve(null); } },
    });

    function finish(url) {
      if (settled) return;
      settled = true;
      resolve(url || null);
      close();
    }

    const header = dialogHeader('从图床选择图片', { subtitle: '点选一张图片，把它用作文章封面。', iconName: 'image' });
    header.querySelector('.dialog-title')?.setAttribute('id', titleId);

    const searchInput = h('input', {
      class: 'input', type: 'search', placeholder: '搜索文件名或路径…',
      attrs: { 'aria-label': '搜索图床图片', autocomplete: 'off', spellcheck: 'false' },
    });
    const grid = h('div', { class: 'picker-grid', attrs: { 'aria-busy': 'true' } });
    const footerInfo = h('span', { class: 'picker-selected' }, '尚未选择图片');
    const prevBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('chevronLeft', 14), '上一页');
    const nextBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, '下一页', icon('chevronRight', 14));
    const chooseBtn = h('button', { class: 'btn btn-primary btn-sm', type: 'button', disabled: true }, icon('check', 15), '使用所选图片');

    const searchRow = h('div', { class: 'picker-search-row' },
      h('div', { class: 'search-box', style: { maxWidth: 'none' } },
        h('span', { class: 'search-icon' }, icon('search', 15)), searchInput),
      h('span', { class: 'hint-inline' }, '仅显示最近上传的图片'));

    body.append(header, searchRow, grid,
      h('div', { class: 'picker-foot' },
        footerInfo,
        h('div', { class: 'flex-row', style: { gap: '8px' } }, prevBtn, nextBtn, chooseBtn)));

    function setSelected(item) {
      selected = item;
      if (item) {
        footerInfo.textContent = `已选择：${item.name}`;
        chooseBtn.disabled = false;
      } else {
        footerInfo.textContent = '尚未选择图片';
        chooseBtn.disabled = true;
      }
      for (const btn of grid.querySelectorAll('.picker-item')) {
        const on = item && btn.dataset.path === item.path;
        btn.setAttribute('aria-pressed', on ? 'true' : 'false');
      }
    }

    function renderGrid() {
      grid.setAttribute('aria-busy', 'false');
      if (!items.length) {
        grid.replaceChildren(h('div', { class: 'picker-empty' },
          h('div', null, q ? '没有找到匹配的图片。' : '图床里还没有图片。'),
          h('p', { class: 'hint-inline', style: { marginTop: '6px' } }, q ? '试试换个关键词。' : '可以先到「图床」页面上传图片，再回来选择。')));
        return;
      }
      grid.replaceChildren(...items.map((item) => {
        const btn = h('button', {
          class: 'picker-item', type: 'button', dataset: { path: item.path },
          attrs: { 'aria-pressed': selected && selected.path === item.path ? 'true' : 'false', title: item.path },
          on: {
            click: () => setSelected(item),
            dblclick: () => finish(item.url),
          },
        },
        h('img', {
          class: 'picker-item-thumb', src: api.rawImageUrl(item.path), alt: item.name || item.path,
          loading: 'lazy', decoding: 'async',
          on: { error: (e) => { e.currentTarget.style.visibility = 'hidden'; } },
        }),
        h('span', { class: 'picker-item-name' }, item.name || item.path),
        h('span', { class: 'picker-item-check', attrs: { 'aria-hidden': 'true' } }, icon('check', 12)));
        return btn;
      }));
      // 重新应用选中态（翻页后）
      setSelected(selected);
    }

    function renderFooter() {
      const totalPages = Math.max(1, Math.ceil(total / size));
      prevBtn.disabled = page <= 1;
      nextBtn.disabled = page >= totalPages;
      if (page === 1 && totalPages === 1) {
        prevBtn.hidden = true;
        nextBtn.hidden = true;
      } else {
        prevBtn.hidden = false;
        nextBtn.hidden = false;
      }
    }

    async function load() {
      const mySeq = ++seq;
      grid.setAttribute('aria-busy', 'true');
      grid.replaceChildren(...Array.from({ length: 6 }, () => h('div', { class: 'picker-item', style: { aspectRatio: '4 / 3', opacity: 0.5 } })));
      try {
        const res = await api.getImages({ q: q.trim() || undefined, page, size, sort: 'modified_desc' });
        if (mySeq !== seq || settled) return;
        items = Array.isArray(res?.items) ? res.items : [];
        total = Number(res?.total) || 0;
        renderGrid();
        renderFooter();
      } catch (err) {
        if (mySeq !== seq || settled) return;
        grid.setAttribute('aria-busy', 'false');
        grid.replaceChildren(h('div', { class: 'picker-empty' },
          h('div', null, err?.message || '图片加载失败'),
          h('button', { class: 'btn btn-secondary btn-sm', type: 'button', style: { marginTop: '10px' }, on: { click: () => load() } }, icon('refresh', 14), '重试')));
      }
    }

    const debouncedSearch = debounce(() => {
      q = searchInput.value;
      page = 1;
      setSelected(null);
      load();
    }, 280);
    searchInput.addEventListener('input', debouncedSearch);
    searchInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { e.preventDefault(); debouncedSearch.cancel(); debouncedSearch.flush(); }
    });
    prevBtn.addEventListener('click', () => { if (page > 1) { page -= 1; setSelected(null); load(); } });
    nextBtn.addEventListener('click', () => {
      if (page < Math.ceil(total / size)) { page += 1; setSelected(null); load(); }
    });
    chooseBtn.addEventListener('click', () => { if (selected) finish(selected.url); });

    load();
    requestAnimationFrame(() => searchInput.focus());
  });
}
