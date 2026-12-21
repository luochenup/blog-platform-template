/**
 * publish-actions.js — 发布相关文案与流程（概览/文章页/草稿箱/发布中心共用）。
 */
import * as api from './api.js';
import { confirmDialog, h, icon, mount, openDialog, toast } from './ui.js';
import { refreshPending } from './pending.js';
import { navigate } from './router.js';

export const JOB_TYPE_META = {
  PUBLISH: {
    label: '正式发布上线',
    short: '正式发布',
    icon: 'send',
    desc: '测试与构建 → 推送线上 → 等待线上核验，约需一分钟至十分钟。',
  },
  FAST_PUBLISH: {
    label: '快速发布上线',
    short: '快速发布',
    icon: 'bolt',
    desc: '仅内容改动可用：测试 → 推送 → 部署平台构建 → 线上核验，跳过本地生产构建。',
  },
  DRY_RUN: {
    label: '隔离预演',
    short: '隔离预演',
    icon: 'play',
    desc: '在隔离环境运行测试与构建，不推送、不影响线上。',
  },
  VERIFY: {
    label: '核验线上版本',
    short: '版本核验',
    icon: 'shield',
    desc: '只核验当前线上版本，不构建、不推送。',
  },
};

export function jobTypeMeta(type) {
  return JOB_TYPE_META[type] || { label: type || '发布任务', short: type || '任务', icon: 'send', desc: '' };
}

export function isActiveJobStatus(status) {
  return status === 'QUEUED' || status === 'RUNNING';
}

/** 待发布变更的中文摘要：{ total, articles, images, other, moments } */
export function pendingSummaryText(pending) {
  if (!pending || !pending.total) return '没有待发布的变更';
  const parts = [];
  if (pending.articles) parts.push(`${pending.articles} 篇文章`);
  if (pending.moments) parts.push(`${pending.moments} 条说说`);
  if (pending.images) parts.push(`${pending.images} 张图片`);
  if (pending.other) parts.push(`${pending.other} 项其他文件`);
  return parts.length ? parts.join('、') : `${pending.total} 项变更`;
}

/**
 * 当前工作区存在非文章/图片改动时，正式发布前必须由用户明确确认一并发布。
 * 列出这些文件并提供“我确认一并发布这 N 个代码/配置改动”勾选框。
 * 快速发布只允许纯内容改动，存在代码/配置改动时会在对话框内明确禁用提交。
 *
 * @returns {Promise<{confirmed: boolean, includeOtherChanges: boolean}>}
 */
