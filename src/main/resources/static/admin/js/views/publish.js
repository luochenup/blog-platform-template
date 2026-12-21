/**
 * views/publish.js — 发布中心
 * 状态横幅 · 待发布清单（按文章/图片/其他分组）· 三个动作 · 任务历史 · 实时日志面板。
 * 日志按 offset 增量轮询（1.2s），终态停止；当前无打开任务但存在 RUNNING 任务时自动接管。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, debounce, formatDateTime, relativeTime,
  formatDuration, formatNumber, emptyState, confirmDialog, skeletonLine, sectionHeading, jobStatusBadge,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { contentEl } from '../shell.js';
import { replaceQuery, navigate } from '../router.js';
import { setPublishState, refreshPending } from '../pending.js';
import {
  jobTypeMeta, isActiveJobStatus, pendingSummaryText, groupChanges, gitStatusLabel, gitStatusTone,
  runFormalPublish, runFastPublish, requestPublish, confirmPublishDialog, runPublishRepair,
} from '../publish-actions.js';

const POLL_MS = 1200;
const JOBS_PAGE_SIZE = 12;
const ANSI_RE = /\u001b\[[0-9;?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)|\u001b[@-_]/g;

function stripAnsi(text) {
  return String(text ?? '').replace(ANSI_RE, '');
}

export async function renderPublish(ctx) {
  const container = contentEl();
  let disposed = false;
  let seq = 0;
  let state = null;                  // /api/publish/state
  let jobs = [];
  let jobsTotal = 0;
  let jobsPage = Math.max(1, Number.parseInt(ctx.query.page, 10) || 1);
  let lastSuccess = null;

  // 日志状态
  let selectedJobId = null;
  let selectedJob = null;
  let logContent = '';
  let logNextOffset = 0;
  let logDone = true;
  let logStatus = null;
  let logPollTimer = null;
  let logAbort = null;
  let logLoading = false;
  let logRequestSeq = 0;
  let logWasLive = false;
  let lastStateFetch = 0;
  let statePollTimer = null;

  let gridEl, stateBannerEl, jobsRegionEl, logRegionEl;
  let diagnosisEl = null;
  let panelState = 'loading';
  let diagnosing = false;
  let repairing = false;

  /* ---------- 初始骨架 ---------- */
  mount(container, h('div', { class: 'publish-page' },
    h('div', { style: { display: 'grid', gap: '10px', marginBottom: '18px' } },
      skeletonLine('100px', 10), skeletonLine('220px', 30), skeletonLine('420px', 12)),
    h('div', { class: 'card skeleton-card' }, skeletonLine('100%', 84)),
    h('div', { class: 'card skeleton-card' }, skeletonLine('30%', 16), skeletonLine('100%', 42), skeletonLine('100%', 42))));

  /* ---------- 静态骨架（加载完成后挂载） ---------- */
  const headEl = pageHeader({
    eyebrow: 'Release · 发布中心',
    title: '发布中心',
    description: '把改好的文章、图片与配置，稳妥地送上线上。每一次发布都有日志与记录可查。',
    actions: h('button', { class: 'btn btn-secondary btn-sm', type: 'button', dataset: { action: 'refresh' } }, icon('refresh', 15), '刷新状态'),
  });

  stateBannerEl = h('div', { dataset: { region: 'publish-banner' } });
  gridEl = h('div', { class: 'publish-layout', dataset: { region: 'publish-main' } });
  jobsRegionEl = h('div', { dataset: { region: 'publish-jobs' } });
  logRegionEl = h('div', { class: 'publish-log-region', dataset: { region: 'publish-log' } });

  /* ---------- 数据加载 ---------- */
  async function loadAll({ silent = false } = {}) {
    const mySeq = ++seq;
    try {
      const [st, jobsRes] = await Promise.all([
        api.getPublishState(),
        api.getPublishJobs({ page: jobsPage, size: JOBS_PAGE_SIZE }),
      ]);
      if (disposed || mySeq !== seq) return;
      state = st;
      lastSuccess = st?.lastSuccess || null;
      jobs = Array.isArray(jobsRes?.items) ? jobsRes.items : [];
      jobsTotal = Number(jobsRes?.total) || 0;
      setPublishState(st);
      lastStateFetch = Date.now();

      // 若当前没有打开任务但存在 RUNNING 任务 → 自动打开日志并轮询
      const active = st?.activeJob || null;
      if (active && (active.status === 'RUNNING' || active.status === 'QUEUED')) {
        if (!selectedJobId) {
          // 优先使用 URL 里指定的 job；否则使用运行中的任务
          const fromQuery = Number.parseInt(ctx.query.job, 10);
          if (fromQuery && fromQuery !== active.id) {
            // 查询参数指定了其他任务（历史查看），不强制切换
          } else {
            openJobLog(active.id, { job: active, auto: true, fromQuery: Boolean(ctx.query.job) });
          }
        } else if (selectedJobId === active.id && (!selectedJob || selectedJob.status !== active.status)) {
          selectedJob = { ...(selectedJob || {}), ...active };
        }
      }
      // 若打开的是终态任务，而其状态在服务端已变化（如刚结束），同步一次任务信息
      if (selectedJobId) {
        const inList = jobs.find((j) => j.id === selectedJobId);
        if (inList && (!selectedJob || (selectedJob.status !== inList.status))) {
          selectedJob = { ...(selectedJob || {}), ...inList };
          if (!isActiveJobStatus(inList.status)) stopLogPolling();
        }
      }

      if (panelState !== 'ready') {
        panelState = 'ready';
        buildLayout();
      }
      renderAll();
      // 最近一次失败还没有诊断（例如旧版本留下的任务）：自动请求一次服务端诊断。
      const lf = st?.lastFailure;
      if (!st?.running && lf?.id && lf.status === 'FAILED' && !lf.diagnosis && !diagnosing) {
        const ls = st?.lastSuccess;
        const lfAt = new Date(lf.finishedAt || lf.createdAt || 0).getTime();
        const lsAt = ls ? new Date(ls.finishedAt || ls.createdAt || 0).getTime() : 0;
        if (!ls || lfAt >= lsAt) {
          // 延迟一点，避免和首屏渲染抢资源。
          setTimeout(() => { if (!disposed && !diagnosing) diagnoseJob(lf.id); }, 60);
        }
      }
      // 有运行中任务时，状态每 5 秒刷新一次（兜底；日志轮询本身会更快地反映终态）
      scheduleStatePoll();
    } catch (err) {
      if (disposed || mySeq !== seq) return;
      if (!silent || panelState !== 'ready') {
        mount(container, errorState(err?.message || '发布中心加载失败。', () => { panelState = 'loading'; loadAll(); }));
      }
    }
  }

  function scheduleStatePoll() {
    clearTimeout(statePollTimer);
    if (disposed) return;
    const active = state?.running || isActiveJobStatus(selectedJob?.status);
    statePollTimer = setTimeout(async () => {
      if (disposed) return;
      if (panelState !== 'ready') return;
      // 运行中：轻量刷新 state + 任务列表（不打断日志轮询）
      await loadAll({ silent: true });
    }, active ? 5000 : 30000);
  }

  /* ---------- 布局组装 ---------- */
  function buildLayout() {
    mount(container, h('div', { class: 'publish-page' },
      headEl,
      stateBannerEl,
      diagnosisEl = h('div', { class: 'publish-diagnosis-region', dataset: { region: 'publish-diagnosis' } }),
      logRegionEl,
      gridEl,
      jobsRegionEl));
    // 刷新状态按钮
    headEl.querySelector('[data-action="refresh"]')?.addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      try { await loadAll(); await refreshPending(); toast('状态已刷新。', { type: 'success', duration: 1800 }); }
      finally { btn.disabled = false; }
    });
    // 初始绑定一次（切换路由后 headEl 重新挂载不会重复绑定，因为 buildLayout 只执行一次）
  }

  /* ---------- 总体渲染 ---------- */
  function renderAll() {
    renderBanner();
    renderDiagnosisPanel();
    renderMain();
    renderLogRegion();
    renderJobs();
    updateTitle();
  }

  function updateTitle() {
    if (ctx.setTitle) ctx.setTitle('发布中心');
  }

  /* ---------- 状态横幅 ---------- */
  function renderBanner() {
    if (!stateBannerEl) return;
    if (!state) { stateBannerEl.replaceChildren(); return; }
    const running = Boolean(state.running || isActiveJobStatus(state.activeJob?.status));
    const activeJob = state.activeJob || null;
    const deployEnabled = state.deployEnabled !== false;
    const ls = lastSuccess || state.lastSuccess || null;
    const lf = state.lastFailure || null;
    const pending = state.pending || { total: 0 };
    const failed = !running && lf?.status === 'FAILED' && (!ls || new Date(lf.finishedAt || lf.createdAt || 0) >= new Date(ls.finishedAt || ls.createdAt || 0));
    const cls = running ? 'is-running' : (failed ? 'is-error' : '');

    let title, desc, meta;
    if (running && activeJob) {
      const metaType = jobTypeMeta(activeJob.type);
      title = [h('span', { class: 'publish-live-dot', attrs: { 'aria-hidden': 'true' } }), `正在执行：${metaType.label}`, badge('运行中', 'blue', { dot: true })];
      desc = [h('span', null, activeJob.summary || `${metaType.desc} 任务 #${activeJob.id} 正在运行。`), ' ', h('span', { class: 'muted' }, '可查看下方实时日志。')];
      meta = [
        h('span', { class: 'pmeta' }, icon('terminal', 13), '任务 #', String(activeJob.id)),
        h('span', { class: 'pmeta' }, icon('clock', 13), '开始于 ', h('strong', null, formatDateTime(activeJob.startedAt || activeJob.createdAt))),
        isActiveJobStatus(selectedJob?.status) && selectedJob?.id === activeJob.id ? h('span', { class: 'pmeta' }, '已运行 ', h('strong', { dataset: { elapsed: true } }, liveElapsed(activeJob.startedAt))) : null,
      ];
    } else if (failed) {
      const diag = lf.diagnosis;
      title = [icon('alert', 20), '最近一次发布失败', badge('已自动诊断', diag ? 'amber' : 'neutral', { dot: true })];
      desc = [h('span', null, `任务 #${lf.id}：${diag?.title || lf.errorMessage || lf.summary || '发布失败'}。`),
        h('span', { class: 'muted' }, ' 下方已给出原因与修复建议。')];
      meta = [
        h('span', { class: 'pmeta' }, icon('clock', 13), '失败于 ', h('strong', null, formatDateTime(lf.finishedAt || lf.createdAt))),
        h('span', { class: 'pmeta' }, icon('branch', 13), '分支 ', h('strong', null, state.branch || '—'), ' · ', h('span', { class: 'mono' }, state.commitShort || '——')),
        ls ? h('span', { class: 'pmeta' }, icon('check', 13), '上次成功 ', h('strong', null, formatDateTime(ls.finishedAt || ls.createdAt))) : null,
        h('span', { class: 'pmeta' }, icon('layers', 13), pending.total > 0 ? `待发布 ${pending.total} 项` : '没有待发布变更'),
      ];
    } else if (ls) {
      title = [icon('check', 20), '当前没有运行中的任务', ls.status === 'SUCCESS' ? badge('上次成功', 'green', { dot: true }) : null];
      desc = [h('span', null, `上次成功发布：${formatDateTime(ls.finishedAt || ls.createdAt)}（${relativeTime(ls.finishedAt || ls.createdAt)}）。`)];
      meta = [
        h('span', { class: 'pmeta' }, icon('branch', 13), '分支 ', h('strong', null, state.branch || '—'), ' · ', h('span', { class: 'mono' }, state.commitShort || '——')),
        h('span', { class: 'pmeta' }, icon('clock', 13), '耗时 ', h('strong', null, formatDuration(ls.durationMs ?? (ls.finishedAt && ls.startedAt ? new Date(ls.finishedAt) - new Date(ls.startedAt) : null)))),
        h('span', { class: 'pmeta' }, icon('layers', 13), pending.total > 0
          ? `待发布 ${pending.total} 项（${pendingSummaryText(pending)}）`
          : '没有待发布变更'),
      ];
    } else {
      title = [icon('publish', 20), '还没有发布记录'];
      desc = ['这是第一次准备上线。确认待发布清单无误后，点击「正式发布上线」。'];
      meta = [
        h('span', { class: 'pmeta' }, icon('branch', 13), '分支 ', h('strong', null, state.branch || '—'), ' · ', h('span', { class: 'mono' }, state.commitShort || '——')),
        h('span', { class: 'pmeta' }, icon('layers', 13), pending.total > 0 ? `待发布 ${pending.total} 项` : '没有待发布变更'),
      ];
    }

    const bannerActions = [
      !deployEnabled ? badge('部署未启用', 'amber') : null,
    ];
    if (running && activeJob) {
      bannerActions.push(h('button', { class: 'btn btn-soft btn-sm', type: 'button', on: { click: () => { if (!selectedJobId || selectedJobId !== activeJob.id) openJobLog(activeJob.id, { job: activeJob }); logRegionEl.scrollIntoView({ behavior: 'smooth', block: 'start' }); } } }, icon('terminal', 14), '查看实时日志'));
    } else if (failed && lf?.diagnosis?.repairable) {
      bannerActions.push(h('button', { class: 'btn btn-primary btn-sm', type: 'button', disabled: repairing?.jobId === lf.id, on: { click: () => repairJob(lf) } }, icon(lf.diagnosis.repairAction === 'VERIFY' ? 'shield' : 'send', 14), lf.diagnosis.repairAction === 'VERIFY' ? '一键修复：重新核验' : '一键修复：重新发布'));
    } else {
      bannerActions.push(h('button', { class: 'btn btn-secondary btn-sm', type: 'button', on: { click: () => { loadAll(); refreshPending(); } }, attrs: { title: '刷新待发布状态' } }, icon('refresh', 14), '刷新'));
    }

    const banner = h('section', { class: `publish-status-banner ${cls}`.trim(), attrs: { 'aria-live': 'polite', 'aria-label': '发布状态' } },
      h('div', { class: 'publish-status-main' },
        h('span', { class: 'publish-status-orb' }, running ? h('span', { class: 'spinner spinner-md', attrs: { 'aria-label': '任务运行中' } }) : icon(failed ? 'alert' : 'publish', 22)),
        h('div', { class: 'publish-status-copy' },
          h('div', { class: 'publish-status-title' }, ...title),
          h('p', { class: 'publish-status-desc' }, ...desc),
          h('div', { class: 'publish-status-meta' }, ...meta))),
      h('div', { class: 'flex-row' }, ...bannerActions));
    mount(stateBannerEl, banner);
  }

  function liveElapsed(startIso) {
    if (!startIso) return '—';
    const d = new Date(startIso);
    if (Number.isNaN(d.getTime())) return '—';
    return formatDuration(Math.max(0, Date.now() - d.getTime()));
  }

  /* ---------- 失败自动诊断 ---------- */
  /** 当前需要在横幅下方解释的任务：优先正在查看的任务，其次最近一次失败任务。 */
  function diagnosisTargetJob() {
    const fromSelected = selectedJob?.id ? (jobs.find((j) => j.id === selectedJob.id) || selectedJob) : null;
    if (fromSelected && fromSelected.status === 'FAILED') return fromSelected;
    const lf = state?.lastFailure;
    const ls = state?.lastSuccess;
    if (lf?.id) {
      const lfAt = new Date(lf.finishedAt || lf.createdAt || 0).getTime();
      const lsAt = ls ? new Date(ls.finishedAt || ls.createdAt || 0).getTime() : 0;
      if (!ls || lfAt >= lsAt) return lf;
    }
    const failed = jobs.find((j) => j.status === 'FAILED');
    return failed && (!ls || new Date(failed.finishedAt || failed.createdAt || 0) >= new Date(ls.finishedAt || ls.createdAt || 0)) ? failed : null;
  }

  function renderDiagnosisPanel() {
    if (!diagnosisEl) return;
    const job = diagnosisTargetJob();
    if (!job) { diagnosisEl.replaceChildren(); return; }
    const diagnosingNow = diagnosing && diagnosing.jobId === job.id;
    const repairingNow = repairing && repairing.jobId === job.id;
    const running = Boolean(state?.running || isActiveJobStatus(state?.activeJob?.status));
    const diag = job.diagnosis;

    const head = h('div', { class: 'diag-head' },
      h('span', { class: 'diag-head-icon' }, icon('alert', 19)),
      h('div', { class: 'diag-head-copy' },
        h('div', { class: 'diag-title-row' },
          h('h2', { class: 'diag-title' }, diag?.title || (diagnosingNow ? '正在分析失败原因…' : '发布任务失败，等待诊断')),
          job.repairOf ? badge(`修复任务 · 原任务 #${job.repairOf}`, 'blue') : null,
          job.autoRepair ? badge('自动修复', 'amber') : null),
        h('p', { class: 'diag-sub' }, `任务 #${job.id} · ${jobTypeMeta(job.type).short} · 失败于 ${formatDateTime(job.finishedAt || job.createdAt)}`)),
      !diag ? null : badge(repairableLabel(diag), diag.repairable ? 'amber' : 'neutral', { dot: true }));

    const evidence = Array.isArray(diag?.evidence) ? diag.evidence : [];
    const detail = diag?.detail || (diagnosingNow
      ? '正在读取任务日志、比对本地与远端 Git 版本，并探测线上页面。稍等片刻即可看到结论。'
      : (job.errorMessage || '还没有诊断结果。可以点击「重新诊断」，平台会读取日志并检查线上状态。'));

    const actionHint = diag?.repairable && diag?.repairAction
      ? (diag.repairAction === 'VERIFY'
        ? '推荐修复：只读线上核验（不会重新构建，也不会再次推送代码）。'
        : '推荐修复：重新发布当前待发布改动（会重新运行测试、构建并推送）。')
      : (diag ? '该失败需要先处理对应问题，暂不支持自动修复。' : null);

    const actions = h('div', { class: 'diag-actions' },
      !diag || diagnosingNow
        ? h('button', { class: 'btn btn-secondary btn-sm', type: 'button', disabled: true }, icon('refresh', 14), '分析中…')
        : h('button', {
            class: 'btn btn-secondary btn-sm', type: 'button', disabled: diagnosingNow || repairingNow,
            on: { click: () => diagnoseJob(job.id) },
          }, icon('refresh', 14), '重新诊断'),
      diag?.repairable && diag?.repairAction
        ? h('button', {
            class: 'btn btn-primary btn-sm', type: 'button', disabled: running || repairingNow || diagnosingNow,
            attrs: { title: running ? '当前有发布任务正在运行，结束后才能修复' : '' },
            on: { click: () => repairJob(job) },
          }, icon(diag.repairAction === 'VERIFY' ? 'shield' : 'send', 14),
            repairingNow ? '正在提交修复…' : (diag.repairAction === 'VERIFY' ? '一键修复：重新核验' : '一键修复：重新发布'))
        : null,
      !diag?.repairable && diag?.category === 'BUILD_OR_TEST_FAILED'
        ? h('button', { class: 'btn btn-secondary btn-sm', type: 'button', on: { click: () => openJobLog(job.id, { job, scroll: true }) } }, icon('terminal', 14), '查看失败日志')
        : null);

    const panel = h('section', { class: 'publish-diagnosis-card', attrs: { 'aria-label': '发布失败诊断' } },
      head,
      h('p', { class: 'diag-detail' }, detail),
      evidence.length ? h('details', { class: 'diag-evidence', attrs: { open: diag?.category === 'INTERRUPTED_RESTART' } },
        h('summary', null, icon('info', 13), `判断依据（${evidence.length} 项）`),
        h('ul', null, evidence.map((line) => h('li', null, line)))) : null,
      h('div', { class: 'diag-foot' },
        h('span', { class: 'diag-hint' }, icon('info', 13), actionHint || '可展开下方任务日志查看完整输出。'),
        actions));
    mount(diagnosisEl, panel);
  }

  function repairableLabel(diag) {
    if (!diag) return '';
    if (diag.repairable) return diag.repairAction === 'VERIFY' ? '可自动核验修复' : '可修复重试';
    return '需人工处理';
  }

  async function diagnoseJob(jobId) {
    if (!jobId || diagnosing) return;
    diagnosing = { jobId };
    renderDiagnosisPanel();
    try {
      const fresh = await api.diagnosePublishJob(jobId);
      if (fresh) {
        mergeJob(fresh);
        if (selectedJobId === jobId) selectedJob = { ...(selectedJob || {}), ...fresh };
        if (fresh.diagnosis?.category === 'INTERRUPTED_RESTART' || fresh.diagnosis?.category === 'VERIFY_INCOMPLETE') {
          toast(fresh.diagnosis.title || '已完成诊断', { type: fresh.diagnosis.repairable ? 'info' : 'warning', duration: 4200 });
        }
      }
    } catch (err) {
      toast(err?.message || '重新诊断失败，请稍后重试。', { type: 'error' });
    } finally {
      diagnosing = false;
      await loadAll({ silent: true }).catch(() => {});
      renderDiagnosisPanel();
    }
  }

  function mergeJob(fresh) {
    const idx = jobs.findIndex((j) => j.id === fresh.id);
    if (idx >= 0) jobs[idx] = { ...jobs[idx], ...fresh };
  }

  async function repairJob(job) {
    if (!job || repairing) return;
    repairing = { jobId: job.id };
    renderDiagnosisPanel();
    try {
      const res = await runPublishRepair(job, {
        onStarted: (started) => {
          if (started?.id) {
            resetJobsPage();
            loadAll({ silent: true }).then(() => openJobLog(started.id, { job: started, fromAction: true }));
          }
        },
      });
      if (res?.job?.id) {
        resetJobsPage();
        await loadAll({ silent: true });
        openJobLog(res.job.id, { job: res.job, fromAction: true });
      }
    } finally {
      repairing = false;
      renderDiagnosisPanel();
    }
  }

  /* ---------- 主区域：待发布清单 + 动作 ---------- */
  function renderMain() {
    if (!gridEl || !state) return;
    const pending = state.pending || { total: 0, changes: [], articles: 0, moments: 0, images: 0, other: 0 };
    const running = Boolean(state.running || isActiveJobStatus(state.activeJob?.status));
    const deployEnabled = state.deployEnabled !== false;

    /* --- 待发布变更卡 --- */
    const changes = Array.isArray(pending.changes) ? pending.changes : [];
    const groups = groupChanges(changes);
    const groupMeta = [
      { key: 'article', label: '文章', iconName: 'article', items: groups.article, count: pending.articles ?? groups.article.length },
      { key: 'moment', label: '说说', iconName: 'quote', items: groups.moment, count: pending.moments ?? groups.moment.length },
      { key: 'image', label: '图片', iconName: 'image', items: groups.image, count: pending.images ?? groups.image.length },
      { key: 'other', label: '其他文件（代码 / 配置）', iconName: 'layers', items: groups.other, count: pending.other ?? groups.other.length },
    ];
    const GROUP_LIMIT = 40;

    const openGroups = new Set(changes.length > 40 ? [] : ['article', 'moment', 'image', 'other']);
    const groupsWrap = h('div', { class: 'pending-groups' });
    let anyGroup = false;

    for (const g of groupMeta) {
      if (!g.count && !g.items.length) continue;
      anyGroup = true;
      const itemsEl = h('div', { class: 'change-group-items', hidden: !openGroups.has(g.key) });
      const moreBtn = h('button', { class: 'change-group-more', type: 'button', hidden: true }, icon('chevronDown', 13), `展开其余 ${Math.max(0, g.count - GROUP_LIMIT)} 项`);
      function renderGroupItems(expanded) {
        itemsEl.replaceChildren(...g.items.slice(0, expanded ? 9999 : GROUP_LIMIT).map((c) => h('div', { class: 'change-item' },
          h('span', { class: `change-status${c.status === '??' ? ' is-new' : (c.status || '').startsWith('D') ? ' is-del' : ''}`, attrs: { title: `Git 状态 ${c.status || ''}` } }, c.status || 'Δ'),
          h('span', { class: 'change-path', attrs: { title: c.path } }, renderPath(c.path)),
          h('span', { class: 'change-kind' }, badge(gitStatusLabel(c.status), gitStatusTone(c.status))))));
        const remaining = g.items.length - GROUP_LIMIT;
        moreBtn.hidden = remaining <= 0 || expanded;
        moreBtn.replaceChildren(icon('chevronDown', 13), `展开其余 ${remaining} 项`);
      }
      renderGroupItems(false);
      moreBtn.addEventListener('click', () => { renderGroupItems(true); });
      const groupEl = h('div', { class: 'change-group' },
        h('div', { class: 'change-group-head' },
          icon(g.iconName, 14), h('span', null, g.label), h('span', { class: 'cg-count' }, `· ${g.count} 项`),
          h('span', { class: 'toolbar-spacer' }),
          h('button', {
            class: 'link-btn is-muted', type: 'button', style: { fontSize: '11.5px', fontWeight: 500 },
            attrs: { 'aria-expanded': 'true' },
            on: { click: (e) => {
              const hiddenNow = !itemsEl.hidden;
              itemsEl.hidden = hiddenNow;
              moreBtn.hidden = hiddenNow || g.items.length <= GROUP_LIMIT;
              e.currentTarget.setAttribute('aria-expanded', hiddenNow ? 'false' : 'true');
              e.currentTarget.replaceChildren(document.createTextNode(hiddenNow ? '展开' : '收起'), icon(hiddenNow ? 'chevronDown' : 'chevronDown', 12));
            } },
          }, '收起', icon('chevronDown', 12))),
        itemsEl, moreBtn);
      groupsWrap.appendChild(groupEl);
    }

    const pendingCard = h('section', { class: 'card card-flush pending-card', attrs: { 'aria-labelledby': 'pending-list-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'pending-list-title' } },
          h('span', { class: 'head-icon' }, icon('layers', 17)), '待发布变更',
          h('span', { class: 'section-count' }, String(pending.total ?? 0))),
        pending.total > 0
          ? h('div', { class: 'pending-counts' },
            h('span', { class: 'cnt' }, `文章 ${pending.articles || 0}`),
            h('span', { class: 'cnt' }, `说说 ${pending.moments || 0}`),
            h('span', { class: 'cnt' }, `图片 ${pending.images || 0}`),
            h('span', { class: 'cnt' }, `其他 ${pending.other || 0}`))
          : badge('已与线上同步', 'green', { dot: true })),
      pending.total > 0
        ? [anyGroup ? groupsWrap : h('div', { class: 'pending-card-empty' }, h('p', { class: 'hint-inline' }, pendingSummaryText(pending))),
          (pending.total || 0) > changes.length
            ? h('p', { class: 'change-more' }, `服务端共报告 ${pending.total} 项变更，其中 ${changes.length} 项有明细。`) : null,
          (pending.other || 0) > 0
            ? h('p', { class: 'notice is-amber pending-card-note' }, icon('alert', 15),
              h('span', null, '检测到 ', h('strong', null, `${pending.other} 个代码 / 配置等非内容改动`), '。正式发布时需要在确认框中明确勾选「一并发布」才会继续。')) : null]
        : h('div', { class: 'pending-card-empty' }, emptyState({
          iconName: 'check', title: '没有等待发布的变更',
          description: '当前文章、说说、草稿与图床都已与线上一致。编辑文章、发条说说或上传图片后，这里会出现新的待发布项。',
          compact: true,
          action: h('a', { class: 'btn btn-secondary btn-sm', href: '/admin/articles' }, icon('article', 14), '去写文章'),
        })),
      pending.total > 0 ? h('div', { class: 'pending-foot' },
        h('span', { class: 'hint-inline' }, icon('info', 13), ' 仅内容改动可使用快速发布；含代码/配置改动时请用正式发布并在确认框勾选。'),
        h('span', { class: 'hint-inline' }, `分支 ${state.branch || '—'} · ${state.commitShort || '——'}`)) : null);

    /* --- 动作卡 --- */
    function actionButton({ type, title, desc, iconName, cls, disabled, onClick }) {
      const btn = h('button', { class: `publish-action ${cls || ''}`, type: 'button', disabled },
        h('span', { class: 'publish-action-icon' }, icon(iconName, 19)),
        h('span', { class: 'publish-action-copy' },
          h('span', { class: 'publish-action-title' }, title),
          h('span', { class: 'publish-action-desc' }, desc)),
        icon('arrowRight', 16, 'publish-action-arrow'));
      btn.addEventListener('click', onClick);
      return btn;
    }

    const disabledReason = !deployEnabled
      ? '部署未启用（见系统信息），暂时不能发起发布任务。'
      : running
        ? '当前有发布任务正在运行，结束后才能发起新的任务。'
        : null;

    const fastBtn = actionButton({
      type: 'FAST_PUBLISH', iconName: 'bolt', cls: 'is-fast',
      title: [h('span', null, '快速发布上线'), pending.total > 0 && pending.other === 0 ? h('span', { class: 'badge badge-blue' }, '跳过本地构建') : null],
      desc: pending.other > 0
        ? `仅内容改动可用；当前有 ${pending.other} 个代码/配置改动，请使用正式发布。`
        : '仅内容改动时可用：运行配置的检查并推送，跳过本地构建。',
      disabled: Boolean(disabledReason) || pending.total === 0 || pending.other > 0,
      onClick: async () => {
        await startFast();
      },
    });

    const publishBtn = actionButton({
      type: 'PUBLISH', iconName: 'send', cls: 'is-primary',
      title: [h('span', null, '正式发布上线'), pending.total > 0 ? h('span', { class: 'badge badge-amber' }, `${pending.total} 项待发布`) : null],
      desc: pending.other > 0
        ? `检查 + 构建 + Git 推送；包含 ${pending.other} 个代码/配置改动，需在确认框勾选。约一至十分钟。`
        : '运行已配置的检查与构建，再推送快照。由托管平台继续部署。',
      disabled: Boolean(disabledReason) || pending.total === 0,
      onClick: async () => {
        await startFormal();
      },
    });

    const dryBtn = actionButton({
      type: 'DRY_RUN', iconName: 'play', cls: 'is-dry',
      title: '隔离预演',
      desc: '在隔离环境运行测试与构建，不推送、不影响线上。',
      disabled: Boolean(disabledReason),
      onClick: () => startSimple('DRY_RUN'),
    });

    const verifyBtn = actionButton({
      type: 'VERIFY', iconName: 'shield', cls: 'is-verify',
      title: '检查线上站点',
      desc: '按配置检查线上站点；Git 模式只验证可访问性，不证明新版本已上线。',
      disabled: Boolean(disabledReason),
      onClick: () => startSimple('VERIFY'),
    });

    const warnNotice = disabledReason
      ? h('p', { class: 'notice is-amber publish-deploy-warning' }, icon('alert', 15), disabledReason)
      : pending.total === 0
        ? h('p', { class: 'notice is-pine publish-deploy-warning' }, icon('info', 15), '没有待发布变更时无需正式发布；仍可执行「隔离预演」或「检查线上站点」。')
        : pending.other > 0
          ? h('p', { class: 'notice is-amber publish-deploy-warning' }, icon('alert', 15), `有 ${pending.other} 项代码/配置改动：快速发布不可用，请使用正式发布（发布前会要求确认一并发布）。`)
          : h('p', { class: 'notice is-pine publish-deploy-warning' }, icon('bolt', 15), '当前只有内容改动，可使用「快速发布上线」：跳过本地构建，运行已配置的检查并推送。');

    const actionsCard = h('section', { class: 'card publish-actions-card', attrs: { 'aria-labelledby': 'publish-actions-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'publish-actions-title' } }, h('span', { class: 'head-icon' }, icon('publish', 17)), '发布操作')),
      h('div', { class: 'card-body' },
        fastBtn, publishBtn, dryBtn, verifyBtn,
        warnNotice,
        h('p', { class: 'publish-actions-note' }, '同一时间只允许一个发布任务；任务运行期间会实时显示日志，可随时取消。')));

    /* --- 部署信息卡 --- */
    const ls = lastSuccess || state.lastSuccess || null;
    const lastJob = jobs[0] || null;
    const deployCard = h('section', { class: 'card', attrs: { 'aria-labelledby': 'deploy-info-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'deploy-info-title' } }, h('span', { class: 'head-icon' }, icon('branch', 17)), '发布通道')),
      h('div', { class: 'card-body' },
        h('div', { class: 'deploy-meta-list' },
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '部署状态'), h('span', { class: 'deploy-meta-val' }, deployEnabled ? badge('已启用', 'green', { dot: true }) : badge('未启用', 'amber', { dot: true }))),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '当前分支'), h('span', { class: 'deploy-meta-val mono' }, state.branch || '—')),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '当前提交'), h('span', { class: 'deploy-meta-val mono' }, state.commitShort || '——')),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '站点地址'), h('span', { class: 'deploy-meta-val' }, state.siteUrl ? h('a', { href: state.siteUrl, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, state.siteUrl, ' ', icon('external', 12)) : '—')),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '上次成功'), h('span', { class: 'deploy-meta-val' }, ls ? formatDateTime(ls.finishedAt || ls.createdAt) : '尚未成功发布')),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '上次耗时'), h('span', { class: 'deploy-meta-val mono' }, ls ? formatDuration(ls.durationMs ?? null) : '—')),
          h('div', { class: 'deploy-meta-row' }, h('span', { class: 'deploy-meta-key' }, '最近一次任务'), h('span', { class: 'deploy-meta-val' }, lastJob ? `${jobTypeMeta(lastJob.type).short} · ${lastJob.status}` : '—'))),
        h('div', { class: 'divider' }),
        h('p', { class: 'hint-inline', style: { lineHeight: 1.7 } }, 'Git 模式在独立快照中执行检查与构建，然后推送同一份快照。快速发布跳过本地构建。推送成功后请在 GitHub Actions、Vercel 等托管平台查看部署进度；线上检查只证明站点可访问。所有选项均可在「连接与配置」中修改。')));

    // 左列：待发布清单；右列：发布操作 + 发布通道
    mount(gridEl,
      h('div', { class: 'publish-col' }, pendingCard),
      h('div', { class: 'publish-col publish-side' }, actionsCard, deployCard));
  }

  function renderPath(path) {
    const s = String(path || '');
    const idx = s.lastIndexOf('/');
    if (idx <= 0) return h('span', null, s);
    return h('span', null, h('span', { class: 'cp-dir' }, s.slice(0, idx + 1)), s.slice(idx + 1));
  }

  async function startFormal() {
    await startPublish('PUBLISH');
  }

  async function startFast() {
    await startPublish('FAST_PUBLISH');
  }

  async function startPublish(type) {
    const pending = state?.pending || null;
    let job = null;
    const onStarted = (jb, info) => {
      // 冲突：已有任务运行中 → 直接接管它的日志
      if (info?.running && jb?.id) {
        resetJobsPage();
        openJobLog(jb.id, { job: jb, fromAction: true });
        loadAll({ silent: true });
      }
    };
    job = type === 'FAST_PUBLISH'
      ? await runFastPublish({ pending, onStarted })
      : await runFormalPublish({ pending, onStarted });
    if (job) {
      resetJobsPage();
      await loadAll({ silent: true });
      const jid = typeof job === 'object' ? job.id : null;
      if (jid) openJobLog(jid, { job: typeof job === 'object' ? job : null, fromAction: true });
    }
  }

  /** 发起新任务后回到任务历史第一页（新任务在最前） */
  function resetJobsPage() {
    if (jobsPage === 1) return;
    jobsPage = 1;
    const usp = new URLSearchParams(window.location.search);
    usp.delete('page');
    const qs = usp.toString();
    try { window.history.replaceState({ admin: true }, '', window.location.pathname + (qs ? `?${qs}` : '')); } catch { /* noop */ }
  }

  async function startSimple(type) {
    // 隔离预演与版本核验都不改动线上内容，按需求不设二次确认；
    // 仅“正式发布上线”必须经过确认弹窗（含无关代码/配置改动的勾选）。
    const res = await requestPublish(type, { includeOtherChanges: false });
    if (!res.ok) {
      if (res.code === 'JOB_RUNNING' && res.runningJob) {
        toast(res.message || '已有任务正在运行，已打开该任务的日志。', { type: 'warning' });
        await loadAll({ silent: true });
        openJobLog(res.runningJob.id, { job: res.runningJob });
      } else {
        toast(res.message || '任务提交失败，请稍后重试。', { type: 'error' });
      }
      return;
    }
    const job = res.job || {};
    toast('任务已提交，正在执行。', { type: 'success' });
    await loadAll({ silent: true });
    if (job.id) openJobLog(job.id, { job });
  }

  /* ---------- 任务历史 ---------- */
  function renderJobs() {
    if (!jobsRegionEl) return;
    const rows = jobs.map((j) => {
      const meta = jobTypeMeta(j.type);
      const active = j.id === selectedJobId;
      const commit = j.commitBefore || j.commitAfter
        ? h('span', { class: 'job-commit' }, h('span', null, (j.commitBefore || '——').slice(0, 7)), j.commitAfter ? [h('span', { class: 'arrow' }, '→'), h('span', null, j.commitAfter.slice(0, 7))] : null)
        : h('span', { class: 'job-commit is-empty' }, '—');
      const sub = j.status === 'FAILED' && j.errorMessage
        ? h('span', { class: 'job-sub is-error', attrs: { title: j.errorMessage } }, j.errorMessage)
        : j.summary ? h('span', { class: 'job-sub', attrs: { title: j.summary } }, j.summary) : null;
      const row = h('tr', {
        class: `job-row${active ? ' is-active' : ''}`, tabindex: '0',
        attrs: { 'aria-label': `查看任务 #${j.id} 日志：${meta.label}，${j.status}`, 'aria-selected': active ? 'true' : 'false' },
        dataset: { jobId: String(j.id) },
        on: {
          click: () => openJobLog(j.id, { job: j, scroll: true }),
          keydown: (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); openJobLog(j.id, { job: j, scroll: true }); } },
        },
      },
      h('td', { attrs: { 'data-label': '任务' } },
        h('span', { class: 'job-type-cell' }, icon(meta.icon, 15), `#${j.id} ${meta.short}`), sub),
      h('td', { attrs: { 'data-label': '状态' } }, jobStatusBadge(j.status)),
      h('td', { attrs: { 'data-label': '操作人' } }, h('span', { class: 'job-operator' }, j.operator || '—')),
      h('td', { attrs: { 'data-label': '耗时' } }, h('span', { class: 'job-duration job-elapsed' }, formatDuration(j.durationMs ?? null))),
      h('td', { attrs: { 'data-label': '开始时间' } },
        h('div', null, formatDateTime(j.startedAt || j.createdAt)),
        h('div', { class: 'hint-inline' }, relativeTime(j.startedAt || j.createdAt))),
      h('td', { attrs: { 'data-label': '提交' } }, commit));
      return row;
    });

    const table = jobs.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'data-table' },
        h('thead', null, h('tr', null,
          h('th', { attrs: { scope: 'col' } }, '类型 / 任务'),
          h('th', { attrs: { scope: 'col' } }, '状态'),
          h('th', { attrs: { scope: 'col' } }, '操作人'),
          h('th', { attrs: { scope: 'col' } }, '耗时'),
          h('th', { attrs: { scope: 'col' } }, '开始时间'),
          h('th', { attrs: { scope: 'col' } }, '提交'))),
        h('tbody', null, rows)))
      : emptyState({
        iconName: 'publish', title: '还没有任务记录',
        description: '发起一次正式发布、隔离预演或版本核验后，任务历史会出现在这里。',
        compact: true,
      });

    const pager = jobsTotal > JOBS_PAGE_SIZE ? h('div', { style: { padding: '0 18px 10px' } }, buildPagination({
      page: jobsPage, size: JOBS_PAGE_SIZE, total: jobsTotal, itemLabel: '条',
      onChange: (p) => {
        jobsPage = p;
        replaceQuery({ ...currentQuerySnapshot(), page: p > 1 ? p : '' });
        loadAll();
        jobsRegionEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
      },
    })) : null;

    mount(jobsRegionEl, h('section', { class: 'card card-flush jobs-card', attrs: { 'aria-labelledby': 'jobs-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'jobs-title' } }, h('span', { class: 'head-icon' }, icon('clock', 17)), '任务历史',
          h('span', { class: 'section-count' }, String(jobsTotal))),
        h('span', { class: 'hint-inline' }, icon('info', 13), ' 点击任意任务查看实时日志')),
      table, pager));
  }

  function currentQuerySnapshot() {
    return { job: selectedJobId || '' };
  }

  /* ---------- 日志面板 ---------- */
  let logTerminalEl = null;
  let logHeadEl = null;
  let logFootEl = null;

  function renderLogRegion() {
    if (!logRegionEl) return;
    if (!selectedJobId) {
      logTerminalEl = null;
      mount(logRegionEl, h('div', { class: 'publish-log-placeholder' },
        icon('terminal', 18),
        h('span', null, '点击下方任务历史中的任意任务，或发起新的发布任务，即可在这里查看实时日志。'),
        state?.activeJob ? h('button', { class: 'btn btn-soft btn-sm', type: 'button', on: { click: () => { const a = state.activeJob; openJobLog(a.id, { job: a }); } } }, icon('terminal', 14), '查看运行中任务') : null));
      return;
    }
    if (logTerminalEl && logRegionEl.contains(logTerminalEl)) {
      // 已存在：只更新头部/底部状态
      updateLogChrome();
      return;
    }
    const job = selectedJob || jobs.find((j) => j.id === selectedJobId) || { id: selectedJobId };
    const meta = jobTypeMeta(job.type);
    const status = logStatus || job.status || 'RUNNING';
    const statusMeta = { QUEUED: ['queued', '排队中'], RUNNING: ['running', '运行中'], SUCCESS: ['success', '成功'], FAILED: ['failed', '失败'], CANCELLED: ['cancelled', '已取消'] }[status] || ['running', status];

    const cancelBtn = h('button', { class: 'log-btn is-danger', type: 'button', hidden: !isActiveJobStatus(status) }, icon('stop', 13), '取消任务');
    cancelBtn.addEventListener('click', () => cancelSelectedJob());
    const followBtn = h('button', { class: 'log-btn', type: 'button', attrs: { title: '跳到底部' } }, icon('chevronDown', 13), '滚动到底部');
    followBtn.addEventListener('click', () => { if (logTerminalEl) logTerminalEl.scrollTop = logTerminalEl.scrollHeight; });
    const copyLogBtn = h('button', { class: 'log-btn', type: 'button' }, icon('copy', 13), '复制日志');
    copyLogBtn.addEventListener('click', async () => {
      try {
        const { copyToClipboard } = await import('../ui.js');
        await copyToClipboard(logContent || '');
        toast('日志已复制。', { type: 'success', duration: 2000 });
      } catch { toast('复制失败，请手动选择日志文本。', { type: 'error' }); }
    });
    const closeBtn = h('button', { class: 'log-btn', type: 'button', attrs: { 'aria-label': '关闭日志面板', title: '关闭日志面板' } }, icon('x', 14));
    closeBtn.addEventListener('click', () => closeJobLog());

    logHeadEl = h('div', { class: 'log-panel-head' },
      h('div', { class: 'log-panel-title' },
        icon('terminal', 16),
        h('span', null, meta.label, ' · ', '任务 #', String(job.id)),
        h('span', { class: `log-badge is-${statusMeta[0]}` }, statusMeta[1]),
        h('span', { class: 'log-job-meta' },
          job.operator ? h('span', null, `操作人 ${job.operator}`) : null,
          h('span', { class: 'lj-sep' }, '/'),
          h('span', null, job.startedAt || job.createdAt ? `开始于 ${formatDateTime(job.startedAt || job.createdAt)}` : '等待开始'))),
      h('div', { class: 'log-panel-actions' }, followBtn, copyLogBtn, cancelBtn, closeBtn));

    logTerminalEl = h('pre', { class: 'log-terminal', tabindex: '0', attrs: { role: 'log', 'aria-label': '任务实时日志', 'aria-live': 'off' } });
    logFootEl = h('div', { class: 'log-panel-foot' });

    const panel = h('section', { class: 'log-panel', attrs: { 'aria-label': '发布任务实时日志' } }, logHeadEl, logTerminalEl, logFootEl);
    mount(logRegionEl, panel);
    paintLogTerminal(true);
    updateLogChrome();
  }

  function updateLogChrome() {
    if (!logHeadEl || !logTerminalEl) return;
    const job = selectedJob || {};
    const status = logStatus || job.status || 'RUNNING';
    const active = isActiveJobStatus(status);
    const badgeEl = logHeadEl.querySelector('.log-badge');
    if (badgeEl) {
      const map = { QUEUED: ['queued', '排队中'], RUNNING: ['running', '运行中'], SUCCESS: ['success', '成功'], FAILED: ['failed', '失败'], CANCELLED: ['cancelled', '已取消'] };
      const [cls, label] = map[status] || ['running', status];
      badgeEl.className = `log-badge is-${cls}`;
      badgeEl.textContent = label;
    }
    const cancelBtn = logHeadEl.querySelector('.log-btn.is-danger');
    if (cancelBtn) cancelBtn.hidden = !active;
    if (logFootEl) {
      const meta = jobTypeMeta(job.type);
      const done = logDone || !active;
      mount(logFootEl,
        h('span', { class: `polling-indicator${active && !logDone ? ' is-live' : ''}` },
          h('span', { class: 'dot', attrs: { 'aria-hidden': 'true' } }),
          active && !logDone ? '每 1.2 秒自动刷新日志…' : (done ? '日志已加载完成' : '已暂停轮询')),
        h('span', null, `任务 #${job.id || selectedJobId} · ${meta.short} · 偏移 ${formatNumber(logNextOffset)} 字节 · ${logContent.split('\n').length} 行`));
    }
  }

  /** 把 logContent 增量写入终端（安全：仅用文本节点） */
  function paintLogTerminal(reset = false) {
    if (!logTerminalEl) return;
    if (reset) {
      if (!logContent) {
        logTerminalEl.replaceChildren(h('span', { class: 'log-empty' }, isActiveJobStatus(logStatus || selectedJob?.status) ? '等待任务输出…' : '这个任务没有产生日志输出。'));
      } else {
        logTerminalEl.textContent = stripAnsi(logContent);
      }
    } else {
      // 追加：重建全部文本（日志体积可控），并保持滚动到底部
      logTerminalEl.textContent = stripAnsi(logContent) || '';
      if (!logContent) logTerminalEl.replaceChildren(h('span', { class: 'log-empty' }, '等待任务输出…'));
    }
  }

  function scrollLogToBottom() {
    if (logTerminalEl) logTerminalEl.scrollTop = logTerminalEl.scrollHeight;
  }

  function stopLogPolling() {
    clearTimeout(logPollTimer);
    logPollTimer = null;
    if (logAbort) { try { logAbort.abort(); } catch { /* noop */ } logAbort = null; }
  }

  /** 打开某个任务的日志并开始轮询 */
  function openJobLog(jobId, { job = null, auto = false, fromQuery = false, fromAction = false, scroll = false } = {}) {
    const id = Number(jobId);
    if (!Number.isFinite(id)) return;
    stopLogPolling();
    selectedJobId = id;
    selectedJob = job || jobs.find((j) => j.id === id) || { id };
    logContent = '';
    logNextOffset = 0;
    logDone = false;
    logStatus = selectedJob?.status || 'RUNNING';
    logWasLive = isActiveJobStatus(logStatus);
    logRequestSeq += 1;
    logLoading = false;
    updateQueryJob(id);
    // 重建日志面板
    if (logTerminalEl) {
      const holder = logRegionEl.querySelector('.log-panel');
      if (holder) holder.remove();
      logTerminalEl = null; logHeadEl = null; logFootEl = null;
    }
    renderLogRegion();
    // 历史任务终态：仍需拉取一次全量日志（offset 0），done 后停止
    pollLogOnce();
    if (selectedJobId) {
      // 高亮任务行
      for (const row of jobsRegionEl.querySelectorAll('.job-row')) {
        const on = Number(row.dataset.jobId) === id;
        row.classList.toggle('is-active', on);
        row.setAttribute('aria-selected', on ? 'true' : 'false');
      }
    }
    if (scroll) {
      requestAnimationFrame(() => logRegionEl.scrollIntoView({ behavior: 'smooth', block: 'start' }));
    }
  }

  function closeJobLog() {
    stopLogPolling();
    selectedJobId = null;
    selectedJob = null;
    logTerminalEl = null; logHeadEl = null; logFootEl = null;
    updateQueryJob(null);
    renderLogRegion();
    for (const row of jobsRegionEl.querySelectorAll('.job-row')) {
      row.classList.remove('is-active');
      row.setAttribute('aria-selected', 'false');
    }
  }

  function updateQueryJob(id) {
    // 仅替换 URL，不触发重新渲染
    const usp = new URLSearchParams(window.location.search);
    if (id) usp.set('job', String(id)); else usp.delete('job');
    const qs = usp.toString();
    try { window.history.replaceState({ admin: true }, '', window.location.pathname + (qs ? `?${qs}` : '')); } catch { /* noop */ }
  }

  /** 轮询日志：每次用 nextOffset 请求；done 或终态后停止 */
  async function pollLogOnce() {
    if (disposed || !selectedJobId) return;
    const myReq = ++logRequestSeq;
    const jobId = selectedJobId;
    if (logLoading) return;
    logLoading = true;
    if (logAbort) { try { logAbort.abort(); } catch { /* noop */ } }
    logAbort = new AbortController();
    try {
      const res = await api.getPublishJobLog(jobId, logNextOffset, logAbort.signal);
      if (disposed || myReq !== logRequestSeq || jobId !== selectedJobId) return;
      const chunk = typeof res?.content === 'string' ? res.content : '';
      if (chunk) {
        logContent += chunk;
        logNextOffset = Number.isFinite(Number(res?.nextOffset)) ? Number(res.nextOffset) : logNextOffset + chunk.length;
      } else if (Number.isFinite(Number(res?.nextOffset))) {
        logNextOffset = Math.max(logNextOffset, Number(res.nextOffset));
      }
      if (res?.status) logStatus = res.status;
      logDone = Boolean(res?.done);

      // 首次渲染或增量：重建终端文本并滚到底部
      if (logTerminalEl) {
        if (!logContent) {
          logTerminalEl.replaceChildren(h('span', { class: 'log-empty' }, logDone ? '这个任务没有产生日志输出。' : '等待任务输出…'));
        } else {
          logTerminalEl.textContent = stripAnsi(logContent);
        }
        scrollLogToBottom();
      }
      if (selectedJob) selectedJob = { ...selectedJob, status: logStatus || selectedJob.status };
      updateLogChrome();

      if (logDone || !isActiveJobStatus(logStatus)) {
        stopLogPolling();
        updateLogChrome();
        // 任务结束：刷新 state、任务列表、待发布数
        await onJobFinished(jobId);
        return;
      }
    } catch (err) {
      if (err?.name === 'AbortError') return;
      if (disposed || myReq !== logRequestSeq) return;
      if (err?.status === 404) {
        logStatus = null;
        logDone = true;
        if (logTerminalEl) logTerminalEl.replaceChildren(h('span', { class: 'log-empty' }, '找不到这个任务的日志，可能记录已被清理。'));
        updateLogChrome();
        return;
      }
      // 其他错误（网络抖动等）：保持轮询，稍后重试
      if (logFootEl) {
        const ind = logFootEl.querySelector('.polling-indicator');
        if (ind) ind.textContent = `日志刷新失败，1.2 秒后重试…`;
      }
      logLoading = false;
      if (!disposed && selectedJobId === jobId) {
        logPollTimer = setTimeout(() => { logLoading = false; pollLogOnce(); }, POLL_MS);
      }
      return;
    } finally {
      if (myReq === logRequestSeq) logLoading = false;
    }
    // 继续轮询
    if (!disposed && selectedJobId === jobId && !logDone && isActiveJobStatus(logStatus)) {
      logPollTimer = setTimeout(() => { logLoading = false; pollLogOnce(); }, POLL_MS);
    }
  }

  async function onJobFinished(jobId) {
    try {
      // 刷新当前任务详情（拿终态、耗时、错误信息）
      try {
        const fresh = await api.getPublishJob(jobId);
        if (fresh && selectedJobId === jobId) {
          selectedJob = fresh;
          if (fresh.status) logStatus = fresh.status;
        }
      } catch { /* 忽略单任务刷新失败 */ }
      await loadAll({ silent: true });
      // 状态同步后，如果当前页面仍有错误提示，明确 toast 结果
      const st = selectedJob?.status || logStatus;
      if (logWasLive) {
        if (st === 'SUCCESS') toast('任务执行成功。', { type: 'success' });
        else if (st === 'FAILED') toast(selectedJob?.errorMessage || '任务执行失败，请查看日志了解原因。', { type: 'error', duration: 5000 });
        else if (st === 'CANCELLED') toast('任务已取消。', { type: 'info' });
      }
      logWasLive = false;
      if (logTerminalEl) updateLogChrome();
    } catch { /* 静默 */ }
  }

  async function cancelSelectedJob() {
    const jobId = selectedJobId;
    if (!jobId) return;
    const ok = await confirmDialog({
      title: '取消这个发布任务？',
      message: ['取消会中止当前正在执行的发布流程。', '如果已经推送代码到线上，取消可能不会回滚已经生效的部分；建议在任务结束后检查线上站点。'],
      confirmText: '取消任务', cancelText: '继续运行',
      tone: 'danger', iconName: 'stop',
    });
    if (!ok) return;
    try {
      const res = await api.cancelPublishJob(jobId);
      toast('已请求取消任务。', { type: 'success' });
      if (res?.job && selectedJobId === jobId) {
        selectedJob = { ...selectedJob, ...res.job };
        if (res.job.status) logStatus = res.job.status;
        updateLogChrome();
      }
      // 继续轮询直到服务端报告 done；若已终态则刷新
      if (res?.job && !isActiveJobStatus(res.job.status)) {
        logDone = true;
        await onJobFinished(jobId);
      }
      await loadAll({ silent: true });
    } catch (err) {
      if (err?.status === 409) {
        toast('任务已不在运行中，状态已更新。', { type: 'info' });
        await loadAll({ silent: true });
      } else {
        toast(err?.message || '取消任务失败，请稍后重试。', { type: 'error' });
      }
    }
  }

  /* ---------- 启动 ---------- */
  const fromQueryJob = Number.parseInt(ctx.query.job, 10);
  if (Number.isFinite(fromQueryJob)) {
    selectedJobId = fromQueryJob; // 先标记，待数据到达后加载日志
  }
  await loadAll();
  if (disposed) return;
  if (fromQueryJob) {
    // 数据已到达：按 query 打开指定任务日志（此前 loadAll 可能已因为 RUNNING 自动打开其他任务）
    if (selectedJobId === fromQueryJob) {
      const job = jobs.find((j) => j.id === fromQueryJob) || state?.activeJob;
      // 如果 loadAll 已经打开了这个任务，避免重复
      if (!logTerminalEl || selectedJobId !== fromQueryJob) {
        openJobLog(fromQueryJob, { job, fromQuery: true });
      } else if (!logContent && !logLoading) {
        pollLogOnce();
      }
    }
  }

  // 定时刷新已运行时长（仅运行中）
  const elapsedTimer = setInterval(() => {
    if (disposed) return;
    const el = stateBannerEl?.querySelector('[data-elapsed]');
    if (el && state?.activeJob?.startedAt) el.textContent = liveElapsed(state.activeJob.startedAt);
  }, 1000);

  // 页面重新可见时刷新
  const onVisible = () => {
    if (document.hidden || disposed || panelState !== 'ready') return;
    if (state?.running || isActiveJobStatus(selectedJob?.status)) loadAll({ silent: true });
  };
  document.addEventListener('visibilitychange', onVisible);

  return () => {
    disposed = true;
    seq += 1;
    logRequestSeq += 1;
    clearTimeout(statePollTimer);
    clearInterval(elapsedTimer);
    stopLogPolling();
    document.removeEventListener('visibilitychange', onVisible);
  };
}
