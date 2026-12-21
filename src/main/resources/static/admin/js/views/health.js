/**
 * views/health.js — 内容体检
 * 统计条（错误/警告/信息/缺失引用/未使用图片）+ 问题列表（可按级别筛选，跳转编辑/图床）
 * + 未使用图片列表（可跳图床筛选）。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, formatBytes, formatDateTime,
  relativeTime, formatNumber, emptyState, skeletonLine, debounce,
} from '../ui.js';
import { contentEl } from '../shell.js';
import { navigate } from '../router.js';

const SEV_META = {
  ERROR: { label: '错误', tone: 'red', iconName: 'alert' },
  WARNING: { label: '警告', tone: 'amber', iconName: 'alert' },
  INFO: { label: '信息', tone: 'blue', iconName: 'info' },
};
const SEV_ORDER = { ERROR: 0, WARNING: 1, INFO: 2 };

/** 问题 → 关联文章/草稿/图床的跳转链接 */
function issueTargets(issue, allArticles, allDrafts) {
  const targets = [];
  const articleId = issue.articleId || issue.article || null;
  if (articleId) {
    // 先看是否在文章库；不是则可能来自草稿（体检可能覆盖草稿）
    const aid = String(articleId);
    const isArticle = !allArticles || allArticles.some((a) => a.id === aid);
    const isDraft = (allDrafts || []).some((d) => d.id === aid);
    if (isArticle && !isDraft) targets.push({ label: '编辑文章', href: `/admin/articles/edit?key=${encodeURIComponent(aid)}`, iconName: 'edit' });
    else if (isDraft && !isArticle) targets.push({ label: '编辑草稿', href: `/admin/drafts/edit?key=${encodeURIComponent(aid)}`, iconName: 'edit' });
    else {
      targets.push({ label: '编辑文章', href: `/admin/articles/edit?key=${encodeURIComponent(aid)}`, iconName: 'edit' });
      targets.push({ label: '编辑草稿', href: `/admin/drafts/edit?key=${encodeURIComponent(aid)}`, iconName: 'edit' });
    }
  }
  const momentId = issue.momentId || null;
  if (momentId) {
    targets.push({ label: '编辑说说', href: `/admin/moments/edit?key=${encodeURIComponent(momentId)}`, iconName: 'edit' });
  }
  if (issue.imagePath) {
    targets.push({ label: '查看图片', href: `/admin/images?q=${encodeURIComponent(issue.imagePath)}`, iconName: 'image' });
  }
  if (issue.code === 'PENDING_CHANGES') {
    targets.push({ label: '去发布中心', href: '/admin/publish', iconName: 'publish' });
  }
  if (issue.code === 'DRAFT_COUNT' || issue.code === 'BRANCH_NOT_MAIN' || issue.code === 'DRAFTS_PENDING') {
    targets.push({ label: '查看草稿箱', href: '/admin/drafts', iconName: 'drafts' });
  }
  return targets;
}

