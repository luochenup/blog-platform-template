/**
 * views/articles.js — 文章列表：搜索、状态、分类、排序、分页、编辑、删除、移入草稿、草稿入库。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, debounce, formatDateTime, formatDate,
  relativeTime, truncate, articleStatusBadge, emptyState, gitStatusBadge, formatNumber, skeletonLine,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { withButtonBusy } from '../ui.js';
import { replaceQuery } from '../router.js';
import { refreshPending } from '../pending.js';
import { unpublishWithConfirm, publishDraftToLibrary } from '../publish-actions.js';
import { contentEl } from '../shell.js';

const STATUS_TABS = [
  { key: 'all', label: '全部' },
  { key: 'published', label: '已发布' },
  { key: 'draft', label: '草稿' },
];
const SORTS = [
  { key: 'updated_desc', label: '最近更新' },
  { key: 'date_desc', label: '发布日期（新 → 旧）' },
  { key: 'title_asc', label: '标题（A → Z）' },
];
const PAGE_SIZE = 10;

export async function renderArticles(ctx) {
  const q0 = ctx.query || {};
  const state = {
    status: STATUS_TABS.some((t) => t.key === q0.status) ? q0.status : 'all',
    q: typeof q0.q === 'string' ? q0.q : '',
    category: typeof q0.category === 'string' ? q0.category : '',
    sort: SORTS.some((s) => s.key === q0.sort) ? q0.sort : 'updated_desc',
    page: Math.max(1, Number.parseInt(q0.page, 10) || 1),
  };
  let meta = { categories: [], counts: null };
  let items = [];
  let total = 0;
  let seq = 0;
  let disposed = false;

  /* ---------- 页面静态骨架 ---------- */
  const tabButtons = new Map();
  const tabsEl = h('div', { class: 'segmented', attrs: { role: 'tablist', 'aria-label': '文章状态' } });
  function renderTabs() {
    mount(tabsEl, STATUS_TABS.map((t) => {
      const count = t.key === 'all' ? meta.counts?.totalArticles : t.key === 'published' ? meta.counts?.published : meta.counts?.drafts;
      const btn = h('button', {
        class: 'seg-tab', type: 'button',
        attrs: { role: 'tab', 'aria-selected': state.status === t.key ? 'true' : 'false' },
        on: { click: () => setFilter({ status: t.key, page: 1 }) },
      }, t.label, count !== undefined && count !== null ? h('span', { class: 'seg-count' }, String(count)) : null);
      tabButtons.set(t.key, btn);
      return btn;
    }));
  }
  renderTabs();

  const searchInput = h('input', {
    class: 'input', type: 'search', id: 'article-search', placeholder: '搜索标题、摘要、路径…',
    value: state.q, attrs: { 'aria-label': '搜索文章', autocomplete: 'off', spellcheck: 'false' },
  });
  const clearSearchBtn = h('button', { class: 'search-clear', type: 'button', attrs: { 'aria-label': '清除搜索', hidden: !state.q } }, icon('x', 13));
  const categorySelect = h('select', { class: 'select filter-select', attrs: { 'aria-label': '按分类筛选' } });
  const sortSelect = h('select', { class: 'select filter-select', attrs: { 'aria-label': '排序方式' } },
    SORTS.map((s) => h('option', { value: s.key, selected: s.key === state.sort }, s.label)));
  const resultMeta = h('span', { class: 'result-meta', attrs: { 'aria-live': 'polite' } });
  const listRegion = h('div', { dataset: { region: 'article-list' } });
  const pagerRegion = h('div', { style: { padding: '0 18px 12px' } });

  function renderCategoryOptions() {
    const names = meta.categories.map((c) => c.name);
    if (state.category && !names.includes(state.category)) names.unshift(state.category);
    const current = state.category;
    mount(categorySelect,
      h('option', { value: '' }, '全部分类'),
      names.map((name) => h('option', { value: name, selected: name === current }, name)));
    categorySelect.value = current;
  }
  renderCategoryOptions();

  const head = pageHeader({
    eyebrow: 'Content · 文章库',
    title: '文章',
    description: '管理已发布的文章与仍需打磨的草稿。每一处改动都要经过发布中心，才会抵达线上。',
    actions: [
      h('a', { class: 'btn btn-secondary', href: '/admin/import' }, icon('upload', 16), '本地上传文章'),
      h('a', { class: 'btn btn-primary', href: '/admin/articles/new' }, icon('plus', 16), '新建文章'),
    ],
  });

  const toolbar = h('div', { class: 'card-body', style: { padding: '16px 18px 10px' } },
    h('div', { class: 'article-tabs-row' },
      tabsEl,
      h('div', { class: 'filter-bar', style: { marginBottom: 0, flex: '1 1 280px', justifyContent: 'flex-end' } },
        h('div', { class: 'search-box' },
          h('span', { class: 'search-icon' }, icon('search', 15)),
          searchInput, clearSearchBtn),
        categorySelect,
        sortSelect)));
  const card = h('section', { class: 'card card-flush', attrs: { 'aria-label': '文章列表' } },
    toolbar, listRegion, pagerRegion);

  mount(contentEl(), h('div', { class: 'page articles-page' }, head, card, h('p', { class: 'hint-inline', style: { marginTop: '12px' } },
    '已发布文章的修改需要正式发布后才会更新线上；删除文章前会自动备份到回收站。')));

  /* ---------- 交互 ---------- */
  const applyQuery = () => {
    replaceQuery({
      status: state.status === 'all' ? '' : state.status,
      q: state.q.trim(),
      category: state.category,
      sort: state.sort === 'updated_desc' ? '' : state.sort,
      page: state.page > 1 ? state.page : '',
    });
  };

  const loadList = async ({ scroll = false } = {}) => {
    const mySeq = ++seq;
    renderLoading();
    try {
      const params = { status: state.status, page: state.page, size: PAGE_SIZE, sort: state.sort };
      if (state.q.trim()) params.q = state.q.trim();
      if (state.category) params.category = state.category;
      const res = await api.getArticles(params);
      if (disposed || mySeq !== seq) return;
      items = Array.isArray(res?.items) ? res.items : [];
      total = Number(res?.total) || 0;
      // 当前页被删空时回退一页
      const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
      if (state.page > totalPages) {
        state.page = totalPages;
        applyQuery();
        return loadList({ scroll });
      }
      renderList();
      if (scroll) window.scrollTo({ top: 0, behavior: 'smooth' });
    } catch (err) {
      if (disposed || mySeq !== seq) return;
      mount(listRegion, h('div', { style: { padding: '18px' } }, errorState(err?.message || '文章列表加载失败。', () => loadList())));
      mount(pagerRegion);
    }
  };

  const loadMeta = async () => {
    try {
      const [tax, dash] = await Promise.all([api.getTaxonomy(), api.getDashboard()]);
      if (disposed) return;
      meta = {
        categories: Array.isArray(tax?.categories) ? tax.categories : [],
        counts: dash?.counts || null,
      };
      if (dash?.pending) {
        // 概览数据同时给出最新的待发布数
        const { setPendingFromDashboard } = await import('../pending.js');
        setPendingFromDashboard(dash.pending);
      }
      renderCategoryOptions();
      renderTabs();
    } catch { /* 分类/计数属于增强信息，失败时静默降级 */ }
  };

  function setFilter(patch, { skipLoad = false } = {}) {
    Object.assign(state, patch);
    applyQuery();
    renderTabs();
    if (!skipLoad) loadList();
  }

  function bindSearch() {
    let composing = false;
    searchInput.addEventListener('compositionstart', () => { composing = true; });
    searchInput.addEventListener('compositionend', () => { composing = false; debouncedSearch(); });
    const debouncedSearch = debounce(() => {
      if (composing && false) return;
      const val = searchInput.value;
      if (val.trim() === state.q.trim() && state.page === 1) return;
      state.q = val;
      state.page = 1;
      clearSearchBtn.hidden = !val;
      applyQuery();
      loadList();
    }, 320);
    searchInput.addEventListener('input', () => {
      clearSearchBtn.hidden = !searchInput.value;
      if (composing) return;
      debouncedSearch();
    });
    searchInput.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') { e.preventDefault(); debouncedSearch.cancel(); debouncedSearch.flush(); }
      if (e.key === 'Escape' && searchInput.value) { searchInput.value = ''; clearSearchBtn.hidden = true; debouncedSearch.cancel(); state.q = ''; state.page = 1; applyQuery(); loadList(); }
    });
    clearSearchBtn.addEventListener('click', () => {
      searchInput.value = '';
      clearSearchBtn.hidden = true;
      debouncedSearch.cancel();
      state.q = '';
      state.page = 1;
      applyQuery();
      loadList();
      searchInput.focus();
    });
    cleanupFns.push(() => debouncedSearch.cancel());
  }

  const cleanupFns = [];
  bindSearch();

  categorySelect.addEventListener('change', () => { setFilter({ category: categorySelect.value, page: 1 }); });
  sortSelect.addEventListener('change', () => { setFilter({ sort: sortSelect.value, page: 1 }); });

  /* ---------- 渲染列表 ---------- */
  function renderLoading() {
    resultMeta.textContent = '正在加载…';
    const rows = Array.from({ length: 4 }, () => h('div', { style: { padding: '14px 20px', borderBottom: '1px solid var(--line-soft)', display: 'grid', gap: '8px' } },
      skeletonLine('42%', 15), skeletonLine('86%', 11), skeletonLine('60%', 10)));
    mount(listRegion, h('div', { attrs: { 'aria-busy': 'true', 'aria-label': '正在加载文章' } }, rows));
    mount(pagerRegion);
  }

  function renderList() {
    resultMeta.textContent = total > 0 ? `共 ${formatNumber(total)} 篇` : '暂无文章';
    if (!items.length) {
      const filtered = Boolean(state.q.trim() || state.category || state.status !== 'all');
      mount(listRegion, emptyState({
        iconName: filtered ? 'search' : 'article',
        title: filtered ? '没有找到匹配的文章' : '文章库还是空的',
        description: filtered ? '换一个关键词或分类试试，也可以清除当前的筛选条件。' : '写下第一篇文章并保存为草稿；发布到文章库后，还需要在发布中心正式上线。',
        action: filtered
          ? h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => resetFilters() } }, icon('refresh', 15), '清除筛选')
          : h('div', { class: 'flex-row', style: { justifyContent: 'center' } },
            h('a', { class: 'btn btn-primary', href: '/admin/articles/new' }, icon('plus', 16), '写第一篇文章'),
            h('a', { class: 'btn btn-secondary', href: '/admin/import' }, icon('upload', 16), '本地上传文章')),
      }));
      mount(pagerRegion);
      return;
    }

    const rows = items.map((a) => renderArticleRow(a));
    mount(listRegion, h('div', { class: 'article-table-wrap table-wrap' },
      h('table', { class: 'data-table article-table' },
        h('thead', null, h('tr', null,
          h('th', { attrs: { scope: 'col' } }, '文章'),
          h('th', { attrs: { scope: 'col' } }, '分类 / 标签'),
          h('th', { attrs: { scope: 'col' } }, '更新'),
          h('th', { attrs: { scope: 'col', style: { textAlign: 'right' } } }, '操作'))),
        h('tbody', null, rows))));
    mount(pagerRegion, buildPagination({
      page: state.page, size: PAGE_SIZE, total, itemLabel: '篇',
      onChange: (p) => { state.page = p; applyQuery(); loadList({ scroll: true }); },
    }));
  }

  function renderArticleRow(a) {
    const isDraft = a.status === 'DRAFT';
    const isLocal = a.origin === 'local' || isDraft;
    const editHref = isLocal
      ? `/admin/drafts/edit?key=${encodeURIComponent(a.id)}`
      : `/admin/articles/edit?key=${encodeURIComponent(a.id)}`;

    const badges = [articleStatusBadge(a.status)];
    if (a.needsPublish) badges.push(badge('待发布', 'amber', { dot: true, title: '已保存改动，等待正式发布' }));
    if (a.type === 'story') badges.push(badge('随笔', 'neutral'));
    if (Number(a.recommend) > 0) badges.push(badge(`推荐 ${a.recommend}`, 'amber'));

    const categories = Array.isArray(a.categories) ? a.categories : [];
    const tags = Array.isArray(a.tags) ? a.tags : [];
    const metaChips = h('div', { class: 'article-tags' },
      categories.slice(0, 3).map((c) => h('span', { class: 'tag-chip is-cat' }, c)),
      tags.slice(0, 3).map((t) => h('span', { class: 'tag-chip' }, `# ${t}`)),
      (categories.length + tags.length) > 6 ? h('span', { class: 'hint-inline' }, `+${(categories.length + tags.length) - 6}`) : null);
    if (!categories.length && !tags.length) metaChips.appendChild(h('span', { class: 'hint-inline' }, '未分类'));

    const wordMeta = a.wordCount ? `${formatNumber(a.wordCount)} 字` : '';
    const readMeta = a.readingMinutes ? `约 ${a.readingMinutes} 分钟` : '';

    const editBtn = h('a', { class: 'btn btn-secondary btn-sm', href: editHref }, icon('edit', 14), isLocal ? '继续编辑' : '编辑');
    const actions = h('div', { class: 'article-row-actions' },
      editBtn,
      !isDraft ? h('button', {
        class: 'btn btn-ghost btn-sm', type: 'button',
        attrs: { title: '移入草稿箱' },
        on: { click: (e) => withButtonBusy(e.currentTarget, async () => {
          await unpublishWithConfirm(a, { onDone: async () => { await Promise.all([loadList(), loadMeta(), refreshPending()]); } });
        }) },
      }, icon('drafts', 14), '移入草稿') : null,
      isLocal && a.origin === 'local' ? h('button', {
        class: 'btn btn-ghost btn-sm', type: 'button',
        on: { click: (e) => withButtonBusy(e.currentTarget, async () => {
          await publishDraftToLibrary(a, { onDone: async () => { await Promise.all([loadList(), loadMeta(), refreshPending()]); } });
          await Promise.all([loadList(), loadMeta()]);
        }) },
      }, icon('inbox', 14), '发布到文章库') : null,
      !isDraft && a.publicUrl ? h('a', {
        class: 'icon-btn icon-btn-sm', href: a.publicUrl, target: '_blank', rel: 'noopener noreferrer',
        attrs: { 'data-native': 'true', 'aria-label': `查看线上文章：${a.title || a.id}`, title: '查看线上文章' },
      }, icon('external', 15)) : null,
      h('button', {
        class: 'icon-btn icon-btn-sm is-danger', type: 'button',
        attrs: { 'aria-label': `删除${isLocal ? '草稿' : '文章'}：${a.title || a.id}`, title: '删除' },
        on: { click: (e) => withButtonBusy(e.currentTarget, () => confirmDelete(a)) },
      }, icon('trash', 15)));

    return h('tr', { dataset: { id: a.id } },
      h('td', { class: 'col-title' },
        h('div', { class: 'article-title-cell' },
          h('div', { class: 'article-title-main' },
            h('div', { class: 'article-title-row' },
              h('a', { class: 'article-title', href: editHref }, a.title || '（无标题）'),
              ...badges,
              a.gitStatus ? gitStatusBadge(a.gitStatus) : null),
            a.description ? h('p', { class: 'article-desc' }, a.description) : null,
            h('div', { class: 'article-sub' },
              h('span', { class: 'path', attrs: { title: a.id } }, a.id),
              wordMeta ? h('span', null, '·') : null, wordMeta ? h('span', null, wordMeta) : null,
              readMeta ? h('span', null, '·') : null, readMeta ? h('span', null, readMeta) : null),
            h('div', { class: 'article-mobile-meta' }, metaChips)))),
      h('td', { class: 'col-meta' }, metaChips),
      h('td', { class: 'col-date' },
        h('div', { class: 'col-num' }, relativeTime(a.updated || a.date)),
        h('div', { class: 'col-num', style: { color: 'var(--ink-4)' }, attrs: { title: formatDateTime(a.date, { seconds: true }) } }, formatDate(a.date))),
      h('td', { class: 'col-actions' }, actions));
  }

  async function confirmDelete(a) {
    const isDraft = a.status === 'DRAFT';
    const isLocal = a.origin === 'local' || isDraft;
    const title = a.title || a.id;
    const ok = await confirmDeleteDialog({ title, isLocal });
    if (!ok) return;
    try {
      if (isLocal) await api.deleteDraft(a.id);
      else await api.deleteArticle(a.id);
      toast(isLocal ? '草稿已删除。' : '文章已删除，需正式发布后线上才会移除。', { type: 'success' });
      await refreshPending();
      await Promise.all([loadList(), loadMeta()]);
    } catch (err) {
      toast(err?.message || '删除失败，请稍后重试。', { type: 'error' });
    }
  }

  async function resetFilters() {
    state.status = 'all'; state.q = ''; state.category = ''; state.sort = 'updated_desc'; state.page = 1;
    searchInput.value = '';
    clearSearchBtn.hidden = true;
    sortSelect.value = 'updated_desc';
    renderCategoryOptions();
    applyQuery();
    renderTabs();
    await loadList();
  }

  // 加入路由查询变化（浏览器前进后退由 router 重新渲染，这里无需监听）

  /* ---------- 启动 ---------- */
  await Promise.all([loadList(), loadMeta()]);
  if (disposed) return;

  return () => {
    disposed = true;
    seq += 1;
    for (const fn of cleanupFns) { try { fn(); } catch { /* noop */ } }
  };
}

/** 删除二次确认（草稿 / 已发布文章文案不同） */
async function confirmDeleteDialog({ title, isLocal }) {
  const { confirmDialog } = await import('../ui.js');
  return confirmDialog({
    title: isLocal ? '删除这篇草稿？' : '删除这篇文章？',
    message: isLocal
      ? [`《${title}》将从草稿箱中移除，删除后无法恢复。`, '删除操作会记入操作日志。']
      : [`《${title}》将从文章库中移除，原文件会被备份到回收站。`, '注意：线上文章不会立即下线，需在发布中心正式发布后才会移除。'],
    confirmText: isLocal ? '删除草稿' : '删除文章',
    cancelText: '取消',
    tone: 'danger',
    iconName: 'trash',
  });
}
