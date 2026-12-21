/**
 * views/notfound.js — 后台内的 404 页面。
 */
import { h, icon, mount } from '../ui.js';
import { contentEl } from '../shell.js';

export function renderNotFound(ctx) {
  mount(contentEl(), h('div', { class: 'notfound-page' },
    h('div', { class: 'notfound-code', attrs: { 'aria-hidden': 'true' } }, '404'),
    h('h1', { class: 'notfound-title' }, '这一页走丢了'),
    h('p', { class: 'notfound-desc' }, '你访问的后台地址不存在，或者页面已经搬了家。可以回到概览，或者从侧栏继续工作。'),
    h('div', { class: 'flex-row', style: { marginTop: '18px' } },
      h('a', { class: 'btn btn-primary', href: '/admin/' }, icon('dashboard', 16), '回到概览'),
      h('a', { class: 'btn btn-secondary', href: '/admin/articles' }, icon('article', 16), '文章列表'))));
  return () => {};
}
