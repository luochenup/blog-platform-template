/**
 * views/system.js — 系统页：系统信息、修改密码、操作审计日志。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, errorState, toast, badge, formatDateTime, formatNumber,
  emptyState, skeletonLine, confirmDialog, copyToClipboard, setFieldError, showFormAlert, relativeTime,
} from '../ui.js';
import { buildPagination } from '../pagination.js';
import { contentEl } from '../shell.js';
import { replaceQuery, navigate } from '../router.js';
import { session, clearSession } from '../session.js';

const PAGE_SIZE = 20;
const AUDIT_ACTIONS = {
  LOGIN: '登录', LOGOUT: '退出登录', PASSWORD_CHANGE: '修改密码',
  ARTICLE_SAVE: '保存文章', ARTICLE_DELETE: '删除文章', ARTICLE_UNPUBLISH: '移入草稿箱',
  DRAFT_SAVE: '保存草稿', DRAFT_DELETE: '删除草稿', DRAFT_PUBLISH: '草稿写入文章库',
  IMAGE_UPLOAD: '上传图片', IMAGE_RENAME: '重命名图片', IMAGE_DELETE: '删除图片',
  PUBLISH_START: '发起发布', PUBLISH_CANCEL: '取消发布', PUBLISH_FINISH: '发布结束',
};
const AUDIT_TONE = {
  LOGIN: 'green', LOGOUT: 'neutral', PASSWORD_CHANGE: 'amber',
  ARTICLE_SAVE: 'green', ARTICLE_DELETE: 'red', ARTICLE_UNPUBLISH: 'amber',
  DRAFT_SAVE: 'amber', DRAFT_DELETE: 'red', DRAFT_PUBLISH: 'green',
  IMAGE_UPLOAD: 'blue', IMAGE_RENAME: 'blue', IMAGE_DELETE: 'red',
  PUBLISH_START: 'green', PUBLISH_CANCEL: 'amber', PUBLISH_FINISH: 'blue',
};
const PASSWORD_SOURCE = {
  environment: '来自环境变量',
  saved: '来自已保存的配置',
  generated: '首次启动自动生成',
};

function auditActionLabel(code) {
  return AUDIT_ACTIONS[code] || code || '操作';
}
function auditTone(code) {
  return AUDIT_TONE[code] || 'neutral';
}

export async function renderSystem(ctx) {
  const container = contentEl();
  let disposed = false;
  let info = null;
  let audit = { items: [], total: 0 };
  let auditPage = Math.max(1, Number.parseInt(ctx.query.page, 10) || 1);
  let auditSeq = 0;

  /* ---------- 页面骨架 ---------- */
  const head = pageHeader({
    eyebrow: 'System · 系统',
    title: '系统',
    description: '运行环境、发布命令与操作审计。需要调整管理员密码或排查发布命令时，来这里看看。',
    actions: h('button', { class: 'btn btn-secondary', type: 'button', dataset: { action: 'refresh' } }, icon('refresh', 15), '刷新系统信息'),
  });
  const sysRegion = h('div', { dataset: { region: 'sys-info' } });
  const auditRegion = h('div', { dataset: { region: 'audit' } });

  mount(container, h('div', { class: 'page system-page' }, head, sysRegion, auditRegion));

  head.querySelector('[data-action="refresh"]')?.addEventListener('click', async (e) => {
    const btn = e.currentTarget;
    btn.disabled = true;
    try { await loadInfo(); toast('系统信息已刷新。', { type: 'success', duration: 1800 }); }
    finally { btn.disabled = false; }
  });

  /* ---------- 系统信息加载 ---------- */
  async function loadInfo() {
    mount(sysRegion, h('div', { class: 'sys-grid' },
      h('div', { class: 'card skeleton-card' }, skeletonLine('30%', 16), skeletonLine('100%', 12), skeletonLine('80%', 12), skeletonLine('90%', 12)),
      h('div', { class: 'card skeleton-card' }, skeletonLine('40%', 16), skeletonLine('100%', 36), skeletonLine('100%', 36))));
    try {
      const res = await api.getSystemInfo();
      if (disposed) return;
      info = res || {};
      renderInfo();
    } catch (err) {
      if (disposed) return;
      mount(sysRegion, errorState(err?.message || '系统信息加载失败。', () => loadInfo()));
    }
  }

  function renderInfo() {
    const workspace = info.workspace || {};
    const deploy = info.deploy || {};
    const runtime = info.runtime || {};
    const admin = info.admin || {};
    const docs = info.docs || {};

    const item = (label, value, { mono = false, sub = '' } = {}) => h('div', { class: 'sys-info-item' },
      h('div', { class: 'sys-info-label' }, label),
      h('div', { class: `sys-info-value${mono ? ' mono' : ''}` }, value, sub ? h('span', { class: 'sub' }, sub) : null));

    const swaggerHref = docs.swagger || '/swagger-ui.html';
    const apiDocsHref = docs.api || '/v3/api-docs';

    const infoCard = h('section', { class: 'card', attrs: { 'aria-labelledby': 'sys-info-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'sys-info-title' } }, h('span', { class: 'head-icon' }, icon('cpu', 17)), '系统信息'),
        info.version ? badge(`v${info.version}`, 'neutral') : null),
      h('div', { class: 'card-body' },
        h('div', { class: 'sys-info-grid' },
          item('应用版本', info.version || '—', { mono: true }),
          item('启动时间', info.startedAt ? formatDateTime(info.startedAt, { seconds: true }) : '—'),
          item('Java 运行时', runtime.javaVersion || '—', { mono: true, sub: runtime.os || '' }),
          item('工作区分支', workspace.branch || '—', { mono: true, sub: workspace.commitShort ? `提交 ${workspace.commitShort}` : '' }),
          item('工作区路径', workspace.root || '—', { mono: true }),
          item('数据目录', workspace.dataDir || '—', { mono: true }),
          item('站点地址', info.siteUrl ? h('a', { href: info.siteUrl, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, info.siteUrl) : '—'),
          item('图床地址', info.imageBaseUrl ? h('a', { href: info.imageBaseUrl, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, info.imageBaseUrl) : '—'),
          item('管理员账号', admin.username || '—', { sub: `${admin.displayName || '管理员'}${admin.passwordSource ? ' · 密码' + (PASSWORD_SOURCE[admin.passwordSource] || '已配置') : ''}` }),
          item('接口文档', h('span', null,
            h('a', { href: swaggerHref, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, 'Swagger UI ', icon('external', 11)),
            h('span', { class: 'dot-sep' }, '·'),
            h('a', { href: apiDocsHref, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, 'OpenAPI JSON ', icon('external', 11)))))),
        h('div', { class: 'divider' }),
        h('h3', { class: 'section-title', style: { fontSize: '14px', marginBottom: '8px' } }, '发布命令'),
        h('div', { class: 'cmd-row' },
          h('span', { class: 'cmd-name' }, '正式发布'),
          h('code', { attrs: { title: deploy.publishCommand || '' } }, deploy.publishCommand || './deploy.sh'),
          h('button', { class: 'detail-copy-btn', type: 'button', attrs: { 'aria-label': '复制正式发布命令', title: '复制' }, on: { click: () => copyCmd(deploy.publishCommand || './deploy.sh') } }, icon('copy', 14))),
        h('div', { class: 'cmd-row' },
          h('span', { class: 'cmd-name' }, '快速发布'),
          h('code', { attrs: { title: deploy.fastPublishCommand || '' } }, deploy.fastPublishCommand || './deploy.sh --fast'),
          h('button', { class: 'detail-copy-btn', type: 'button', attrs: { 'aria-label': '复制快速发布命令', title: '复制' }, on: { click: () => copyCmd(deploy.fastPublishCommand || './deploy.sh --fast') } }, icon('copy', 14))),
        h('div', { class: 'cmd-row' },
          h('span', { class: 'cmd-name' }, '隔离预演'),
          h('code', { attrs: { title: deploy.dryRunCommand || '' } }, deploy.dryRunCommand || './deploy.sh --dry-run'),
          h('button', { class: 'detail-copy-btn', type: 'button', attrs: { 'aria-label': '复制隔离预演命令', title: '复制' }, on: { click: () => copyCmd(deploy.dryRunCommand || './deploy.sh --dry-run') } }, icon('copy', 14))),
        h('div', { class: 'cmd-row' },
          h('span', { class: 'cmd-name' }, '版本核验'),
          h('code', { attrs: { title: deploy.verifyCommand || '' } }, deploy.verifyCommand || './deploy.sh --verify'),
          h('button', { class: 'detail-copy-btn', type: 'button', attrs: { 'aria-label': '复制版本核验命令', title: '复制' }, on: { click: () => copyCmd(deploy.verifyCommand || './deploy.sh --verify') } }, icon('copy', 14))),
        h('p', { class: 'hint-inline', style: { marginTop: '9px' } },
          `部署功能${deploy.enabled === false ? '未启用' : '已启用'}${deploy.timeoutMinutes ? ` · 单次任务超时 ${deploy.timeoutMinutes} 分钟` : ''}。发布命令由服务端在后台执行，建议通过「发布中心」发起并查看实时日志。`));

    /* ---------- 修改密码 ---------- */
    const currInput = h('input', { class: 'input', id: 'pwd-current', name: 'currentPassword', type: 'password', autocomplete: 'current-password', required: true, attrs: { 'aria-describedby': 'pwd-current-error' } });
    const newInput = h('input', { class: 'input', id: 'pwd-new', name: 'newPassword', type: 'password', autocomplete: 'new-password', required: true, minlength: '8', attrs: { 'aria-describedby': 'pwd-new-error pwd-rules' } });
    const confirmInput = h('input', { class: 'input', id: 'pwd-confirm', name: 'confirmPassword', type: 'password', autocomplete: 'new-password', required: true, attrs: { 'aria-describedby': 'pwd-confirm-error' } });
    const submitBtn = h('button', { class: 'btn btn-primary', type: 'submit' }, icon('shield', 16), '更新密码');

    const pwdForm = h('form', { class: 'password-form', attrs: { novalidate: true } },
      h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'pwd-current' } }, '当前密码'), currInput,
        h('p', { class: 'field-error', attrs: { id: 'pwd-current-error', 'data-error-for': 'currentPassword' } })),
      h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'pwd-new' } }, '新密码', h('span', { class: 'optional' }, '至少 8 位')), newInput,
        h('p', { class: 'field-error', attrs: { id: 'pwd-new-error', 'data-error-for': 'newPassword' } })),
      h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'pwd-confirm' } }, '确认新密码'), confirmInput,
        h('p', { class: 'field-error', attrs: { id: 'pwd-confirm-error', 'data-error-for': 'confirmPassword' } })),
      h('p', { class: 'password-rules', attrs: { id: 'pwd-rules' } }, '新密码至少 8 位，建议混合大小写字母、数字与符号。修改成功后，当前登录会话会被注销，需要使用新密码重新登录。'),
      submitBtn);

    let pwdBusy = false;
    pwdForm.addEventListener('submit', async (evt) => {
      evt.preventDefault();
      if (pwdBusy) return;
      showFormAlert(pwdForm, '');
      setFieldError(pwdForm, 'currentPassword', '');
      setFieldError(pwdForm, 'newPassword', '');
      setFieldError(pwdForm, 'confirmPassword', '');
      const currentPassword = currInput.value;
      const newPassword = newInput.value;
      const confirmPassword = confirmInput.value;
      let bad = false;
      if (!currentPassword) { setFieldError(pwdForm, 'currentPassword', '请输入当前密码'); bad = true; }
      if (!newPassword) { setFieldError(pwdForm, 'newPassword', '请输入新密码'); bad = true; }
      else if (newPassword.length < 8) { setFieldError(pwdForm, 'newPassword', '新密码至少需要 8 位'); bad = true; }
      if (newPassword && newPassword === currentPassword) { setFieldError(pwdForm, 'newPassword', '新密码不能与当前密码相同'); bad = true; }
      if (confirmPassword !== newPassword) { setFieldError(pwdForm, 'confirmPassword', '两次输入的新密码不一致'); bad = true; }
      if (bad) { (currInput.value ? (newPassword ? confirmInput : newInput) : currInput).focus(); return; }

      const ok = await confirmDialog({
        title: '确认修改密码？',
        message: ['修改成功后，当前登录会话会被注销，需要使用新密码重新登录。', '请确保已经记住新密码。'],
        confirmText: '修改并重新登录', cancelText: '取消', tone: 'primary', iconName: 'shield',
      });
      if (!ok) return;

      pwdBusy = true;
      submitBtn.disabled = true;
      const prev = submitBtn.innerHTML;
      submitBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('正在更新…'));
      try {
        await api.auth.changePassword(currentPassword, newPassword);
        toast('密码已更新，请使用新密码重新登录。', { type: 'success', duration: 4000 });
        // 后端会注销当前会话：清理本地状态并跳登录页
        clearSession();
        setTimeout(async () => {
          try { await navigate('/admin/login', { replace: true, skipGuard: true }); }
          catch { window.location.assign('/admin/login'); }
        }, 500);
      } catch (err) {
        let msg = err?.message || '修改密码失败，请稍后重试。';
        if (err?.code === 'INVALID_CURRENT_PASSWORD') { msg = '当前密码不正确，请重新输入。'; setFieldError(pwdForm, 'currentPassword', msg); currInput.focus(); }
        else if (err?.code === 'WEAK_PASSWORD') { msg = err.message || '新密码强度不足，请至少使用 8 位字符。'; setFieldError(pwdForm, 'newPassword', msg); newInput.focus(); }
        else showFormAlert(pwdForm, msg);
      } finally {
        pwdBusy = false;
        submitBtn.disabled = false;
        submitBtn.innerHTML = prev;
      }
    });

    const pwdCard = h('section', { class: 'card password-card', attrs: { 'aria-labelledby': 'pwd-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'pwd-title' } }, h('span', { class: 'head-icon' }, icon('lock', 17)), '修改密码'),
        badge('仅管理员', 'neutral')),
      h('div', { class: 'card-body' }, pwdForm));

    mount(sysRegion, h('div', { class: 'sys-grid' }, infoCard, pwdCard));
  }

  async function copyCmd(text) {
    try { await copyToClipboard(text); toast('命令已复制。', { type: 'success', duration: 2000 }); }
    catch { toast('复制失败，请手动选择文本复制。', { type: 'error' }); }
  }

  /* ---------- 操作审计日志 ---------- */
  async function loadAudit(showSkeleton = true) {
    const mySeq = ++auditSeq;
    if (showSkeleton) {
      mount(auditRegion, h('div', { class: 'card skeleton-card', style: { marginTop: '16px' } }, skeletonLine('28%', 16), skeletonLine('100%', 16), skeletonLine('100%', 16), skeletonLine('100%', 16)));
    }
    try {
      const res = await api.getAudit({ page: auditPage, size: PAGE_SIZE });
      if (disposed || mySeq !== auditSeq) return;
      audit = { items: Array.isArray(res?.items) ? res.items : [], total: Number(res?.total) || 0 };
      const totalPages = Math.max(1, Math.ceil(audit.total / PAGE_SIZE));
      if (auditPage > totalPages && audit.total > 0) { auditPage = totalPages; replaceQuery({ page: auditPage > 1 ? auditPage : '' }); return loadAudit(false); }
      renderAudit();
    } catch (err) {
      if (disposed || mySeq !== auditSeq) return;
      mount(auditRegion, h('div', { style: { marginTop: '16px' } }, errorState(err?.message || '操作日志加载失败。', () => loadAudit())));
    }
  }

  function renderAudit() {
    const rows = audit.items.map((a) => h('tr', null,
      h('td', { attrs: { 'data-label': '时间' } },
        h('div', { class: 'nowrap' }, formatDateTime(a.at, { seconds: true })),
        h('div', { class: 'hint-inline' }, relativeTime(a.at))),
      h('td', { attrs: { 'data-label': '操作人' } }, a.actor || '—'),
      h('td', { attrs: { 'data-label': '动作' } }, h('span', { class: `audit-action badge badge-${auditTone(a.action)}` }, auditActionLabel(a.action))),
      h('td', { class: 'cell-target', attrs: { 'data-label': '对象' } }, a.target || '—'),
      h('td', { class: 'cell-detail', attrs: { 'data-label': '详情' } }, a.detail || '—')));

    const table = audit.items.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'data-table audit-table' },
        h('thead', null, h('tr', null,
          h('th', { attrs: { scope: 'col' } }, '时间'),
          h('th', { attrs: { scope: 'col' } }, '操作人'),
          h('th', { attrs: { scope: 'col' } }, '动作'),
          h('th', { attrs: { scope: 'col' } }, '对象'),
          h('th', { attrs: { scope: 'col' } }, '详情'))),
        h('tbody', null, rows)))
      : emptyState({
        iconName: 'terminal', title: '还没有操作记录',
        description: '登录、保存文章、上传图片与发布等操作都会在这里留下审计记录。', compact: true,
      });

    const pager = audit.total > PAGE_SIZE ? h('div', { style: { padding: '4px 18px 12px' } }, buildPagination({
      page: auditPage, size: PAGE_SIZE, total: audit.total, itemLabel: '条',
      onChange: (p) => {
        auditPage = p;
        replaceQuery({ page: p > 1 ? p : '' });
        loadAudit();
        auditRegion.scrollIntoView({ behavior: 'smooth', block: 'start' });
      },
    })) : null;

    mount(auditRegion, h('section', { class: 'card card-flush', style: { marginTop: '16px' }, attrs: { 'aria-labelledby': 'audit-title' } },
      h('div', { class: 'card-head' },
        h('h2', { class: 'card-head-title', attrs: { id: 'audit-title' } }, h('span', { class: 'head-icon' }, icon('terminal', 17)), '操作审计日志',
          h('span', { class: 'section-count' }, String(audit.total))),
        h('span', { class: 'hint-inline' }, '按时间倒序显示最近的操作')),
      table, pager));
  }

  await Promise.all([loadInfo(), loadAudit()]);

  return () => { disposed = true; auditSeq += 1; };
}
