/**
 * views/login.js — 登录页。
 * 品牌感：左侧松绿纸页 + 衬线大标题；右侧简洁登录卡片。
 * 不硬编码任何默认密码，仅提示首次启动密码的获取位置。
 */
import { h, icon, mount, setFieldError, showFormAlert, spinner } from '../ui.js';
import { login } from '../session.js';
import { navigate, resolveRoute } from '../router.js';
import { safeNextPath } from '../publish-actions.js';

export function renderLogin({ query = {} } = {}) {
  const app = document.getElementById('app');
  document.body.classList.remove('nav-open', 'login-mode');
  document.title = '登录 · 博客发布台';

  const next = safeNextPath(query.next) || '/admin/';

  const usernameInput = h('input', {
    class: 'input', id: 'login-username', name: 'username', type: 'text',
    autocomplete: 'username', required: true, placeholder: '请输入用户名',
    attrs: { autocapitalize: 'none', spellcheck: 'false', 'aria-describedby': 'login-username-error' },
  });
  const passwordInput = h('input', {
    class: 'input has-suffix', id: 'login-password', name: 'password', type: 'password',
    autocomplete: 'current-password', required: true, placeholder: '请输入密码',
    attrs: { 'aria-describedby': 'login-password-error' },
  });
  const revealBtn = h('button', {
    class: 'icon-btn input-suffix-btn', type: 'button',
    attrs: { 'aria-label': '显示密码', 'aria-pressed': 'false', title: '显示密码' },
  }, icon('eye', 17));
  revealBtn.addEventListener('click', () => {
    const show = passwordInput.type === 'password';
    passwordInput.type = show ? 'text' : 'password';
    revealBtn.setAttribute('aria-label', show ? '隐藏密码' : '显示密码');
    revealBtn.setAttribute('aria-pressed', String(show));
    revealBtn.replaceChildren(icon(show ? 'eyeOff' : 'eye', 17));
    passwordInput.focus();
  });

  const errorBox = h('div', { class: 'form-alert', attrs: { role: 'alert', hidden: true } }, icon('alert', 17), h('span', { class: 'form-alert-text' }));
  const submitBtn = h('button', { class: 'btn btn-primary btn-lg', type: 'submit' }, '登录发布台', icon('arrowRight', 17));

  const form = h('form', { class: 'login-form', attrs: { novalidate: true } },
    errorBox,
    h('div', { class: 'field' },
      h('label', { class: 'field-label', attrs: { for: 'login-username' } }, '用户名'),
      usernameInput,
      h('p', { class: 'field-error', attrs: { id: 'login-username-error', 'data-error-for': 'username' } })),
    h('div', { class: 'field' },
      h('label', { class: 'field-label', attrs: { for: 'login-password' } }, '密码'),
      h('div', { class: 'input-group' }, passwordInput, revealBtn),
      h('p', { class: 'field-error', attrs: { id: 'login-password-error', 'data-error-for': 'password' } })),
    submitBtn);

  let busy = false;
  form.addEventListener('submit', async (evt) => {
    evt.preventDefault();
    if (busy) return;
    showFormAlert(form, '');
    setFieldError(form, 'username', '');
    setFieldError(form, 'password', '');
    const username = usernameInput.value.trim();
    const password = passwordInput.value;
    let invalid = false;
    if (!username) { setFieldError(form, 'username', '请输入用户名'); invalid = true; }
    if (!password) { setFieldError(form, 'password', '请输入密码'); invalid = true; }
    if (invalid) { (username ? passwordInput : usernameInput).focus(); return; }

    busy = true;
    submitBtn.disabled = true;
    submitBtn.replaceChildren(spinner('sm', '正在登录'), document.createTextNode('正在登录…'));
    try {
      await login(username, password);
      // 登录成功后由 app 统一处理跳转
      await navigate(next, { skipGuard: true, replace: true });
    } catch (err) {
      let message = err?.message || '登录失败，请稍后重试。';
      if (err?.code === 'INVALID_CREDENTIALS') message = err.message || '用户名或密码不正确，请重新输入。';
      else if (err?.code === 'TOO_MANY_ATTEMPTS') message = err.message || '尝试次数过多，请稍等片刻后再试。';
      else if (err?.status === 0) message = '无法连接发布台服务，请确认服务已启动后重试。';
      showFormAlert(form, message);
      passwordInput.value = '';
      passwordInput.focus();
    } finally {
      busy = false;
      submitBtn.disabled = false;
      submitBtn.replaceChildren(document.createTextNode('登录发布台'), icon('arrowRight', 17));
    }
  });

  const art = h('section', { class: 'login-art', attrs: { 'aria-label': '博客发布台介绍' } },
    h('div', { class: 'login-brand' },
      h('span', { class: 'brand-mark', attrs: { 'aria-hidden': 'true' } }),
      h('span', { class: 'brand-text' },
        h('span', { class: 'brand-name', style: { color: '#f6f0e1' } }, '博客发布台'),
        h('span', { class: 'brand-sub', style: { color: 'rgba(246,240,225,.58)' } }, '博客 · 图床 · 线上发布'))),
    h('div', { class: 'login-art-main' },
      h('p', { class: 'login-eyebrow' }, 'Editorial Console · Since 2024'),
      h('h1', null, '把灵感写完，', h('br'), '把世界更新。'),
      h('p', { class: 'login-art-lead' }, '一个安静的编辑部工作台：写稿、配图、体检、发布。让每一篇文章从草稿走到线上，都有迹可循。'),
      h('div', { class: 'login-sheet', attrs: { 'aria-hidden': 'true' } },
        h('p', { class: 'sheet-kicker' }, 'BLOG JOURNAL'),
        h('p', { class: 'sheet-title' }, '博客'),
        h('div', { class: 'sheet-rule' }),
        h('div', { class: 'sheet-lines' }, h('i'), h('i'), h('i')),
        h('span', { class: 'sheet-seal' }, '发布'))),
    h('div', { class: 'login-art-foot' },
      h('span', { class: 'foot-sites' },
        h('span', null, '站点地址按配置展示'),
        h('span', null, '图床地址按配置展示')),
      h('span', null, '把灵感写完，把世界更新。')));

  const panel = h('section', { class: 'login-panel', attrs: { 'aria-label': '登录' } },
    h('div', { class: 'login-card' },
      h('a', { class: 'login-back', href: '/admin/login' }, icon('chevronLeft', 14), '博客发布台'),
      h('span', { class: 'login-kicker' }, '管理员入口'),
      h('h2', null, '欢迎回来'),
      h('p', { class: 'login-desc' }, '登录后即可管理文章、图床与线上发布。会话仅保存在此浏览器的安全 Cookie 中。'),
      form,
      h('div', { class: 'login-hint' },
        icon('lock', 16),
        h('span', null,
          '首次启动时，初始管理员密码会在服务端终端打印，并写入 ',
          h('code', null, 'data/initial-admin-password.txt'),
          '。登录后请在「系统」中修改密码。')),
      h('div', { class: 'login-foot' },
        h('span', null, '博客发布台 · 编辑部工作台'),
        h('a', { class: 'link-btn is-muted', href: '/', target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, '打开平台首页', icon('arrowUpRight', 13)))));

  const screen = h('div', { class: 'login-screen' }, art, panel);
  mount(app, screen);
  app.removeAttribute('aria-busy');

  // 已预填用户名？不预填密码。自动聚焦
  requestAnimationFrame(() => { usernameInput.focus(); });

  return () => { /* 无需清理 */ };
}
