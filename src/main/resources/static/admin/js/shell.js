/**
 * shell.js — 管理后台的固定外框：侧栏、顶栏、内容容器、移动端抽屉导航。
 */
import { h, icon, mount } from './ui.js';
import { session } from './session.js';
import { getPending, refreshPending, subscribePending } from './pending.js';
import { currentRoute, navigate } from './router.js';

const NAV = [
  { group: '工作台', items: [
    { name: 'dashboard', label: '概览', href: '/admin/', iconName: 'dashboard' },
    { name: 'articles', label: '文章', href: '/admin/articles', iconName: 'article' },
    { name: 'imports', label: '本地上传', href: '/admin/import', iconName: 'upload' },
    { name: 'moments', label: '说说', href: '/admin/moments', iconName: 'quote' },
    { name: 'drafts', label: '草稿箱', href: '/admin/drafts', iconName: 'drafts' },
    { name: 'images', label: '图床', href: '/admin/images', iconName: 'image' },
  ] },
  { group: '发布与质量', items: [
    { name: 'publish', label: '发布中心', href: '/admin/publish', iconName: 'publish', badge: 'pending' },
    { name: 'health', label: '内容体检', href: '/admin/health', iconName: 'health' },
    { name: 'setup', label: '连接与配置', href: '/admin/setup', iconName: 'system' },
    { name: 'system', label: '系统', href: '/admin/system', iconName: 'system' },
  ] },
];

const NAV_ACTIVE = {
  'dashboard': 'dashboard',
  'articles': 'articles',
  'imports': 'imports',
  'moments': 'moments',
  'moment-new': 'moments',
  'moment-edit': 'moments',
  'editor-new': 'articles',
  'editor-edit': 'articles',
  'draft-edit': 'drafts',
  'drafts': 'drafts',
  'images': 'images',
  'publish': 'publish',
  'health': 'health',
  'system': 'system',
  'setup': 'setup',
};

let els = null;
let unsubPending = null;
let pendingTimer = null;
let onLogout = null;

export function isShellMounted() { return Boolean(els && els.shell.isConnected); }

/** 创建外框 DOM 并挂载到 #app。onLogoutRequested: async () => void */
export function mountShell({ onLogoutRequested }) {
  onLogout = onLogoutRequested;
  const user = session.user || { username: 'admin', displayName: '管理员' };
  const displayName = user.displayName || user.username || '管理员';
  const initial = displayName.trim().slice(0, 1) || '站';

  const navBadge = h('span', { class: 'nav-badge is-empty', attrs: { 'aria-label': '待发布数量' } });
  const navGroups = NAV.map((g) => h('div', { class: 'nav-group' },
    h('p', { class: 'nav-group-label' }, g.group),
    h('ul', null, g.items.map((item) => h('li', null,
      h('a', { class: 'nav-item', href: item.href, dataset: { nav: item.name } },
        icon(item.iconName, 18),
        h('span', { class: 'nav-label' }, item.label),
        item.badge === 'pending' ? navBadge : null))))));

  const topbarPending = h('a', { class: 'pending-pill', href: '/admin/publish', attrs: { 'aria-label': '查看待发布变更' } });

  const sidebar = h('aside', { class: 'sidebar', attrs: { 'aria-label': '主导航' } },
    h('a', { class: 'sidebar-brand', href: '/admin/', attrs: { 'aria-label': '博客发布台，回到概览' } },
      h('span', { class: 'brand-mark', attrs: { 'aria-hidden': 'true' } }),
      h('span', { class: 'brand-text' },
        h('span', { class: 'brand-name' }, '博客发布台'),
        h('span', { class: 'brand-sub' }, '博客 · 图床 · 线上发布'))),
    h('nav', { class: 'side-nav', attrs: { 'aria-label': '后台导航' } }, navGroups),
    h('div', { class: 'sidebar-foot' },
      h('p', { class: 'sidebar-note', dataset: { note: 'workspace' } },
        h('span', { class: 'dot' }), h('span', null, '正在读取工作区…')),
      h('div', { class: 'user-card' },
        h('span', { class: 'user-avatar', attrs: { 'aria-hidden': 'true' } }, initial),
        h('div', { class: 'user-meta' },
          h('div', { class: 'user-name' }, displayName),
          h('div', { class: 'user-role' }, `${user.username || 'admin'} · 博客管理员`)),
        h('button', { class: 'logout-btn', type: 'button', attrs: { 'aria-label': '退出登录', title: '退出登录' }, on: { click: () => onLogout?.() } },
          icon('logout', 17)))));

  const backdrop = h('div', { class: 'nav-backdrop', attrs: { 'aria-hidden': 'true' }, on: { click: () => closeNav() } });

  const crumbNow = h('span', { class: 'crumb-now' }, '');
  const topbar = h('header', { class: 'topbar' },
    h('button', { class: 'nav-toggle', type: 'button', attrs: { 'aria-label': '打开导航菜单', 'aria-expanded': 'false' }, on: { click: () => toggleNav() } }, icon('menu', 19)),
    h('a', { class: 'mobile-brand', href: '/admin/' }, h('span', { class: 'brand-mark', attrs: { 'aria-hidden': 'true' } }), '博客发布台'),
    h('nav', { class: 'topbar-crumb', attrs: { 'aria-label': '当前位置' } },
      h('span', { class: 'crumb-root' }, '发布台'), h('span', { class: 'crumb-sep', attrs: { 'aria-hidden': 'true' } }, '/'), crumbNow),
    h('span', { class: 'topbar-date' }, todayText()),
    h('div', { class: 'topbar-actions' },
      topbarPending,
      h('span', { class: 'topbar-user' },
        h('span', { class: 'mini-avatar', attrs: { 'aria-hidden': 'true' } }, initial),
        h('span', { class: 'topbar-username' }, displayName))));

  const content = h('main', { class: 'content', attrs: { id: 'main', tabindex: '-1' } });
  const foot = h('footer', { class: 'site-foot' },
    h('span', { class: 'foot-mark' }, h('i', { attrs: { 'aria-hidden': 'true' } }), '博客发布台 · 把灵感写完，把世界更新。'),
    h('span', null, '站点地址在「系统」中查看'));

  const shell = h('div', { class: 'shell' }, sidebar, backdrop,
    h('div', { class: 'main-col' }, topbar, content, foot));

  els = { shell, sidebar, content, backdrop, navBadge, topbarPending, crumbNow, navToggle: topbar.querySelector('.nav-toggle') };

  document.getElementById('app').replaceChildren(shell);
  document.getElementById('app').removeAttribute('aria-busy');
  document.body.classList.remove('login-mode');

  // 待发布状态：先订阅，再拉取
  if (unsubPending) unsubPending();
  unsubPending = subscribePending(renderPending);
  refreshPending();
  // 周期刷新（30 秒），离开外框时清理
  clearInterval(pendingTimer);
  pendingTimer = setInterval(() => refreshPending(), 30000);

  bindGlobalKeys();
  return els;
}

