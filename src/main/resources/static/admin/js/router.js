/**
 * router.js — 基于 History API 的轻量 SPA 路由器。
 * - pushState 导航，支持浏览器前进/后退
 * - 拦截 <a data-link> / 同源 /admin 链接
 * - 内部路由离开守卫（供编辑器未保存提醒使用）
 * - 查询参数与路径解析
 */

export const ADMIN_BASE = '/admin';

/** 路由表：pattern 用于匹配 pathname，name 用于视图分发 */
const ROUTES = [
  { name: 'setup', pattern: /^\/admin\/setup\/?$/, title: '连接与配置' },
  { name: 'change-password', pattern: /^\/admin\/change-password\/?$/, title: '修改初始密码' },
  { name: 'dashboard', pattern: /^\/admin\/?$/, title: '概览' },
  { name: 'dashboard', pattern: /^\/admin\/dashboard\/?$/, title: '概览' },
  { name: 'articles', pattern: /^\/admin\/articles\/?$/, title: '文章' },
  { name: 'imports', pattern: /^\/admin\/import\/?$/, title: '本地上传文章' },
  { name: 'editor-new', pattern: /^\/admin\/articles\/new\/?$/, title: '新建文章' },
  { name: 'editor-edit', pattern: /^\/admin\/articles\/edit\/?$/, title: '编辑文章' },
  { name: 'draft-edit', pattern: /^\/admin\/drafts\/edit\/?$/, title: '编辑草稿' },
  { name: 'moments', pattern: /^\/admin\/moments\/?$/, title: '说说' },
  { name: 'moment-new', pattern: /^\/admin\/moments\/new\/?$/, title: '新建说说' },
  { name: 'moment-edit', pattern: /^\/admin\/moments\/edit\/?$/, title: '编辑说说' },
  { name: 'drafts', pattern: /^\/admin\/drafts\/?$/, title: '草稿箱' },
  { name: 'images', pattern: /^\/admin\/images\/?$/, title: '图床' },
  { name: 'publish', pattern: /^\/admin\/publish\/?$/, title: '发布中心' },
  { name: 'health', pattern: /^\/admin\/health\/?$/, title: '内容体检' },
  { name: 'system', pattern: /^\/admin\/system\/?$/, title: '系统' },
  { name: 'login', pattern: /^\/admin\/login\/?$/, title: '登录' },
];

let current = null;
let onRouteChange = null;       // async (route, { initial, replace }) => void
let leaveGuard = null;          // async () => boolean (true = 允许离开)
let navInProgress = false;
let started = false;

/** 解析 location.pathname + search → route 对象 */
export function resolveRoute(pathname = window.location.pathname, search = window.location.search) {
  const cleanPath = pathname.replace(/\/+$/, '') || '/';
  for (const r of ROUTES) {
    if (r.pattern.test(pathname) || r.pattern.test(cleanPath)) {
      const query = Object.fromEntries(new URLSearchParams(search));
      return { ...r, path: pathname, query, matched: true };
    }
  }
  return { name: 'not-found', title: '页面不存在', path: pathname, query: {}, matched: false };
}

export function currentRoute() { return current; }

/** 更新当前路由（不触发导航） */
export function setCurrentRoute(route) { current = route; }

/** 注册路由变化处理函数（由 app.js 提供） */
export function setRouteChangeHandler(fn) { onRouteChange = fn; }

/** 注册离开守卫。守卫返回 true 允许离开，false 取消导航。 */
export function setLeaveGuard(fn) { leaveGuard = fn || null; }
export function hasLeaveGuard() { return typeof leaveGuard === 'function'; }
export function clearLeaveGuard() { leaveGuard = null; }

/** 主动触发一次离开守卫（退出登录前使用）。true 表示允许继续 */
export async function runLeaveGuard() {
  if (typeof leaveGuard !== 'function') return true;
  try { return Boolean(await leaveGuard()); } catch { return false; }
}

