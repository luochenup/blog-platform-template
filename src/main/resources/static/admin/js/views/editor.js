/**
 * views/editor.js — 文章编辑器（核心）
 * 新建草稿 / 编辑已发布文章 / 编辑草稿 共用。
 *
 * 路由：
 *   /admin/articles/new                         新建（保存时 PUT /api/drafts/{id}）
 *   /admin/articles/edit?key=<articleId>        编辑已发布文章（PUT /api/articles/{id}）
 *   /admin/drafts/edit?key=<draftId>            编辑草稿（PUT /api/drafts/{id}）
 *
 * 要点：完整 ArticleRequest 提交；Markdown 实时预览（400ms 防抖）；
 * 输入防抖与请求取消；Tab 缩进；未保存离开提醒（beforeunload + 内部路由拦截）。
 */
import * as api from '../api.js';
import {
  h, icon, mount, toast, badge, confirmDialog, openDialog, dialogHeader, debounce,
  formatDateTime, formatNumber, emptyState, errorState, withButtonBusy, copyToClipboard, truncate,
} from '../ui.js';
import { replaceUrl, navigate, setLeaveGuard, clearLeaveGuard } from '../router.js';
import { contentEl, updateShell } from '../shell.js';
import { refreshPending } from '../pending.js';
import { openImagePicker } from '../image-picker.js';
import { openCoverStudio } from '../cover-studio.js';
import { publishDraftToLibrary, showDraftPublishedDialog } from '../publish-actions.js';

const MODE_LABEL = {
  new: { title: '新建文章', crumb: '文章 · 新建', saveLabel: '保存为草稿' },
  article: { title: '编辑文章', crumb: '文章 · 编辑', saveLabel: '保存修改' },
  draft: { title: '编辑草稿', crumb: '草稿箱 · 编辑', saveLabel: '保存草稿' },
};

/* ------------------------------------------------------------------ */
/* 小工具                                                              */
/* ------------------------------------------------------------------ */