export async function renderHealth(ctx) {
  const container = contentEl();
  let disposed = false;
  let data = null;
  let articles = [];
  let drafts = [];
  let sevFilter = 'ALL';
  let unusedLimit = 12;
  let unusedExpanded = false;
  let regionEl;

  const head = pageHeader({
    eyebrow: 'Quality · 内容体检',
    title: '内容体检',
    description: '在发布之前，替文章和图床做一次全面检查：缺失的引用、空摘要、未使用的图片，以及尚未上线的改动。',
    actions: h('button', { class: 'btn btn-secondary', type: 'button', dataset: { action: 'refresh' } }, icon('refresh', 15), '重新体检'),
  });

  regionEl = h('div', { dataset: { region: 'health-body' } },
    h('div', { class: 'health-stats' }, Array.from({ length: 6 }, () => h('div', { class: 'health-stat' }, skeletonLine('32px', 28), h('div', { style: { flex: 1, display: 'grid', gap: '5px' } }, skeletonLine('52px', 11), skeletonLine('40px', 10))))),
    h('div', { class: 'card skeleton-card' }, skeletonLine('34%', 18), skeletonLine('100%', 12), skeletonLine('88%', 12), skeletonLine('76%', 12)));

  mount(container, h('div', { class: 'page health-page' }, head, regionEl));
  head.querySelector('[data-action="refresh"]')?.addEventListener('click', async (e) => {
    const btn = e.currentTarget;
    btn.disabled = true;
    try {
      await load(true);
      toast('已完成一次新的体检。', { type: 'success', duration: 2000 });
    } finally { btn.disabled = false; }
  });

  async function load(showSkeleton = false) {
    if (showSkeleton) {
      mount(regionEl, h('div', { class: 'card skeleton-card' }, skeletonLine('40%', 18), skeletonLine('100%', 60)));
    }
    try {
      const [hc, arts, draftsRes] = await Promise.all([
        api.getHealthcheck(),
        api.getArticles({ status: 'all', page: 1, size: 100 }).catch(() => ({ items: [] })),
        api.getDrafts({ page: 1, size: 100 }).catch(() => ({ items: [] })),
      ]);
      if (disposed) return;
      data = hc || {};
      articles = Array.isArray(arts?.items) ? arts.items : [];
      drafts = Array.isArray(draftsRes?.items) ? draftsRes.items : [];
      render();
    } catch (err) {
      if (disposed) return;
      mount(regionEl, errorState(err?.message || '体检报告加载失败。', () => load(true)));
    }
  }

  function render() {
    const stats = data.stats || {};
    const issues = Array.isArray(data.issues) ? [...data.issues] : [];
    const unused = Array.isArray(data.unusedImages) ? data.unusedImages : [];
    issues.sort((a, b) => (SEV_ORDER[a.severity] ?? 9) - (SEV_ORDER[b.severity] ?? 9));

    /* ---------- 统计条 ---------- */
    const statDefs = [
      { key: 'errors', label: '错误', iconName: 'alert', tone: 'red', value: stats.errors ?? issues.filter((i) => i.severity === 'ERROR').length },
      { key: 'warnings', label: '警告', iconName: 'alert', tone: 'amber', value: stats.warnings ?? issues.filter((i) => i.severity === 'WARNING').length },
      { key: 'info', label: '信息', iconName: 'info', tone: 'blue', value: stats.info ?? issues.filter((i) => i.severity === 'INFO').length },
      { key: 'missingReferences', label: '缺失引用', iconName: 'link', tone: 'red', value: stats.missingReferences ?? 0 },
      { key: 'unusedImages', label: '未使用图片', iconName: 'image', tone: 'amber', value: stats.unusedImages ?? unused.length },
      { key: 'pendingChanges', label: '待发布变更', iconName: 'publish', tone: 'pine', value: stats.pendingChanges ?? 0 },
    ];
    const statsEl = h('section', { class: 'health-stats', attrs: { 'aria-label': '体检统计' } },
      statDefs.map((s) => h('div', { class: `health-stat tone-${s.tone}` },
        h('span', { class: `health-stat-icon tone-${s.tone}` }, icon(s.iconName, 17)),
        h('div', { class: 'health-stat-body' },
          h('div', { class: 'health-stat-value' }, formatNumber(s.value ?? 0)),
          h('div', { class: 'health-stat-label' }, s.label)))));

    /* ---------- 问题列表 ---------- */
    const countsBySev = { ALL: issues.length, ERROR: 0, WARNING: 0, INFO: 0 };
    for (const it of issues) countsBySev[it.severity] = (countsBySev[it.severity] || 0) + 1;
    const shownIssues = sevFilter === 'ALL' ? issues : issues.filter((i) => i.severity === sevFilter);

    const filterRow = h('div', { class: 'issue-filter-row', attrs: { role: 'group', 'aria-label': '按问题级别筛选' } },
      ['ALL', 'ERROR', 'WARNING', 'INFO'].map((key) => h('button', {
        class: 'issue-filter-btn', type: 'button',
        attrs: { 'aria-pressed': sevFilter === key ? 'true' : 'false' },
        on: { click: () => { sevFilter = key; render(); } },
      }, key === 'ALL' ? '全部' : (SEV_META[key]?.label || key), h('span', { class: 'n' }, String(countsBySev[key] || 0)))));

    const issueListEl = shownIssues.length
      ? h('div', { class: 'issue-list' }, shownIssues.map(renderIssue))
      : h('div', null, emptyState({
        iconName: sevFilter === 'ALL' ? 'check' : 'search',
        title: sevFilter === 'ALL' ? '没有发现需要处理的问题' : `没有${SEV_META[sevFilter]?.label || ''}级别的问题`,
        description: sevFilter === 'ALL'
          ? '文章结构、摘要、封面与图片引用都通过了检查。可以放心去发布中心上线了。'
          : '换一个级别标签查看其他问题，或查看全部。',
        compact: true,
        action: sevFilter !== 'ALL' ? h('button', { class: 'btn btn-secondary btn-sm', type: 'button', on: { click: () => { sevFilter = 'ALL'; render(); } } }, '查看全部问题') : null,
      }));

    const issuesCard = h('section', { class: 'card card-flush', attrs: { 'aria-labelledby': 'issues-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'issues-title' } }, h('span', { class: 'head-icon' }, icon('health', 17)), '问题列表',
          h('span', { class: 'section-count' }, String(issues.length))),
        filterRow),
      issueListEl);

    /* ---------- 未使用图片 ---------- */
    const shownUnused = unusedExpanded ? unused : unused.slice(0, unusedLimit);
    const unusedListEl = unused.length
      ? h('div', { class: 'unused-list-scroll' }, h('div', { class: 'unused-image-row' }, h('span', { class: 'sr-only' }, '未使用图片列表'), ...[]),
        shownUnused.map((img) => h('div', { class: 'unused-image-row' },
          h('img', {
            class: 'unused-thumb', src: api.rawImageUrl(img.path), alt: img.path, loading: 'lazy', decoding: 'async',
            on: { error: (e) => { e.currentTarget.replaceWith(h('span', { class: 'unused-thumb', style: { display: 'flex', alignItems: 'center', justifyContent: 'center' } }, icon('image', 16))); } },
          }),
          h('div', { class: 'unused-main' },
            h('div', { class: 'unused-name', attrs: { title: img.path } }, img.path),
            h('div', { class: 'unused-meta' }, formatBytes(img.sizeBytes), ' · 未被任何文章或配置引用')),
          h('a', { class: 'btn btn-ghost btn-sm', href: `/admin/images?q=${encodeURIComponent(img.path)}` }, icon('image', 14), '在图床查看'),
          h('a', { class: 'btn btn-ghost btn-sm', href: `/admin/images?filter=unused` }, icon('arrowUpRight', 13), '查看全部未引用'))))
      : emptyState({
        iconName: 'check', title: '没有未使用的图片',
        description: '图床里的每一张图片都有它的去处。', compact: true,
      });

    const unusedCard = h('section', { class: 'card card-flush', attrs: { 'aria-labelledby': 'unused-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'unused-title' } }, h('span', { class: 'head-icon' }, icon('image', 17)), '未使用图片',
          h('span', { class: 'section-count' }, String(unused.length))),
        h('a', { class: 'section-link', href: '/admin/images?filter=unused' }, '在图床中筛选', icon('arrowRight', 14))),
      unusedListEl,
      unused.length ? h('div', { class: 'pending-foot', style: { background: 'var(--surface-2)' } },
        h('span', { class: 'hint-inline' }, unused.length > unusedLimit && !unusedExpanded ? `已显示前 ${unusedLimit} 张，共 ${unused.length} 张` : `共 ${unused.length} 张未使用图片`),
        unused.length > unusedLimit
          ? h('button', { class: 'link-btn', type: 'button', on: { click: () => { unusedExpanded = !unusedExpanded; render(); } } }, unusedExpanded ? '收起' : `展开全部 ${unused.length} 张`)
          : null) : null);

    const generated = data.generatedAt ? `报告生成于 ${formatDateTime(data.generatedAt, { seconds: true })}（${relativeTime(data.generatedAt)}）` : '';

    mount(regionEl,
      statsEl,
      h('div', { class: 'notice is-pine', style: { marginBottom: '14px' } },
        icon('info', 15),
        h('span', null, generated ? `${generated}。` : '', '体检为只读检查，不会改动任何文件；修复后点击右上角「重新体检」即可刷新结果。')),
      h('div', { class: 'health-layout' },
        issuesCard,
        unusedCard),
      h('p', { class: 'hint-inline', style: { marginTop: '14px', textAlign: 'center' } },
        `检查范围：${formatNumber(stats.articles ?? 0)} 篇文章 · ${formatNumber(stats.moments ?? 0)} 条说说 · ${formatNumber(stats.drafts ?? 0)} 篇草稿 · ${formatNumber(stats.images ?? 0)} 张图片 · 核验 ${formatNumber(stats.referencesChecked ?? 0)} 处引用`));
  }

  function renderIssue(issue) {
    const sev = SEV_META[issue.severity] || SEV_META.INFO;
    const targets = issueTargets(issue, articles, drafts);
    const articleLink = issue.articleId
      ? h('a', { class: 'btn btn-secondary btn-sm', href: `/admin/articles/edit?key=${encodeURIComponent(issue.articleId)}` }, icon('edit', 14), '查看文章')
      : null;
    const imageLink = issue.imagePath
      ? h('a', { class: 'btn btn-secondary btn-sm', href: `/admin/images?q=${encodeURIComponent(issue.imagePath)}` }, icon('image', 14), '查看图片')
      : null;
    return h('article', { class: `issue-item is-${issue.severity || 'INFO'}` },
      h('span', { class: 'issue-sev' }, badge(sev.label, sev.tone, { dot: true })),
      h('div', { class: 'issue-main' },
        h('div', { class: 'issue-title' },
          h('span', null, issue.title || '内容问题'),
          issue.code ? h('span', { class: 'issue-code' }, issue.code) : null),
        h('p', { class: 'issue-msg' }, issue.message || ''),
        (issue.articleId || issue.imagePath || issue.momentId) ? h('div', { class: 'flex-row', style: { marginTop: '6px', gap: '3px', flexWrap: 'wrap' } },
          issue.articleId ? h('span', { class: 'issue-target' }, issue.articleId) : null,
          issue.momentId ? h('span', { class: 'issue-target' }, `说说：${issue.momentId}`) : null,
          issue.imagePath ? h('span', { class: 'issue-target' }, issue.imagePath) : null) : null,
        targets.length ? h('div', { class: 'issue-actions' }, targets.map((t) => h('a', { class: 'btn btn-secondary btn-sm', href: t.href }, icon(t.iconName, 13), t.label))) : null));
  }

  await load();
  return () => { disposed = true; };
}
