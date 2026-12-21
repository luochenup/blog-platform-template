/**
 * app.js — 博客发布台管理后台入口。
 * 负责：启动鉴权 → 外框挂载 → 路由分发 → 离开守卫 / 401 / 退出登录 → 全局错误兜底。
 */
import { loadMe, session, clearSession, logout as apiLogout } from './js/session.js';
import { setUnauthorizedHandler } from './js/api.js';
import {
  startRouter, setRouteChangeHandler, setLeaveGuard, clearLeaveGuard, runLeaveGuard,
  navigate, resolveRoute, replaceUrl, currentRoute, hasLeaveGuard,
} from './js/router.js';
import {
  mountShell, unmountShell, isShellMounted, setContent, updateShell, contentEl,
} from './js/shell.js';
import { h, icon, toast, confirmDialog, skeletonLine, errorState } from './js/ui.js';

/* ------------------------------------------------------------------ */
/* 视图加载表                                                           */
/* ------------------------------------------------------------------ */
async function loadView(route) {
  switch (route.name) {
    case 'setup': return (await import('./js/views/setup.js')).renderSetup;
    case 'change-password': return (await import('./js/views/change-password.js')).renderChangePassword;
    case 'login': return (await import('./js/views/login.js')).renderLogin;
    case 'dashboard': return (await import('./js/views/dashboard.js')).renderDashboard;
    case 'articles': return (await import('./js/views/articles.js')).renderArticles;
    case 'imports': return (await import('./js/views/import.js')).renderImport;
    case 'editor-new':
    case 'editor-edit':
    case 'draft-edit': return (await import('./js/views/editor.js')).renderEditor;
    case 'moments': return (await import('./js/views/moments.js')).renderMoments;
    case 'moment-new':
    case 'moment-edit': return (await import('./js/views/moment-editor.js')).renderMomentEditor;
    case 'drafts': return (await import('./js/views/drafts.js')).renderDrafts;
    case 'images': return (await import('./js/views/images.js')).renderImages;
    case 'publish': return (await import('./js/views/publish.js')).renderPublish;
    case 'health': return (await import('./js/views/health.js')).renderHealth;
    case 'system': return (await import('./js/views/system.js')).renderSystem;
    default: return (await import('./js/views/notfound.js')).renderNotFound;
  }
}

/* ------------------------------------------------------------------ */
/* 状态                                                                */
/* ------------------------------------------------------------------ */
let activeCleanup = null;
let routeSeq = 0;
let unauthorizedPending = false;
let booted = false;

const VIEW_META = {
  setup: { title: '连接与配置', crumb: '连接与配置' },
  dashboard: { title: '概览', crumb: '概览' },
  articles: { title: '文章', crumb: '文章' },
  imports: { title: '本地上传文章', crumb: '文章 · 本地上传' },
  moments: { title: '说说', crumb: '说说' },
  'moment-new': { title: '新建说说', crumb: '说说 · 新建' },
  'moment-edit': { title: '编辑说说', crumb: '说说 · 编辑' },
  'editor-new': { title: '新建文章', crumb: '文章 · 新建' },
  'editor-edit': { title: '编辑文章', crumb: '文章 · 编辑' },
  'draft-edit': { title: '编辑草稿', crumb: '草稿箱 · 编辑' },
  drafts: { title: '草稿箱', crumb: '草稿箱' },
  images: { title: '图床', crumb: '图床' },
  publish: { title: '发布中心', crumb: '发布中心' },
  health: { title: '内容体检', crumb: '内容体检' },
  system: { title: '系统', crumb: '系统' },
  'not-found': { title: '页面不存在', crumb: '页面不存在' },
};

/* ------------------------------------------------------------------ */
/* 加载骨架                                                             */
/* ------------------------------------------------------------------ */
function loadingSkeleton() {
  return h('div', { class: 'route-loading', attrs: { 'aria-busy': 'true', 'aria-label': '正在加载页面' } },
    h('div', { style: { display: 'grid', gap: '10px', marginBottom: '22px' } },
      skeletonLine('88px', 10),
      skeletonLine('220px', 30),
      skeletonLine('380px', 12)),
    h('div', { class: 'card skeleton-card' },
      skeletonLine('100%', 16), skeletonLine('86%', 12), skeletonLine('70%', 12)),
    h('div', { class: 'card skeleton-card', style: { marginTop: '14px' } },
      skeletonLine('40%', 16), skeletonLine('100%', 12), skeletonLine('92%', 12), skeletonLine('64%', 12)));
}

