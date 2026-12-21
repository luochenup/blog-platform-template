/**
 * views/dashboard.js — 概览 Dashboard
 * 欢迎语 · 工作区信息 · 统计卡片 · 最近文章 · 最近发布任务 · 待发布变更 · 内容体检摘要
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, skeletonLine, errorState, toast, badge,
  formatBytes, formatNumber, formatDateTime, relativeTime, truncate,
  articleStatusBadge, jobStatusBadge, gitStatusBadge, changeKindLabel, changeKindTone,
  emptyState, sectionHeading,
} from '../ui.js';
import { session } from '../session.js';
import { setPendingFromDashboard } from '../pending.js';
import { updateWorkspaceNote, contentEl } from '../shell.js';
import { jobTypeMeta, pendingSummaryText, gitStatusLabel, gitStatusTone, isActiveJobStatus, runFormalPublish } from '../publish-actions.js';
import { navigate } from '../router.js';

function greeting(hour) {
  if (hour < 5) return '夜深了';
  if (hour < 11) return '早上好';
  if (hour < 13) return '中午好';
  if (hour < 18) return '下午好';
  return '晚上好';
}

export async function renderDashboard(ctx) {
  const container = contentEl();
  const user = session.user || { displayName: '管理员' };

  // 骨架
  mount(container,
    h('div', { class: 'dash-hero', style: { opacity: 0.55, minHeight: '190px' } },
      h('div', { style: { display: 'grid', gap: '10px' } }, skeletonLine('120px', 10), skeletonLine('340px', 30), skeletonLine('420px', 12))),
    h('div', { class: 'stat-grid' }, Array.from({ length: 6 }, () => h('div', { class: 'stat-card' }, skeletonLine('54px', 12), skeletonLine('70px', 28), skeletonLine('90%', 10)))),
    h('div', { class: 'dash-grid' },
      h('div', { class: 'dash-col' }, h('div', { class: 'card skeleton-card' }, skeletonLine('30%', 16), skeletonLine('100%', 46), skeletonLine('100%', 46))),
      h('div', { class: 'dash-col' }, h('div', { class: 'card skeleton-card' }, skeletonLine('40%', 16), skeletonLine('100%', 12), skeletonLine('80%', 12)))));

  let data;
  let health = null;
  try {
    const results = await Promise.allSettled([api.getDashboard(), api.getHealthcheck()]);
    if (results[0].status === 'rejected') throw results[0].reason;
    data = results[0].value;
    if (results[1].status === 'fulfilled') health = results[1].value;
  } catch (err) {
    if (ctx.isStale()) return;
    mount(container, errorState(err?.message || '概览数据加载失败。', () => ctx.reload()));
    return;
  }
  if (ctx.isStale()) return;

  const ws = data.workspace || {};
  const counts = data.counts || {};
  const pending = data.pending || { total: 0, articles: 0, moments: 0, images: 0, other: 0, changes: [] };
  const recentArticles = Array.isArray(data.recentArticles) ? data.recentArticles : [];
  const recentJobs = Array.isArray(data.recentJobs) ? data.recentJobs : [];
  const categories = Array.isArray(data.categories) ? data.categories : [];
  const lastSuccess = data.lastSuccessJob || null;

  // 同步全局待发布 & 侧栏工作区信息
  setPendingFromDashboard(pending);
  if (ws.branch) updateWorkspaceNote(`${ws.branch}${ws.commitShort ? ' · ' + ws.commitShort : ''}`, { warn: ws.deployEnabled === false });

  const today = new Date();
  const weekdays = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
  const dateLine = `${today.getMonth() + 1} 月 ${today.getDate()} 日 · ${weekdays[today.getDay()]}`;
  const hello = greeting(today.getHours());

  /* ------------------------- Hero ------------------------- */
  const hero = h('section', { class: 'dash-hero', attrs: { 'aria-labelledby': 'dash-greeting' } },
    h('div', { class: 'dash-hero-top' },
      h('div', null,
        h('p', { class: 'dash-hero-eyebrow' }, `Editorial Desk · ${dateLine}`),
        h('h1', { attrs: { id: 'dash-greeting' } }, `${hello}，`, h('span', { class: 'hero-name' }, user.displayName || '管理员'), '。'),
        h('p', { class: 'dash-hero-sub' }, pending.total > 0
          ? `草稿箱和素材库里有 ${pending.total} 项变更正等着上线，写完这一篇，世界就该更新了。`
          : '当前工作区与线上保持一致。可以开始写下一篇，或者整理一下图床里的旧素材。')),
      h('div', { class: 'dash-hero-ws', attrs: { title: ws.path || '' } },
        icon('branch', 15),
        h('span', null, ws.branch || '未知分支'),
        h('span', { class: 'ws-sep' }, '·'),
        h('span', { class: 'mono' }, ws.commitShort || '——'),
        h('span', { class: 'ws-sep' }, '·'),
        h('span', null, ws.isRepo === false ? '非 Git 仓库' : '工作区已连接'))),
    h('div', { class: 'dash-hero-bottom' },
      h('div', { class: 'dash-hero-quick' },
        h('a', { class: 'btn btn-light', href: '/admin/articles/new' }, icon('plus', 16), '写新文章'),
        h('a', { class: 'btn btn-outline-light', href: '/admin/moments/new' }, icon('quote', 16), '写条说说'),
        h('a', { class: 'btn btn-outline-light', href: '/admin/images' }, icon('image', 16), '打开图床'),
        h('a', { class: 'btn btn-outline-light', href: '/admin/import' }, icon('upload', 16), '本地上传文章'),
        h('a', { class: 'btn btn-ghost', href: '/admin/health' }, icon('health', 16), '内容体检')),
      h('div', { class: 'dash-hero-meta' },
        pending.total > 0
          ? h('span', { class: 'meta-item is-pending' }, icon('clock', 14), `待发布 ${pending.total} 项`)
          : h('span', { class: 'meta-item' }, icon('check', 14), '没有待发布变更'),
        h('span', { class: 'meta-item' }, icon('publish', 14),
          lastSuccess ? `上次上线 ${relativeTime(lastSuccess.finishedAt || lastSuccess.createdAt)}` : '尚未发布过'))));

  /* ------------------------- 统计卡片 ------------------------- */
  const statCards = [
    {
      label: '已发布文章', value: formatNumber(counts.published ?? 0), unit: '篇',
      iconName: 'article', tone: 'pine', href: '/admin/articles?status=published',
      foot: `文章库共 ${formatNumber(counts.totalArticles ?? 0)} 篇`,
    },
    {
      label: '草稿箱', value: formatNumber(counts.drafts ?? 0), unit: '篇',
      iconName: 'drafts', tone: 'amber', href: '/admin/drafts',
      foot: counts.drafts > 0 ? '等待继续打磨' : '草稿箱是空的',
    },
    {
      label: '说说', value: formatNumber(counts.moments ?? 0), unit: '条',
      iconName: 'quote', tone: 'blue', href: '/admin/moments',
      foot: '生活手记 · 说说',
    },
    {
      label: '图片总量', value: formatNumber(counts.images ?? 0), unit: '张',
      iconName: 'image', tone: 'blue', href: '/admin/images',
      foot: `占用 ${formatBytes(counts.imageBytes ?? 0)}`,
    },
    {
      label: '未使用图片', value: formatNumber(counts.unusedImages ?? 0), unit: '张',
      iconName: 'layers', tone: 'amber', href: '/admin/images?filter=unused',
      foot: `可释放 ${formatBytes(counts.unusedImageBytes ?? 0)}`,
    },
    {
      label: '待发布变更', value: formatNumber(pending.total ?? 0), unit: '项',
      iconName: 'publish', tone: pending.total > 0 ? 'amber' : 'pine', href: '/admin/publish',
      foot: pending.total > 0 ? `${pending.articles || 0} 文章 · ${pending.moments || 0} 说说 · ${pending.images || 0} 图片${pending.other ? ` · ${pending.other} 其他` : ''}` : '与线上保持一致',
      amber: pending.total > 0,
    },
  ];

  const statGrid = h('section', { class: 'stat-grid', attrs: { 'aria-label': '内容数据概览' } },
    statCards.map((s) => h('a', { class: `stat-card is-link${s.amber ? ' is-amber' : ''}`, href: s.href },
      h('div', { class: 'stat-card-top' },
        h('span', { class: 'stat-card-label' }, s.label),
        h('span', { class: `stat-card-icon tone-${s.tone}` }, icon(s.iconName, 16))),
      h('div', { class: 'stat-card-value' }, s.value, h('span', { class: 'unit' }, s.unit)),
      h('div', { class: 'stat-card-foot' },
        s.amber ? h('span', { class: 'trend is-amber' }, icon('clock', 12), s.foot) : h('span', null, s.foot)))));

  /* ------------------------- 最近文章 ------------------------- */
  const recentArticlesCard = h('section', { class: 'card card-flush', attrs: { 'aria-labelledby': 'recent-articles-title' } },
    h('div', { class: 'card-head' },
      h('h2', { class: 'card-head-title', attrs: { id: 'recent-articles-title' } }, h('span', { class: 'head-icon' }, icon('article', 17)), '最近文章'),
      h('a', { class: 'section-link', href: '/admin/articles' }, '全部文章', icon('arrowRight', 14))),
    recentArticles.length
      ? h('div', { class: 'recent-list' }, recentArticles.slice(0, 6).map(renderRecentArticle))
      : emptyState({
        iconName: 'article', title: '还没有文章',
        description: '写下第一篇稿子，保存为草稿；满意后发布到文章库，再到发布中心上线。',
        action: h('a', { class: 'btn btn-primary', href: '/admin/articles/new' }, icon('plus', 16), '写新文章'),
        compact: true,
      }));

  function renderRecentArticle(a) {
    const published = a.status === 'PUBLISHED';
    const editHref = published ? `/admin/articles/edit?key=${encodeURIComponent(a.id)}` : `/admin/drafts/edit?key=${encodeURIComponent(a.id)}`;
    const thumb = a.image
      ? h('img', { class: 'recent-thumb', src: a.image, alt: '', loading: 'lazy', on: { error: (e) => { e.currentTarget.replaceWith(h('span', { class: 'recent-thumb is-empty' }, icon('image', 18))); } } })
      : h('span', { class: 'recent-thumb is-empty', attrs: { 'aria-hidden': 'true' } }, icon('image', 18));
    return h('article', { class: 'recent-item' },
      thumb,
      h('div', { class: 'recent-main' },
        h('div', { class: 'recent-title-row' },
          h('h3', { class: 'recent-title' }, h('a', { href: editHref }, a.title || '（无标题）')),
          articleStatusBadge(a.status),
          a.needsPublish ? badge('待发布', 'amber', { dot: true }) : null),
        h('div', { class: 'recent-meta' },
          a.date ? h('span', null, formatDateTime(a.date)) : null,
          a.categories?.length ? h('span', { class: 'dot-sep' }, '·') : null,
          a.categories?.slice(0, 2).map((c) => h('span', null, c)),
          a.wordCount ? h('span', null, h('span', { class: 'dot-sep' }, '·'), `${formatNumber(a.wordCount)} 字`) : null,
          a.readingMinutes ? h('span', null, `约 ${a.readingMinutes} 分钟`) : null),
        a.description ? h('p', { class: 'recent-excerpt' }, a.description) : null,
        h('div', { class: 'recent-actions', style: { marginTop: '4px' } },
          h('a', { class: 'link-btn', href: editHref }, icon('edit', 13), published ? '编辑' : '继续编辑'))),
      published && a.publicUrl
        ? h('div', { class: 'recent-side' },
          h('span', { class: 'recent-date' }, relativeTime(a.updated || a.date)),
          h('a', { class: 'icon-btn icon-btn-sm', href: a.publicUrl, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true', 'aria-label': '查看线上文章', title: '查看线上文章' } }, icon('external', 14)))
        : h('div', { class: 'recent-side' },
          h('span', { class: 'recent-date' }, relativeTime(a.updated || a.date))));
  }

  /* ------------------------- 待发布变更 ------------------------- */
  const pChanges = Array.isArray(pending.changes) ? pending.changes : [];
  const pMore = Math.max(0, (pending.total || 0) - pChanges.length);
  const publishBtn = h('button', { class: 'btn btn-amber btn-sm', type: 'button' }, icon('send', 14), '立即发布');
  publishBtn.addEventListener('click', async () => {
    publishBtn.disabled = true;
    try {
      const job = await runFormalPublish({ pending });
      if (job) navigate(`/admin/publish${job && typeof job === 'object' && job.id ? '?job=' + encodeURIComponent(job.id) : ''}`);
    } finally {
      publishBtn.disabled = false;
    }
  });

  const pendingPanel = h('section', { class: `pending-panel ${pending.total > 0 ? '' : 'is-clear'}`, attrs: { 'aria-labelledby': 'pending-title' } },
    h('div', { class: 'pending-head' },
      h('div', { class: 'pending-head-title', attrs: { id: 'pending-title' } },
        h('span', { class: 'pending-head-icon' }, icon(pending.total > 0 ? 'clock' : 'check', 16)),
        pending.total > 0 ? '待发布变更' : '工作区已同步'),
      pending.total > 0
        ? h('div', { class: 'pending-counts' },
          h('span', { class: `cnt${pending.articles ? '' : ' is-zero'}` }, `文章 ${pending.articles || 0}`),
          h('span', { class: `cnt${pending.moments ? '' : ' is-zero'}` }, `说说 ${pending.moments || 0}`),
          h('span', { class: `cnt${pending.images ? '' : ' is-zero'}` }, `图片 ${pending.images || 0}`),
          h('span', { class: `cnt${pending.other ? '' : ' is-zero'}` }, `其他 ${pending.other || 0}`))
        : h('span', { class: 'badge badge-green' }, icon('check', 12), '与线上一致')),
    pending.total > 0
      ? h('div', { class: 'change-list' },
        pChanges.slice(0, 8).map((c) => h('div', { class: 'change-item' },
          h('span', { class: `change-status${c.status === '??' ? ' is-new' : (c.status || '').startsWith('D') ? ' is-del' : ''}` }, c.status || 'Δ'),
          h('span', { class: 'change-path', attrs: { title: c.path } }, c.path || '（未知路径）'),
          h('span', { class: 'change-kind' }, badge(changeKindLabel(c.kind), changeKindTone(c.kind)))),
          pMore > 0 || pChanges.length > 8
            ? h('div', { class: 'change-more' }, `另有 ${Math.max(pMore, pChanges.length - 8)} 项变更未在此展开，可在发布中心查看完整清单。`) : null),
        pChanges.length === 0 ? h('p', { class: 'change-more', style: { borderTop: 0 } }, pendingSummaryText(pending)) : null)
      : h('div', { class: 'card-body', style: { padding: '16px 20px' } },
        h('p', { style: { fontSize: '12.5px', color: 'var(--ink-2)', lineHeight: 1.75 } }, '文章、说说、草稿与图床的改动都已发布上线，当前没有排队中的变更。')),
    h('div', { class: 'pending-foot' },
      pending.total > 0
        ? [h('span', null, `共 ${pending.total} 项 · 正式发布约需一至十分钟`), publishBtn]
        : [h('span', null, '下一次保存文章、说说或上传图片后，这里会出现新的待发布变更。'),
          h('a', { class: 'section-link', href: '/admin/publish' }, '查看发布中心', icon('arrowRight', 13))]));

  /* ------------------------- 内容体检摘要 ------------------------- */
  const hs = health?.stats || {};
  const issues = Array.isArray(health?.issues) ? health.issues : [];
  const healthCard = h('section', { class: 'card', attrs: { 'aria-labelledby': 'health-mini-title' } },
    h('div', { class: 'card-head' },
      h('h2', { class: 'card-head-title', attrs: { id: 'health-mini-title' } }, h('span', { class: 'head-icon' }, icon('health', 17)), '内容体检'),
      h('a', { class: 'section-link', href: '/admin/health' }, '查看报告', icon('arrowRight', 14))),
    health
      ? h('div', { class: 'card-body' },
        h('div', { class: 'health-mini-grid' },
          h('div', { class: `health-mini${hs.errors ? ' is-red' : ''}` }, h('div', { class: 'hm-value' }, formatNumber(hs.errors ?? 0)), h('div', { class: 'hm-label' }, '错误')),
          h('div', { class: `health-mini${hs.warnings ? ' is-amber' : ''}` }, h('div', { class: 'hm-value' }, formatNumber(hs.warnings ?? 0)), h('div', { class: 'hm-label' }, '警告')),
          h('div', { class: `health-mini${hs.missingReferences ? ' is-amber' : ''}` }, h('div', { class: 'hm-value' }, formatNumber(hs.missingReferences ?? 0)), h('div', { class: 'hm-label' }, '缺失引用')),
          h('div', { class: 'health-mini is-pine' }, h('div', { class: 'hm-value' }, formatNumber(hs.unusedImages ?? 0)), h('div', { class: 'hm-label' }, '未使用图片'))),
        issues.length
          ? h('div', { class: 'health-issue-list' },
            issues.slice(0, 3).map((it) => h('div', { class: 'health-issue-mini' },
              h('span', { class: `sev-dot sev-${it.severity || 'INFO'}`, attrs: { 'aria-hidden': 'true' } }),
              h('span', null, it.message || it.title || '内容问题'))),
            issues.length > 3
              ? h('p', { class: 'hint-inline', style: { marginTop: '8px' } }, `还有 ${issues.length - 3} 项问题，前往内容体检查看完整列表。`) : null)
          : h('p', { class: 'notice is-pine' }, icon('check', 15), '体检通过：没有发现需要处理的问题。'))
      : h('div', { class: 'card-body' }, h('p', { class: 'hint-inline' }, '体检报告暂时无法获取，可前往内容体检页重试。')));

  /* ------------------------- 最近发布任务 ------------------------- */
  const recentJobsCard = h('section', { class: 'card card-flush', attrs: { 'aria-labelledby': 'recent-jobs-title' } },
    h('div', { class: 'card-head' },
      h('h2', { class: 'card-head-title', attrs: { id: 'recent-jobs-title' } }, h('span', { class: 'head-icon' }, icon('publish', 17)), '最近发布任务'),
      h('a', { class: 'section-link', href: '/admin/publish' }, '发布中心', icon('arrowRight', 14))),
    recentJobs.length
      ? h('div', { class: 'job-mini-list' }, recentJobs.slice(0, 4).map((j) => {
        const meta = jobTypeMeta(j.type);
        return h('a', { class: 'job-mini', href: `/admin/publish?job=${encodeURIComponent(j.id)}` },
          h('span', { class: 'job-mini-type' }, icon(meta.icon, 14), meta.short),
          jobStatusBadge(j.status),
          h('span', { class: 'job-mini-summary' }, j.summary || (isActiveJobStatus(j.status) ? '正在执行…' : '—')),
          h('span', { class: 'job-mini-time' }, relativeTime(j.startedAt || j.createdAt)),
          icon('chevronRight', 14, 'chev'));
      }))
      : emptyState({
        iconName: 'publish', title: '还没有发布记录',
        description: '完成一次正式发布后，任务记录与实时日志会出现在这里。', compact: true,
        action: h('a', { class: 'btn btn-secondary btn-sm', href: '/admin/publish' }, '前往发布中心'),
      }));

  /* ------------------------- 分类分布 ------------------------- */
  const maxCat = Math.max(1, ...categories.map((c) => Number(c.count) || 0));
  const categoryCard = categories.length
    ? h('section', { class: 'card', attrs: { 'aria-labelledby': 'cat-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'cat-title' } }, h('span', { class: 'head-icon' }, icon('hash', 17)), '分类分布'),
        h('a', { class: 'section-link', href: '/admin/articles' }, '筛选文章', icon('arrowRight', 14))),
      h('div', { class: 'card-body' },
        h('div', { class: 'cat-bars' }, categories.slice(0, 6).map((c) => h('a', { class: 'cat-bar-row', href: `/admin/articles?category=${encodeURIComponent(c.name)}` },
          h('span', { class: 'cat-bar-name', attrs: { title: c.name } }, c.name),
          h('span', { class: 'cat-bar-track' }, h('span', { class: 'cat-bar-fill', style: { width: `${Math.max(4, Math.round(((Number(c.count) || 0) / maxCat) * 100))}%` } })),
          h('span', { class: 'cat-bar-num' }, String(c.count ?? 0)))))))
    : null;

  /* ------------------------- 组装 ------------------------- */
  mount(container,
    hero,
    statGrid,
    h('div', { class: 'dash-grid' },
      h('div', { class: 'dash-col' },
        recentArticlesCard,
        pendingPanel),
      h('div', { class: 'dash-col' },
        recentJobsCard,
        healthCard,
        categoryCard)),
    h('p', { class: 'hint-inline', style: { marginTop: '18px', textAlign: 'center' } },
      `数据生成于 ${formatDateTime(data.generatedAt)} · 工作区 ${ws.path || '—'}`));

  // 最近发布任务卡中的“立即发布”已由 hero 改写；清理：无定时器
  return () => {};
}