export function confirmPublishDialog({ pending = null, type = 'PUBLISH' } = {}) {
  const fast = type === 'FAST_PUBLISH';
  const otherCount = Number(pending?.other) || 0;
  const contentKinds = new Set(['article', 'image', 'moment']);
  const otherChanges = (pending?.changes || []).filter((c) => c && (c.kind === 'other' || !contentKinds.has(c.kind)));
  // 后端的 other 是权威计数；若 changes 因列表截断而更少，以 other 为准
  const effectiveOther = Math.max(otherCount, otherChanges.length);
  const conflicts = effectiveOther > 0;
  const fastBlocked = fast && conflicts;

  return new Promise((resolve) => {
    let settled = false;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      resolve(value);
    };

    const summary = pending && pending.total
      ? `当前有 ${pending.total} 项待发布变更（${pendingSummaryText(pending)}）。`
      : '';
    const otherBox = h('input', { type: 'checkbox', attrs: { id: 'confirm-other-changes' } });
    const otherList = h('ul', { class: 'other-change-list' },
      otherChanges.map((c) => h('li', null,
        h('span', { class: 'change-status ' + (c.status === '??' || c.status === 'LOCAL' ? 'is-new' : c.status?.startsWith('D') ? 'is-del' : ''), title: c.status || '' }, c.status || 'Δ'),
        h('span', { class: 'other-change-path' }, c.path || '（未知路径）'))));
    if (otherChanges.length < effectiveOther) {
      otherList.appendChild(h('li', { class: 'muted' }, `另有 ${effectiveOther - otherChanges.length} 项其他文件改动未列出`));
    }
    const otherBlock = fast && conflicts
      ? h('div', { class: 'confirm-other-block', attrs: { role: 'group', 'aria-labelledby': 'confirm-other-title' } },
        h('p', { class: 'confirm-other-title', attrs: { id: 'confirm-other-title' } },
          icon('alert', 15), `快速发布不可用：检测到 ${effectiveOther} 个代码 / 配置改动`),
        h('p', { class: 'confirm-other-desc' }, '快速发布跳过本地生产构建，只支持文章、说说和图片等内容改动。请关闭后改用「正式发布上线」。'),
        h('div', { class: 'confirm-other-box' }, otherList))
      : conflicts
        ? h('div', { class: 'confirm-other-block', attrs: { role: 'group', 'aria-labelledby': 'confirm-other-title' } },
          h('p', { class: 'confirm-other-title', attrs: { id: 'confirm-other-title' } },
            icon('alert', 15), `检测到 ${effectiveOther} 个代码 / 配置改动`),
          h('p', { class: 'confirm-other-desc' }, '以下改动不属于文章或图片内容。正式发布时若不一并发布，任务将不会开始。请确认是否把它们一起推送到线上：'),
          h('div', { class: 'confirm-other-box' }, otherList),
          h('label', { class: 'check confirm-other-check', attrs: { for: 'confirm-other-changes' } },
            otherBox,
            h('span', null, `我确认一并发布这 ${effectiveOther} 个代码/配置改动`))) : null;

    const { dialog, body, close, titleId } = openDialog({
      className: 'dialog-sm confirm-dialog confirm-publish-dialog',
      closeOnBackdrop: false,
      onClose: () => finish({ confirmed: false, includeOtherChanges: false }),
    });
    const cancelBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, '再想想');
    const okBtn = h('button', { class: 'btn btn-primary', type: 'button' }, icon(fast ? 'bolt' : 'send', 16), fast ? '开始快速发布' : '开始正式发布');
    if (fastBlocked || (conflicts && !fast)) okBtn.disabled = true;

    mount(body,
      h('div', { class: 'confirm-head' },
        h('span', { class: 'confirm-icon tone-green' }, icon(fast ? 'bolt' : 'send', 22)),
        h('h2', { class: 'dialog-title', attrs: { id: titleId } }, fast ? '确认快速发布上线？' : '确认正式发布上线？')),
      h('p', { class: 'confirm-msg' }, fast
        ? `${summary}快速发布仅适用于内容改动：跳过本地生产构建，但仍会运行完整测试、由发布脚本推送到你的 Git 仓库，并按脚本配置核验线上状态。`
        : `${summary}发布任务会依次执行测试、构建并推送到线上，然后等待线上核验，通常需要一分钟至十分钟。`),
      h('p', { class: 'confirm-msg' }, '发布期间会占用发布通道，请保持页面开启以便查看实时日志；如需中止可随时取消任务。'),
      h('div', { class: 'confirm-detail' },
        h('ul', null,
          fast
            ? h('li', null, '运行依赖安装与完整测试，确认发布流程正常')
            : h('li', null, '运行测试与构建，确认内容通过检查'),
          fast
            ? h('li', null, '推送到配置的 Git 远端，由托管平台完成构建')
            : h('li', null, '推送到配置的 Git 远端并等待线上生效'),
          fast
            ? h('li', null, '等待首页、文章列表、健康接口与统计数据全部核验通过')
            : null)),
      otherBlock,
      h('div', { class: 'dialog-actions' }, cancelBtn, okBtn));

    if (conflicts && !fast) {
      otherBox.addEventListener('change', () => { okBtn.disabled = !otherBox.checked; });
    }
    cancelBtn.addEventListener('click', () => { finish({ confirmed: false, includeOtherChanges: false }); close(); });
    okBtn.addEventListener('click', () => {
      if (fastBlocked) return;
      if (conflicts && !fast && !otherBox.checked) return;
      finish({ confirmed: true, includeOtherChanges: conflicts && !fast ? otherBox.checked : false });
      close();
    });
    requestAnimationFrame(() => {
      if (fastBlocked) cancelBtn.focus();
      else if (conflicts) otherBox.focus();
      else okBtn.focus();
    });
  });
}