export function unmountShell() {
  clearInterval(pendingTimer);
  pendingTimer = null;
  if (unsubPending) { unsubPending(); unsubPending = null; }
  document.removeEventListener('keydown', onGlobalKey);
  document.body.classList.remove('nav-open');
  els = null;
}

function onGlobalKey(evt) {
  if (evt.key === 'Escape' && document.body.classList.contains('nav-open')) closeNav();
}
function bindGlobalKeys() {
  document.removeEventListener('keydown', onGlobalKey);
  document.addEventListener('keydown', onGlobalKey);
}

function todayText() {
  const d = new Date();
  const weekdays = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
  return `${d.getFullYear()} 年 ${d.getMonth() + 1} 月 ${d.getDate()} 日 · ${weekdays[d.getDay()]}`;
}

export function openNav() {
  if (!els) return;
  document.body.classList.add('nav-open');
  els.navToggle?.setAttribute('aria-expanded', 'true');
  // 焦点移到侧栏第一个链接
  requestAnimationFrame(() => { els.sidebar.querySelector('.nav-item')?.focus(); });
}
export function closeNav() {
  if (!document.body.classList.contains('nav-open')) return;
  document.body.classList.remove('nav-open');
  els?.navToggle?.setAttribute('aria-expanded', 'false');
  els?.navToggle?.focus();
}
export function toggleNav() {
  if (document.body.classList.contains('nav-open')) closeNav();
  else openNav();
}

/** 内容容器 */
export function contentEl() {
  return els?.content || document.getElementById('main');
}

/** 设置内容（同时把滚动位置重置到顶部） */
export function setContent(...nodes) {
  if (!els) return;
  mount(els.content, ...nodes);
  window.scrollTo({ top: 0, left: 0, behavior: 'auto' });
}

/** 路由切换后更新外框高亮与面包屑 */
export function updateShell(route, title = '') {
  if (!els) return;
  const active = NAV_ACTIVE[route.name] || '';
  for (const a of els.sidebar.querySelectorAll('[data-nav]')) {
    const on = a.dataset.nav === active;
    a.classList.toggle('is-active', on);
    if (on) a.setAttribute('aria-current', 'page');
    else a.removeAttribute('aria-current');
  }
  els.crumbNow.textContent = title || route.title || '';
  document.title = title ? `${title} · 博客发布台` : '博客发布台';
  closeNavSilently();
}

function closeNavSilently() {
  document.body.classList.remove('nav-open');
  els?.navToggle?.setAttribute('aria-expanded', 'false');
}

/** 更新侧栏底部的工作区信息 */
export function updateWorkspaceNote(text, { warn = false } = {}) {
  if (!els) return;
  const note = els.sidebar.querySelector('[data-note="workspace"]');
  if (!note) return;
  const dot = note.querySelector('.dot');
  dot?.classList.toggle('is-warn', warn);
  const span = note.querySelector('span:last-child');
  if (span) { span.textContent = text; span.title = text; }
}

/** 渲染顶部待发布提示与侧栏角标 */
function renderPending(state) {
  if (!els) return;
  const pending = state?.pending;
  const running = Boolean(state?.running);
  const total = Number(pending?.total) || 0;
  const badge = els.navBadge;
  if (badge) {
    badge.textContent = running ? '运行中' : String(total);
    badge.classList.toggle('is-empty', !running && total === 0);
    badge.classList.toggle('is-running', running);
    badge.setAttribute('aria-label', running ? '发布任务运行中' : `待发布 ${total} 项`);
  }
  const pill = els.topbarPending;
  if (running) {
    pill.className = 'pending-pill is-running';
    mount(pill, h('span', { class: 'pill-dot', attrs: { 'aria-hidden': 'true' } }), icon('publish', 14), h('span', null, '发布中…', h('span', { class: 'pill-label-long' }, ' 查看日志')));
  } else if (total > 0) {
    pill.className = 'pending-pill is-pending';
    mount(pill, h('span', { class: 'pill-dot', attrs: { 'aria-hidden': 'true' } }), icon('publish', 14), h('span', null, `待发布 ${total} 项`, h('span', { class: 'pill-label-long' }, ' → 去发布')));
  } else {
    pill.className = 'pending-pill';
    mount(pill, h('span', { class: 'pill-dot', attrs: { 'aria-hidden': 'true' } }), h('span', null, '已同步'));
  }
}

/** 退出登录后回到品牌登录页 */
export function showLoginScreen() {
  unmountShell();
}
