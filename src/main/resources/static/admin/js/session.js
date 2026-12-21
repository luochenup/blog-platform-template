/**
 * session.js — 会话状态（当前用户 / CSRF Token）。
 * 登录成功后必须重新 GET /api/auth/me 以取得新的 csrfToken。
 */
import * as api from './api.js';

export const session = {
  authenticated: false,
  user: null, // { username, displayName }
  csrfToken: null,
  passwordChangeRequired: false,
  setupRequired: false,
};

/** 拉取当前会话；无论是否登录都更新 csrfToken */
export async function loadMe() {
  const me = await api.auth.me();
  session.authenticated = Boolean(me?.authenticated);
  session.passwordChangeRequired = Boolean(me?.passwordChangeRequired);
  session.setupRequired = Boolean(me?.setupRequired);
  session.csrfToken = me?.csrfToken || null;
  api.setCsrfToken(session.csrfToken);
  session.user = session.authenticated
    ? { username: me.username || 'admin', displayName: me.displayName || me.username || '管理员' }
    : null;
  return session;
}

export function clearSession() {
  session.authenticated = false;
  session.user = null;
  session.passwordChangeRequired = false;
  session.setupRequired = false;
  session.csrfToken = null;
  api.setCsrfToken(null);
}

/** 登录：POST /api/auth/login 成功后立即重新获取 /api/auth/me 的 csrfToken */
export async function login(username, password) {
  await api.auth.login(username, password);
  return loadMe();
}

/** 安全退出：先让服务端销毁会话，成功后再清理本地状态 */
export async function logout() {
  await api.auth.logout();
  clearSession();
}

export function currentUser() {
  return session.user;
}

export function initials(name) {
  const s = String(name || '站').trim();
  return s ? s.slice(0, 1) : '站';
}