/**
 * 提交发布任务。
 * @param {'PUBLISH'|'FAST_PUBLISH'|'DRY_RUN'|'VERIFY'} type
 * @param {{includeOtherChanges?: boolean}} [options]
 * 返回 { ok, job?, runningJob?, otherChanges?, code?, message? }，不抛错。
 */
export async function requestPublish(type, { includeOtherChanges = false } = {}) {
  try {
    const res = await api.startPublishJob(type, { includeOtherChanges });
    refreshPending();
    return { ok: true, job: res?.job || res };
  } catch (err) {
    if (err.code === 'JOB_RUNNING') {
      refreshPending();
      return {
        ok: false,
        code: err.code,
        runningJob: err.details?.activeJob || null,
        message: err.message || '当前已有发布任务正在运行，请等待它结束。',
      };
    }
    if (err.code === 'FAST_PUBLISH_REQUIRES_FULL') {
      refreshPending();
      return {
        ok: false,
        code: err.code,
        otherChanges: err.details || null,
        message: err.message || '快速发布仅支持内容改动，存在代码/配置改动时请使用正式发布。',
      };
    }
    if (err.code === 'UNRELATED_CHANGES') {
      refreshPending();
      return {
        ok: false,
        code: err.code,
        otherChanges: err.details || null,
        message: err.message || '工作区还有代码/配置等非文章图片改动，需确认一并发布后才能开始。',
      };
    }
    if (err.code === 'DEPLOY_DISABLED') {
      return { ok: false, code: err.code, message: err.message || '部署功能未启用，暂时无法发起发布。' };
    }
    let message = err.message || '发布任务提交失败，请稍后重试。';
    // 网络类提交失败：主动探测服务端健康状态，避免让用户只看到笼统的“稍后重试”。
    if (err.code === 'NETWORK_ERROR' || err.status === 0) {
      try {
        const probe = await api.request('GET', '/api/health', { authRedirect: false });
        if (probe?.status === 'UP') message = '发布台后端可以访问，但本次提交连接中断（可能是短暂网络波动），请重试。';
      } catch {
        message = '无法连接发布台后端服务（http://localhost:8080），请确认服务仍在运行后重试。';
      }
    }
    return { ok: false, code: err.code || 'PUBLISH_FAILED', message, details: err.details || null };
  }
}

/**
 * 对失败的发布任务执行服务端诊断推荐的修复动作。
 * - 已推送但核验失败：只运行只读核验，不会重复构建或推送。
 * - 需要重新发布且存在代码/配置改动：弹出确认框，确认后才一并发布。
 * @returns {Promise<{ok:boolean, job?:object, diagnosis?:object, runningJob?:object, message?:string}>}
 */
export async function runPublishRepair(job, { onStarted = null } = {}) {
  const id = typeof job === 'object' ? job?.id : job;
  if (!id) return { ok: false, message: '缺少任务编号，无法修复。' };
  let res = await requestPublishRepair(id, false);
  if (!res.ok && res.code === 'UNRELATED_CHANGES' && res.otherChanges) {
    const details = res.otherChanges;
    const fallbackPending = {
      total: (details.other || 0) + (details.changes?.length || 0),
      articles: 0, images: 0, moments: 0,
      other: details.other ?? (details.changes?.length || 0),
      changes: details.changes || [],
    };
    const again = await confirmPublishDialog({ pending: fallbackPending });
    if (!again.confirmed) return { ok: false, cancelled: true };
    res = await requestPublishRepair(id, again.includeOtherChanges);
  }
  if (!res.ok) {
    if (res.code === 'JOB_RUNNING') {
      toast(res.message || '当前已有任务正在运行。', { type: 'warning' });
      if (res.runningJob && typeof onStarted === 'function') onStarted(res.runningJob, { running: true });
    } else if (res.code === 'ALREADY_REPAIRED' && res.repairJob) {
      toast(res.message || '该任务已修复。', { type: 'info' });
      if (typeof onStarted === 'function') onStarted(res.repairJob, { alreadyRepaired: true });
    } else {
      toast(res.message || '自动修复提交失败，请稍后重试。', { type: 'error', duration: 5000 });
    }
    return res;
  }
  toast('自动修复任务已提交，正在执行。', { type: 'success' });
  if (typeof onStarted === 'function') onStarted(res.job, { diagnosis: res.diagnosis });
  return res;
}