export function adminUrl(path) {
  if (!path) return `${ADMIN_BASE}/`;
  if (/^https?:\/\//i.test(path)) return path;
  const withSlash = path.startsWith('/') ? path : `/${path}`;
  return withSlash.startsWith(`${ADMIN_BASE}/`) || withSlash === ADMIN_BASE
    ? withSlash.replace(/^\/admin(?=\/|$)/, ADMIN_BASE)
    : `${ADMIN_BASE}${withSlash}`;
}

/**
 * 导航到 /admin 内部路径。
 * 若被离开守卫拦截则返回 false；成功返回 true。
 */
export async function navigate(to, { replace = false, skipGuard = false } = {}) {
  const target = adminUrl(to);
  if (/^https?:\/\//i.test(target)) { window.location.href = target; return true; }
  const url = new URL(target, window.location.origin);
  if (url.origin !== window.location.origin) { window.location.href = target; return true; }

  if (navInProgress) return false;
  navInProgress = true;
  try {
    if (!skipGuard && typeof leaveGuard === 'function') {
      let allowed = false;
      try { allowed = await leaveGuard(); } catch (err) { console.error('[router] leave guard error', err); allowed = false; }
      if (!allowed) return false;
    }
    // 同一位置：仅 query 变化也允许强制刷新视图
    if (!replace) window.history.pushState({ admin: true }, '', url.pathname + url.search + url.hash);
    else window.history.replaceState({ admin: true }, '', url.pathname + url.search + url.hash);
    const route = resolveRoute(url.pathname, url.search);
    current = route;
    if (typeof onRouteChange === 'function') await onRouteChange(route, { initial: false, replace });
    return true;
  } finally {
    navInProgress = false;
  }
}

/** 仅替换当前历史记录与当前路由对象，不重新渲染（用于新建草稿保存后切到草稿编辑地址等） */
export function replaceUrl(to) {
  const target = adminUrl(to);
  const url = new URL(target, window.location.origin);
  window.history.replaceState({ admin: true }, '', url.pathname + url.search + url.hash);
  current = resolveRoute(url.pathname, url.search);
  return current;
}

/** 仅替换 URL（不重新渲染），用于筛选/分页等局部状态同步 */
export function replaceQuery(query, { keep = [] } = {}) {
  const usp = new URLSearchParams();
  const prev = new URLSearchParams(window.location.search);
  for (const k of keep) {
    if (prev.get(k) !== null) usp.set(k, prev.get(k));
  }
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    usp.set(k, String(v));
  }
  const qs = usp.toString();
  const url = window.location.pathname + (qs ? `?${qs}` : '') + window.location.hash;
  window.history.replaceState({ admin: true }, '', url);
  if (current) {
    current = { ...current, query: Object.fromEntries(usp) };
  }
}

/** 是否是可交给 SPA 处理的内部链接 */
function isSpaLink(a) {
  if (!a || !a.getAttribute) return false;
  if (a.target && a.target !== '_self') return false;
  if (a.hasAttribute('download')) return false;
  const href = a.getAttribute('href');
  if (!href || href.startsWith('#') || href.startsWith('mailto:') || href.startsWith('tel:')) return false;
  if (href.startsWith('javascript:')) return false;
  try {
    const url = new URL(href, window.location.origin);
    if (url.origin !== window.location.origin) return false;
    return url.pathname === ADMIN_BASE || url.pathname.startsWith(`${ADMIN_BASE}/`);
  } catch { return false; }
}

/** 启动：绑定链接拦截、popstate，并进行首次渲染 */
export async function startRouter({ handleRoute }) {
  if (started) return;
  started = true;
  onRouteChange = handleRoute;

  document.addEventListener('click', (evt) => {
    if (evt.defaultPrevented || evt.button !== 0 || evt.metaKey || evt.ctrlKey || evt.shiftKey || evt.altKey) return;
    const a = evt.target.closest?.('a[href]');
    if (!a || !isSpaLink(a)) return;
    // 明确的纯锚点/外链由 data-native 绕过
    if (a.dataset.native === 'true') return;
    evt.preventDefault();
    const href = a.getAttribute('href');
    navigate(href);
  });

  window.addEventListener('popstate', async () => {
    const route = resolveRoute();
    // 浏览器后退时也要走离开守卫：若被拦截，把地址推回原处
    if (typeof leaveGuard === 'function') {
      let allowed = false;
      try { allowed = await leaveGuard(); } catch { allowed = false; }
      if (!allowed) {
        // 回到当前已渲染路由的地址
        const prev = current?.path || `${ADMIN_BASE}/`;
        window.history.pushState({ admin: true }, '', prev);
        return;
      }
    }
    current = route;
    try {
      await onRouteChange?.(route, { initial: false, popstate: true });
    } catch (err) {
      console.error('[router] popstate render failed', err);
    }
  });

  // hash 变化（如 #main）保持默认行为即可
  current = resolveRoute();
  await onRouteChange?.(current, { initial: true });
}

/** 供页面把当前筛选写回 URL，刷新后保持状态；不触发渲染 */
export function buildAdminPath(path, query = {}) {
  const usp = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    usp.set(k, String(v));
  }
  const s = usp.toString();
  return adminUrl(path) + (s ? `?${s}` : '');
}