function pad2(n) { return String(n).padStart(2, '0'); }
function nowDateString() {
  const d = new Date();
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:00`;
}
function toInputDateTime(value) {
  if (!value) return '';
  const m = String(value).match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})/);
  if (m) return `${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}`;
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return '';
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}T${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}
function fromInputDateTime(value, fallback) {
  if (!value) return fallback || nowDateString();
  const m = String(value).match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/);
  if (m) return `${m[1]}-${m[2]}-${m[3]} ${m[4]}:${m[5]}:00`;
  return value;
}
function slugify(text) {
  return String(text || '')
    .toLowerCase()
    .trim()
    .replace(/[\s_]+/g, '-')
    .replace(/[^\p{L}\p{N}-]+/gu, '')
    .replace(/-+/g, '-')
    .replace(/^-|-$/g, '');
}
/** 校验并规范化文章 id；返回 { ok, id, error } */
function validateId(raw) {
  let id = String(raw || '').trim().replace(/^\/+/, '').replace(/\/+$/, '');
  if (!id) return { ok: false, id, error: '请填写文章路径（如 2026/hello-world）' };
  if (id.includes('\\')) return { ok: false, id, error: '路径不能包含反斜杠' };
  if (id.includes('//')) return { ok: false, id, error: '路径不能包含连续的 /' };
  if (/\/$/.test(id) || /^\//.test(id)) return { ok: false, id, error: '路径首尾不能是 /' };
  const segs = id.split('/');
  for (const seg of segs) {
    if (!seg) return { ok: false, id, error: '路径段不能为空' };
    if (seg === '.' || seg === '..') return { ok: false, id, error: '路径不能包含 . 或 ..' };
    if (seg.startsWith('.')) return { ok: false, id, error: '路径段不能以 . 开头' };
    if (/[<>:"|?*\u0000-\u001f]/.test(seg)) return { ok: false, id, error: '路径包含非法字符' };
  }
  if (id === 'content/posts/test' || id === 'test') return { ok: false, id, error: 'test 路径被 .gitignore 忽略，请换一个路径' };
  return { ok: true, id, error: '' };
}

/* ------------------------------------------------------------------ */
/* Markdown 格式工具（工具栏与快捷键共用；纯文本计算，不直接操作 DOM）      */
/* ------------------------------------------------------------------ */

/** 取选区覆盖的整行范围；若选区恰好在下一行行首结束，不把下一行算进去。 */
function selectedLineRange(value, start, end) {
  const lineStart = start === 0 ? 0 : value.lastIndexOf('\n', start - 1) + 1;
  let effectiveEnd = end;
  if (effectiveEnd > start && value[effectiveEnd - 1] === '\n') effectiveEnd -= 1;
  let lineEnd = value.indexOf('\n', effectiveEnd);
  if (lineEnd === -1) lineEnd = value.length;
  if (lineEnd < lineStart) lineEnd = lineStart;
  return { lineStart, lineEnd };
}

/** 在 [start, end) 处插入块级内容时，计算保证前后各有一个空行的换行补丁。 */
function blockPadding(value, start, end) {
  let before = '';
  let after = '';
  if (start > 0) {
    const pre = value.slice(0, start);
    if (!pre.endsWith('\n')) before = '\n\n';
    else if (!pre.endsWith('\n\n')) before = '\n';
  }
  if (end < value.length) {
    const post = value.slice(end);
    if (!post.startsWith('\n')) after = '\n\n';
    else if (!post.startsWith('\n\n')) after = '\n';
  }
  return { before, after };
}

/** 图片 alt 文本清理：去掉会破坏 Markdown 图片语法的字符并压成一行。 */
function escapeMarkdownAlt(text) {
  return String(text || '')
    .replace(/[\r\n]+/g, ' ')
    .replace(/[[\]]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 120);
}

function isImageFile(file) {
  if (!file) return false;
  if (String(file.type || '').toLowerCase().startsWith('image/')) return true;
  return /\.(png|jpe?g|gif|webp|avif|bmp|svg)$/i.test(String(file.name || ''));
}

function isImportableDocFile(file) {
  return /\.(md|markdown|mdx|txt|html?|zip)$/i.test(String(file?.name || ''));
}

/* ------------------------------------------------------------------ */
/* 主视图                                                              */
/* ------------------------------------------------------------------ */
export async function renderEditor(ctx) {
  const container = contentEl();
  const isNew = ctx.mode === 'new';
  const isDraftMode = ctx.mode === 'draft';
  let mode = ctx.mode; // 'new' | 'article' | 'draft'
  const key = (ctx.query.key || '').trim();
  let currentId = key;
  let existing = null;       // 已加载的 ArticleDetail
  let disposed = false;
  let saving = false;
  let savedSnapshot = '';
  let initialSnapshot = '';
  let composeStatus = null;
  let pageDirtyGuard = null;
  let previewAbort = null;
  let previewSeq = 0;
  let previewTimer = null;
  const cleanups = [];

  if (!isNew && !key) {
    mount(container, errorState('缺少文章标识（key 参数），无法打开编辑器。', () => navigate('/admin/articles')));
    return () => {};
  }

  /* ---------- 加载骨架 ---------- */
  mount(container, h('div', { class: 'editor-loading' },
    h('div', { style: { display: 'grid', gap: '10px', marginBottom: '18px' } },
      h('span', { class: 'skeleton-line', style: { width: '120px', height: '10px' } }),
      h('span', { class: 'skeleton-line', style: { width: '62%', height: '34px' } }),
      h('span', { class: 'skeleton-line', style: { width: '320px', height: '12px' } })),
    h('div', { class: 'card skeleton-card' }, h('span', { class: 'skeleton-line', style: { width: '100%', height: '300px' } }))));

  /* ---------- 先加载数据（编辑模式）与分类/标签建议 ---------- */
  let taxonomy = { categories: [], tags: [] };
  try {
    const jobs = [api.getTaxonomy().catch(() => taxonomy)];
    if (!isNew) {
      jobs.push(isDraftMode ? api.getDraft(key) : api.getArticle(key));
    }
    const results = await Promise.all(jobs);
    taxonomy = results[0] || taxonomy;
    if (!isNew) existing = results[1];
  } catch (err) {
    // 文章与草稿的编辑入口可能互相指向：404 时尝试另一侧，便于从体检报告等处直接跳转
    if (!isNew && err?.status === 404) {
      try {
        const alt = isDraftMode ? await api.getArticle(key) : await api.getDraft(key);
        if (alt) {
          existing = alt;
          const altMode = isDraftMode ? 'article' : 'draft';
          mode = altMode;
          replaceUrl(altMode === 'draft'
            ? `/admin/drafts/edit?key=${encodeURIComponent(key)}`
            : `/admin/articles/edit?key=${encodeURIComponent(key)}`);
          updateShell({ ...(ctx.route || {}), name: altMode === 'draft' ? 'draft-edit' : 'editor-edit' }, altMode === 'draft' ? '草稿箱 · 编辑' : '文章 · 编辑');
        }
      } catch { /* 两侧都不存在，走统一错误 */ }
    }
    if (!existing) {
      if (disposed || ctx.isStale()) return () => {};
      mount(container, errorState(
        err?.status === 404 ? '没有找到这篇文章，可能已被删除或路径发生了变化。' : (err?.message || '文章加载失败。'),
        () => { if (err?.status === 404) navigate(mode === 'draft' ? '/admin/drafts' : '/admin/articles'); else ctx.reload(); }));
      return () => {};
    }
  }
  if (disposed || ctx.isStale()) return () => {};

  const knownCategories = (taxonomy.categories || []).map((c) => c.name).filter(Boolean);
  const knownTags = (taxonomy.tags || []).map((t) => t.name).filter(Boolean);

  /* ---------- 表单状态 ---------- */
  const state = {
    title: existing?.title || '',
    description: existing?.description || '',
    id: existing?.id || key || '',
    date: existing?.date || nowDateString(),
    categories: Array.isArray(existing?.categories) ? [...existing.categories] : [],
    tags: Array.isArray(existing?.tags) ? [...existing.tags] : [],
    image: existing?.image || '',
    type: existing?.type === 'story' ? 'story' : 'tech',
    recommend: Number.isFinite(Number(existing?.recommend)) ? Math.max(0, Math.min(99, Number(existing.recommend))) : 0,
    cover: existing?.cover && typeof existing.cover === 'object' ? {
      title: existing.cover.title || '',
      subtitle: existing.cover.subtitle || '',
      icon: existing.cover.icon || '',
      focus: Number.isFinite(Number(existing.cover.focus)) ? Math.max(0, Math.min(100, Number(existing.cover.focus))) : 50,
    } : null,
    body: existing?.body || '',
  };
  let idTouched = !isNew; // 已有文章/草稿的路径不可改；新建时用户手动输入后不再自动跟随标题

  const snapshot = () => JSON.stringify({
    title: state.title,
    description: state.description,
    id: isNew ? state.id.trim() : undefined,
    date: state.date,
    categories: state.categories,
    tags: state.tags,
    image: state.image,
    type: state.type,
    recommend: state.recommend,
    cover: state.cover,
    body: state.body,
  });
  initialSnapshot = snapshot();
  savedSnapshot = initialSnapshot;
  let dirty = false;

  /* ---------- DOM 引用 ---------- */
  const titleInput = h('input', {
    class: 'editor-title-input', type: 'text', id: 'editor-title', name: 'title',
    placeholder: '给这篇文章起个标题…', value: state.title, maxlength: 120,
    attrs: { 'aria-label': '文章标题', autocomplete: 'off', spellcheck: 'false', 'aria-describedby': 'editor-title-error' },
  });
  const titleError = h('p', { class: 'field-error', id: 'editor-title-error' });
  const saveStateEl = h('span', { class: 'save-state' });
  const dirtyDot = h('span', { class: 'dirty-dot is-clean' });
  const errorSlot = h('div', { class: 'editor-error-slot' });

  const initialSaveLabel = isNew ? '保存为草稿' : (mode === 'draft' ? '保存草稿' : '保存修改');
  const saveBtn = h('button', { class: 'btn btn-primary', type: 'button' }, icon('save', 16), initialSaveLabel);
  saveBtn.dataset.savedLabel = initialSaveLabel;
  // 草稿（含刚保存的新文章）可发布到文章库；初始为新建时先隐藏
  const publishLibBtn = (isDraftMode || isNew || existing?.status === 'DRAFT')
    ? h('button', { class: 'btn btn-soft', type: 'button', hidden: isNew && !existing }, icon('inbox', 16), '发布到文章库')
    : null;
  const moreActions = [];

  /* ---------- 正文编辑区 ---------- */
  const bodyInput = h('textarea', {
    class: 'md-input', id: 'editor-body', name: 'body', spellcheck: 'false',
    placeholder: '用 Markdown 写下正文…\n\n支持标题、列表、引用、代码块与图片；右侧会实时预览。',
    value: state.body, attrs: { 'aria-label': 'Markdown 正文', wrap: 'soft' },
  });
  const previewEl = h('div', { class: 'md-preview markdown-body', attrs: { 'aria-label': 'Markdown 实时预览', 'aria-live': 'off' } });
  const previewStateEl = h('span', { class: 'preview-state' });
  const wordStat = h('span', { class: 'est' }, '字数 ', h('strong', null, '0'));
  const readStat = h('span', { class: 'est' }, '预计阅读 ', h('strong', null, '—'));
  const modeSeg = h('div', { class: 'segmented', attrs: { role: 'tablist', 'aria-label': '编辑视图模式' } });
  let viewMode = 'split'; // edit | split | preview
  let fmtToolbar = null; // 格式工具栏（在下方构建；预览模式下隐藏）
  const MODES = [
    { key: 'edit', label: '编辑', iconName: 'edit' },
    { key: 'split', label: '分栏', iconName: 'layers' },
    { key: 'preview', label: '预览', iconName: 'eye' },
  ];

  const editorPanes = h('div', { class: 'editor-panes mode-split' });
  const editPane = h('div', { class: 'editor-pane' },
    h('div', { class: 'pane-label' },
      h('span', null, 'Markdown'),
      h('span', { class: 'pane-tip' }, h('span', { class: 'kbd' }, 'Tab'), ' 缩进两格')),
    bodyInput);
  const previewPane = h('div', { class: 'editor-pane' },
    h('div', { class: 'pane-label' },
      h('span', null, '实时预览'),
      previewStateEl),
    previewEl);
  editorPanes.append(editPane, previewPane);

  function setViewMode(next) {
    if (!MODES.some((m) => m.key === next)) return;
    viewMode = next;
    editorPanes.classList.remove('mode-edit', 'mode-split', 'mode-preview');
    editorPanes.classList.add(`mode-${viewMode}`);
    editPane.hidden = viewMode === 'preview';
    previewPane.hidden = viewMode === 'edit';
    for (const b of modeSeg.querySelectorAll('[data-mode]')) {
      b.setAttribute('aria-selected', b.dataset.mode === viewMode ? 'true' : 'false');
    }
    if (viewMode !== 'edit') schedulePreview(0);
    if (viewMode === 'preview' || viewMode === 'split') {
      // 预览恢复后滚到顶部，避免停留在旧位置
      previewEl.scrollTop = 0;
    }
    if (fmtToolbar) fmtToolbar.hidden = viewMode === 'preview';
    resetDragHighlight();
  }
  mount(modeSeg, MODES.map((m) => h('button', {
    class: 'seg-tab', type: 'button', dataset: { mode: m.key },
    attrs: { role: 'tab', 'aria-selected': m.key === viewMode ? 'true' : 'false' },
    on: { click: () => setViewMode(m.key) },
  }, icon(m.iconName, 14), m.label)));
  // 记住上次视图模式
  try {
    const savedMode = localStorage.getItem('luochen.editor.viewMode');
    if (MODES.some((m) => m.key === savedMode)) viewMode = savedMode;
  } catch { /* ignore */ }

  /* ---------- 顶部标题区 ---------- */
  const statusLine = h('div', { class: 'editor-status-line' });
  const crumbUp = () => (mode === 'draft' ? '/admin/drafts' : '/admin/articles');
  const headBack = h('a', { class: 'back-link', href: '/admin/articles' }, icon('chevronLeft', 15), '返回文章列表');

  const srHeading = h('h1', { class: 'sr-only' }, MODE_LABEL[mode]?.title || '编辑文章');
  const headEl = h('div', { class: 'editor-head' },
    h('div', { class: 'editor-head-left' },
      srHeading,
      headBack,
      titleInput,
      titleError,
      statusLine),
    h('div', { class: 'editor-head-actions' }, publishLibBtn, saveBtn));

  /* ---------- 预览请求 ---------- */
  function setPreviewStatus(text, cls = '') {
    previewStateEl.className = `preview-state ${cls}`.trim();
    previewStateEl.replaceChildren();
    if (cls === 'is-loading') previewStateEl.appendChild(h('span', { class: 'spinner spinner-xs' }));
    previewStateEl.appendChild(document.createTextNode(text || ''));
  }

  async function runPreview() {
    const mySeq = ++previewSeq;
    if (previewAbort) { try { previewAbort.abort(); } catch { /* noop */ } }
    previewAbort = new AbortController();
    previewEl.classList.add('is-loading');
    setPreviewStatus('正在更新预览…', 'is-loading');
    try {
      const res = await api.previewMarkdown(bodyInput.value, previewAbort.signal);
      if (disposed || mySeq !== previewSeq) return;
      // 后端返回已清理的 HTML；仅在此处使用 innerHTML
      previewEl.innerHTML = res?.html || '';
      if (!previewEl.innerHTML.trim()) {
        previewEl.replaceChildren(h('p', { class: 'preview-placeholder' }, '正文为空。在左侧输入 Markdown，这里会实时显示排版效果。'));
      }
      const wc = Number(res?.wordCount);
      const rm = Number(res?.readingMinutes);
      wordStat.querySelector('strong').textContent = Number.isFinite(wc) ? formatNumber(wc) : '—';
      readStat.querySelector('strong').textContent = Number.isFinite(rm) ? `${rm} 分钟` : '—';
      setPreviewStatus('已同步', 'is-ok');
    } catch (err) {
      if (err?.name === 'AbortError') return;
      if (disposed || mySeq !== previewSeq) return;
      setPreviewStatus(err?.message || '预览更新失败', 'is-error');
    } finally {
      if (mySeq === previewSeq) previewEl.classList.remove('is-loading');
    }
  }
  function schedulePreview(delay = 400) {
    clearTimeout(previewTimer);
    previewTimer = setTimeout(() => { if (!disposed) runPreview(); }, delay);
  }
  cleanups.push(() => clearTimeout(previewTimer));

  /* ---------- 保存 / 脏状态 ---------- */
  function refreshDirty() {
    const next = snapshot();
    dirty = next !== savedSnapshot;
    dirtyDot.classList.toggle('is-clean', !dirty);
    if (dirty) {
      saveStateEl.replaceChildren(h('span', { class: 'saved-flash' }, '有未保存的修改'));
    } else if (savedSnapshot !== initialSnapshot) {
      saveStateEl.replaceChildren(icon('check', 13), `已保存于 ${formatDateTime(new Date(), { seconds: true })}`);
    } else {
      saveStateEl.replaceChildren(existing?.updated ? `上次保存 ${formatDateTime(existing.updated)}` : '尚未保存');
    }
    if (pageDirtyGuard) pageDirtyGuard(dirty);
  }
  function markDirty() { refreshDirty(); }

  function validateForm() {
    const errors = [];
    titleError.textContent = '';
    titleInput.removeAttribute('aria-invalid');
    removeFormAlert();
    if (!state.title.trim()) {
      titleError.textContent = '请填写文章标题';
      titleInput.setAttribute('aria-invalid', 'true');
      errors.push('title');
    }
    if (isNew) {
      const v = validateId(state.id);
      if (!v.ok) { idError.textContent = v.error; idInput.setAttribute('aria-invalid', 'true'); errors.push('id'); }
    }
    if (state.recommend < 0 || state.recommend > 99 || !Number.isFinite(Number(state.recommend))) {
      errors.push('recommend');
    }
    if (state.cover) {
      const coverErr = [];
      if (!state.cover.title.trim()) coverErr.push('封面标题');
      if (!state.cover.subtitle.trim()) coverErr.push('封面副标题');
      if (!state.cover.icon.trim()) coverErr.push('封面图标');
      if (coverErr.length) {
        coverErrorEl.textContent = `填写封面信息时，${coverErr.join('、')}不能为空；不想要封面请关闭「启用封面信息」。`;
        errors.push('cover');
      } else coverErrorEl.textContent = '';
    } else {
      coverErrorEl.textContent = '';
    }
    if (errors.length) {
      showFormAlert(errors.includes('title') ? '请先补全必填内容，再保存。' : '表单还有需要修正的地方，请查看字段旁的提示。');
      if (errors.includes('title')) titleInput.focus();
      else if (errors.includes('id')) idInput.focus();
      return false;
    }
    return true;
  }

  let formAlertEl = null;
  function showFormAlert(msg) {
    if (!formAlertEl) {
      formAlertEl = h('div', { class: 'form-alert', attrs: { role: 'alert' } }, icon('alert', 17), h('span', { class: 'form-alert-text' }));
      errorSlot.appendChild(formAlertEl);
    }
    formAlertEl.querySelector('.form-alert-text').textContent = msg;
    formAlertEl.hidden = false;
  }
  function removeFormAlert() { if (formAlertEl) formAlertEl.hidden = true; }

  function buildPayload() {
    const payload = {
      title: state.title.trim(),
      description: state.description.trim(),
      date: state.date,
      image: state.image.trim(),
      type: state.type,
      categories: state.categories.length ? state.categories : ['未分类'],
      tags: state.tags,
      recommend: Math.max(0, Math.min(99, Number(state.recommend) || 0)),
      cover: state.cover
        ? { title: state.cover.title.trim(), subtitle: state.cover.subtitle.trim(), icon: state.cover.icon.trim(), focus: Math.max(0, Math.min(100, Number(state.cover.focus) || 0)) }
        : null,
      body: bodyInput.value,
    };
    return payload;
  }

  async function save({ silent = false } = {}) {
    if (saving) return false;
    if (!validateForm()) return false;
    saving = true;
    // 图片仍在上传时先等队列结束，避免把 `uploading:` 占位符保存进正文。
    if (uploadRunning || uploadQueue.length) {
      saveBtn.disabled = true;
      saveBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('等待图片上传…'));
      saveBtn.setAttribute('aria-busy', 'true');
      const startedAt = Date.now();
      while (!disposed && (uploadRunning || uploadQueue.length) && Date.now() - startedAt < 60_000) {
        await new Promise((resolve) => setTimeout(resolve, 120));
      }
      if (disposed) { saving = false; return false; }
    }
    saveBtn.disabled = true;
    const prevSaveLabel = saveBtn.innerHTML;
    saveBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('正在保存…'));
    saveBtn.setAttribute('aria-busy', 'true');
    try {
      const payload = buildPayload();
      let saved;
      if (mode === 'new') {
        const v = validateId(state.id);
        saved = await api.saveDraft(v.id, { id: v.id, ...payload });
        currentId = saved?.id || v.id;
        mode = 'draft';
        existing = saved || existing;
        // 新建草稿保存后，地址切到草稿编辑地址；之后保存走 PUT /api/drafts/{id}
        replaceUrl(`/admin/drafts/edit?key=${encodeURIComponent(currentId)}`);
        if (ctx.setCrumb) ctx.setCrumb('草稿箱 · 编辑');
        updateShell({ ...(ctx.route || {}), name: 'draft-edit' }, '草稿箱 · 编辑');
        headBack.setAttribute('href', '/admin/drafts');
        headBack.replaceChildren(icon('chevronLeft', 15), '返回草稿箱');
        headBack.dataset.href = '/admin/drafts';
        // 将标题区按钮文案改成“保存草稿”，并显示“发布到文章库”
        saveBtn.dataset.savedLabel = '保存草稿';
        if (publishLibBtn) publishLibBtn.hidden = false;
        if (srHeading) srHeading.textContent = '编辑草稿';
        refreshSavebarText();
        if (ctx.setTitle) ctx.setTitle('编辑草稿');
      } else if (mode === 'draft') {
        saved = await api.saveDraft(currentId, payload);
        existing = saved || existing;
      } else {
        saved = await api.updateArticle(currentId, payload);
        existing = saved || existing;
      }
      // 保存成功后：同步服务端返回的规范值，并刷新快照
      if (saved) {
        if (typeof saved.title === 'string' && !state.title.trim()) state.title = saved.title;
        if (typeof saved.date === 'string' && saved.date) state.date = saved.date;
      }
      savedSnapshot = snapshot();
      initialSnapshot = initialSnapshot || savedSnapshot;
      refreshDirty();
      if (typeof composeStatus === 'function') composeStatus();
      if (!silent) {
        if (mode === 'article') {
          toast('已保存修改。需要到发布中心正式发布，线上才会更新。', { type: 'success', duration: 4200 });
        } else if (mode === 'new' || mode === 'draft') {
          toast('草稿已保存。', { type: 'success' });
        }
      }
      refreshPending();
      return true;
    } catch (err) {
      if (err?.code === 'ARTICLE_EXISTS') {
        toast('文章库中已存在同路径文章，无法保存草稿。请更换路径。', { type: 'error' });
        idError.textContent = '文章库中已存在同路径文章，请更换路径。';
        idInput.setAttribute('aria-invalid', 'true');
      } else if (err?.status === 404) {
        toast('要保存的文章或草稿不存在，可能已被删除。', { type: 'error' });
      } else {
        toast(err?.message || '保存失败，请稍后重试。', { type: 'error' });
      }
      return false;
    } finally {
      saving = false;
      saveBtn.disabled = false;
      saveBtn.removeAttribute('aria-busy');
      const label = saveBtn.dataset.savedLabel || (mode === 'new' ? '保存为草稿' : mode === 'draft' ? '保存草稿' : '保存修改');
      saveBtn.replaceChildren(icon('save', 16), label);
      if (prevSaveLabel === '') { /* noop */ }
    }
  }

  /* ---------- 标题 / 摘要 / 路径 ---------- */
  titleInput.addEventListener('input', () => {
    state.title = titleInput.value;
    if (titleError.textContent) { titleError.textContent = ''; titleInput.removeAttribute('aria-invalid'); }
    if (mode === 'new' && !idTouched) {
      const slug = slugify(titleInput.value) || 'untitled';
      const d = new Date();
      idInput.value = `${d.getFullYear()}/${slug}`;
      state.id = idInput.value;
      idError.textContent = '';
      idInput.removeAttribute('aria-invalid');
    }
    markDirty();
  });
  titleInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); bodyInput.focus(); }
  });

  // 摘要
  const descInput = h('textarea', {
    class: 'textarea', id: 'editor-desc', name: 'description', rows: 2, maxlength: 300,
    placeholder: '一两句话概括这篇文章，会显示在文章列表与分享卡片中…', value: state.description,
    attrs: { 'aria-label': '文章摘要' },
  });
  descInput.addEventListener('input', () => { state.description = descInput.value; markDirty(); });

  // 路径（仅新建可编辑）
  const idInput = h('input', {
    class: 'input', id: 'editor-id', name: 'id', type: 'text', value: state.id,
    placeholder: '例如 2026/hello-world', autocomplete: 'off', spellcheck: 'false',
    attrs: { readonly: !isNew, 'aria-label': '文章路径' },
  });
  const idError = h('p', { class: 'field-error' });
  const idLock = !isNew;
  if (isNew) {
    idInput.addEventListener('input', () => {
      idTouched = true;
      state.id = idInput.value;
      if (idError.textContent) { idError.textContent = ''; idInput.removeAttribute('aria-invalid'); }
      markDirty();
    });
    idInput.addEventListener('blur', () => {
      const v = validateId(idInput.value);
      if (!v.ok) { idError.textContent = v.error; idInput.setAttribute('aria-invalid', 'true'); }
      else { idError.textContent = ''; idInput.removeAttribute('aria-invalid'); }
    });
  }

  // 日期
  const dateInput = h('input', {
    class: 'input', id: 'editor-date', name: 'date', type: 'datetime-local',
    value: toInputDateTime(state.date), attrs: { 'aria-label': '文章日期' },
  });
  dateInput.addEventListener('change', () => {
    state.date = fromInputDateTime(dateInput.value, state.date);
    markDirty();
  });

  /* ---------- 分类 / 标签 chips 输入 ---------- */
  function createChipsField({ name, placeholder, initial, suggestions, variant = '', max = 12, onKeyEnterEmpty = null, ariaLabel }) {
    let values = [...initial];
    let composing = false;
    const fieldLabel = variant === 'tag' ? '标签' : '分类';
    const wrap = h('div', { class: 'chips-input', dataset: { field: name } });
    const input = h('input', {
      type: 'text', placeholder, autocomplete: 'off', spellcheck: 'false',
      attrs: { 'aria-label': ariaLabel || name },
    });
    const errorEl = h('p', { class: 'field-error' });
    const sugWrap = h('div', { class: 'suggest-list' });

    const emit = () => { if (typeof onChange === 'function') onChange([...values]); };

    function addValue(raw) {
      const v = String(raw || '').trim().replace(/^#/, '');
      if (!v) return false;
      if (v.length > 30) { errorEl.textContent = '单个分类/标签请控制在 30 字以内'; return false; }
      if (values.includes(v)) { input.value = ''; return false; }
      if (values.length >= max) { errorEl.textContent = `最多添加 ${max} 个`; return false; }
      errorEl.textContent = '';
      values.push(v);
      input.value = '';
      render();
      emit();
      return true;
    }
    function removeValue(v) { values = values.filter((x) => x !== v); render(); emit(); }

    function openCustomDialog() {
      let added = false;
      const customInput = h('input', {
        class: 'input', id: `custom-${name}-input`, type: 'text', maxlength: '30',
        placeholder: `输入自定义${fieldLabel}…`,
        attrs: { 'aria-label': `自定义${fieldLabel}`, autocomplete: 'off', spellcheck: 'false' },
      });
      const dialogError = h('p', { class: 'field-error' });
      const cancelBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, '取消');
      const addBtn = h('button', { class: 'btn btn-primary', type: 'submit' }, icon('plus', 14), `添加${fieldLabel}`);
      const form = h('form', { class: 'custom-taxonomy-form', attrs: { novalidate: 'true' } },
        h('div', { class: 'field' },
          h('label', { class: 'field-label', attrs: { for: `custom-${name}-input` } }, `自定义${fieldLabel}`),
          customInput,
          h('p', { class: 'field-hint' }, variant === 'tag'
            ? `输入新的标签名称后回车，最多 ${max} 个。`
            : `输入新的分类名称后回车，最多 ${max} 个。`),
          dialogError),
        h('div', { class: 'dialog-actions' }, cancelBtn, addBtn));
      const { body, close, dialog, titleId } = openDialog({
        className: 'dialog-sm',
        closeOnBackdrop: false,
        initialFocus: customInput,
      });
      dialog.setAttribute('aria-labelledby', titleId);
      mount(body, dialogHeader(`添加自定义${fieldLabel}`, {
        subtitle: '也可以直接在输入框中输入后回车添加。',
        iconName: 'hash',
      }), form);
      customInput.addEventListener('input', () => { dialogError.textContent = ''; });

      const submit = () => {
        const raw = customInput.value.trim().replace(/^#/, '');
        if (!raw) { dialogError.textContent = `请输入${fieldLabel}名称`; customInput.focus(); return; }
        if (raw.length > 30) { dialogError.textContent = '单个分类/标签请控制在 30 字以内'; return; }
        if (values.includes(raw)) { dialogError.textContent = `「${raw}」已经添加过了`; customInput.select(); return; }
        if (values.length >= max) { dialogError.textContent = `最多添加 ${max} 个${fieldLabel}`; return; }
        added = true;
        close();
        if (addValue(raw)) input.focus();
      };
      form.addEventListener('submit', (e) => { e.preventDefault(); submit(); });
      cancelBtn.addEventListener('click', () => { if (!added) close(); });
    }

    function render() {
      // 保留 input 元素，只重排 chip
      const chips = values.map((v) => h('span', { class: `chip${variant === 'tag' ? ' is-tag' : ''}` },
        h('span', null, variant === 'tag' ? `# ${v}` : v),
        h('button', { type: 'button', attrs: { 'aria-label': `移除 ${v}`, tabindex: '-1' }, on: { click: () => removeValue(v) } }, icon('x', 11))));
      wrap.replaceChildren(...chips, input);
      renderSuggestions();
    }
    function renderSuggestions() {
      const rest = suggestions.filter((s) => !values.includes(s)).slice(0, 8);
      const customChip = h('button', {
        class: 'suggest-chip is-custom', type: 'button',
        attrs: { 'aria-label': `添加自定义${fieldLabel}` },
        on: { click: () => openCustomDialog() },
      }, `+ 自定义`);
      sugWrap.replaceChildren(...rest.map((s) => h('button', {
        class: 'suggest-chip', type: 'button', attrs: { 'aria-label': `${variant === 'tag' ? '添加标签' : '添加分类'} ${s}` },
        on: { click: () => addValue(s) },
      }, `+ ${s}`)), customChip);
    }

    input.addEventListener('compositionstart', () => { composing = true; });
    input.addEventListener('compositionend', () => { composing = false; });
    input.addEventListener('keydown', (e) => {
      if (e.isComposing || e.keyCode === 229 || composing) return;
      if (e.key === 'Enter' || e.key === ',' || e.key === '，') {
        if (input.value.trim()) { e.preventDefault(); addValue(input.value); return; }
        if (e.key === 'Enter' && typeof onKeyEnterEmpty === 'function') { e.preventDefault(); onKeyEnterEmpty(); }
      } else if (e.key === 'Backspace' && !input.value && values.length) {
        removeValue(values[values.length - 1]);
      }
    });
    input.addEventListener('blur', () => { if (input.value.trim()) addValue(input.value); });
    wrap.addEventListener('click', (e) => { if (e.target === wrap) input.focus(); });

    let onChange = null;
    render();
    return {
      el: wrap,
      suggestionsEl: sugWrap,
      errorEl,
      input,
      getValues: () => [...values],
      setValues: (next) => { values = [...next]; render(); },
      onChange: (fn) => { onChange = fn; },
    };
  }

  const catsField = createChipsField({
    name: 'categories', placeholder: '输入分类后回车…', initial: state.categories, suggestions: knownCategories,
    ariaLabel: '文章分类', max: 8,
  });
  catsField.onChange((vals) => { state.categories = vals; markDirty(); });
  const tagsField = createChipsField({
    name: 'tags', placeholder: '输入标签后回车…', initial: state.tags, suggestions: knownTags, variant: 'tag',
    ariaLabel: '文章标签', max: 16,
  });
  tagsField.onChange((vals) => { state.tags = vals; markDirty(); });

  /* ---------- 封面图 ---------- */
  const imageInput = h('input', {
    class: 'input', id: 'editor-image', name: 'image', type: 'text', value: state.image,
    placeholder: 'https://images.example.com/…', autocomplete: 'off', spellcheck: 'false',
    attrs: { 'aria-label': '封面图 URL' },
  });
  const coverPreview = h('div', { class: 'cover-preview' });
  const coverFile = h('input', { type: 'file', accept: 'image/jpeg,image/png,image/gif,image/webp,image/avif', hidden: true, attrs: { 'aria-label': '上传封面图' } });

  function renderCoverPreview() {
    const url = imageInput.value.trim();
    if (!url) {
      coverPreview.replaceChildren(h('span', { class: 'cover-empty' }, icon('image', 22), '尚未设置封面图'));
      return;
    }
    const img = h('img', {
      src: url, alt: '封面预览',
      on: { error: () => { coverPreview.replaceChildren(h('span', { class: 'cover-empty' }, icon('alert', 20), '封面图加载失败，请检查 URL')); } },
    });
    coverPreview.replaceChildren(img);
  }
  imageInput.addEventListener('input', () => {
    state.image = imageInput.value;
    renderCoverPreview();
    markDirty();
  });

  const pickImageBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('image', 14), '从图床选择');
  pickImageBtn.addEventListener('click', async () => {
    const url = await openImagePicker({ currentUrl: imageInput.value.trim() || null });
    if (url) {
      imageInput.value = url;
      state.image = url;
      renderCoverPreview();
      markDirty();
      toast('已选择封面图。', { type: 'success', duration: 2200 });
    }
  });
  const uploadCoverBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('upload', 14), '上传新图');
  uploadCoverBtn.addEventListener('click', () => coverFile.click());
  coverFile.addEventListener('change', async () => {
    const file = coverFile.files && coverFile.files[0];
    coverFile.value = '';
    if (!file) return;
    const label = uploadCoverBtn.innerHTML;
    uploadCoverBtn.disabled = true;
    uploadCoverBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('上传中…'));
    try {
      const res = await api.uploadImage(file, 'covers');
      const url = res?.item?.url;
      if (url) {
        imageInput.value = url;
        state.image = url;
        renderCoverPreview();
        markDirty();
        if (res?.synced === false) {
          toast(`封面图已保存，但同步 GitHub 图床失败：${res?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5000 });
        } else {
          toast(res?.duplicate ? '图床已有相同图片，已复用并同步该地址。' : '封面图已上传并同步到 GitHub 图床。', { type: 'success' });
        }
        refreshPending();
      }
    } catch (err) {
      toast(err?.message || '上传失败，请稍后重试。', { type: 'error' });
    } finally {
      uploadCoverBtn.disabled = false;
      uploadCoverBtn.innerHTML = label;
    }
  });
  const clearCoverBtn = h('button', { class: 'btn btn-ghost btn-sm', type: 'button', attrs: { title: '清除封面图' } }, icon('x', 14), '清除');
  clearCoverBtn.addEventListener('click', () => {
    imageInput.value = ''; state.image = ''; renderCoverPreview(); markDirty();
  });
  const coverUrlRow = h('div', { class: 'cover-url-row' }, imageInput, pickImageBtn);
  const coverToolsRow = h('div', { class: 'flex-row', style: { gap: '6px', marginTop: '-4px' } }, uploadCoverBtn, clearCoverBtn, coverFile);
  const coverStudioBtn = h('button', {
    class: 'btn btn-soft btn-sm cover-studio-trigger', type: 'button',
    attrs: { title: '上传封面图，选择图标并填写文字，预览文章列表效果' },
  }, icon('wand', 14), '封面工坊 · 选择图标与文字');
  coverStudioBtn.addEventListener('click', () => {
    const currentCover = state.cover ? { ...state.cover } : null;
    void openCoverStudio({
      imageUrl: imageInput.value.trim(),
      cover: currentCover,
      articleTitle: state.title.trim() || existing?.title || '',
      description: state.description.trim() || existing?.description || '',
      category: state.categories[0] || '',
      onApply: ({ image, cover }) => {
        if (image) {
          state.image = image;
          imageInput.value = image;
          renderCoverPreview();
        }
        state.cover = {
          title: cover.title,
          subtitle: cover.subtitle,
          icon: cover.icon,
          focus: cover.focus,
        };
        coverEnable.checked = true;
        coverFields.hidden = false;
        coverTitleInput.value = cover.title;
        coverSubtitleInput.value = cover.subtitle;
        coverIconInput.value = cover.icon;
        coverFocusInput.value = String(cover.focus);
        coverFocusOut.textContent = `${cover.focus}%`;
        coverErrorEl.textContent = '';
        markDirty();
        toast('已应用到文章封面，记得保存草稿。', { type: 'success' });
      },
    });
  });

  /* ---------- 封面信息（可折叠） ---------- */
  const coverEnable = h('input', { type: 'checkbox', attrs: { id: 'cover-enable' } });
  coverEnable.checked = Boolean(state.cover);
  const coverFields = h('div', { class: 'cover-fields', hidden: !state.cover, attrs: { id: 'cover-fields' } });
  const coverTitleInput = h('input', { class: 'input', type: 'text', placeholder: '封面主标题', value: state.cover?.title || '', attrs: { 'aria-label': '封面标题', maxlength: 60 } });
  const coverSubtitleInput = h('input', { class: 'input', type: 'text', placeholder: '封面副标题', value: state.cover?.subtitle || '', attrs: { 'aria-label': '封面副标题', maxlength: 80 } });
  const coverIconInput = h('input', { class: 'input is-mono', type: 'text', placeholder: 'ph:leaf-fill', value: state.cover?.icon || '', attrs: { 'aria-label': '封面图标', spellcheck: 'false' } });
  const coverFocusInput = h('input', { type: 'range', min: '0', max: '100', step: '1', value: String(state.cover?.focus ?? 50), attrs: { 'aria-label': '封面焦点位置' } });
  const coverFocusOut = h('span', { class: 'range-out' }, `${state.cover?.focus ?? 50}%`);
  const coverErrorEl = h('p', { class: 'field-error' });
  coverFields.append(
    h('div', { class: 'field' }, h('label', { class: 'field-label' }, '封面标题'), coverTitleInput),
    h('div', { class: 'field' }, h('label', { class: 'field-label' }, '封面副标题'), coverSubtitleInput),
    h('div', { class: 'field' }, h('label', { class: 'field-label' }, '图标标识'), coverIconInput,
      h('p', { class: 'field-hint' }, '如 ph:leaf-fill（Phosphor 图标名）。')),
    h('div', { class: 'field' }, h('label', { class: 'field-label' }, '焦点位置', h('span', { class: 'optional' }, '0–100')),
      h('div', { class: 'range-row' }, coverFocusInput, coverFocusOut)),
    coverErrorEl);

  function ensureCover() {
    if (!state.cover) state.cover = { title: state.title.trim() || '', subtitle: state.description.trim().slice(0, 40) || '', icon: '', focus: 50 };
    return state.cover;
  }
  coverEnable.addEventListener('change', () => {
    if (coverEnable.checked) {
      ensureCover();
      if (!coverTitleInput.value) coverTitleInput.value = state.cover.title;
      if (!coverSubtitleInput.value) coverSubtitleInput.value = state.cover.subtitle;
      coverFields.hidden = false;
      coverTitleInput.focus();
    } else {
      state.cover = null;
      coverFields.hidden = true;
      coverErrorEl.textContent = '';
    }
    markDirty();
  });
  coverTitleInput.addEventListener('input', () => { ensureCover().title = coverTitleInput.value; coverErrorEl.textContent = ''; markDirty(); });
  coverSubtitleInput.addEventListener('input', () => { ensureCover().subtitle = coverSubtitleInput.value; coverErrorEl.textContent = ''; markDirty(); });
  coverIconInput.addEventListener('input', () => { ensureCover().icon = coverIconInput.value; coverErrorEl.textContent = ''; markDirty(); });
  coverFocusInput.addEventListener('input', () => {
    ensureCover().focus = Number(coverFocusInput.value) || 0;
    coverFocusOut.textContent = `${coverFocusInput.value}%`;
    markDirty();
  });

  const coverCard = h('section', { class: 'aside-card is-collapsible is-collapsed', dataset: { coverCard: true } },
    h('div', { class: 'aside-card-head', attrs: { role: 'button', tabindex: '0', 'aria-expanded': 'false', 'aria-label': '展开或收起封面信息' } },
      h('span', { class: 'aside-card-title' }, icon('book', 14), '封面信息'),
      spanChevron()),
    h('div', { class: 'aside-card-body' },
      h('p', { class: 'field-hint' }, '文章详情页顶部的标题、副标题与图标。不需要留空即可。'),
      h('label', { class: 'cover-info-toggle', attrs: { for: 'cover-enable' } }, coverEnable, '启用封面信息'),
      coverFields));
  function spanChevron() { return h('span', { class: 'aside-toggle' }, icon('chevronDown', 15)); }
  {
    const head = coverCard.querySelector('.aside-card-head');
    const toggleCoverCard = () => {
      const collapsed = coverCard.classList.toggle('is-collapsed');
      head.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
    };
    head.addEventListener('click', toggleCoverCard);
    head.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggleCoverCard(); } });
  }

  /* ---------- 侧栏卡片 ---------- */
  const publishSettingCard = h('section', { class: 'aside-card' },
    h('div', { class: 'aside-card-head' }, h('span', { class: 'aside-card-title' }, icon('clock', 14), '发布设置')),
    h('div', { class: 'aside-card-body' },
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'editor-date' } }, '文章日期', h('span', { class: 'optional' }, '展示与排序用')),
        dateInput),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'editor-id' } }, '路径 / Slug', idLock ? h('span', { class: 'optional' }, '只读') : h('span', { class: 'optional' }, '保存后建议不再修改')),
        idInput, idError,
        h('p', { class: 'field-hint' }, idLock
          ? '路径即文章 ID。已创建的文章不支持在此改名，以免断链与重复文件。'
          : '例如 2026/hello-world；会生成 content/posts/2026/hello-world.md。支持中文，用 / 分级。')),
      h('div', { class: 'aside-grid-2' },
        h('div', { class: 'field' },
          h('label', { class: 'field-label', attrs: { for: 'editor-type' } }, '文章类型'),
          h('select', { class: 'select', id: 'editor-type', on: { change: (e) => { state.type = e.target.value; markDirty(); } } },
            h('option', { value: 'tech', selected: state.type === 'tech' }, '技术 · tech'),
            h('option', { value: 'story', selected: state.type === 'story' }, '随笔 · story'))),
        h('div', { class: 'field' },
          h('label', { class: 'field-label', attrs: { for: 'editor-recommend' } }, '推荐值'),
          h('input', {
            class: 'input', id: 'editor-recommend', type: 'number', min: '0', max: '99', step: '1', value: String(state.recommend),
            attrs: { inputmode: 'numeric' },
            on: {
              input: (e) => {
                const n = Number(e.target.value);
                state.recommend = Number.isFinite(n) ? Math.max(0, Math.min(99, Math.round(n))) : 0;
                markDirty();
              },
              blur: (e) => { e.target.value = String(state.recommend); },
            },
          }))),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'editor-desc' } }, '摘要', h('span', { class: 'optional' }, '建议 60–160 字')),
        descInput)));

  const coverPicCard = h('section', { class: 'aside-card' },
    h('div', { class: 'aside-card-head' }, h('span', { class: 'aside-card-title' }, icon('image', 14), '封面图')),
    h('div', { class: 'aside-card-body' },
      coverPreview,
      coverUrlRow,
      coverToolsRow,
      coverStudioBtn));

  const taxonomyCard = h('section', { class: 'aside-card' },
    h('div', { class: 'aside-card-head' }, h('span', { class: 'aside-card-title' }, icon('hash', 14), '分类与标签')),
    h('div', { class: 'aside-card-body' },
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'editor-categories' } }, '分类', h('span', { class: 'optional' }, '可多选，可选或新建')),
        catsField.el, catsField.suggestionsEl, catsField.errorEl,
        h('p', { class: 'editor-cats-hint' }, '留空时保存为「未分类」。')),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'editor-tags' } }, '标签', h('span', { class: 'optional' }, '回车添加')),
        tagsField.el, tagsField.suggestionsEl, tagsField.errorEl)));

  const aside = h('aside', { class: 'editor-aside', attrs: { 'aria-label': '文章设置' } },
    publishSettingCard, coverPicCard, taxonomyCard, coverCard);

  /* ---------- 左侧编辑区 ---------- */
  const editorToolbar = h('div', { class: 'editor-toolbar' },
    h('div', { class: 'editor-mode-toolbar' }, modeSeg),
    h('span', { class: 'tb-spacer' }),
    h('div', { class: 'editor-stats' }, wordStat, readStat));

  /* ---------- Markdown 格式工具栏 / 图片粘贴与拖拽上传 ---------- */
  let bodyComposing = false;
  let dragDepth = 0;
  let uploadSeq = 0;
  const uploadQueue = [];
  let uploadRunning = false;
  let uploadTotal = 0;
  let uploadFinished = 0;
  let uploadFailed = 0;
  let uploadStatusTimer = null;

  const uploadStatusEl = h('span', { class: 'fmt-status', attrs: { role: 'status', 'aria-live': 'polite' } });
  uploadStatusEl.hidden = true;

  function fmtButton({ key, label, title, text, iconName, glyphClass, action, shortcut }) {
    return h('button', {
      class: 'fmt-btn', type: 'button', dataset: { fmt: key },
      attrs: { 'aria-label': label, title, ...(shortcut ? { 'aria-keyshortcuts': shortcut } : {}) },
      on: {
        mousedown: (e) => e.preventDefault(), // 保持正文焦点与选区
        click: () => { if (!disposed) action(); },
      },
    }, iconName
      ? icon(iconName, 15)
      : h('span', { class: `fmt-glyph${glyphClass ? ` ${glyphClass}` : ''}`, attrs: { 'aria-hidden': 'true' } }, text));
  }

  const fmtSep = () => h('span', { class: 'fmt-sep', attrs: { role: 'separator', 'aria-hidden': 'true' } });

  const fmtScroll = h('div', { class: 'fmt-scroll' },
    fmtButton({ key: 'bold', label: '加粗', title: '加粗（Ctrl/⌘ + B）', text: 'B', glyphClass: 'is-bold', shortcut: 'Control+B Meta+B', action: () => applyInlineFormat('**', '加粗文字') }),
    fmtButton({ key: 'italic', label: '斜体', title: '斜体（Ctrl/⌘ + I）', text: 'I', glyphClass: 'is-italic', shortcut: 'Control+I Meta+I', action: () => applyInlineFormat('*', '斜体文字') }),
    fmtButton({ key: 'strike', label: '删除线', title: '删除线', text: 'S', glyphClass: 'is-strike', action: () => applyInlineFormat('~~', '删除线文字') }),
    fmtSep(),
    fmtButton({ key: 'h2', label: '二级标题', title: '二级标题（##）', text: 'H2', action: () => applyLinePrefixFormat('h2') }),
    fmtButton({ key: 'h3', label: '三级标题', title: '三级标题（###）', text: 'H3', action: () => applyLinePrefixFormat('h3') }),
    fmtButton({ key: 'quote', label: '引用', title: '引用', text: '❝', glyphClass: 'is-quote', action: () => applyLinePrefixFormat('quote') }),
    fmtSep(),
    fmtButton({ key: 'code', label: '行内代码', title: '行内代码', text: '</>', glyphClass: 'is-mono', action: () => applyInlineFormat('`', '行内代码') }),
    fmtButton({ key: 'codeblock', label: '代码块', title: '代码块', text: '```', glyphClass: 'is-mono is-codeblock', action: insertCodeBlock }),
    fmtSep(),
    fmtButton({ key: 'ul', label: '无序列表', title: '无序列表', text: '•', glyphClass: 'is-bullet', action: () => applyLinePrefixFormat('ul') }),
    fmtButton({ key: 'ol', label: '有序列表', title: '有序列表', text: '1.', glyphClass: 'is-ordered', action: () => applyLinePrefixFormat('ol') }),
    fmtButton({ key: 'task', label: '任务列表', title: '任务列表', text: '☑', glyphClass: 'is-task', action: () => applyLinePrefixFormat('task') }),
    fmtSep(),
    fmtButton({ key: 'link', label: '插入链接', title: '插入链接（Ctrl/⌘ + K）', iconName: 'link', shortcut: 'Control+K Meta+K', action: insertLink }),
    fmtButton({ key: 'image', label: '插入图片', title: '从图床选择图片并插入', iconName: 'image', action: pickImageForBody }),
    fmtButton({ key: 'table', label: '插入表格', title: '插入表格', text: '▦', action: insertTable }),
    fmtButton({ key: 'hr', label: '插入分割线', title: '插入分割线', text: '—', action: insertDivider }));

  fmtToolbar = h('div', { class: 'fmt-toolbar', attrs: { role: 'toolbar', 'aria-label': 'Markdown 格式工具栏' } },
    fmtScroll, uploadStatusEl);

  /* --- 通用：把 [start, end) 替换成 text，并尽量保留撤销栈 --- */
  function getBodySelection() {
    return { value: bodyInput.value, start: bodyInput.selectionStart, end: bodyInput.selectionEnd };
  }

  function applyTextEdit(start, end, text, selStart, selEnd, { focus = true } = {}) {
    if (disposed) return;
    const oldValue = bodyInput.value;
    if (focus) bodyInput.focus({ preventScroll: true });
    bodyInput.setSelectionRange(start, end);
    let applied = false;
    try {
      applied = typeof document.execCommand === 'function' && document.execCommand('insertText', false, text);
    } catch { applied = false; }
    const expected = oldValue.slice(0, start) + text + oldValue.slice(end);
    if (!applied || bodyInput.value !== expected) {
      // execCommand 不可用或未生效：还原后用 setRangeText 兜底
      if (bodyInput.value !== oldValue) bodyInput.value = oldValue;
      bodyInput.setSelectionRange(start, end);
      bodyInput.setRangeText(text, start, end, 'end');
    }
    const s = typeof selStart === 'number' ? selStart : start + text.length;
    const e = typeof selEnd === 'number' ? selEnd : s;
    const len = bodyInput.value.length;
    bodyInput.setSelectionRange(Math.max(0, Math.min(s, len)), Math.max(0, Math.min(e, len)));
    // execCommand 通常会原生触发 input；这里统一补发一次，确保 state.body、脏状态与预览一定刷新
    bodyInput.dispatchEvent(new Event('input', { bubbles: true }));
  }

  function applyInlineFormat(marker, placeholder) {
    if (disposed) return;
    const { value, start, end } = getBodySelection();
    const m = marker.length;
    const ch = marker[0];
    let runBefore = 0;
    let runAfter = 0;
    for (let i = start - 1; i >= 0 && value[i] === ch; i -= 1) runBefore += 1;
    for (let i = end; i < value.length && value[i] === ch; i += 1) runAfter += 1;
    if (start !== end) {
      const selected = value.slice(start, end);
      if (marker === '*' || marker === '**') {
        const isBoldSel = selected.startsWith('**') && selected.endsWith('**') && selected.length > 4;
        const isBoldItalicSel = selected.startsWith('***') && selected.endsWith('***') && selected.length > 6;
        const isItalicSel = !isBoldSel && selected.startsWith('*') && selected.endsWith('*') && selected.length > 2;
        if (m === 2) {
          if (isBoldSel) {
            // 选区自身含 ** → 去掉
            const inner = selected.slice(2, selected.length - 2);
            applyTextEdit(start, end, inner, start, start + inner.length);
            return;
          }
          if (runBefore >= 2 && runAfter >= 2) {
            // 外侧已有 ** 包裹选区 → 取消
            applyTextEdit(start - 2, end + 2, selected, start - 2, start - 2 + selected.length);
            return;
          }
        } else {
          if (isBoldItalicSel) {
            const inner = selected.slice(1, selected.length - 1);
            applyTextEdit(start, end, inner, start, start + inner.length);
            return;
          }
          if (isItalicSel) {
            const inner = selected.slice(1, selected.length - 1);
            applyTextEdit(start, end, inner, start, start + inner.length);
            return;
          }
          if (runBefore >= 3 && runAfter >= 3) {
            // ***text*** 内选区：去掉一层斜体
            applyTextEdit(start - 1, end + 1, selected, start - 1, start - 1 + selected.length);
            return;
          }
          if (runBefore === 1 && runAfter === 1) {
            applyTextEdit(start - 1, end + 1, selected, start - 1, start - 1 + selected.length);
            return;
          }
        }
      } else {
        // 删除线 / 行内代码：选区自身含标记，或外侧已有标记 → 取消
        if (selected.length > m * 2 && selected.startsWith(marker) && selected.endsWith(marker)) {
          const inner = selected.slice(m, selected.length - m);
          applyTextEdit(start, end, inner, start, start + inner.length);
          return;
        }
        if (runBefore >= m && runAfter >= m) {
          applyTextEdit(start - m, end + m, selected, start - m, start - m + selected.length);
          return;
        }
      }
      applyTextEdit(start, end, marker + selected + marker, start + m, end + m);
      return;
    }
    if (runBefore >= m && runAfter >= m) {
      // 光标正好位于一对空标记之间 → 取消
      applyTextEdit(start - m, start + m, '', start - m, start - m);
      return;
    }
    const text = marker + placeholder + marker;
    applyTextEdit(start, end, text, start + m, start + m + placeholder.length);
  }

  const LINE_FORMATS = {
    h2: { match: /^\s*##\s+/, strip: /^#{1,6}\s+/, build: () => '## ', placeholder: '标题' },
    h3: { match: /^\s*###\s+/, strip: /^#{1,6}\s+/, build: () => '### ', placeholder: '标题' },
    quote: { match: /^\s*>\s?/, strip: /^>\s?/, build: () => '> ', placeholder: '引用内容' },
    ul: { match: /^\s*[-*+]\s+(?!\[[ xX]\])/, strip: /^(?:[-*+]\s+(?:\[[ xX]\]\s+)?|\d+[.)]\s+)/, build: () => '- ', placeholder: '列表项' },
    ol: { match: /^\s*\d+[.)]\s+/, strip: /^(?:[-*+]\s+(?:\[[ xX]\]\s+)?|\d+[.)]\s+)/, build: (i) => `${i + 1}. `, placeholder: '列表项' },
    task: { match: /^\s*[-*+]\s+\[[ xX]\]\s+/, strip: /^(?:[-*+]\s+(?:\[[ xX]\]\s+)?|\d+[.)]\s+)/, build: () => '- [ ] ', placeholder: '待办事项' },
  };

  function applyLinePrefixFormat(kind) {
    if (disposed) return;
    const cfg = LINE_FORMATS[kind];
    if (!cfg) return;
    const { value, start, end } = getBodySelection();
    const { lineStart, lineEnd } = selectedLineRange(value, start, end);
    const block = value.slice(lineStart, lineEnd);
    const lines = block.split('\n');
    const nonEmpty = lines.filter((l) => l.trim());
    if (!nonEmpty.length) {
      // 空行：插入占位文本并选中，方便直接改写
      const prefix = cfg.build(0);
      const text = prefix + cfg.placeholder;
      applyTextEdit(lineStart, lineEnd, text, lineStart + prefix.length, lineStart + prefix.length + cfg.placeholder.length);
      return;
    }
    const allMatch = nonEmpty.every((l) => cfg.match.test(l));
    let n = 0;
    const nextLines = lines.map((line) => {
      if (!line.trim()) return line;
      if (allMatch) return line.replace(cfg.match, '');
      const indent = (line.match(/^\s*/) || [''])[0];
      const rest = line.slice(indent.length).replace(cfg.strip, '');
      return indent + cfg.build(n++) + rest;
    });
    const nextBlock = nextLines.join('\n');
    if (start !== end) {
      applyTextEdit(lineStart, lineEnd, nextBlock, lineStart, lineStart + nextBlock.length);
    } else {
      const caret = lineStart + nextBlock.length;
      applyTextEdit(lineStart, lineEnd, nextBlock, caret, caret);
    }
  }

  function insertCodeBlock() {
    if (disposed) return;
    const { value, start, end } = getBodySelection();
    const selected = value.slice(start, end).replace(/\n+$/, '');
    const content = selected || '代码块';
    const fence = content.includes('```') ? '````' : '```';
    const { before, after } = blockPadding(value, start, end);
    const text = `${before}${fence}\n${content}\n${fence}${after}`;
    const contentStart = start + before.length + fence.length + 1;
    applyTextEdit(start, end, text, contentStart, contentStart + content.length);
  }

  function insertTable() {
    if (disposed) return;
    const { value, start, end } = getBodySelection();
    const table = '| 列 1 | 列 2 | 列 3 |\n| --- | --- | --- |\n| 内容 | 内容 | 内容 |';
    const at = end;
    const { before, after } = blockPadding(value, at, at);
    const full = before + table + after;
    const cellStart = at + before.length + 2;
    applyTextEdit(at, at, full, cellStart, cellStart + '列 1'.length);
  }

  function insertDivider() {
    if (disposed) return;
    const { value, start, end } = getBodySelection();
    const at = end;
    const { before, after } = blockPadding(value, at, at);
    const full = before + '---' + after;
    const caret = at + before.length + 3 + (after ? 1 : 0);
    applyTextEdit(at, at, full, caret, caret);
  }

  function insertLink() {
    if (disposed) return;
    const { value, start, end } = getBodySelection();
    const selected = value.slice(start, end);
    const placeholderUrl = 'https://example.com';
    if (!selected) {
      const text = `[链接文字](${placeholderUrl})`;
      applyTextEdit(start, end, text, start + 1, start + 1 + '链接文字'.length);
      return;
    }
    const existing = selected.match(/^\[([^\]\n]*)\]\(([^)\n]*)\)$/);
    if (existing) {
      const urlStart = start + 1 + existing[1].length + 2;
      bodyInput.focus({ preventScroll: true });
      bodyInput.setSelectionRange(urlStart, urlStart + existing[2].length);
      return;
    }
    if (/^https?:\/\/\S+$/i.test(selected.trim())) {
      const url = selected.trim();
      const text = `[链接文字](${url})`;
      applyTextEdit(start, end, text, start + 1, start + 1 + '链接文字'.length);
      return;
    }
    const label = selected.replace(/[[\]]/g, ' ').replace(/\n+/g, ' ');
    const text = `[${label}](${placeholderUrl})`;
    const urlStart = start + 1 + label.length + 2;
    applyTextEdit(start, end, text, urlStart, urlStart + placeholderUrl.length);
  }

  async function pickImageForBody() {
    if (disposed || document.querySelector('dialog[open]')) return;
    const { value, start, end } = getBodySelection();
    const selected = value.slice(start, end);
    const altText = escapeMarkdownAlt(selected);
    const alt = altText || '图片说明';
    let url = null;
    try {
      url = await openImagePicker({ currentUrl: null });
    } catch (err) {
      if (!disposed) toast(err?.message || '打开图床失败，请稍后重试。', { type: 'error' });
      return;
    }
    if (disposed) return;
    if (!url) {
      if (!document.querySelector('dialog[open]')) {
        bodyInput.focus({ preventScroll: true });
        try { bodyInput.setSelectionRange(start, end); } catch { /* noop */ }
      }
      return;
    }
    const urlPart = /[\s()]/.test(url) ? `<${url}>` : url;
    const markdown = `![${alt}](${urlPart})`;
    if (altText) {
      applyTextEdit(start, end, markdown, start + markdown.length, start + markdown.length);
    } else {
      // 无选区：选中占位 alt，方便直接改写
      applyTextEdit(start, end, markdown, start + 2, start + 2 + alt.length);
    }
  }

  /* --- 图片粘贴 / 拖拽：占位文本 → 逐张上传 → 原位替换 --- */
  function replaceSpanWithText(span, replacement) {
    if (disposed) return -1;
    const value = bodyInput.value;
    const idx = value.indexOf(span);
    if (idx < 0) return -1;
    const start = idx;
    const end = idx + span.length;
    const delta = replacement.length - span.length;
    const focused = document.activeElement === bodyInput;
    const dialogOpen = Boolean(document.querySelector('dialog[open]'));
    const oldS = bodyInput.selectionStart;
    const oldE = bodyInput.selectionEnd;
    const adjust = (p) => (p >= end ? p + delta : p > start ? start + replacement.length : p);
    let ns = adjust(oldS);
    let ne = adjust(oldE);
    if (focused && oldS >= start && oldE <= end) ns = ne = start + replacement.length;
    if (focused && !dialogOpen) {
      bodyInput.setSelectionRange(start, end);
      let ok = false;
      try { ok = document.execCommand('insertText', false, replacement); } catch { ok = false; }
      if (!ok || bodyInput.value.length !== value.length + delta || bodyInput.value.slice(start, start + replacement.length) !== replacement) {
        if (bodyInput.value !== value) bodyInput.value = value;
        bodyInput.setSelectionRange(start, end);
        bodyInput.setRangeText(replacement, start, end, 'end');
      }
      const len = bodyInput.value.length;
      bodyInput.setSelectionRange(Math.max(0, Math.min(ns, len)), Math.max(0, Math.min(ne, len)));
    } else {
      bodyInput.setRangeText(replacement, start, end, 'preserve');
      try { bodyInput.setSelectionRange(ns, ne); } catch { /* noop */ }
    }
    bodyInput.dispatchEvent(new Event('input', { bubbles: true }));
    return start + replacement.length;
  }

  function removeSpan(span) {
    if (disposed) return -1;
    const value = bodyInput.value;
    const idx = value.indexOf(span);
    if (idx < 0) return -1;
    const start = idx;
    const end = idx + span.length;
    const focused = document.activeElement === bodyInput;
    const dialogOpen = Boolean(document.querySelector('dialog[open]'));
    const oldS = bodyInput.selectionStart;
    const oldE = bodyInput.selectionEnd;
    const adjust = (p) => (p >= end ? p - span.length : p > start ? start : p);
    let ns = adjust(oldS);
    let ne = adjust(oldE);
    if (focused && oldS >= start && oldE <= end) ns = ne = start;
    if (focused && !dialogOpen) {
      bodyInput.setSelectionRange(start, end);
      let ok = false;
      try { ok = document.execCommand('insertText', false, ''); } catch { ok = false; }
      if (!ok || bodyInput.value.length !== value.length - span.length) {
        if (bodyInput.value !== value) bodyInput.value = value;
        bodyInput.setSelectionRange(start, end);
        bodyInput.setRangeText('', start, end, 'end');
      }
      const len = bodyInput.value.length;
      bodyInput.setSelectionRange(Math.max(0, Math.min(ns, len)), Math.max(0, Math.min(ne, len)));
    } else {
      bodyInput.setRangeText('', start, end, 'preserve');
      try { bodyInput.setSelectionRange(ns, ne); } catch { /* noop */ }
    }
    bodyInput.dispatchEvent(new Event('input', { bubbles: true }));
    return start;
  }

  function insertImageAtCursorOrEnd(markdown) {
    if (disposed) return -1;
    const value = bodyInput.value;
    const focused = document.activeElement === bodyInput;
    const at = focused ? bodyInput.selectionEnd : value.length;
    // 在末尾兜底插入时与上一段之间留一个空行；光标处插入则保持行内位置。
    const gap = at === value.length && value.length > 0
      ? (value.endsWith('\n\n') ? '' : value.endsWith('\n') ? '\n' : '\n\n') : '';
    const text = gap + markdown;
    bodyInput.setRangeText(text, at, at, 'end');
    bodyInput.setSelectionRange(at + text.length, at + text.length);
    bodyInput.dispatchEvent(new Event('input', { bubbles: true }));
    return at + text.length;
  }

  function isEditingOtherField() {
    const a = document.activeElement;
    if (!a || a === bodyInput || a === document.body) return false;
    return typeof a.matches === 'function' && a.matches('input, textarea, select, [contenteditable="true"]');
  }

  function restoreBodyFocus(pos) {
    if (disposed || viewMode === 'preview') return;
    if (document.querySelector('dialog[open]')) return;
    if (isEditingOtherField()) return;
    if (document.activeElement !== bodyInput) bodyInput.focus({ preventScroll: true });
    if (typeof pos === 'number') {
      const p = Math.max(0, Math.min(bodyInput.value.length, pos));
      bodyInput.setSelectionRange(p, p);
    }
  }

  function renderUploadStatus() {
    if (disposed || !uploadStatusEl) return;
    clearTimeout(uploadStatusTimer);
    if (uploadRunning || uploadQueue.length) {
      uploadStatusEl.hidden = false;
      uploadStatusEl.replaceChildren(
        h('span', { class: 'spinner spinner-xs', attrs: { 'aria-hidden': 'true' } }),
        h('span', null, `上传中 ${Math.min(uploadFinished + 1, uploadTotal)}/${uploadTotal}…`));
      return;
    }
    if (uploadTotal > 0 && uploadFinished >= uploadTotal) {
      uploadStatusEl.hidden = false;
      const okCount = Math.max(0, uploadFinished - uploadFailed);
      uploadStatusEl.replaceChildren(
        icon(uploadFailed ? 'alert' : 'check', 13),
        h('span', null, uploadFailed ? `已上传 ${okCount} 张，${uploadFailed} 张失败` : `已上传 ${uploadFinished} 张图片`));
      uploadStatusTimer = setTimeout(() => {
        if (disposed) return;
        uploadTotal = 0;
        uploadFinished = 0;
        uploadFailed = 0;
        uploadStatusEl.hidden = true;
        uploadStatusEl.replaceChildren();
      }, 2600);
      return;
    }
    uploadStatusEl.hidden = true;
    uploadStatusEl.replaceChildren();
  }

  async function uploadOneImage(job) {
    if (disposed) return;
    const { file, placeholder } = job;
    try {
      const res = await api.uploadImage(file, 'editor');
      if (disposed) return;
      const url = res?.item?.url || res?.url || '';
      if (!url) throw new Error('图床没有返回图片地址');
      const markdown = `![图片说明](${url})`;
      const pos = replaceSpanWithText(placeholder, markdown);
      if (pos >= 0) {
        if (document.activeElement !== bodyInput) restoreBodyFocus(pos);
      } else {
        // 占位文本被用户改写或删除：插入到当前光标 / 末尾
        const inserted = insertImageAtCursorOrEnd(markdown);
        restoreBodyFocus(inserted);
      }
      if (res?.synced === false) {
        toast(`图片已插入，但同步 GitHub 图床失败：${res?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5000 });
      }
    } catch (err) {
      if (disposed) return;
      uploadFailed += 1;
      const pos = removeSpan(placeholder);
      if (pos >= 0) restoreBodyFocus(pos);
      toast(err?.message || '图片上传失败，请稍后重试。', { type: 'error' });
    }
  }

  async function runUploadQueue() {
    if (uploadRunning || disposed) return;
    uploadRunning = true;
    renderUploadStatus();
    try {
      while (uploadQueue.length && !disposed) {
        const job = uploadQueue.shift();
        await uploadOneImage(job);
        if (disposed) return;
        uploadFinished += 1;
        renderUploadStatus();
      }
    } finally {
      uploadRunning = false;
    }
    if (disposed) return;
    renderUploadStatus();
  }

  function enqueueImageUploads(files) {
    if (disposed || !files || !files.length) return;
    clearTimeout(uploadStatusTimer);
    // 一次性插入所有占位文本（每张图片一个唯一 token），上传期间用户可继续编辑
    const jobs = files.map((file) => {
      uploadSeq += 1;
      const token = `${Date.now().toString(36)}-${uploadSeq.toString(36)}`;
      return { file, placeholder: `![正在上传图片…](uploading:${token})` };
    });
    const block = jobs.map((job) => job.placeholder).join('\n');
    if (document.activeElement === bodyInput) {
      const start = bodyInput.selectionStart;
      const end = bodyInput.selectionEnd;
      applyTextEdit(start, end, block, start + block.length, start + block.length);
    } else {
      // 正文未聚焦（例如粘贴时焦点在别处）：追加到末尾，并保证与上一段之间有空行。
      const value = bodyInput.value;
      const gap = value.length === 0 ? '' : value.endsWith('\n\n') ? '' : value.endsWith('\n') ? '\n' : '\n\n';
      bodyInput.setRangeText(gap + block, value.length, value.length, 'end');
      bodyInput.dispatchEvent(new Event('input', { bubbles: true }));
    }
    if (!uploadRunning) {
      uploadTotal = jobs.length;
      uploadFinished = 0;
      uploadFailed = 0;
    } else {
      uploadTotal += jobs.length;
    }
    uploadQueue.push(...jobs);
    renderUploadStatus();
    if (!uploadRunning) runUploadQueue();
  }

  function onBodyPaste(e) {
    const cd = e.clipboardData;
    if (!cd || disposed) return;
    const files = [];
    try {
      for (const item of Array.from(cd.items || [])) {
        if (item.kind === 'file' && /^image\//i.test(item.type || '')) {
          const f = item.getAsFile();
          if (f) files.push(f);
        }
      }
    } catch { /* noop */ }
    if (!files.length) {
      try {
        for (const f of Array.from(cd.files || [])) {
          if (/^image\//i.test(f.type || '')) files.push(f);
        }
      } catch { /* noop */ }
    }
    if (!files.length) return;
    e.preventDefault();
    enqueueImageUploads(files);
  }

  function resetDragHighlight() {
    dragDepth = 0;
    if (editorPanes) editorPanes.classList.remove('is-dragover');
  }

  function dragHasFiles(dt) {
    if (!dt) return false;
    try {
      if (Array.from(dt.types || []).includes('Files')) return true;
    } catch { /* noop */ }
    return Boolean(dt.files && dt.files.length);
  }

  function dragHasImage(dt) {
    if (!dt) return false;
    try {
      const items = Array.from(dt.items || []);
      if (items.length) return items.some((it) => it.kind === 'file' && String(it.type || '').toLowerCase().startsWith('image/'));
    } catch { /* noop */ }
    const files = Array.from(dt.files || []);
    if (files.length) return files.some(isImageFile);
    // 某些浏览器在 dragover 阶段不暴露条目类型：有 Files 就先高亮，drop 时再判断
    return dragHasFiles(dt);
  }

  function onEditDragEnter(e) {
    if (!dragHasFiles(e.dataTransfer)) return;
    e.preventDefault();
    dragDepth += 1;
    if (dragHasImage(e.dataTransfer)) editorPanes.classList.add('is-dragover');
  }

  function onEditDragOver(e) {
    if (!dragHasFiles(e.dataTransfer)) return;
    e.preventDefault();
    try { e.dataTransfer.dropEffect = 'copy'; } catch { /* noop */ }
    if (dragHasImage(e.dataTransfer)) editorPanes.classList.add('is-dragover');
  }

  function onEditDragLeave(e) {
    if (dragDepth <= 0) return;
    dragDepth = Math.max(0, dragDepth - 1);
    if (dragDepth === 0) editorPanes.classList.remove('is-dragover');
  }

  function handleDroppedFiles(files) {
    resetDragHighlight();
    const images = files.filter(isImageFile);
    if (images.length) {
      enqueueImageUploads(images);
      return;
    }
    if (files.some(isImportableDocFile)) {
      toast('导入 Markdown 请前往本地文章上传（侧栏「本地上传」）。', { type: 'info', duration: 4200 });
    } else if (files.length) {
      toast('仅支持拖入图片文件；Markdown 等文档请前往本地文章上传。', { type: 'info', duration: 3600 });
    }
  }

  function onEditDrop(e) {
    if (!e.dataTransfer) return;
    const hasFiles = dragHasFiles(e.dataTransfer) || (e.dataTransfer.files && e.dataTransfer.files.length > 0);
    if (!hasFiles) return;
    e.preventDefault();
    e.stopPropagation();
    handleDroppedFiles(Array.from(e.dataTransfer.files || []));
  }

  // 拖到编辑器卡片其它位置（工具栏、预览、摘要等）时也不要让浏览器直接打开文件：
  // 阻止默认行为并把图片/文档交给与编辑区相同的处理逻辑。
  function onWindowDragOver(e) {
    if (e.defaultPrevented || !dragHasFiles(e.dataTransfer)) return;
    e.preventDefault();
  }

  function onWindowDrop(e) {
    if (!e.dataTransfer) return;
    const hasFiles = dragHasFiles(e.dataTransfer) || (e.dataTransfer.files && e.dataTransfer.files.length > 0);
    if (!hasFiles) return;
    e.preventDefault();
    if (editorPanes.contains(e.target)) return; // 编辑区自己的 drop 已处理（冒泡到 window 的已被 stopPropagation）
    handleDroppedFiles(Array.from(e.dataTransfer.files || []));
  }

  editorPanes.classList.add('fmt-drop-host');
  // 蒙层挂在 editor-panes 上（绝对定位，不参与 grid 布局）：编辑 / 分栏 / 预览三种视图都能高亮
  editorPanes.append(h('div', { class: 'fmt-drop-hint', attrs: { 'aria-hidden': 'true' } },
    icon('upload', 24),
    h('strong', null, '松开上传图片'),
    h('span', null, '图片会先上传到图床，再插入正文')));
  editorPanes.addEventListener('dragenter', onEditDragEnter);
  editorPanes.addEventListener('dragover', onEditDragOver);
  editorPanes.addEventListener('dragleave', onEditDragLeave);
  editorPanes.addEventListener('drop', onEditDrop);
  window.addEventListener('dragover', onWindowDragOver);
  window.addEventListener('drop', onWindowDrop);
  window.addEventListener('dragend', resetDragHighlight);
  bodyInput.addEventListener('paste', onBodyPaste);
  bodyInput.addEventListener('compositionstart', () => { bodyComposing = true; });
  bodyInput.addEventListener('compositionend', () => { bodyComposing = false; });
  cleanups.push(() => {
    clearTimeout(uploadStatusTimer);
    window.removeEventListener('dragover', onWindowDragOver);
    window.removeEventListener('drop', onWindowDrop);
    window.removeEventListener('dragend', resetDragHighlight);
  });

  // 仅新建的草稿在保存后可“发布到文章库”；已发布文章不存在该入口
  // （publishLibBtn 的显示逻辑见 save() 内与初始化段）

  const saveBar = h('div', { class: 'editor-savebar' },
    h('span', { class: 'savebar-tip' }, icon('info', 15), h('span', { dataset: { savebarText: true } })),
    h('div', { class: 'savebar-actions' }, h('span', { class: 'hint-inline' }, h('span', { class: 'kbd' }, '⌘/Ctrl'), ' + ', h('span', { class: 'kbd' }, 'S'), ' 保存')));

  const editorMain = h('div', { class: 'editor-main' },
    errorSlot,
    h('div', { class: 'editor-card' },
      h('div', { class: 'editor-lead' },
        h('label', { class: 'field-label', attrs: { for: 'editor-desc' } }, '摘要', h('span', { class: 'optional' }, '会展示在文章列表与分享卡片中'))),
      h('div', { class: 'editor-lead', style: { paddingTop: 0 } }, descInput),
      editorToolbar,
      fmtToolbar,
      editorPanes),
    saveBar);

  // 说明文字：当前模式对应的保存/上线语义
  function refreshSavebarText() {
    const el = saveBar.querySelector('[data-savebar-text]');
    if (!el) return;
    let text = '';
    if (mode === 'new') text = '新建的文章会先保存为草稿，不会出现在线上；之后可在草稿箱或这里发布到文章库。';
    else if (mode === 'draft') text = '草稿只保存在本机，不会自动上线。保存后可在草稿箱「发布到文章库」，再到发布中心正式发布。';
    else text = '这是已发布文章。保存修改后还需要到发布中心正式发布，线上内容才会更新。';
    el.textContent = text;
  }

  /* ---------- 页面组装 ---------- */
  mount(container,
    h('div', { class: 'page editor-page' },
      headEl,
      h('div', { class: 'editor-layout' }, editorMain, aside)));

  renderCoverPreview();
  refreshSavebarText();

  // 状态行：路径 + 状态（保存成功/模式切换后可重绘徽标）
  {
    const idSpan = h('span', { class: 'path-text' }, currentId || state.id || '尚未命名');
    composeStatus = () => {
      const parts = [];
      if (mode === 'article') parts.push(badge('已发布', 'green', { dot: true }));
      else if (mode === 'draft') parts.push(badge('草稿', 'amber', { dot: true }));
      else parts.push(badge('新草稿', 'neutral', { dot: true }));
      if (existing?.needsPublish) parts.push(badge('待发布', 'amber', { dot: true }));
      statusLine.replaceChildren(...parts, idSpan, dirtyDot, saveStateEl);
    };
    composeStatus();
    // 路径变化时更新状态行
    const syncPath = () => { idSpan.textContent = state.id || '尚未命名'; idSpan.title = state.id || ''; };
    idInput.addEventListener('input', syncPath);
    if (!isNew) idSpan.textContent = currentId;
  }
  // 保存状态（路径/保存提示）更新后，保存语义也在切换
  refreshDirty();
  refreshSavebarText();

  /* ---------- 事件绑定 ---------- */
  bodyInput.addEventListener('input', () => {
    state.body = bodyInput.value;
    markDirty();
    schedulePreview(400);
  });

  // Tab 缩进（支持多行选区缩进 / Shift+Tab 反缩进）
  bodyInput.addEventListener('keydown', (e) => {
    if (e.key === 'Tab' && !e.ctrlKey && !e.metaKey && !e.altKey) {
      e.preventDefault();
      const start = bodyInput.selectionStart;
      const end = bodyInput.selectionEnd;
      const value = bodyInput.value;
      if (e.shiftKey) {
        // 反缩进：删除行首两个空格（或一个 Tab）
        const lineStart = value.lastIndexOf('\n', start - 1) + 1;
        const line = value.slice(lineStart, end);
        if (line.startsWith('  ')) {
          bodyInput.value = value.slice(0, lineStart) + value.slice(lineStart + 2);
          bodyInput.selectionStart = Math.max(lineStart, start - 2);
          bodyInput.selectionEnd = Math.max(lineStart, end - 2);
        } else if (line.startsWith('\t')) {
          bodyInput.value = value.slice(0, lineStart) + value.slice(lineStart + 1);
          bodyInput.selectionStart = Math.max(lineStart, start - 1);
          bodyInput.selectionEnd = Math.max(lineStart, end - 1);
        }
      } else if (start !== end && value.slice(start, end).includes('\n')) {
        // 多行：每行行首加两个空格
        const lineStart = value.lastIndexOf('\n', start - 1) + 1;
        const lines = value.slice(lineStart, end).split('\n');
        const inserted = lines.map((l) => '  ' + l).join('\n');
        bodyInput.value = value.slice(0, lineStart) + inserted + value.slice(end);
        bodyInput.selectionStart = lineStart;
        bodyInput.selectionEnd = lineStart + inserted.length;
      } else {
        bodyInput.value = value.slice(0, start) + '  ' + value.slice(end);
        bodyInput.selectionStart = bodyInput.selectionEnd = start + 2;
      }
      state.body = bodyInput.value;
      markDirty();
      schedulePreview(400);
    }
    // 格式快捷键：Ctrl/Cmd + B / I / K（输入法组合中、对话框打开时不触发）
    if ((e.metaKey || e.ctrlKey) && !e.altKey && !e.shiftKey) {
      const lower = String(e.key || '').toLowerCase();
      if (lower === 'b' || lower === 'i' || lower === 'k') {
        if (e.isComposing || e.keyCode === 229 || bodyComposing) return;
        if (document.querySelector('dialog[open]')) return;
        e.preventDefault();
        if (lower === 'b') applyInlineFormat('**', '加粗文字');
        else if (lower === 'i') applyInlineFormat('*', '斜体文字');
        else insertLink();
        return;
      }
    }
    // Ctrl/Cmd + S 保存
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
      e.preventDefault();
      save();
    }
  });

  saveBtn.addEventListener('click', () => save());

  if (publishLibBtn) {
    publishLibBtn.addEventListener('click', async (e) => {
      if (dirty) {
        const ok = await confirmDialog({
          title: '先保存当前修改？',
          message: '发布到文章库之前，需要先保存这篇草稿的最新修改。',
          confirmText: '保存并继续', cancelText: '取消', tone: 'primary', iconName: 'save',
        });
        if (!ok) return;
        const saved = await save({ silent: true });
        if (!saved) return;
      }
      await withButtonBusy(e.currentTarget, async () => {
        const done = await publishDraftToLibrary({ id: currentId, title: state.title.trim() || '这篇草稿' }, {
          onDone: () => { refreshPending(); },
        });
        if (done) {
          // 草稿 id 变成同 id 的已发布文章，后续编辑走 /api/articles/{id}
          await navigate(`/admin/articles/edit?key=${encodeURIComponent(currentId)}`, { skipGuard: true });
        }
      });
    });
  }

  document.addEventListener('keydown', onGlobalKey);
  cleanups.push(() => document.removeEventListener('keydown', onGlobalKey));
  function onGlobalKey(e) {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
      if (document.querySelector('dialog[open]')) return;
      e.preventDefault();
      save();
    }
  }

  /* ---------- 离开守卫 ---------- */
  pageDirtyGuard = (isDirty) => { /* 由 setLeaveGuard 动态读取 dirty 变量 */ };
  setLeaveGuard(async () => {
    if (!dirty || disposed) return true;
    const answer = await promptUnsaved();
    if (answer === 'stay') return false;
    if (answer === 'discard') return true;
    if (answer === 'save') {
      const ok = await save({ silent: false });
      return ok;
    }
    return false;
  });

  const beforeUnloadHandler = (e) => {
    if (!dirty || disposed) return;
    e.preventDefault();
    e.returnValue = '';
  };
  window.addEventListener('beforeunload', beforeUnloadHandler);
  cleanups.push(() => window.removeEventListener('beforeunload', beforeUnloadHandler));

  // 顶部返回链接：已通过 router 的 popstate/click 拦截进入守卫
  if (isDraftMode || (existing && existing.status === 'DRAFT')) {
    headBack.setAttribute('href', '/admin/drafts');
    headBack.replaceChildren(icon('chevronLeft', 15), '返回草稿箱');
  }

  /* ---------- 初始渲染 ---------- */
  setViewMode(viewMode);
  if (viewMode !== 'edit') schedulePreview(0);
  else setPreviewStatus('切换到预览即可查看排版', '');
  refreshSavebarText();

  if (existing) {
    const pageKind = mode === 'article' ? '文章' : '草稿';
    saveStateEl.replaceChildren(`上次保存 ${formatDateTime(existing.updated || existing.date)}`);
  }

  return () => {
    disposed = true;
    dirty = false; // 清理阶段不再弹窗
    uploadQueue.length = 0;
    clearTimeout(previewTimer);
    if (previewAbort) { try { previewAbort.abort(); } catch { /* noop */ } }
    for (const fn of cleanups) { try { fn(); } catch { /* noop */ } }
  };
}

/* ------------------------------------------------------------------ */
/* 未保存修改的离开确认：继续编辑 / 不保存离开 / 保存并离开                 */
/* ------------------------------------------------------------------ */
function promptUnsaved() {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (val) => { if (settled) return; settled = true; resolve(val); close(); };
    const { body, close, dialog, titleId } = openDialog({
      className: 'dialog-sm confirm-dialog',
      closeOnBackdrop: false,
      onClose: () => { if (!settled) { settled = true; resolve('stay'); } },
    });
    const stayBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, '继续编辑');
    const discardBtn = h('button', { class: 'btn btn-danger-ghost', type: 'button' }, '不保存离开');
    const saveBtn = h('button', { class: 'btn btn-primary', type: 'button' }, icon('save', 15), '保存并离开');
    mount(body,
      h('div', { class: 'confirm-head' },
        h('span', { class: 'confirm-icon tone-warning' }, icon('alert', 22)),
        h('h2', { class: 'dialog-title', attrs: { id: titleId } }, '有未保存的修改')),
      h('p', { class: 'confirm-msg' }, '当前文章还有修改没有保存。离开后这些修改会丢失。'),
      h('div', { class: 'dialog-actions' }, stayBtn, discardBtn, saveBtn));
    stayBtn.addEventListener('click', () => finish('stay'));
    discardBtn.addEventListener('click', () => finish('discard'));
    saveBtn.addEventListener('click', () => finish('save'));
    requestAnimationFrame(() => stayBtn.focus());
  });
}
