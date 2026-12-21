/**
 * views/images.js — 图床：统计、搜索/筛选/排序/分页、上传（多选 + 拖拽 + 进度）、
 * 网格卡片、详情抽屉（复制 Markdown/URL、引用列表、查看原图）、删除（409 → force 重试）。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, debounce, formatBytes, formatDateTime,
  relativeTime, emptyState, openDialog, openDrawer, confirmDialog, copyToClipboard, dialogHeader,
  truncate, formatNumber, setFieldError,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { replaceQuery } from '../router.js';
import { contentEl } from '../shell.js';
import { refreshPending } from '../pending.js';

const PAGE_SIZE = 24;
const FILTERS = [
  { key: 'all', label: '全部' },
  { key: 'unused', label: '未被引用' },
  { key: 'referenced', label: '已引用' },
  { key: 'new', label: '待同步' },
];
const SORTS = [
  { key: 'modified_desc', label: '最近更新' },
  { key: 'name_asc', label: '文件名 A → Z' },
  { key: 'size_desc', label: '体积最大' },
];
const ACCEPT_EXT = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'avif'];
const MAX_FILE = 50 * 1024 * 1024;

function isNewImage(item) {
  const s = item?.gitStatus;
  return s === '??' || s === 'A' || (typeof s === 'string' && s.includes('??'));
}
function fileExt(name) {
  const m = String(name || '').toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1] : '';
}
function splitImageName(name) {
  const text = String(name || '');
  const dot = text.lastIndexOf('.');
  if (dot <= 0 || dot === text.length - 1) return { stem: text, suffix: '' };
  return { stem: text.slice(0, dot), suffix: text.slice(dot) };
}
/** 引用文件 → 后台文章/草稿编辑链接（若可映射） */
function referenceLink(ref) {
  const s = String(ref || '');
  let m = s.match(/^content\/posts\/(.+)\.md$/);
  if (m) return `/admin/articles/edit?key=${encodeURIComponent(m[1])}`;
  m = s.match(/^(?:\.blog-platform\/)?drafts\/(.+)\.md$/);
  if (m) return `/admin/drafts/edit?key=${encodeURIComponent(m[1])}`;
  m = s.match(/^content\/novel\/(.+)\.md$/);
  if (m) return `/admin/moments/edit?key=${encodeURIComponent(m[1])}`;
  return null;
}