async function requestPublishRepair(id, includeOtherChanges) {
  try {
    const res = await api.repairPublishJob(id, { includeOtherChanges });
    refreshPending();
    return { ok: true, job: res?.job || null, diagnosis: res?.diagnosis || null };
  } catch (err) {
    if (err.code === 'JOB_RUNNING') {
      return {
        ok: false, code: err.code,
        runningJob: err.details?.activeJob || null,
        message: err.message || '已有发布任务正在运行，请等待它结束。',
      };
    }
    if (err.code === 'UNRELATED_CHANGES') {
      return { ok: false, code: err.code, otherChanges: err.details || null, message: err.message };
    }
    if (err.code === 'ALREADY_REPAIRED') {
      return { ok: false, code: err.code, repairJob: err.details?.repairJob || null, message: err.message };
    }
    return {
      ok: false, code: err.code || 'REPAIR_FAILED',
      message: err.message || '自动修复提交失败，请稍后重试。',
      details: err.details || null,
    };
  }
}

/**
 * 统一的“发起发布”流程：确认 → 提交 → 处理冲突（运行中/无关改动）。
 * 正式发布（PUBLISH）会先本地构建；快速发布（FAST_PUBLISH）仅内容改动可用，跳过本地构建但保留测试与完整线上核验。
 * 成功返回 job，用户取消返回 null；失败已给出 toast/提示，返回 null。
 */
export async function runFormalPublish({ pending = null, onStarted = null, type = 'PUBLISH' } = {}) {
  const fast = type === 'FAST_PUBLISH';
  const answer = await confirmPublishDialog({ pending, type });
  if (!answer.confirmed) return null;

  const submit = (includeOther) => requestPublish(type, { includeOtherChanges: fast ? false : includeOther });
  let result = await submit(answer.includeOtherChanges);

  // 若 pending 数据过期，后端提示存在无关改动：再弹一次带勾选框的确认（数据来自错误详情）
  if (!result.ok && !fast && result.code === 'UNRELATED_CHANGES' && result.otherChanges) {
    const details = result.otherChanges;
    const fallbackPending = {
      total: pending?.total ?? ((details.other || 0) + (pending?.articles || 0) + (pending?.moments || 0) + (pending?.images || 0)),
      articles: pending?.articles || 0,
      moments: pending?.moments || 0,
      images: pending?.images || 0,
      other: details.other ?? (details.changes?.length || 0),
      changes: details.changes || pending?.changes || [],
    };
    const again = await confirmPublishDialog({ pending: fallbackPending });
    if (!again.confirmed) return null;
    result = await submit(again.includeOtherChanges);
  }

  if (!result.ok) {
    if (result.code === 'JOB_RUNNING') {
      toast(result.message || '当前已有发布任务正在运行。', { type: 'warning' });
      if (result.runningJob && typeof onStarted === 'function') onStarted(result.runningJob, { running: true });
    } else if (result.code === 'DEPLOY_DISABLED' || result.code === 'FAST_PUBLISH_REQUIRES_FULL') {
      toast(result.message, { type: 'warning' });
    } else {
      toast(result.message || '发布任务提交失败，请稍后重试。', { type: 'error' });
    }
    return null;
  }
  toast(fast ? '快速发布任务已提交，正在执行。' : '发布任务已提交，正在执行。', { type: 'success' });
  if (typeof onStarted === 'function') onStarted(result.job, { running: false });
  return result.job || true;
}

/** 快速发布：仅纯内容改动可用，跳过本地生产构建但保留测试、推送与完整线上核验。 */
export async function runFastPublish(options = {}) {
  return runFormalPublish({ ...options, type: 'FAST_PUBLISH' });
}

/** 草稿写入文章库后的提示：明确告知还需到发布中心正式发布才会在线上生效 */
export async function showDraftPublishedDialog(article) {
  const title = article?.title || '文章';
  const go = await confirmDialog({
    title: '已写入文章库',
    message: [
      `《${title}》已进入文章库，但还未上线。`,
      '还需要到发布中心正式发布，线上一分钟后才会更新。',
    ],
    confirmText: '去发布中心',
    cancelText: '稍后再说',
    tone: 'primary',
    iconName: 'check',
  });
  if (go) navigate('/admin/publish');
  return go;
}

