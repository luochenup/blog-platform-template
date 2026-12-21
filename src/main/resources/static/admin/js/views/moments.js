/**
 * views/moments.js — 说说（生活手记）
 * 数据位于博客工作区 content/novel/*.md（Nuxt Content collection "novel"，对应博客 /novel 页面）。
 * 支持搜索、按标签筛选、排序、分页、新建、编辑、删除。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, debounce, formatDateTime,
  relativeTime, emptyState, skeletonLine, confirmDialog, withButtonBusy, formatNumber,
  gitStatusBadge, truncate,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { replaceQuery } from '../router.js';
import { contentEl } from '../shell.js';
import { refreshPending } from '../pending.js';

const PAGE_SIZE = 12;
const SORTS = [
  { key: 'date_desc', label: '日期（新 → 旧）' },
  { key: 'date_asc', label: '日期（旧 → 新）' },
  { key: 'updated_desc', label: '最近更新' },
];

export async function renderMoments(ctx) {
  const q0 = ctx.query || {};
  const state = {
    q: typeof q0.q === 'string' ? q0.q : '',
    tag: typeof q0.tag === 'string' ? q0.tag : '',
    sort: SORTS.some((s) => s.key === q0.sort) ? q0.sort : 'date_desc',
    page: Math.max(1, Number.parseInt(q0.page, 10) || 1),
  };
  let items = [];
  let total = 0;
  let allTotal = 0;
  let tags = [];
  let seq = 0;
  let disposed = false;
  const cleanups = [];

  const searchInput = h('input', {
    class: 'input', type: 'search', id: 'moment-search', placeholder: '搜索正文、标题、地点、标签…',
    value: state.q, attrs: { 'aria-label': '搜索说说', autocomplete: 'off', spellcheck: 'false' },
  });
  const clearBtn = h('button', { class: 'search-clear', type: 'button', attrs: { 'aria-label': '清除搜索', hidden: !state.q } }, icon('x', 13));
  const tagSelect = h('select', { class: 'select filter-select', attrs: { 'aria-label': '按标签筛选' } });
  const sortSelect = h('select', { class: 'select filter-select', attrs: { 'aria-label': '排序方式' } },
    SORTS.map((s) => h('option', { value: s.key, selected: s.key === state.sort }, s.label)));
  const resultMeta = h('span', { class: 'result-meta', attrs: { 'aria-live': 'polite' } });
  const gridRegion = h('div', { dataset: { region: 'moment-list' } });
  const pagerRegion = h('div', { style: { padding: '0 18px 12px' } });

  const head = pageHeader({
    eyebrow: 'Life · 生活手记',
    title: '说说',
    description: '一些近况，几段随想，还有路上的见闻。写入博客的 content/novel，发布上线后出现在 /novel 生活手记。',
    actions: h('a', { class: 'btn btn-primary', href: '/admin/moments/new' }, icon('plus', 16), '新建说说'),
  });

  const toolbar = h('div', { class: 'card-body', style: { padding: '16px 18px 10px' } },
    h('div', { class: 'article-tabs-row', style: { marginBottom: 0 } },
      h('div', { class: 'filter-bar', style: { marginBottom: 0, flex: '1 1 320px' } },
        h('div', { class: 'search-box' },
          h('span', { class: 'search-icon' }, icon('search', 15)),
          searchInput, clearBtn),
        tagSelect,
        sortSelect),
      resultMeta));

  const notice = h('p', { class: 'notice is-pine moment-page-notice' },
    icon('info', 15),
    h('span', null, '说说随文章一起发布：保存后到 ', h('a', { class: 'link-btn', href: '/admin/publish' }, '发布中心'), ' 勾选上线，才会更新线上 /novel 页面。'));

  const card = h('section', { class: 'card card-flush', attrs: { 'aria-label': '说说列表' } },
    toolbar, gridRegion, pagerRegion);

  mount(contentEl(), h('div', { class: 'page moments-page' }, head, card,
    h('p', { class: 'hint-inline', style: { marginTop: '12px' } },
      '删除说说前会自动备份到回收站；线上内容需正式发布后才会移除。')));

  /* ---------- helpers ---------- */
  const applyQuery = () => {
    replaceQuery({
      q: state.q.trim(),
      tag: state.tag,
      sort: state.sort === 'date_desc' ? '' : state.sort,
      page: state.page > 1 ? state.page : '',
    });
  };

  function renderTagOptions() {
    const current = state.tag;
    const list = tags.slice();
    if (current && !list.includes(current)) list.unshift(current);
    mount(tagSelect,
      h('option', { value: '' }, '全部标签'),
      list.map((name) => h('option', { value: name, selected: name === current }, `# ${name}`)));
    tagSelect.value = current;
  }

  function momentDisplayTitle(m) {
    const title = (m.title || '').trim();
    if (title) return title;
    const content = (m.content || '').trim().replace(/\s+/g, ' ');
    return content ? truncate(content, 26) : '（未填写内容）';
  }

  function momentStamp(m) {
    return m.date ? formatDateTime(m.date, { seconds: false }) : '未填写日期';
  }

  /* ---------- loading ---------- */
  function renderLoading() {
    resultMeta.textContent = '正在加载…';
    mount(gridRegion, h('div', { class: 'moment-grid', attrs: { 'aria-busy': 'true', 'aria-label': '正在加载说说' } },
      Array.from({ length: 6 }, () => h('div', { class: 'moment-admin-card', style: { padding: '16px 16px 14px', display: 'grid', gap: '9px' } },
        skeletonLine('76px', 11), skeletonLine('100%', 15), skeletonLine('92%', 15), skeletonLine('54%', 12)))));
    mount(pagerRegion);
  }

  async function load() {
    const mySeq = ++seq;
    renderLoading();
    try {
      const params = { page: state.page, size: PAGE_SIZE, sort: state.sort };
      if (state.q.trim()) params.q = state.q.trim();
      if (state.tag) params.tag = state.tag;
      const res = await api.getMoments(params);
      if (disposed || mySeq !== seq) return;
      items = Array.isArray(res?.items) ? res.items : [];
      total = Number(res?.total) || 0;
      allTotal = Number(res?.all) || total;
      tags = Array.isArray(res?.tags) ? res.tags : [];
      const totalPages = Math.max(1, Math.ceil(total / PAGE_SIZE));
      if (state.page > totalPages && total > 0) {
        state.page = totalPages;
        applyQuery();
        return load();
      }
      renderTagOptions();
      renderList();
    } catch (err) {
      if (disposed || mySeq !== seq) return;
      mount(gridRegion, errorState(err?.message || '说说加载失败。', () => load()));
    }
  }

  /* ---------- render ---------- */
  function renderList() {
    resultMeta.textContent = total > 0 ? `共 ${formatNumber(total)} 条${total !== allTotal ? `（全部 ${formatNumber(allTotal)} 条）` : ''}` : '暂无说说';
    if (!items.length) {
      const filtered = Boolean(state.q.trim() || state.tag);
      mount(gridRegion, emptyState({
        iconName: filtered ? 'search' : 'quote',
        title: filtered ? '没有找到匹配的说说' : '还没有写过说说',
        description: filtered ? '换一个关键词或标签试试，也可以清除当前筛选。' : '记一条近况、一段随想或路上的见闻。保存后会出现在博客的「生活手记」里，发布上线后读者可见。',
        action: filtered
          ? h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => resetFilters() } }, icon('refresh', 15), '清除筛选')
          : h('a', { class: 'btn btn-primary', href: '/admin/moments/new' }, icon('plus', 16), '写第一条说说'),
      }));
      mount(pagerRegion);
      return;
    }
    mount(gridRegion, h('div', { class: 'moment-grid' }, items.map(renderMomentCard)));
    mount(pagerRegion, buildPagination({
      page: state.page, size: PAGE_SIZE, total, itemLabel: '条',
      onChange: (p) => { state.page = p; applyQuery(); load(); window.scrollTo({ top: 0, behavior: 'smooth' }); },
    }));
  }

  function renderMomentCard(m) {
    const editHref = `/admin/moments/edit?key=${encodeURIComponent(m.id)}`;
    const title = momentDisplayTitle(m);
    const contentText = (m.content || '').trim();
    const imageUrl = (m.image || '').trim();
    const tagsArr = Array.isArray(m.tags) ? m.tags : [];
    const badges = [];
    if (m.needsPublish) badges.push(badge('待发布', 'amber', { dot: true, title: '已保存，等待正式发布后上线' }));
    if (m.gitStatus) badges.push(gitStatusBadge(m.gitStatus));
    if ((m.video || []).length) badges.push(badge(`视频 ${m.video.length}`, 'neutral'));

    const metaBits = [];
    if (m.mood) metaBits.push(h('span', { class: 'moment-meta-bit' }, icon('spark', 12), m.mood));
    if (m.weather) metaBits.push(h('span', { class: 'moment-meta-bit' }, icon('sun', 12), m.weather));
    if (m.location) metaBits.push(h('span', { class: 'moment-meta-bit' }, icon('pin', 12), m.location));

    const media = imageUrl
      ? h('div', { class: 'moment-card-media' },
        h('img', { src: imageUrl, alt: m.title || '说说图片', loading: 'lazy', decoding: 'async', on: { error: (e) => { e.currentTarget.closest('.moment-card-media')?.classList.add('is-broken'); e.currentTarget.replaceWith(h('span', { class: 'moment-media-fallback' }, icon('imageOff', 20), '图片加载失败')); } } }))
      : null;

    return h('article', { class: `moment-admin-card${imageUrl ? ' has-image' : ''}`, dataset: { id: m.id } },
      h('div', { class: 'moment-card-body' },
        h('div', { class: 'moment-card-top' },
          h('a', { class: 'moment-card-title', href: editHref }, title),
          ...badges),
        h('time', { class: 'moment-card-date', attrs: { datetime: m.date || '' } }, icon('clock', 12), momentStamp(m)),
        contentText ? h('p', { class: 'moment-card-text' }, contentText) : h('p', { class: 'moment-card-text is-empty' }, '还没有填写说说内容'),
        metaBits.length ? h('div', { class: 'moment-card-meta' }, metaBits) : null,
        tagsArr.length ? h('div', { class: 'moment-card-tags' }, tagsArr.slice(0, 5).map((t) => h('a', { class: 'tag-chip', href: `/admin/moments?tag=${encodeURIComponent(t)}` }, `# ${t}`)),
          tagsArr.length > 5 ? h('span', { class: 'hint-inline' }, `+${tagsArr.length - 5}`) : null) : null,
        h('div', { class: 'moment-card-foot' },
          h('span', { class: 'moment-card-id mono', attrs: { title: `content/novel/${m.id}.md` } }, `content/novel/${m.id}.md`),
          h('div', { class: 'moment-card-actions' },
            h('a', { class: 'btn btn-secondary btn-sm', href: editHref }, icon('edit', 14), '编辑'),
            h('button', {
              class: 'icon-btn icon-btn-sm is-danger', type: 'button',
              attrs: { 'aria-label': `删除说说：${title}`, title: '删除' },
              on: { click: (e) => withButtonBusy(e.currentTarget, () => confirmDelete(m)) },
            }, icon('trash', 15))))),
      media);
  }

  async function confirmDelete(m) {
    const title = momentDisplayTitle(m);
    const ok = await confirmDialog({
      title: '删除这条说说？',
      message: [`《${title}》将从 content/novel 中移除，原文件会先备份到回收站。`, '注意：线上说说不会立即消失，需在发布中心正式发布后才会移除。'],
      confirmText: '删除说说',
      cancelText: '取消',
      tone: 'danger',
      iconName: 'trash',
    });
    if (!ok) return;
    try {
      await api.deleteMoment(m.id);
      toast('说说已删除，需正式发布后线上才会移除。', { type: 'success' });
      await refreshPending();
      await load();
    } catch (err) {
      toast(err?.message || '删除失败，请稍后重试。', { type: 'error' });
    }
  }

  function setFilter(patch) {
    Object.assign(state, patch);
    applyQuery();
    load();
  }

  async function resetFilters() {
    state.q = ''; state.tag = ''; state.sort = 'date_desc'; state.page = 1;
    searchInput.value = '';
    clearBtn.hidden = true;
    sortSelect.value = 'date_desc';
    renderTagOptions();
    applyQuery();
    await load();
  }

  /* ---------- events ---------- */
  const debouncedSearch = debounce(() => {
    state.q = searchInput.value;
    state.page = 1;
    applyQuery();
    load();
  }, 320);
  searchInput.addEventListener('input', () => {
    clearBtn.hidden = !searchInput.value;
    if (!searchInput.value && state.q) { debouncedSearch.cancel(); state.q = ''; state.page = 1; applyQuery(); load(); return; }
    debouncedSearch();
  });
  searchInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); debouncedSearch.cancel(); debouncedSearch.flush(); }
    if (e.key === 'Escape' && searchInput.value) { searchInput.value = ''; clearBtn.hidden = true; debouncedSearch.cancel(); state.q = ''; state.page = 1; applyQuery(); load(); }
  });
  clearBtn.addEventListener('click', () => {
    searchInput.value = ''; clearBtn.hidden = true; debouncedSearch.cancel();
    state.q = ''; state.page = 1; applyQuery(); load(); searchInput.focus();
  });
  cleanups.push(() => debouncedSearch.cancel());
  tagSelect.addEventListener('change', () => setFilter({ tag: tagSelect.value, page: 1 }));
  sortSelect.addEventListener('change', () => setFilter({ sort: sortSelect.value, page: 1 }));

  renderTagOptions();
  await load();

  return () => {
    disposed = true;
    seq += 1;
    for (const fn of cleanups) { try { fn(); } catch { /* noop */ } }
  };
}