export async function renderImages(ctx) {
  const q0 = ctx.query || {};
  const state = {
    q: typeof q0.q === 'string' ? q0.q : '',
    filter: FILTERS.some((f) => f.key === q0.filter) ? q0.filter : 'all',
    sort: SORTS.some((s) => s.key === q0.sort) ? q0.sort : 'modified_desc',
    page: Math.max(1, Number.parseInt(q0.page, 10) || 1),
  };
  let items = [];
  let total = 0;
  let stats = null;
  let folders = [];
  let seq = 0;
  let disposed = false;
  let currentDrawer = null;
  const cleanups = [];

  /* ---------- 页面骨架 ---------- */
  const head = pageHeader({
    eyebrow: 'Library · 图床',
    title: '图床',
    description: '文章与站点用到的图片都在这里。上传、复制引用，或清理不再需要的素材。',
    actions: h('button', { class: 'btn btn-primary', type: 'button', dataset: { action: 'open-upload' } }, icon('upload', 16), '上传图片'),
  });

  const statsRegion = h('div', { class: 'stat-strip', dataset: { region: 'image-stats' }, attrs: { 'aria-label': '图床统计' } });
  const tabsEl = h('div', { class: 'segmented', attrs: { role: 'tablist', 'aria-label': '图片引用筛选' } });
  const searchInput = h('input', {
    class: 'input', type: 'search', id: 'image-search', placeholder: '搜索文件名或路径…',
    value: state.q, attrs: { 'aria-label': '搜索图床', autocomplete: 'off', spellcheck: 'false' },
  });
  const clearSearchBtn = h('button', { class: 'search-clear', type: 'button', attrs: { 'aria-label': '清除搜索', hidden: !state.q } }, icon('x', 13));
  const sortSelect = h('select', { class: 'select filter-select', attrs: { 'aria-label': '图片排序方式' } },
    SORTS.map((s) => h('option', { value: s.key, selected: s.key === state.sort }, s.label)));
  const resultMeta = h('span', { class: 'result-meta', attrs: { 'aria-live': 'polite' } });
  const gridRegion = h('div', { class: 'images-grid-region', dataset: { region: 'image-grid' } });
  const pagerRegion = h('div', { class: 'images-pager-region' });
  const toolbarNote = h('div', { class: 'upload-zone images-upload-zone' },
    h('span', { class: 'upload-zone-icon' }, icon('uploadCloud', 19)),
    h('div', { class: 'upload-zone-text' },
      h('div', { class: 'upload-zone-title' }, '把图片拖到这里，或点击上传'),
      h('div', { class: 'upload-zone-desc' }, `支持 JPG / PNG / GIF / WebP / AVIF，单张不超过 50 MB · 也可把文件拖到本区域`)),
    h('div', { class: 'upload-zone-controls' },
      h('button', { class: 'btn btn-secondary', type: 'button', dataset: { action: 'open-upload' } }, icon('imagePlus', 16), '选择图片…')));

  const page = h('div', { class: 'page images-page' },
    head,
    statsRegion,
    h('section', { class: 'images-upload-panel', attrs: { 'aria-label': '上传图片' } }, toolbarNote),
    h('section', { class: 'card images-library-card', attrs: { 'aria-label': '图床图片列表' } },
      h('div', { class: 'images-library-controls' },
        h('div', { class: 'filter-bar images-filter-bar' },
          h('div', { class: 'images-filter-tabs' }, tabsEl),
          h('div', { class: 'search-box images-search' }, h('span', { class: 'search-icon' }, icon('search', 15)), searchInput, clearSearchBtn),
          sortSelect),
        h('div', { class: 'toolbar images-result-bar' },
          resultMeta,
          h('span', { class: 'hint-inline images-result-hint' }, icon('info', 12), '点击缩略图查看详情；Markdown 与链接可一键复制'))),
      gridRegion,
      pagerRegion),
    h('p', { class: 'images-footnote' }, icon('info', 14),
      h('span', null, '开启独立图床 Git 同步后，上传、重命名与删除会提交并推送对应图片；删除的图片会移入回收站备份，若仍被文章或配置引用会先提示引用列表再确认是否强制删除。')));

  mount(contentEl(), page);

  /* ---------- 弹窗 / 抽屉相关 ---------- */
  function closeDrawer() {
    if (currentDrawer) { try { currentDrawer.close(); } catch { /* noop */ } currentDrawer = null; }
  }
  cleanups.push(closeDrawer);

  /* ---------- 列表加载 ---------- */
  async function load({ keepDrawer = false } = {}) {
    const mySeq = ++seq;
    if (!keepDrawer) closeDrawer();
    mount(gridRegion, h('div', { class: 'image-grid', attrs: { 'aria-busy': 'true', 'aria-label': '正在加载图片' } },
      Array.from({ length: 8 }, () => h('div', { class: 'image-card is-loading' },
        h('div', { class: 'skeleton-line image-card-skeleton-thumb' }),
        h('div', { class: 'image-card-body' }, h('span', { class: 'skeleton-line', style: { width: '72%', height: '11px' } }), h('span', { class: 'skeleton-line', style: { width: '48%', height: '10px' } }))))));
    mount(pagerRegion);
    try {
      const params = { filter: state.filter, page: state.page, size: PAGE_SIZE, sort: state.sort };
      if (state.q.trim()) params.q = state.q.trim();
      const res = await api.getImages(params);
      if (disposed || mySeq !== seq) return;
      items = Array.isArray(res?.items) ? res.items : [];
      total = Number(res?.total) || 0;
      stats = res?.stats || stats;
      folders = Array.isArray(res?.folders) ? res.folders : folders;
      const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
      if (state.page > totalPages && total > 0) { state.page = totalPages; applyQuery(); return load(); }
      renderStats();
      renderTabs();
      renderGrid();
      renderPager();
    } catch (err) {
      if (disposed || mySeq !== seq) return;
      mount(gridRegion, h('div', { class: 'images-grid-error' }, errorState(err?.message || '图床加载失败。', () => load())));
    }
  }

  function applyQuery() {
    replaceQuery({
      q: state.q.trim(),
      filter: state.filter === 'all' ? '' : state.filter,
      sort: state.sort === 'modified_desc' ? '' : state.sort,
      page: state.page > 1 ? state.page : '',
    });
  }

  function renderStats() {
    const s = stats || {};
    const tiles = [
      { iconName: 'image', tone: 'pine', label: '全部图片', value: formatNumber(s.total ?? 0), note: `占用 ${formatBytes(s.totalBytes ?? 0)}` },
      { iconName: 'link', tone: 'blue', label: '已引用', value: formatNumber(s.referenced ?? 0), note: '被文章或配置使用' },
      { iconName: 'layers', tone: 'amber', label: '未被引用', value: formatNumber(s.unused ?? 0), note: `可释放 ${formatBytes(s.unusedBytes ?? 0)}` },
      { iconName: 'imagePlus', tone: 'pine', label: '待同步', value: formatNumber(s.newCount ?? 0), note: '尚未推送到 GitHub 图床' },
    ];
    mount(statsRegion, tiles.map((t) => h('div', { class: 'stat-tile' },
      h('span', { class: `stat-tile-icon tone-${t.tone}` }, icon(t.iconName, 16)),
      h('div', { class: 'stat-tile-body' },
        h('div', { class: 'stat-tile-label' }, t.label),
        h('div', { class: 'stat-tile-value' }, t.value),
        h('div', { class: 'stat-tile-note' }, t.note)))));
  }

  function renderTabs() {
    const s = stats || {};
    const countFor = { all: s.total, unused: s.unused, referenced: s.referenced, new: s.newCount };
    mount(tabsEl, FILTERS.map((f) => {
      const count = countFor[f.key];
      return h('button', {
        class: 'seg-tab', type: 'button', attrs: { role: 'tab', 'aria-selected': state.filter === f.key ? 'true' : 'false' },
        on: { click: () => setFilter({ filter: f.key, page: 1 }) },
      }, f.label, count !== undefined && count !== null ? h('span', { class: 'seg-count' }, String(count)) : null);
    }));
  }

  function renderPager() {
    mount(pagerRegion, total > 0 ? h('div', { class: 'images-pager' }, buildPagination({
      page: state.page, size: PAGE_SIZE, total, itemLabel: '张',
      onChange: (p) => { state.page = p; applyQuery(); load(); window.scrollTo({ top: 0, behavior: 'smooth' }); },
    })) : null);
  }

  function renderGrid() {
    if (stats) resultMeta.textContent = `共 ${formatNumber(total)} 张图片`;
    if (!items.length) {
      const filtered = Boolean(state.q.trim() || state.filter !== 'all');
      mount(gridRegion, emptyState({
        iconName: filtered ? 'search' : 'image',
        title: filtered ? '没有符合条件的图片' : '图床还是空的',
        description: filtered ? '换个关键词或筛选条件试试，也可以清除筛选查看全部图片。' : '把文章用到的图片上传到这里，之后可以在编辑器里一键选用与复制引用。',
        action: filtered
          ? h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => resetFilters() } }, icon('refresh', 15), '清除筛选')
          : h('button', { class: 'btn btn-primary', type: 'button', on: { click: () => openUploadDialog() } }, icon('upload', 16), '上传第一张图片'),
      }));
      return;
    }
    mount(gridRegion, h('div', { class: 'image-grid' }, items.map(renderImageCard)));
  }

  function renderImageCard(item) {
    const raw = api.rawImageUrl(item.path);
    const isNew = isNewImage(item);
    const badgeLine = h('span', { class: 'image-badges' },
      h('span', null, isNew ? h('span', { class: 'image-badge-new' }, '新上传 · 待同步') : null),
      h('span', null, item.unused ? h('span', { class: 'badge badge-amber' }, '未引用') : null));
    const img = h('img', {
      src: raw, alt: item.name || item.path, loading: 'lazy', decoding: 'async',
      on: { error: (e) => {
        const holder = e.currentTarget.parentElement;
        e.currentTarget.remove();
        if (holder && !holder.querySelector('.image-thumb-fallback')) holder.appendChild(h('span', { class: 'image-thumb-fallback' }, icon('imageOff', 30)));
      } },
    });
    const thumbBtn = h('button', { class: 'image-thumb-btn', type: 'button', attrs: { 'aria-label': `查看图片详情：${item.name || item.path}` }, on: { click: () => openItemDrawer(item) } },
      img, badgeLine);

    const copyMdBtn = h('button', {
      class: 'icon-btn icon-btn-sm', type: 'button', attrs: { 'aria-label': `复制 ${item.name || '图片'} 的 Markdown 引用`, title: '复制 Markdown 引用' },
      on: { click: async (e) => { e.stopPropagation(); await copyWithToast(item.markdown || `![${item.name}]( ${item.url} )`.replace('( ', '(').replace(' )', ')'), '已复制 Markdown 引用'); } },
    }, icon('copy', 14));
    const copyUrlBtn = h('button', {
      class: 'icon-btn icon-btn-sm', type: 'button', attrs: { 'aria-label': `复制 ${item.name || '图片'} 的链接`, title: '复制图片链接' },
      on: { click: async (e) => { e.stopPropagation(); await copyWithToast(item.url || raw, '已复制图片链接'); } },
    }, icon('link', 14));
    const renameBtn = h('button', {
      class: 'icon-btn icon-btn-sm', type: 'button', attrs: { 'aria-label': `编辑图片名称：${item.name || item.path}`, title: '编辑图片名称' },
      on: { click: (e) => { e.stopPropagation(); openRenameDialog(item, { onDone: () => load() }); } },
    }, icon('edit', 14));
    const delBtn = h('button', {
      class: 'icon-btn icon-btn-sm is-danger', type: 'button', attrs: { 'aria-label': `删除图片：${item.name || item.path}`, title: '删除图片' },
      on: { click: async (e) => { e.stopPropagation(); const ok = await deleteFlow(item); if (ok) { await load(); } } },
    }, icon('trash', 14));

    return h('article', { class: 'image-card', dataset: { path: item.path } },
      thumbBtn,
      h('div', { class: 'image-card-body' },
        h('button', { class: 'image-name', type: 'button', attrs: { title: item.path }, on: { click: () => openItemDrawer(item) } }, item.name || item.path),
        h('div', { class: 'image-meta' },
          h('span', null, `${item.width || '?'} × ${item.height || '?'}`),
          h('span', { class: 'dot-sep' }, '·'),
          h('span', null, formatBytes(item.sizeBytes)),
          h('span', { class: 'dot-sep' }, '·'),
          h('span', null, (item.type || fileExt(item.name) || 'img').toUpperCase())),
        h('div', { class: 'image-foot' },
          h('span', { class: `image-ref ${item.unused ? 'is-unused' : 'is-used'}` },
            item.unused ? '未引用' : `引用 ${item.references ?? 0} 次`),
          h('div', { class: 'image-card-actions' }, renameBtn, copyMdBtn, copyUrlBtn, delBtn))));
  }

  function setFilter(patch) {
    Object.assign(state, patch);
    applyQuery();
    load();
  }

  async function resetFilters() {
    state.q = ''; searchInput.value = ''; clearSearchBtn.hidden = true;
    state.filter = 'all'; state.sort = 'modified_desc'; state.page = 1;
    sortSelect.value = 'modified_desc';
    applyQuery();
    await load();
  }

  /* ---------- 删除（409 → 强制删除确认） ---------- */
  async function deleteFlow(item, { onDone = null } = {}) {
    let result = null;
    try {
      result = await api.deleteImage(item.path, false);
    } catch (err) {
      if (err?.status === 409 && err?.code === 'IMAGE_IN_USE') {
        const details = err.details || {};
        const refCount = Number(details.references ?? item.references ?? 0);
        const refs = Array.isArray(details.referencedBy) ? details.referencedBy : (item.referencedBy || []);
        const ok = await confirmDialog({
          title: '这张图片仍在使用中',
          message: [`该图片仍被 ${refCount} 篇文章引用，确认强制删除？`, '强制删除后，这些文章或配置中的图片将无法显示。原文件会移入回收站备份。'],
          detail: refs.length ? h('div', { class: 'confirm-detail' },
            h('div', { class: 'detail-box' },
              h('p', { style: { fontWeight: 600, marginBottom: '4px', fontSize: '12px' } }, '引用位置'),
              h('ul', null, refs.slice(0, 8).map((r) => h('li', null, r))),
              refs.length > 8 ? h('p', { class: 'hint-inline', style: { marginTop: '4px' } }, `以及另外 ${refs.length - 8} 处引用`) : null)) : null,
          confirmText: '仍要强制删除',
          cancelText: '取消',
          tone: 'danger',
          iconName: 'alert',
        });
        if (!ok) return false;
        try {
          result = await api.deleteImage(item.path, true);
        } catch (err2) {
          toast(err2?.message || '强制删除失败，请稍后重试。', { type: 'error' });
          return false;
        }
      } else {
        toast(err?.message || '删除图片失败，请稍后重试。', { type: 'error' });
        return false;
      }
    }
    if (result?.synced === false) {
      toast(`图片已删除并移入回收站，但同步 GitHub 图床失败：${result?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5000 });
    } else {
      const commit = result?.commit ? `（${String(result.commit).slice(0, 7)}）` : '';
      toast(`图片已删除，已同步到 GitHub 图床${commit}，部署平台会按你的仓库配置更新。`, { type: 'success' });
    }
    refreshPending();
    if (typeof onDone === 'function') onDone();
    return true;
  }

  /* ---------- 详情抽屉 ---------- */
  function openItemDrawer(item) {
    closeDrawer();
    const raw = api.rawImageUrl(item.path);
    const openOriginal = item.url || raw;
    const isNew = isNewImage(item);

    const copyField = (label, value, toastMsg) => h('div', { class: 'detail-section' },
      h('div', { class: 'detail-label' }, h('span', null, label),
        h('button', {
          class: 'detail-copy-btn', type: 'button', attrs: { 'aria-label': `复制${label}`, title: `复制${label}` },
          on: { click: () => copyWithToast(value, toastMsg) },
        }, icon('copy', 14))),
      h('div', { class: 'detail-value' }, h('span', { class: 'grow' }, value)));

    const refs = Array.isArray(item.referencedBy) ? item.referencedBy : [];
    const refNodes = refs.length
      ? h('div', { class: 'ref-file-list' }, refs.map((ref) => {
        const href = referenceLink(ref);
        return h('div', { class: 'ref-file' },
          icon('article', 13),
          href ? h('a', { href }, ref) : h('span', null, ref));
      }))
      : h('p', { class: 'notice is-amber' }, icon('info', 14), '这张图片还没有被任何文章或配置引用，可以放心清理。');

    const delBtn = h('button', { class: 'btn btn-danger-ghost btn-sm', type: 'button' }, icon('trash', 14), '删除图片');
    delBtn.addEventListener('click', async () => {
      const ok = await deleteFlow(item, { onDone: () => { closeDrawer(); reloadAfterMutation(); } });
      if (ok) closeDrawer();
    });
    const renameBtn = h('button', { class: 'btn btn-soft btn-sm', type: 'button' }, icon('edit', 14), '编辑名称');
    renameBtn.addEventListener('click', () => openRenameDialog(item, {
      onDone: () => { closeDrawer(); reloadAfterMutation(); },
    }));

    const content = h('div', { class: 'drawer-inner' },
      h('div', { class: 'drawer-head' },
        h('div', { class: 'drawer-title-row' },
          h('h2', { class: 'drawer-title', attrs: { id: 'image-drawer-title' } }, item.name || item.path),
          isNew ? h('span', { class: 'badge badge-green' }, '待同步') : null,
          item.unused ? h('span', { class: 'badge badge-amber' }, '未引用') : h('span', { class: 'badge badge-green' }, `引用 ${item.references ?? 0} 次`)),
        h('p', { class: 'drawer-sub', attrs: { title: item.path } }, item.path)),
      h('div', { class: 'drawer-scroll' },
        h('div', { class: 'img-detail-preview' },
          h('img', {
            src: raw, alt: item.name || item.path,
            on: { click: () => window.open(openOriginal, '_blank', 'noopener,noreferrer'), error: (e) => { e.currentTarget.replaceWith(h('span', { class: 'hint-inline', style: { padding: '30px' } }, '无法预览这张图片')); } },
          })),
        h('div', { class: 'detail-section', style: { marginTop: '14px' } },
          h('div', { class: 'detail-attr-grid' },
            h('div', { class: 'detail-attr' }, h('div', { class: 'detail-attr-label' }, '尺寸'), h('div', { class: 'detail-attr-value' }, `${item.width || '?'} × ${item.height || '?'} px`)),
            h('div', { class: 'detail-attr' }, h('div', { class: 'detail-attr-label' }, '大小'), h('div', { class: 'detail-attr-value' }, formatBytes(item.sizeBytes))),
            h('div', { class: 'detail-attr' }, h('div', { class: 'detail-attr-label' }, '格式'), h('div', { class: 'detail-attr-value' }, (item.type || fileExt(item.name) || '—').toUpperCase())),
            h('div', { class: 'detail-attr' }, h('div', { class: 'detail-attr-label' }, '修改时间'), h('div', { class: 'detail-attr-value' }, formatDateTime(item.modifiedAt))))),
        copyField('图片 URL', item.url || raw, '已复制图片链接'),
        copyField('Markdown 引用', item.markdown || `![${item.name || '图片'}](${item.url || raw})`, '已复制 Markdown 引用'),
        h('div', { class: 'detail-section' },
          h('div', { class: 'detail-label' }, h('span', null, `引用文件 · ${refs.length}`),
            h('a', { class: 'link-btn', href: `/admin/health`, style: { fontSize: '11.5px' } }, '内容体检', icon('arrowRight', 12))),
          refNodes)),
      h('div', { class: 'drawer-foot' },
        h('div', { class: 'flex-row' },
          renameBtn,
          h('a', { class: 'btn btn-secondary btn-sm', href: openOriginal, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, icon('external', 14), '查看原图'),
          h('button', { class: 'btn btn-soft btn-sm', type: 'button', on: { click: () => copyWithToast(item.markdown || '', '已复制 Markdown 引用') } }, icon('copy', 14), '复制 Markdown')),
        delBtn));

    const drawer = openDrawer({ content, label: `图片详情：${item.name || item.path}`, className: 'image-drawer', onClose: () => { if (currentDrawer === drawer) currentDrawer = null; } });
    currentDrawer = drawer;
    drawer.dialog.setAttribute('aria-labelledby', 'image-drawer-title');
    // openDialog 已按 label 设置 aria-label；同时提供 title 关联亦可
    drawer.dialog.removeAttribute('aria-label');
  }

  async function reloadAfterMutation() {
    await load({ keepDrawer: true });
  }

  /* ---------- 编辑图片名称 ---------- */
  function openRenameDialog(item, { onDone = null } = {}) {
    const { stem, suffix } = splitImageName(item.name || item.path);
    const refCount = Number(item.references ?? (Array.isArray(item.referencedBy) ? item.referencedBy.length : 0));
    let submitting = false;

    const input = h('input', {
      class: 'input', id: 'image-rename-name', name: 'name', type: 'text', value: stem,
      maxlength: '80', attrs: {
        autocomplete: 'off', spellcheck: 'false', 'aria-describedby': 'image-rename-hint',
      },
    });
    const errorEl = h('div', { class: 'field-error', dataset: { errorFor: 'name' }, attrs: { role: 'alert' }, hidden: true });
    const cancelBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, '取消');
    const saveBtn = h('button', { class: 'btn btn-primary', type: 'submit' }, icon('check', 15), '保存名称');
    const form = h('form', { class: 'rename-image-form', attrs: { novalidate: 'true' } },
      h('div', { class: 'rename-image-current' },
        h('span', { class: 'rename-image-current-label' }, '当前路径'),
        h('code', { attrs: { title: item.path } }, item.path)),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'image-rename-name' } }, '图片名称'),
        h('div', { class: 'rename-input-row' },
          input,
          suffix ? h('span', { class: 'rename-ext' }, suffix) : null),
        h('p', { class: 'field-hint', attrs: { id: 'image-rename-hint' } }, '只修改文件名，目录保持不变；扩展名会保留。'),
        errorEl),
      refCount > 0
        ? h('div', { class: 'notice is-amber rename-ref-notice' }, icon('link', 14),
          h('span', null, `这张图片被 ${refCount} 个文件引用，保存后会同步更新这些文件中的链接。`))
        : h('div', { class: 'notice is-pine rename-ref-notice' }, icon('info', 14),
          h('span', null, '这张图片还没有被引用，只会修改图片文件名。')),
      h('div', { class: 'dialog-actions' }, cancelBtn, saveBtn));

    const { dialog, body, close } = openDialog({
      className: 'dialog-sm rename-image-dialog',
      closeOnBackdrop: false,
      initialFocus: input,
    });
    const closeBtn = dialog.querySelector('.dialog-close');

    const clearError = () => setFieldError(form, 'name', '');
    const encodedName = () => {
      const value = input.value.trim();
      if (!value) return '';
      return suffix ? `${value}${suffix}` : value;
    };
    const syncSubmitState = () => {
      saveBtn.disabled = submitting || !input.value.trim() || encodedName() === (item.name || item.path);
    };
    const resetBusy = () => {
      submitting = false;
      input.disabled = false;
      cancelBtn.disabled = false;
      if (closeBtn) closeBtn.disabled = false;
      saveBtn.replaceChildren(icon('check', 15), '保存名称');
      syncSubmitState();
    };

    input.addEventListener('input', () => { clearError(); syncSubmitState(); });
    cancelBtn.addEventListener('click', () => { if (!submitting) close(); });
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      if (submitting) return;
      clearError();

      const value = input.value.trim();
      if (!value) {
        setFieldError(form, 'name', '请输入新的图片名称。');
        input.focus();
        return;
      }
      if (/[\\/]/.test(value) || value.includes('\0')) {
        setFieldError(form, 'name', '只能修改图片名称，不能包含目录分隔符。');
        input.focus();
        return;
      }
      const name = encodedName();
      if (name === (item.name || item.path)) {
        setFieldError(form, 'name', '请输入新的图片名称。');
        input.focus();
        input.select();
        return;
      }

      submitting = true;
      saveBtn.disabled = true;
      cancelBtn.disabled = true;
      input.disabled = true;
      if (closeBtn) closeBtn.disabled = true;
      saveBtn.replaceChildren(icon('refresh', 15), '正在重命名…');
      try {
        const result = await api.renameImage(item.path, name);
        const renamedName = result?.item?.name || name;
        const updatedReferences = Number(result?.updatedReferences ?? 0);
        close();
        if (result?.renamed === false) {
          toast('图片名称没有变化。', { type: 'info', duration: 2400 });
        } else if (result?.synced === false) {
          toast(`已重命名为 ${renamedName}${updatedReferences ? `，并同步更新 ${updatedReferences} 处引用` : ''}，但同步 GitHub 图床失败：${result?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5500 });
        } else {
          const commit = result?.commit ? `（${String(result.commit).slice(0, 7)}）` : '';
          toast(`已重命名为 ${renamedName}${updatedReferences ? `，并同步更新 ${updatedReferences} 处引用` : ''}，已同步到 GitHub 图床${commit}。`, { type: 'success', duration: 4200 });
        }
        refreshPending();
        if (typeof onDone === 'function') onDone(result);
      } catch (err) {
        resetBusy();
        const message = err?.message || '重命名失败，请稍后重试。';
        if ([400, 404, 409].includes(err?.status)) {
          setFieldError(form, 'name', message);
          input.focus();
          input.select();
        } else {
          toast(message, { type: 'error' });
        }
      }
    });

    mount(body, dialogHeader('编辑图片名称', {
      subtitle: '重命名后会自动更新文章与配置中的图片链接，并同步图床仓库。',
      iconName: 'edit',
    }), form);
    syncSubmitState();
  }

  /* ---------- 上传弹窗 ---------- */
  function openUploadDialog() {
    let closed = false;
    let uploading = false;
    let jobs = []; // { file, status, pct, message }
    let currentAbort = null;
    let uploadedAny = 0;
    const rejected = [];

    const { body, close } = openDialog({
      className: 'dialog-md upload-dialog',
      onClose: () => {
        closed = true;
        if (currentAbort) { try { currentAbort.abort(); } catch { /* noop */ } }
        if (uploadedAny > 0) load({ keepDrawer: false });
      },
    });

    const header = dialogHeader('上传图片', { subtitle: '上传后会自动提交并推送到 GitHub 图床，部署平台会按你的仓库配置更新。', iconName: 'imagePlus' });
    const fileInput = h('input', { type: 'file', accept: ACCEPT_EXT.map((e) => `.${e}`).join(','), multiple: true, hidden: true, attrs: { 'aria-label': '选择要上传的图片' } });
    const folderDatalist = h('datalist', { id: 'upload-folder-list' }, folders.filter(Boolean).map((f) => h('option', { value: f })));
    const folderInput = h('input', {
      class: 'input', id: 'upload-folder', type: 'text', placeholder: '例如 covers/2026-12（可留空）',
      attrs: { list: 'upload-folder-list', autocomplete: 'off', spellcheck: 'false' },
    });
    const queueEl = h('div', { class: 'upload-files', attrs: { 'aria-live': 'polite' } });
    const summaryEl = h('span', { class: 'upload-summary' });
    const pickBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, icon('imagePlus', 15), '选择图片…');
    const startBtn = h('button', { class: 'btn btn-primary', type: 'button', disabled: true }, icon('upload', 15), '开始上传');
    const cancelBtn = h('button', { class: 'btn btn-ghost', type: 'button' }, '取消');

    const dropzone = h('div', { class: 'upload-zone', attrs: { role: 'button', tabindex: '0', 'aria-label': '选择或拖拽图片到此处上传' } },
      h('span', { class: 'upload-zone-icon' }, icon('uploadCloud', 22)),
      h('div', { class: 'upload-zone-text' },
        h('div', { class: 'upload-zone-title' }, '把图片拖到这里，或点击选择'),
        h('div', { class: 'upload-zone-desc' }, '支持多选 · JPG / PNG / GIF / WebP / AVIF · 单张不超过 50 MB')),
      h('span', { class: 'btn btn-soft btn-sm dropzone-browse' }, icon('folder', 14), '选择文件'));

    function addFiles(fileList) {
      if (uploading) return;
      const incoming = Array.from(fileList || []);
      let added = 0;
      for (const file of incoming) {
        const ext = fileExt(file.name);
        if (!ACCEPT_EXT.includes(ext)) { rejected.push(`${file.name}：不支持的格式`); continue; }
        if (file.size > MAX_FILE) { rejected.push(`${file.name}：超过 50 MB`); continue; }
        if (file.size === 0) { rejected.push(`${file.name}：文件为空`); continue; }
        if (jobs.some((j) => j.file.name === file.name && j.file.size === file.size)) continue;
        jobs.push({ file, status: 'pending', pct: 0, message: '' });
        added += 1;
      }
      if (rejected.length) {
        toast(`有 ${rejected.length} 个文件未加入：${rejected[rejected.length - 1]}`, { type: 'warning', duration: 4200 });
      }
      renderQueue();
    }

    function stateLabel(job) {
      switch (job.status) {
        case 'pending': return '等待上传';
        case 'uploading': return `上传中 ${job.pct}%`;
        case 'done': return job.syncFailed ? '已保存 · 未同步' : (job.duplicate ? '已存在 · 已同步' : '已上传并同步');
        case 'error': return '上传失败';
        case 'cancelled': return '已取消';
        default: return '';
      }
    }
    function renderQueue() {
      if (!jobs.length) { queueEl.replaceChildren(); summaryEl.textContent = ''; startBtn.disabled = true; return; }
      queueEl.replaceChildren(...jobs.map((job, idx) => {
        const row = h('div', { class: `upload-progress ${job.status === 'done' ? 'is-ok' : job.status === 'error' ? 'is-error' : job.status === 'pending' ? 'is-pending' : ''}`, dataset: { jobIndex: String(idx) } },
          h('div', { class: 'upload-progress-row' },
            h('span', { class: 'upload-progress-name', attrs: { title: job.file.name } }, `${job.file.name} · ${formatBytes(job.file.size)}`),
            h('span', { class: 'upload-progress-row', style: { gap: '8px', flex: 'none' } },
              h('span', { class: 'upload-progress-state' }, stateLabel(job)),
              job.status === 'pending' && !uploading ? h('button', {
                class: 'icon-btn icon-btn-sm', type: 'button', attrs: { 'aria-label': `移除 ${job.file.name}` },
                on: { click: () => { jobs.splice(idx, 1); renderQueue(); } },
              }, icon('x', 12)) : null)),
          h('div', { class: 'upload-progress-bar' }, h('span', { style: { width: `${job.status === 'done' ? 100 : job.pct}%` } })),
          (job.status === 'error' || (job.status === 'done' && job.syncFailed)) && job.message
            ? h('span', { class: 'field-error', style: { marginTop: '1px' } }, job.message) : null);
        return row;
      }));
      const doneCount = jobs.filter((j) => j.status === 'done').length;
      const errCount = jobs.filter((j) => j.status === 'error').length;
      if (!uploading && (doneCount || errCount)) {
        const parts = [];
        if (doneCount) parts.push(`成功 ${doneCount} 张`);
        if (errCount) parts.push(`失败 ${errCount} 张`);
        summaryEl.textContent = parts.join('，');
      } else summaryEl.textContent = `已选择 ${jobs.length} 个文件`;
      startBtn.disabled = uploading || jobs.filter((j) => j.status === 'pending').length === 0;
      startBtn.replaceChildren(icon(uploading ? 'refresh' : 'upload', 15), uploading ? '正在上传…' : (jobs.some((j) => j.status === 'done' || j.status === 'error') ? '继续上传' : '开始上传'));
    }

    dropzone.addEventListener('click', () => { if (!uploading) fileInput.click(); });
    dropzone.addEventListener('keydown', (e) => { if ((e.key === 'Enter' || e.key === ' ') && !uploading) { e.preventDefault(); fileInput.click(); } });
    for (const evt of ['dragenter', 'dragover']) dropzone.addEventListener(evt, (e) => { e.preventDefault(); e.stopPropagation(); if (!uploading) dropzone.classList.add('is-dragover'); });
    dropzone.addEventListener('dragleave', (e) => { e.preventDefault(); dropzone.classList.remove('is-dragover'); });
    dropzone.addEventListener('drop', (e) => { e.preventDefault(); e.stopPropagation(); dropzone.classList.remove('is-dragover'); if (!uploading) addFiles(e.dataTransfer?.files); });
    pickBtn.addEventListener('click', () => { if (!uploading) fileInput.click(); });
    fileInput.addEventListener('change', () => { addFiles(fileInput.files); fileInput.value = ''; });

    async function startUpload() {
      if (uploading) return;
      const folder = folderInput.value.trim();
      const pending = jobs.filter((j) => j.status === 'pending' || j.status === 'error');
      if (!pending.length) return;
      uploading = true;
      renderQueue();
      let uploaded = 0;
      let failed = 0;
      for (const job of pending) {
        if (closed) break;
        job.status = 'uploading';
        job.pct = 0;
        job.message = '';
        renderQueue();
        try {
          const handle = api.uploadImageWithProgress(job.file, folder, (pct) => {
            job.pct = pct;
            const bar = queueEl.querySelector(`[data-job-index="${jobs.indexOf(job)}"] .upload-progress-bar > span`);
            if (bar) bar.style.width = `${pct}%`;
            const row = queueEl.querySelector(`[data-job-index="${jobs.indexOf(job)}"]`);
            const st = row?.querySelector('.upload-progress-state');
            if (st) st.textContent = `上传中 ${pct}%`;
          });
          currentAbort = handle.abort;
          const res = await handle.promise;
          currentAbort = null;
          job.status = 'done';
          job.duplicate = Boolean(res?.duplicate);
          job.syncFailed = res?.synced === false;
          job.pct = 100;
          job.message = job.syncFailed
            ? `已保存到本地图床，但同步 GitHub 失败：${res?.syncMessage || '未知原因'}`
            : '';
          uploaded += 1;
          uploadedAny += 1;
        } catch (err) {
          currentAbort = null;
          if (err?.code === 'ABORTED') { job.status = 'cancelled'; break; }
          job.status = 'error';
          job.message = err?.message || '上传失败';
          failed += 1;
        }
        renderQueue();
      }
      uploading = false;
      currentAbort = null;
      renderQueue();
      if (uploadedAny > 0) {
        refreshPending();
        await load();
        if (!closed) {
          const syncFailedCount = jobs.filter((j) => j.status === 'done' && j.syncFailed).length;
          if (failed || syncFailedCount) {
            toast(`上传完成：成功 ${uploadedAny} 张${syncFailedCount ? `，其中 ${syncFailedCount} 张未同步到 GitHub` : ''}${failed ? `，失败 ${failed} 张` : ''}。`, { type: 'warning', duration: 5000 });
          } else {
            toast(`已上传 ${uploadedAny} 张图片${jobs.some((j) => j.duplicate) ? '（部分已存在，已复用）' : ''}，已同步到 GitHub 图床。`, { type: 'success' });
          }
        }
      } else if (!closed && failed) {
        toast('图片上传失败，请查看列表中的错误提示。', { type: 'error' });
      }
      summaryEl.textContent = uploadedAny || failed ? `${uploadedAny ? `成功 ${uploadedAny} 张` : ''}${uploadedAny && failed ? '，' : ''}${failed ? `失败 ${failed} 张` : ''}` : summaryEl.textContent;
    }
    startBtn.addEventListener('click', startUpload);
    cancelBtn.addEventListener('click', () => close());

    mount(body, header, dropzone,
      h('div', { class: 'upload-folder-row' },
        h('label', { class: 'field-label', attrs: { for: 'upload-folder' } }, '上传目录'),
        folderInput, folderDatalist),
      h('p', { class: 'upload-dialog-note' }, '目录可留空（上传到图床根目录），也可以填写如 covers/2026-12。系统会自动校验格式与大小；同名同内容文件会自动去重。'),
      queueEl,
      h('div', { class: 'upload-dialog-foot' },
        summaryEl,
        h('div', { class: 'flex-row' }, cancelBtn, startBtn)),
      pickBtn);
    // pickBtn 已在上方传给 dropzone 的占位逻辑中；放置到页面隐藏位置会看不见，因此移除它并依赖 dropzone 点击
    // （此处保留在 DOM 的不可见按钮无意义：直接不 append pickBtn）
    pickBtn.remove();
    // 把文件 input 放在 dialog body 内
    body.appendChild(fileInput);
    body.appendChild(h('div', { class: 'upload-drop-hint' }, icon('info', 12), '也可把文件从访达 / 资源管理器拖到上方虚线区域'));
  }

  /* ---------- 复制 ---------- */
  async function copyWithToast(text, okMsg) {
    try {
      await copyToClipboard(text);
      toast(okMsg || '已复制', { type: 'success', duration: 2200 });
    } catch {
      toast('复制失败，请手动选择文本复制。', { type: 'error' });
    }
  }

  /* ---------- 事件 ---------- */
  let composing = false;
  const debouncedSearch = debounce(() => {
    const val = searchInput.value;
    if (val.trim() === state.q.trim() && state.page === 1) return;
    state.q = val;
    state.page = 1;
    applyQuery();
    load();
  }, 320);
  searchInput.addEventListener('compositionstart', () => { composing = true; });
  searchInput.addEventListener('compositionend', () => { composing = false; debouncedSearch(); });
  searchInput.addEventListener('input', () => {
    clearSearchBtn.hidden = !searchInput.value;
    if (!composing) debouncedSearch();
  });
  searchInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); debouncedSearch.cancel(); debouncedSearch.flush(); }
    if (e.key === 'Escape' && searchInput.value) { searchInput.value = ''; clearSearchBtn.hidden = true; debouncedSearch.cancel(); state.q = ''; state.page = 1; applyQuery(); load(); }
  });
  clearSearchBtn.addEventListener('click', () => {
    searchInput.value = ''; clearSearchBtn.hidden = true; debouncedSearch.cancel();
    state.q = ''; state.page = 1; applyQuery(); load(); searchInput.focus();
  });
  sortSelect.addEventListener('change', () => { state.sort = sortSelect.value; state.page = 1; applyQuery(); load(); });
  cleanups.push(() => debouncedSearch.cancel());

  toolbarNote.querySelector('[data-action="open-upload"]')?.addEventListener('click', openUploadDialog);
  // 顶部“上传图片”按钮
  head.querySelector('[data-action="open-upload"]')?.addEventListener('click', openUploadDialog);
  // 整个上传提示条可点击打开（保留按钮内的独立点击，不重复打开）
  toolbarNote.addEventListener('click', (e) => { if (!e.target.closest('button')) openUploadDialog(); });

  await load();

  return () => {
    disposed = true;
    seq += 1;
    for (const fn of cleanups) { try { fn(); } catch { /* noop */ } }
  };
}