/** 将待发布条目按类型分组（保持服务端顺序） */
export function groupChanges(changes = []) {
  const groups = { article: [], moment: [], image: [], other: [] };
  for (const c of changes) {
    const kind = c.kind === 'article' || c.kind === 'image' || c.kind === 'moment' ? c.kind : 'other';
    groups[kind].push(c);
  }
  return groups;
}

/** git 状态的中文含义（用于待发布清单） */
export function gitStatusLabel(status) {
  if (!status) return '变更';
  if (status === 'LOCAL') return '本地提交';
  if (status === '??' || status === 'A') return '新增';
  if (status.startsWith('D')) return '删除';
  if (status.startsWith('R')) return '重命名';
  if (status.startsWith('M')) return '修改';
  if (status.startsWith('C')) return '复制';
  if (status.startsWith('U')) return '冲突';
  return '变更';
}

export function gitStatusTone(status) {
  if (!status) return 'neutral';
  if (status === 'LOCAL') return 'amber';
  if (status === '??' || status.startsWith('A')) return 'green';
  if (status.startsWith('D')) return 'red';
  if (status.startsWith('M')) return 'amber';
  if (status.startsWith('R') || status.startsWith('C')) return 'blue';
  return 'neutral';
}

/** 校验并返回内部 next 路径；非法返回 null */
export function safeNextPath(next) {
  if (!next || typeof next !== 'string') return null;
  if (!next.startsWith('/admin') || next.startsWith('//')) return null;
  if (next.includes('\\') || next.includes('\n') || next.includes('\r')) return null;
  if (next.startsWith('/admin/login')) return null;
  return next;
}

/** 对已发布文章执行“移入草稿箱”，成功后提示 */
export async function unpublishWithConfirm(article, { onDone } = {}) {
  const ok = await confirmDialog({
    title: '移入草稿箱？',
    message: [
      `《${article.title || '这篇文章'}》将从文章库移入草稿箱，草稿箱中可继续编辑，也可再次发布到文章库。`,
      '注意：线上文章不会立即下线，需要在发布中心正式发布后才会生效。',
    ],
    confirmText: '移入草稿箱',
    cancelText: '取消',
    tone: 'warning',
    iconName: 'drafts',
  });
  if (!ok) return false;
  try {
    await api.unpublishArticle(article.id);
    toast('已移入草稿箱，需正式发布后线上下线。', { type: 'success' });
    refreshPending();
    if (typeof onDone === 'function') onDone();
    return true;
  } catch (err) {
    toast(err.message || '移入草稿箱失败，请稍后重试。', { type: 'error' });
    return false;
  }
}

/** 把草稿发布到文章库（带确认与后续提示） */
export async function publishDraftToLibrary(draft, { onDone } = {}) {
  const ok = await confirmDialog({
    title: '发布到文章库？',
    message: [
      `《${draft.title || '这篇草稿'}》会写入文章库（content/posts），并从草稿箱移除。`,
      '它不会立即上线：还需要在发布中心正式发布，才能出现在线上站点。',
    ],
    confirmText: '写入文章库',
    cancelText: '取消',
    tone: 'primary',
    iconName: 'inbox',
  });
  if (!ok) return false;
  try {
    const res = await api.publishDraftToLibrary(draft.id);
    refreshPending();
    if (typeof onDone === 'function') onDone(res?.article || draft);
    await showDraftPublishedDialog(res?.article || draft);
    return true;
  } catch (err) {
    if (err.code === 'ARTICLE_EXISTS') {
      await confirmDialog({
        title: '文章库中已存在同路径文章',
        message: '无法把这篇草稿写入文章库，因为已有相同路径的文章。请先处理已有文章，或调整草稿的路径后再试。',
        confirmText: '知道了',
        cancelText: '关闭',
        tone: 'danger',
        iconName: 'alert',
      });
    } else {
      toast(err.message || '发布到文章库失败，请稍后重试。', { type: 'error' });
    }
    return false;
  }
}