/* ------------------------------------------------------------------ */
/* 路由分发                                                             */
/* ------------------------------------------------------------------ */
async function handleRoute(route, meta = {}) {
  const seq = ++routeSeq;

  // 若路由切换时仍有残留的模态框（如浏览器后退），先按取消处理，避免其挂在新页面之上
  document.querySelectorAll('#dialog-root dialog[open]').forEach((d) => {
    try { d.dispatchEvent(new Event('cancel', { cancelable: true })); } catch { /* noop */ }
  });

  // 离开旧视图（清理定时器、监听器等）；离开守卫已在 router.navigate 中执行
  if (typeof activeCleanup === 'function') {
    try { await activeCleanup(); } catch (err) { console.error('[app] cleanup failed', err); }
    activeCleanup = null;
  }
  clearLeaveGuard();

  // Normalize protected routes before mounting anything that fetches blog data.
  let target = null;
  if (!session.authenticated && route.name !== 'login') target = '/admin/login?next=' + encodeURIComponent(route.path);
  else if (session.authenticated && session.passwordChangeRequired) target = '/admin/change-password';
  else if (session.authenticated && session.setupRequired) target = '/admin/setup';
  else if (session.authenticated && ['login', 'change-password'].includes(route.name)) target = '/admin/';
  if (target) { replaceUrl(target); route = resolveRoute(); }
  if (route.name === 'login' || route.name === 'change-password' || (route.name === 'setup' && session.setupRequired)) {
    unmountShell();
    const render = await loadView(route);
    if (seq !== routeSeq) return;
    const cleanup = await render({ query: route.query, route, standalone: true });
    activeCleanup = typeof cleanup === 'function' ? cleanup : null;
    return;
  }

  // 已登录访问登录页：回到概览
  if (!isShellMounted()) {
    mountShell({ onLogoutRequested: handleLogout });
  }
  const metaView = VIEW_META[route.name] || VIEW_META['not-found'];
  updateShell(route, metaView.crumb);
  document.title = `${metaView.title} · 博客发布台`;
  setContent(loadingSkeleton());

  try {
    const render = await loadView(route);
    if (seq !== routeSeq) return;
    const ctx = {
      route,
      query: route.query || {},
      mode: route.name === 'editor-new' || route.name === 'moment-new' ? 'new'
        : route.name === 'draft-edit' ? 'draft' : 'article',
      isStale: () => seq !== routeSeq,
      setTitle: (title) => { document.title = title ? `${title} · 博客发布台` : '博客发布台'; },
      setCrumb: (crumb) => updateShell(route, crumb),
      reload: () => handleRoute(resolveRoute(), { initial: false }),
    };
    const cleanup = await render(ctx);
    if (seq !== routeSeq) {
      if (typeof cleanup === 'function') { try { await cleanup(); } catch { /* noop */ } }
      return;
    }
    activeCleanup = typeof cleanup === 'function' ? cleanup : null;
  } catch (err) {
    if (seq !== routeSeq) return;
    console.error('[app] route render failed', err);
    renderRouteError(err);
  }
}

function renderRouteError(err) {
  const retry = () => { handleRoute(resolveRoute(), { initial: false }); };
  setContent(
    h('div', { class: 'card', style: { marginTop: '24px' } },
      h('div', { class: 'card-body' },
        errorState(err?.message ? `页面加载失败：${err.message}` : '页面加载失败，请稍后重试。', retry),
        h('p', { class: 'hint-inline', style: { marginTop: '12px' } }, '如果问题持续出现，可以刷新页面或返回概览。'),
        h('div', { style: { marginTop: '12px' } },
          h('a', { class: 'btn btn-secondary', href: '/admin/' }, icon('chevronLeft', 15), '返回概览')))));
}

/* ------------------------------------------------------------------ */
/* 401 / 退出登录                                                       */
/* ------------------------------------------------------------------ */
function handleUnauthorized() {
  if (unauthorizedPending) return;
  unauthorizedPending = true;
  clearSession();
  clearLeaveGuard();
  const onLogin = resolveRoute().name === 'login';
  const next = window.location.pathname + window.location.search;
  if (!onLogin) toast('登录状态已失效，请重新登录。', { type: 'error' });
  const target = onLogin ? '/admin/login' : `/admin/login?next=${encodeURIComponent(next)}`;
  // 延迟一拍，避开进行中的路由切换
  setTimeout(() => {
    navigate(target, { replace: true, skipGuard: true }).finally(() => { unauthorizedPending = false; });
  }, 20);
}

async function handleLogout() {
  if (hasLeaveGuard()) {
    const allowed = await runLeaveGuard();
    if (!allowed) return;
  }
  const ok = await confirmDialog({
    title: '退出登录？',
    message: '退出后需要重新输入用户名和密码才能进入发布台。',
    confirmText: '退出登录',
    cancelText: '继续工作',
    tone: 'primary',
    iconName: 'logout',
  });
  if (!ok) return;
  try {
    await apiLogout();
    clearLeaveGuard();
    toast('已安全退出登录。', { type: 'success' });
    await navigate('/admin/login', { replace: true, skipGuard: true });
  } catch (err) {
    if (err?.status === 401) {
      // 会话本身已失效，401 处理器会接管跳转
      return;
    }
    toast(err?.message || '退出登录失败，请稍后重试。', { type: 'error' });
  }
}

/* ------------------------------------------------------------------ */
/* 启动                                                                 */
/* ------------------------------------------------------------------ */
async function boot() {
  setUnauthorizedHandler(handleUnauthorized);
  const app = document.getElementById('app');
  app.setAttribute('aria-busy', 'true');
  try {
    await loadMe();
  } catch (err) {
    app.removeAttribute('aria-busy');
    app.replaceChildren(h('div', { class: 'fatal-error' },
      h('span', { class: 'brand-mark', style: { margin: '0 auto 16px' }, attrs: { 'aria-hidden': 'true' } }),
      h('h1', { class: 'page-title', style: { justifyContent: 'center' } }, '无法连接到发布台'),
      h('p', { class: 'page-desc', style: { margin: '10px auto 20px' } }, err?.message || '服务暂时不可用，请确认后端已启动后重试。'),
      h('button', { class: 'btn btn-primary', type: 'button', on: { click: () => window.location.reload() } }, icon('refresh', 16), '重新加载')));
    return;
  }
  setRouteChangeHandler(handleRoute);
  try {
    await startRouter({ handleRoute });
  } catch (err) {
    console.error('[app] boot failed', err);
    renderRouteError(err);
  }
  booted = true;
}

// 页面隐藏时刷新一下待发布角标（用户切回时数据不至于太旧）
document.addEventListener('visibilitychange', () => {
  if (!document.hidden && booted && session.authenticated && !session.passwordChangeRequired && !session.setupRequired) {
    import('./js/pending.js').then((m) => m.refreshPending()).catch(() => {});
  }
});

boot();
