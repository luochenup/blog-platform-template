import { h, mount } from '../ui.js';
import { auth } from '../api.js';
import { session, login, clearSession, logout } from '../session.js';
import { navigate } from '../router.js';

export function renderChangePassword() {
  document.title = '设置专属密码 · 博客发布台';
  const current = h('input', { class: 'input', type: 'password', required: true, autocomplete: 'current-password', value: 'BlogAdmin123!' });
  const password = h('input', { class: 'input', type: 'password', required: true, minLength: 8, maxLength: 128, autocomplete: 'new-password' });
  const confirm = h('input', { class: 'input', type: 'password', required: true, minLength: 8, maxLength: 128, autocomplete: 'new-password' });
  const message = h('p', { class: 'setup-status', role: 'alert' });
  const submit = h('button', { class: 'btn btn-primary btn-lg', type: 'submit' }, '保存密码，继续配置');
  const field = (name, input) => h('label', { class: 'field' }, h('span', { class: 'field-label' }, name), input);
  const form = h('form', { class: 'setup-form' }, field('当前密码（系统已填入初始密码）', current), field('新密码 · 至少 8 位', password), field('再输入一次新密码', confirm), message, submit);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (password.value !== confirm.value) { message.textContent = '两次输入的新密码不一致'; return; }
    if (password.value === 'BlogAdmin123!') { message.textContent = '请设置您自己的密码'; return; }
    submit.disabled = true; message.textContent = '正在保存…';
    const username = session.user.username;
    try {
      await auth.changePassword(current.value, password.value);
      clearSession();
      await login(username, password.value);
      await navigate('/admin/setup', { replace: true, skipGuard: true });
    } catch (err) { message.textContent = err.message; }
    finally { submit.disabled = false; }
  });
  mount(document.getElementById('app'), h('main', { class: 'onboarding-screen' },
    h('section', { class: 'onboarding-card password-card' },
      h('p', { class: 'setup-kicker' }, 'WELCOME / 01'), h('h1', null, '先设置您的专属密码'),
      h('p', { class: 'page-desc' }, '初始账号 admin，初始密码 BlogAdmin123!。完成这一步后才能连接博客与使用管理功能。'),
      form, h('button', { class: 'link-btn', type: 'button', on: { click: async () => { await logout(); await navigate('/admin/login', { replace: true }); } } }, '退出登录'))));
  document.getElementById('app').removeAttribute('aria-busy');
  password.focus();
}
