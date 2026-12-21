/**
 * views/drafts.js — 草稿箱：列表、继续编辑、删除、发布到文章库。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, debounce, formatDateTime, relativeTime,
  formatNumber, articleStatusBadge, badge, emptyState, skeletonLine, confirmDialog, withButtonBusy,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { replaceQuery } from '../router.js';
import { contentEl } from '../shell.js';
import { refreshPending } from '../pending.js';
import { publishDraftToLibrary } from '../publish-actions.js';

const PAGE_SIZE = 20;

export async function renderDrafts(ctx) {
  const q0 = ctx.query || {};
  const state = {
    q: typeof q0.q === 'string' ? q0.q : '',
    page: Math.max(1, Number.parseInt(q0.page, 10) || 1),
  };
  let items = [];
  let total = 0;
  let seq = 0;
  let disposed = false;
  const cleanups = [];

  const searchInput = h('input', {
    class: 'input', type: 'search', id: 'draft-search', placeholder: '搜索草稿标题、摘要、路径…',
    value: state.q, attrs: { 'aria-label': '搜索草稿', autocomplete: 'off', spellcheck: 'false' },
  });
  const clearBtn = h('button', { class: 'search-clear', type: 'button', attrs: { 'aria-label': '清除搜索', hidden: !state.q } }, icon('x', 13));
  const resultMeta = h('span', { class: 'result-meta', attrs: { 'aria-live': 'polite' } });
  const gridRegion = h('div', { dataset: { region: 'draft-list' } });
  const pagerRegion = h('div');

  const head = pageHeader({
    eyebrow: 'Drafts · 草稿箱',
    title: '草稿箱',
    description: '还没准备好面世的文字，可以先放在这里。继续打磨，或把它写进文章库。',
    actions: [
      h('a', { class: 'btn btn-secondary', href: '/admin/import' }, icon('upload', 16), '本地上传文章'),
      h('a', { class: 'btn btn-primary', href: '/admin/articles/new' }, icon('plus', 16), '新建草稿'),
    ],
  });

  const searchRow = h('div', { class: 'toolbar' },
    h('div', { class: 'search-box' }, h('span', { class: 'search-icon' }, icon('search', 15)), searchInput, clearBtn),
    h('span', { class: 'toolbar-spacer' }),
    resultMeta);

  const notice = h('p', { class: 'notice is-amber', style: { marginBottom: '14px' } },
    icon('info', 15),
    h('span', null, '草稿只保存在本机 ',
      h('code', { class: 'mono', style: { fontSize: '11px' } }, 'data/drafts'),
      '，不会出现在线上。点击「发布到文章库」后，还需到发布中心正式发布才会生效。'));

  mount(contentEl(),
    h('div', { class: 'page drafts-page' }, head, searchRow, notice, gridRegion, pagerRegion));

  const applyQuery = () => {
    replaceQuery({
      q: state.q.trim(),
      page: state.page > 1 ? state.page : '',
    });
  };

  const load = async () => {
    const mySeq = ++seq;
    mount(gridRegion, h('div', { class: 'draft-grid', attrs: { 'aria-busy': 'true', 'aria-label': '正在加载草稿' } },
      Array.from({ length: 3 }, () => h('div', { class: 'draft-card', style: { padding: '18px 16px', display: 'grid', gap: '9px' } },
        skeletonLine('56px', 12), skeletonLine('80%', 18), skeletonLine('100%', 11), skeletonLine('70%', 11)))));
    mount(pagerRegion);
    try {
      const params = { page: state.page, size: PAGE_SIZE };
      if (state.q.trim()) params.q = state.q.trim();
      const res = await api.getDrafts(params);
      if (disposed || mySeq !== seq) return;
      items = Array.isArray(res?.items) ? res.items : [];
      total = Number(res?.total) || 0;
      const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
      if (state.page > totalPages && total > 0) {
        state.page = totalPages;
        applyQuery();
        return load();
      }
      renderList();
    } catch (err) {
      if (disposed || mySeq !== seq) return;
      mount(gridRegion, errorState(err?.message || '草稿箱加载失败。', () => load()));
    }
  };

  function renderList() {
    resultMeta.textContent = total > 0 ? `共 ${formatNumber(total)} 篇草稿` : '暂无草稿';
    if (!items.length) {
      mount(gridRegion, h('div', { class: 'card' }, state.q.trim()
        ? emptyState({
          iconName: 'search', title: '没有找到匹配的草稿',
          description: '换一个关键词再找找，或者清除搜索条件。',
          action: h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => clearSearch(true) } }, icon('refresh', 15), '清除搜索'),
        })
        : emptyState({
          iconName: 'drafts', title: '草稿箱是空的',
          description: '新建一篇文章并保存为草稿，它会出现在这里。写好后可发布到文章库，再上线。',
          action: h('a', { class: 'btn btn-primary', href: '/admin/articles/new' }, icon('plus', 16), '写一篇新稿'),
        })));
      mount(pagerRegion);
      return;
    }
    mount(gridRegion, h('div', { class: 'draft-grid' }, items.map(renderDraftCard)));
    mount(pagerRegion, buildPagination({
      page: state.page, size: PAGE_SIZE, total, itemLabel: '篇',
      onChange: (p) => { state.page = p; applyQuery(); load(); window.scrollTo({ top: 0, behavior: 'smooth' }); },
    }));
  }

  function renderDraftCard(d) {
    const editHref = `/admin/drafts/edit?key=${encodeURIComponent(d.id)}`;
    const cats = Array.isArray(d.categories) ? d.categories : [];
    const tags = Array.isArray(d.tags) ? d.tags : [];
    const wordMeta = d.wordCount ? `${formatNumber(d.wordCount)} 字` : '正文待填写';
    return h('article', { class: 'draft-card', dataset: { id: d.id } },
      h('div', { class: 'draft-card-top' },
        h('div', { class: 'draft-card-status' },
          articleStatusBadge('DRAFT'),
          d.needsPublish ? badge('待发布', 'amber', { dot: true }) : null),
        h('span', { class: 'hint-inline', attrs: { title: formatDateTime(d.updated, { seconds: true }) } }, relativeTime(d.updated || d.date))),
      h('div', { class: 'draft-card-body' },
        h('h2', { class: 'draft-card-title' }, h('a', { href: editHref }, d.title || '（无标题草稿）')),
        h('p', { class: 'draft-card-desc' }, d.description || '还没有写摘要，点开继续完善这篇草稿。'),
        h('div', { class: 'draft-card-meta' },
          h('span', { class: 'draft-card-path', attrs: { title: d.id } }, icon('folder', 12), ' ', d.id),
          h('span', null, '·'), h('span', null, wordMeta),
          d.date ? [h('span', null, '·'), h('span', null, formatDateTime(d.date))] : null),
        (cats.length || tags.length) ? h('div', { class: 'article-tags' },
          cats.slice(0, 2).map((c) => h('span', { class: 'tag-chip is-cat' }, c)),
          tags.slice(0, 3).map((t) => h('span', { class: 'tag-chip' }, `# ${t}`))) : null),
      h('div', { class: 'draft-card-foot' },
        h('div', { class: 'flex-row' },
          h('a', { class: 'btn btn-secondary btn-sm', href: editHref }, icon('edit', 14), '继续编辑'),
          h('button', {
            class: 'btn btn-soft btn-sm', type: 'button',
            on: { click: (e) => withButtonBusy(e.currentTarget, () => publishDraftToLibrary(d, { onDone: async () => { await refreshPending(); await load(); } })) },
          }, icon('inbox', 14), '发布到文章库')),
        h('button', {
          class: 'icon-btn icon-btn-sm is-danger', type: 'button',
          attrs: { 'aria-label': `删除草稿：${d.title || d.id}`, title: '删除草稿' },
          on: { click: (e) => withButtonBusy(e.currentTarget, () => removeDraft(d)) },
        }, icon('trash', 15))));
  }

  async function removeDraft(d) {
    const ok = await confirmDialog({
      title: '删除这篇草稿？',
      message: [`《${d.title || d.id}》将从草稿箱中移除，删除后无法恢复。`, '删除操作会记入操作日志。'],
      confirmText: '删除草稿', cancelText: '取消', tone: 'danger', iconName: 'trash',
    });
    if (!ok) return;
    try {
      await api.deleteDraft(d.id);
      toast('草稿已删除。', { type: 'success' });
      await refreshPending();
      await load();
    } catch (err) {
      toast(err?.message || '删除草稿失败，请稍后重试。', { type: 'error' });
    }
  }

  function clearSearch(refocus = false) {
    searchInput.value = '';
    clearBtn.hidden = true;
    state.q = '';
    state.page = 1;
    applyQuery();
    load();
    if (refocus) searchInput.focus();
  }

  // 搜索（防抖 320ms）
  let composing = false;
  const debounced = debounce(() => {
    const val = searchInput.value;
    if (val.trim() === state.q.trim() && state.page === 1) return;
    state.q = val;
    state.page = 1;
    applyQuery();
    load();
  }, 320);
  searchInput.addEventListener('compositionstart', () => { composing = true; });
  searchInput.addEventListener('compositionend', () => { composing = false; debounced(); });
  searchInput.addEventListener('input', () => {
    clearBtn.hidden = !searchInput.value;
    if (!composing) debounced();
  });
  searchInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); debounced.cancel(); debounced.flush(); }
    if (e.key === 'Escape') clearSearch();
  });
  clearBtn.addEventListener('click', () => clearSearch(true));
  cleanups.push(() => debounced.cancel());

  await load();

  return () => {
    disposed = true;
    seq += 1;
    for (const fn of cleanups) { try { fn(); } catch { /* noop */ } }
  };
}
