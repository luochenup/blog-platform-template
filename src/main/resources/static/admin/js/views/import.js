/**
 * views/import.js — 文章导入中心（三步流程：选择 → 检查与调整 → 完成）。
 * 接口契约见 docs/API.md「2c. 文章导入」，产品说明见 README「文章导入中心」。
 *
 * 安全约定：所有用户 / 服务端文本都通过 h() 文本节点插入；只有
 * api.previewMarkdown() 返回的、已由服务端清理的 HTML 使用 innerHTML 渲染
 * （与 editor.js 的做法一致）。
 */
import * as api from '../api.js';
import {
  h, icon, mount, pageHeader, toast, badge, spinner, emptyState, confirmDialog,
  formatBytes, formatDateTime, formatNumber,
} from '../ui.js';
import { contentEl } from '../shell.js';
import { refreshPending } from '../pending.js';

/* ------------------------------------------------------------------ */
/* 常量与小工具                                                          */
/* ------------------------------------------------------------------ */

const ACCEPT = '.md,.markdown,.mdx,.txt,.html,.htm,.zip,image/*';
const MAX_TITLE = 120;
const MAX_DESC = 300;

const STEPS = [
  { n: 1, label: '选择文件' },
  { n: 2, label: '检查与调整' },
  { n: 3, label: '完成' },
];

const TARGETS = [
  { value: 'draft', title: '草稿箱', rec: '推荐', desc: '先存草稿，确认无误后再发布到文章库。', iconName: 'drafts' },
  { value: 'library', title: '文章库', rec: '', desc: '直接写入 content/posts，仍需到发布中心正式上线。', iconName: 'article' },
];

const CONFLICTS = [
  { value: 'rename', label: '自动重命名（推荐）' },
  { value: 'skip', label: '跳过已存在的条目' },
  { value: 'overwrite', label: '覆盖同 ID 内容（覆盖前自动备份）' },
];

const CONFLICT_HINTS = {
  rename: '遇到同 ID 时自动加 -2 后缀，不覆盖任何已有内容。',
  skip: '目标位置已有同 ID 时直接跳过该条，不写入。',
  overwrite: '覆盖同 ID 的文章或草稿；旧文件会先备份到 data/trash/imports/…。',
};

const CONFLICT_SHORT = { rename: '自动重命名', skip: '跳过', overwrite: '覆盖' };

const IMAGE_STATUS = {
  pending: { label: '将转存图床', tone: 'blue' },
  kept: { label: '保留外链', tone: 'green' },
  missing: { label: '未找到，保留原引用', tone: 'red' },
};

const IMAGE_KINDS = {
  local: '本地图片',
  remote: '外链图片',
  data: '内嵌图片',
  missing: '缺失引用',
};

const OUTCOME_META = {
  imported: { label: '已导入', tone: 'green' },
  renamed: { label: '已改名导入', tone: 'green' },
  overwritten: { label: '已覆盖导入', tone: 'amber' },
  skipped: { label: '已跳过', tone: 'neutral' },
  failed: { label: '导入失败', tone: 'red' },
};

const DEFAULT_OPTIONS = {
  target: 'draft',
  conflict: 'rename',
  downloadRemoteImages: false,
  inferMetadata: true,
  extractDescription: true,
  stripTitleHeading: true,
  folderPrefix: '',
};

const IMAGE_EXTS = new Set(['jpg', 'jpeg', 'png', 'gif', 'webp', 'svg', 'avif', 'bmp']);

function extOf(name) {
  const m = String(name || '').toLowerCase().match(/\.([a-z0-9]+)$/);
  return m ? m[1] : '';
}

function fileKindOf(file) {
  const ext = extOf(file?.name);
  if (IMAGE_EXTS.has(ext)) return { label: '图片', tone: 'blue', image: true };
  if (ext === 'zip') return { label: 'ZIP', tone: 'amber' };
  if (ext === 'md' || ext === 'markdown' || ext === 'mdx') return { label: ext === 'mdx' ? 'MDX' : 'Markdown', tone: 'green' };
  if (ext === 'html' || ext === 'htm') return { label: 'HTML', tone: 'blue' };
  if (ext === 'txt') return { label: 'TXT', tone: 'neutral' };
  return { label: ext ? ext.toUpperCase() : '文件', tone: 'neutral' };
}

function formatMeta(format) {
  const key = String(format || '').toLowerCase();
  if (key === 'markdown') return { label: 'Markdown', tone: 'green' };
  if (key === 'html') return { label: 'HTML', tone: 'blue' };
  if (key === 'text') return { label: 'TXT', tone: 'neutral' };
  return { label: '文件', tone: 'neutral' };
}

function targetLabel(target) { return target === 'library' ? '文章库' : '草稿箱'; }

function conflictLabel(value) { return CONFLICT_SHORT[value] || '自动重命名'; }

function sanitizeDomId(value) { return String(value || '').replace(/[^a-zA-Z0-9_-]/g, '_'); }

function truncateMiddle(text, max = 44) {
  const s = String(text ?? '');
  if (s.length <= max) return s;
  const head = Math.ceil((max - 1) / 2);
  const tail = Math.floor((max - 1) / 2);
  return `${s.slice(0, head)}…${s.slice(-tail)}`;
}

/** 校验可编辑的路径 ID（与后端校验保持一致，并额外阻止明显不合法的字符） */
function validateImportId(raw) {
  const id = String(raw ?? '').trim();
  if (!id) return { ok: false, error: '请填写文章路径 ID（必填），如 2026/hello-world。' };
  if (id.length > 200) return { ok: false, error: '路径 ID 不能超过 200 个字符。' };
  if (id.startsWith('/')) return { ok: false, error: '路径 ID 不能以 / 开头。' };
  if (id.endsWith('/')) return { ok: false, error: '路径 ID 不能以 / 结尾。' };
  if (id.includes('\\')) return { ok: false, error: '路径 ID 不能包含反斜杠。' };
  if (id.includes('//')) return { ok: false, error: '路径 ID 不能包含连续的 /。' };
  if (id.includes('..')) return { ok: false, error: '路径 ID 不能包含 ..。' };
  if (/[<>:"|?*\u0000-\u001f]/.test(id)) return { ok: false, error: '路径 ID 不能包含 < > : " | ? * 等非法字符。' };
  for (const seg of id.split('/')) {
    if (!seg) return { ok: false, error: '路径的每一段都不能为空。' };
    if (seg === '.' || seg === '..') return { ok: false, error: '路径段不能是 . 或 ..。' };
    if (seg.startsWith('.')) return { ok: false, error: '路径段不能以 . 开头。' };
    if (seg.startsWith('~')) return { ok: false, error: '路径段不能以 ~ 开头。' };
    if (seg.endsWith('.') || seg.endsWith(' ')) return { ok: false, error: '路径段不能以点或空格结尾。' };
    if (seg.length > 100) return { ok: false, error: '单个路径段不能超过 100 个字符。' };
  }
  if (id === 'test' || id === 'content/posts/test') return { ok: false, error: 'test 路径被 .gitignore 忽略，请换一个路径。' };
  return { ok: true, error: '' };
}

function toDatetimeLocal(value) {
  const s = String(value ?? '').trim();
  const m = s.match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})/);
  if (m) return `${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}`;
  const d = s.match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (d) return `${d[1]}-${d[2]}-${d[3]}T00:00`;
  return '';
}

function fromDatetimeLocal(value) {
  const s = String(value ?? '').trim();
  if (!s) return '';
  const m = s.match(/^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2})(?::(\d{2}))?$/);
  if (!m) return s;
  return `${m[1]} ${m[2]}:${m[3] || '00'}`;
}

function parseListInput(raw) {
  const out = [];
  const seen = new Set();
  for (const part of String(raw ?? '').split(/[,，、]/)) {
    const value = part.trim();
    if (!value || seen.has(value)) continue;
    seen.add(value);
    out.push(value);
  }
  return out;
}

function validateDateText(value) {
  const s = String(value ?? '').trim();
  if (!s) return '';
  const m = s.match(/^(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})$/);
  if (!m) return '日期格式应为 yyyy-MM-dd HH:mm:ss，或留空。';
  const [y, mo, d, hh, mm, ss] = [Number(m[1]), Number(m[2]), Number(m[3]), Number(m[4]), Number(m[5]), Number(m[6])];
  if (mo < 1 || mo > 12 || d < 1 || d > 31 || hh > 23 || mm > 59 || ss > 59) return '日期或时间数值不合法，请重新选择。';
  const dt = new Date(y, mo - 1, d, hh, mm, ss);
  if (dt.getFullYear() !== y || dt.getMonth() !== mo - 1 || dt.getDate() !== d) return '这个日期不存在，请重新选择。';
  return '';
}

/** 校验前端可编辑字段；返回 { 字段名: 错误文案 } */
function validateItemFields(item) {
  const errors = {};
  const title = String(item.title ?? '').trim();
  if (!title) errors.title = '请填写文章标题（必填）。';
  else if (title.length > MAX_TITLE) errors.title = `标题不能超过 ${MAX_TITLE} 个字符（当前 ${title.length} 个）。`;

  const idCheck = validateImportId(item.id);
  if (!idCheck.ok) errors.id = idCheck.error;

  const desc = String(item.description ?? '').trim();
  if (desc.length > MAX_DESC) errors.description = `摘要不能超过 ${MAX_DESC} 个字符（当前 ${desc.length} 个）。`;

  const dateErr = validateDateText(item.date);
  if (dateErr) errors.date = dateErr;

  const recommend = Number(item.recommend);
  if (!Number.isFinite(recommend) || !Number.isInteger(recommend) || recommend < 0 || recommend > 99) {
    errors.recommend = '推荐值需为 0–99 的整数。';
  }

  const categories = Array.isArray(item.categories) ? item.categories : [];
  if (categories.length > 10) errors.categories = '分类最多 10 个。';
  else if (categories.some((c) => String(c).length > 30)) errors.categories = '单个分类不能超过 30 个字符。';

  const tags = Array.isArray(item.tags) ? item.tags : [];
  if (tags.length > 20) errors.tags = '标签最多 20 个。';
  else if (tags.some((t) => String(t).length > 30)) errors.tags = '单个标签不能超过 30 个字符。';

  return errors;
}

function analyzeErrorHint(code) {
  if (code === 'IMPORT_EMPTY' || code === 'IMPORT_NO_FILES') return '没有可分析的内容：请选择受支持的文件，或在「粘贴 Markdown」里粘贴正文。';
  if (code === 'FILE_TOO_LARGE' || code === 'HTTP_413') return '文件超过大小限制：可以压缩图片、拆分 ZIP，或分成几批导入。';
  return '已选文件仍然保留，可以调整选项后重试。';
}

function simpleHash(text) {
  const s = String(text ?? '');
  let hash = 2166136261;
  for (let i = 0; i < s.length; i += 1) {
    hash ^= s.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  return `${s.length}:${(hash >>> 0).toString(36)}`;
}

/* ------------------------------------------------------------------ */
/* 主视图                                                              */
/* ------------------------------------------------------------------ */

export function renderImport(ctx = {}) {
  let disposed = false;

  const state = {
    step: 1,
    files: [],            // { file, key, name, size }
    pasteText: '',
    sourceTab: 'files',
    options: { ...DEFAULT_OPTIONS },
    analyzing: false,
    analyzeError: '',
    analyzeErrorCode: '',
    plan: null,
    planStale: false,
    items: [],
    expanded: new Set(),
    committing: false,
    commitError: null,
    result: null,
    history: null,
    historyError: false,
  };

  let step2Ui = null;
  let analyzeSeq = 0;
  let analyzeAbort = null;
  let historySeq = 0;
  let historyLoading = false;
  let historyRefreshing = false;

  const previewCache = new Map();  // sourceId -> { key, html }
  const previewTasks = new Map();  // sourceId -> { timer, controller, seq }

  /* ---------- 页面骨架 ---------- */
  const head = pageHeader({
    eyebrow: 'Import · 本地文章上传',
    title: '本地上传文章',
    description: '把本地 Markdown、HTML 或整包 ZIP 文章带进发布台：自动识别 front matter、逐张转存配套图片到图床，并检测重复与冲突；确认之后才会写入。',
    actions: [
      h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => showHistory() } }, icon('history', 16), '导入历史'),
      h('a', { class: 'btn btn-ghost', href: '/admin/drafts' }, icon('drafts', 16), '查看草稿箱'),
    ],
  });
  const stepBar = h('nav', { class: 'imp-steps', attrs: { 'aria-label': '导入步骤' } });
  const liveRegion = h('div', { class: 'sr-only', attrs: { role: 'status', 'aria-live': 'polite', 'aria-atomic': 'true' } });
  const stepRegion = h('div', { class: 'imp-step-region' });
  const historyRegion = h('div', { class: 'imp-history-region' });
  const page = h('div', { class: 'page import-page' }, head, stepBar, liveRegion, stepRegion, historyRegion);

  function announce(message) {
    if (disposed || !liveRegion) return;
    liveRegion.textContent = '';
    setTimeout(() => { if (!disposed) liveRegion.textContent = message; }, 24);
  }

  /* ================================================================ */
  /* 步骤条                                                            */
  /* ================================================================ */

  function renderStepBar() {
    const cur = state.step;
    mount(stepBar, h('ol', { class: 'imp-step-list' }, STEPS.map((s) => {
      const cls = s.n === cur ? ' is-current' : s.n < cur ? ' is-done' : '';
      return h('li', {
        class: `imp-step-item${cls}`,
        attrs: s.n === cur ? { 'aria-current': 'step' } : {},
      },
      h('span', { class: 'imp-step-num', attrs: { 'aria-hidden': 'true' } }, s.n < cur ? icon('check', 14) : String(s.n)),
      h('span', { class: 'imp-step-label' }, s.label));
    })));
  }

  /* ================================================================ */
  /* Step 1 — 选择文件                                                 */
  /* ================================================================ */

  function renderStep1() {
    const analyzing = state.analyzing;
    const root = h('div', { class: `imp-step1${analyzing ? ' is-busy' : ''}`, attrs: analyzing ? { 'aria-busy': 'true' } : {} });

    const fileInput = h('input', {
      type: 'file', multiple: true, accept: ACCEPT, hidden: true,
      attrs: { tabindex: '-1', 'aria-hidden': 'true' },
    });
    const filesRegion = h('div', { class: 'imp-files-region' });
    const filesLive = h('span', { class: 'sr-only', attrs: { role: 'status', 'aria-live': 'polite', 'aria-atomic': 'true' } });
    const pasteError = h('p', { class: 'field-error imp-paste-error', attrs: { role: 'alert', hidden: true } });
    const pasteCount = h('span', { class: 'imp-paste-count' }, `${state.pasteText.length} 字符`);

    /* ----- 拖拽区 ----- */
    const dropzone = h('div', {
      class: 'upload-zone imp-dropzone',
      attrs: { role: 'button', tabindex: '0', 'aria-label': '选择或拖拽要导入的文件', 'aria-describedby': 'imp-drop-hint' },
    },
    h('span', { class: 'upload-zone-icon imp-drop-icon', attrs: { 'aria-hidden': 'true' } }, icon('uploadCloud', 26)),
    h('div', { class: 'upload-zone-text imp-drop-text' },
      h('div', { class: 'upload-zone-title imp-drop-title' }, '把本地文章拖到这里，或点击选择文件'),
      h('div', { class: 'upload-zone-desc', attrs: { id: 'imp-drop-hint' } },
        '支持 .md / .markdown / .mdx / .txt / .html / .htm / .zip，可多选、可继续追加；也可以同时选择正文或封面引用的本地图片。')),
    h('span', { class: 'btn btn-soft btn-sm imp-drop-browse', attrs: { 'aria-hidden': 'true' } }, icon('folder', 14), '选择文件'));

    /* ----- 粘贴区 ----- */
    const pasteTextarea = h('textarea', {
      class: 'textarea imp-paste-input', id: 'imp-paste-input', rows: '9',
      placeholder: '在这里粘贴 Markdown 文本（可包含 front matter）…',
      attrs: { spellcheck: 'false' },
    }, state.pasteText);
    pasteTextarea.value = state.pasteText;
    pasteTextarea.addEventListener('input', () => {
      state.pasteText = pasteTextarea.value;
      pasteCount.textContent = `${state.pasteText.length} 字符`;
      if (pasteError.hidden === false) { pasteError.textContent = ''; pasteError.hidden = true; pasteTextarea.removeAttribute('aria-invalid'); }
      state.planStale = true;
      updateContinueNotice();
    });
    pasteTextarea.addEventListener('keydown', (e) => {
      if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
        e.preventDefault();
        addPasted();
      }
    });

    const pastePanel = h('div', {
      class: 'imp-tab-panel imp-paste-panel', id: 'imp-panel-paste', attrs: { role: 'tabpanel', 'aria-labelledby': 'imp-tab-paste' },
      hidden: state.sourceTab !== 'paste',
    },
    h('div', { class: 'field imp-paste-field' },
      h('label', { class: 'field-label', attrs: { for: 'imp-paste-input' } }, '粘贴 Markdown 内容'),
      pasteTextarea,
      h('p', { class: 'field-hint' }, '粘贴内容会作为《粘贴内容.md》加入待分析文件；支持 front matter、Obsidian / Hexo 语法。')),
    pasteError,
    h('div', { class: 'imp-paste-actions' },
      h('button', { class: 'btn btn-soft', type: 'button', on: { click: addPasted } }, icon('fileText', 15), '解析粘贴内容'),
      h('span', { class: 'imp-paste-hint' }, '快捷键 Ctrl / ⌘ + Enter'),
      pasteCount));

    /* ----- tab 切换 ----- */
    const tabFiles = h('button', {
      class: 'seg-tab', type: 'button', id: 'imp-tab-files',
      attrs: { role: 'tab', 'aria-controls': 'imp-panel-files', 'aria-selected': state.sourceTab === 'files' ? 'true' : 'false', tabindex: state.sourceTab === 'files' ? '0' : '-1' },
    }, icon('upload', 14), '本地文章上传');
    const tabPaste = h('button', {
      class: 'seg-tab', type: 'button', id: 'imp-tab-paste',
      attrs: { role: 'tab', 'aria-controls': 'imp-panel-paste', 'aria-selected': state.sourceTab === 'paste' ? 'true' : 'false', tabindex: state.sourceTab === 'paste' ? '0' : '-1' },
    }, icon('fileText', 14), '粘贴 Markdown');
    const tablist = h('div', { class: 'segmented imp-source-tabs', attrs: { role: 'tablist', 'aria-label': '添加待导入内容的方式' } }, tabFiles, tabPaste);

    function switchTab(name, moveFocus = false) {
      if (state.analyzing) return;
      state.sourceTab = name === 'paste' ? 'paste' : 'files';
      const isFiles = state.sourceTab === 'files';
      tabFiles.setAttribute('aria-selected', isFiles ? 'true' : 'false');
      tabPaste.setAttribute('aria-selected', isFiles ? 'false' : 'true');
      tabFiles.setAttribute('tabindex', isFiles ? '0' : '-1');
      tabPaste.setAttribute('tabindex', isFiles ? '-1' : '0');
      filesPanel.hidden = !isFiles;
      pastePanel.hidden = isFiles;
      if (moveFocus) (isFiles ? tabFiles : tabPaste).focus();
    }
    tabFiles.addEventListener('click', () => switchTab('files'));
    tabPaste.addEventListener('click', () => switchTab('paste'));
    tablist.addEventListener('keydown', (e) => {
      if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(e.key)) return;
      e.preventDefault();
      switchTab(state.sourceTab === 'files' ? 'paste' : 'files', true);
    });

    const filesPanel = h('div', {
      class: 'imp-tab-panel', id: 'imp-panel-files', attrs: { role: 'tabpanel', 'aria-labelledby': 'imp-tab-files' },
      hidden: state.sourceTab !== 'files',
    }, dropzone, fileInput);

    /* ----- 文件添加 / 移除 ----- */
    function addFiles(fileList) {
      if (state.analyzing) return;
      const incoming = Array.from(fileList || []).filter(Boolean);
      if (!incoming.length) return;
      const seen = new Set(state.files.map((entry) => entry.key));
      let added = 0;
      let dup = 0;
      for (const f of incoming) {
        const key = `${f.name || 'file'}::${f.size || 0}::${f.lastModified || 0}`;
        if (seen.has(key)) { dup += 1; continue; }
        seen.add(key);
        state.files.push({ file: f, key, name: f.name || '未命名文件', size: Number(f.size) || 0 });
        added += 1;
      }
      if (added) {
        state.planStale = true;
        clearAnalyzeError();
      }
      refreshFiles();
      if (added) {
        filesLive.textContent = `已添加 ${added} 个文件，当前共 ${state.files.length} 个文件。`;
        if (dup) toast(`已忽略 ${dup} 个重复文件。`, { type: 'info' });
      } else if (dup) {
        filesLive.textContent = '所选文件已在列表中，没有新增。';
        toast('所选文件已经在列表中，未重复添加。', { type: 'info' });
      }
    }

    function removeFile(index) {
      if (state.analyzing) return;
      const [removed] = state.files.splice(index, 1);
      if (!removed) return;
      state.planStale = true;
      clearAnalyzeError();
      refreshFiles();
      filesLive.textContent = `已移除 ${removed.name}，还剩 ${state.files.length} 个文件。`;
      try { dropzone.focus(); } catch { /* noop */ }
    }

    function clearFiles() {
      if (state.analyzing || !state.files.length) return;
      state.files = [];
      state.planStale = true;
      clearAnalyzeError();
      refreshFiles();
      filesLive.textContent = '已清空文件列表。';
      try { dropzone.focus(); } catch { /* noop */ }
    }

    function addPasted() {
      if (state.analyzing) return;
      const text = pasteTextarea.value;
      if (!text.trim()) {
        pasteError.textContent = '请先粘贴 Markdown 文本，再加入文件列表。';
        pasteError.hidden = false;
        pasteTextarea.setAttribute('aria-invalid', 'true');
        try { pasteTextarea.focus(); } catch { /* noop */ }
        return;
      }
      pasteError.textContent = '';
      pasteError.hidden = true;
      pasteTextarea.removeAttribute('aria-invalid');
      let name = '粘贴内容.md';
      let suffix = 2;
      while (state.files.some((entry) => entry.name === name)) { name = `粘贴内容 (${suffix}).md`; suffix += 1; }
      const file = new File([text], name, { type: 'text/markdown' });
      state.files.push({ file, key: `paste::${name}::${simpleHash(text)}::${file.size}`, name, size: file.size, pasted: true });
      state.pasteText = '';
      pasteTextarea.value = '';
      pasteCount.textContent = '0 字符';
      state.planStale = true;
      clearAnalyzeError();
      switchTab('files');
      refreshFiles();
      filesLive.textContent = `已把粘贴内容作为 ${name} 加入待分析文件，当前共 ${state.files.length} 个文件。`;
      toast(`已把粘贴内容作为 ${name} 加入待分析文件。`, { type: 'success' });
      requestAnimationFrame(() => { try { analyzeBtn.focus(); } catch { /* noop */ } });
    }

    /* ----- 拖拽事件 ----- */
    let dragDepth = 0;
    dropzone.addEventListener('click', () => { if (!state.analyzing) fileInput.click(); });
    dropzone.addEventListener('keydown', (e) => {
      if (e.target !== dropzone) return;
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        if (!state.analyzing) fileInput.click();
      }
    });
    dropzone.addEventListener('dragenter', (e) => {
      e.preventDefault(); e.stopPropagation();
      if (state.analyzing) return;
      dragDepth += 1;
      dropzone.classList.add('is-dragover');
    });
    dropzone.addEventListener('dragover', (e) => {
      e.preventDefault(); e.stopPropagation();
      if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
    });
    dropzone.addEventListener('dragleave', (e) => {
      e.preventDefault(); e.stopPropagation();
      dragDepth = Math.max(0, dragDepth - 1);
      if (!dragDepth) dropzone.classList.remove('is-dragover');
    });
    dropzone.addEventListener('drop', (e) => {
      e.preventDefault(); e.stopPropagation();
      dragDepth = 0;
      dropzone.classList.remove('is-dragover');
      if (!state.analyzing) addFiles(e.dataTransfer?.files);
    });
    fileInput.addEventListener('change', () => {
      addFiles(fileInput.files);
      fileInput.value = '';
    });
    // 避免文件被拖到页面其他位置时浏览器直接打开
    root.addEventListener('dragover', (e) => {
      if (e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files')) e.preventDefault();
    });
    root.addEventListener('drop', (e) => {
      if (e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files')) e.preventDefault();
    });

    /* ----- 选择文件卡片 ----- */
    const sourceCard = h('section', { class: 'card imp-source-card', attrs: { 'aria-labelledby': 'imp-source-title' } },
      h('div', { class: 'imp-card-head' },
        h('h2', { class: 'imp-card-title', attrs: { id: 'imp-source-title' } }, icon('uploadCloud', 17), '本地文章与配套图片'),
        h('p', { class: 'imp-card-desc' }, '拖入或选择文章文件，也可以同时选择正文 / 封面引用的本地图片；支持一次上传多篇。')),
      h('div', { class: 'card-body imp-source-body' },
        h('div', { class: 'imp-source-head' }, tablist),
        filesPanel,
        pastePanel,
        filesRegion,
        filesLive));

    /* ----- 导入选项 ----- */
    const libraryNote = h('div', {
      class: 'notice is-amber imp-library-note', attrs: { role: 'note' }, hidden: state.options.target !== 'library',
    }, icon('info', 15), h('span', null, '将直接写入文章库 content/posts；仍需到发布中心正式发布才会更新线上。'));

    const targetCards = TARGETS.map((t) => {
      const input = h('input', {
        type: 'radio', name: 'imp-target', value: t.value, checked: state.options.target === t.value, class: 'imp-radio-input',
      });
      const card = h('label', { class: `imp-target-card${state.options.target === t.value ? ' is-checked' : ''}` },
        input,
        h('span', { class: 'imp-target-icon', attrs: { 'aria-hidden': 'true' } }, icon(t.iconName, 18)),
        h('span', { class: 'imp-target-body' },
          h('span', { class: 'imp-target-title' }, t.title, t.rec ? h('span', { class: 'imp-target-rec' }, t.rec) : null),
          h('span', { class: 'imp-target-desc' }, t.desc)));
      input.addEventListener('change', () => {
        if (!input.checked) return;
        state.options.target = t.value;
        state.planStale = true;
        state.options.target = t.value;
        for (const c of targetCards) c.classList.toggle('is-checked', c === card);
        libraryNote.hidden = t.value !== 'library';
        clearAnalyzeError();
        updateContinueNotice();
      });
      return card;
    });

    const targetFieldset = h('fieldset', { class: 'imp-fieldset imp-opt-group' },
      h('legend', { class: 'imp-legend' }, '导入目标'),
      h('div', { class: 'imp-target-grid' }, targetCards),
      libraryNote);

    const conflictSelect = h('select', { class: 'select', id: 'imp-opt-conflict' },
      CONFLICTS.map((c) => h('option', { value: c.value }, c.label)));
    conflictSelect.value = state.options.conflict;
    const conflictHint = h('p', { class: 'field-hint', attrs: { id: 'imp-conflict-hint' } }, CONFLICT_HINTS[state.options.conflict] || '');
    conflictSelect.addEventListener('change', () => {
      state.options.conflict = conflictSelect.value;
      state.planStale = true;
      conflictHint.textContent = CONFLICT_HINTS[conflictSelect.value] || '';
      clearAnalyzeError();
      updateContinueNotice();
    });

    const boolDefs = [
      { key: 'inferMetadata', label: '自动识别标题、日期与摘要', desc: '读取 front matter；缺失时从正文 H1、文件名与修改时间推断。' },
      { key: 'extractDescription', label: '从正文提取摘要', desc: '没有摘要时取开头一段（约 160 字）作为摘要。' },
      { key: 'stripTitleHeading', label: '移除与标题重复的正文 H1', desc: '避免标题在正文开头重复出现。' },
      { key: 'downloadRemoteImages', label: '下载外链图片并转存图床', desc: '会联网抓取远程图片，可能较慢；默认保留外链，不下载。', warn: true },
    ];
    const boolRows = boolDefs.map((def) => {
      const input = h('input', { type: 'checkbox', id: `imp-opt-${def.key}`, checked: Boolean(state.options[def.key]) });
      input.addEventListener('change', () => {
        state.options[def.key] = input.checked;
        state.planStale = true;
        clearAnalyzeError();
        updateContinueNotice();
      });
      return h('label', { class: `imp-check-row${def.warn ? ' is-warn' : ''}`, attrs: { for: `imp-opt-${def.key}` } },
        input,
        h('span', { class: 'imp-check-copy' },
          h('span', { class: 'imp-check-title' }, def.label),
          h('span', { class: 'imp-check-desc' }, def.desc)));
    });

    const prefixInput = h('input', {
      class: 'input is-mono', id: 'imp-opt-prefix', type: 'text',
      value: state.options.folderPrefix || '', placeholder: '如 2026 或 imports/2026',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });
    prefixInput.addEventListener('input', () => {
      state.options.folderPrefix = prefixInput.value;
      state.planStale = true;
      clearAnalyzeError();
      updateContinueNotice();
    });
    const advanced = h('details', { class: 'imp-advanced', open: Boolean(state.options.folderPrefix) },
      h('summary', { class: 'imp-advanced-summary' }, icon('filter', 14), '高级选项 · 统一 ID 前缀'),
      h('div', { class: 'imp-advanced-body' },
        h('label', { class: 'field-label', attrs: { for: 'imp-opt-prefix' } }, '统一 ID 前缀', h('span', { class: 'optional' }, '可选')),
        prefixInput,
        h('p', { class: 'field-hint' }, '留空时按日期年份或源文件目录推断；填写后所有导入文章的 ID 都会以此为前缀（如 2026/hello-world）。')));

    /* ----- 错误 / 加载 / 主按钮 ----- */
    const analyzeErrorRegion = h('div', { class: 'imp-analyze-error', attrs: { role: 'alert' }, hidden: !state.analyzeError });
    if (state.analyzeError) {
      mount(analyzeErrorRegion, h('div', { class: 'notice is-red' }, icon('alert', 16),
        h('div', { class: 'imp-inline-notice-body' },
          h('strong', null, '分析没有完成'),
          h('div', { class: 'imp-inline-notice-text' }, state.analyzeError),
          h('div', { class: 'imp-inline-notice-text imp-muted-note' }, analyzeErrorHint(state.analyzeErrorCode)))))
    }
    function clearAnalyzeError() {
      if (!state.analyzeError && !state.analyzeErrorCode) return;
      state.analyzeError = '';
      state.analyzeErrorCode = '';
      analyzeErrorRegion.hidden = true;
      mount(analyzeErrorRegion);
    }

    const loadingRegion = analyzing
      ? h('div', { class: 'imp-analyze-loading', attrs: { role: 'status', 'aria-live': 'polite' } },
        spinner('sm', '正在解析'),
        h('div', { class: 'imp-analyze-loading-copy' },
          h('strong', null, '正在解析与检查图片…'),
          h('span', null, '读取 front matter、转换 HTML 并核对图片引用，稍等片刻。')))
      : null;

    const analyzeBtn = analyzing
      ? h('button', { class: 'btn btn-primary btn-lg btn-block is-busy', type: 'button', disabled: true, attrs: { 'aria-busy': 'true' } }, spinner('sm', '正在解析'), '正在解析与检查图片…')
      : h('button', { class: 'btn btn-primary btn-lg btn-block imp-analyze-btn', type: 'button', on: { click: () => runAnalyze() } });
    const analyzeHint = h('p', { class: 'imp-analyze-hint' }, state.files.length
      ? '分析不会写入博客；下一步可以逐条检查、编辑字段并预览正文。'
      : '请先选择或粘贴至少一个文件。');

    const analyzeBox = h('div', { class: 'imp-analyze-box' }, analyzeErrorRegion, loadingRegion, analyzeBtn, analyzeHint);

    const helpCard = h('section', { class: 'card imp-help-card', attrs: { 'aria-label': '关于导入' } },
      h('div', { class: 'card-body' },
        h('h2', { class: 'imp-help-title' }, icon('info', 16), '关于导入'),
        h('ul', { class: 'imp-help-list' },
          h('li', null, '分析阶段只读取并暂存文件，不会写入博客仓库；确认之后才会导入。'),
          h('li', null, '暂存批次保留 12 小时；可以随时返回重选，或重新开始丢弃本批。'),
          h('li', null, '支持 Hexo / Hugo / Jekyll front matter、Obsidian 与 Hexo 图片语法。'),
          h('li', null, '确认上传后，本地图片会严格按文章中的引用顺序逐张上传；上一张完成后才会开始下一张。'))));

    const optionsCard = h('section', { class: 'card imp-options-card', attrs: { 'aria-labelledby': 'imp-options-title' } },
      h('div', { class: 'imp-card-head' },
        h('h2', { class: 'imp-card-title', attrs: { id: 'imp-options-title' } }, icon('spark', 17), '导入选项'),
        h('p', { class: 'imp-card-desc' }, '分析阶段只读取与暂存；确认之后才会写入。')),
      h('div', { class: 'card-body imp-options-body' },
        targetFieldset,
        h('div', { class: 'field imp-opt-field' },
          h('label', { class: 'field-label', attrs: { for: 'imp-opt-conflict' } }, '冲突时'),
          conflictSelect,
          conflictHint),
        h('div', { class: 'imp-opt-checks' }, boolRows),
        advanced,
        analyzeBox));

    /* ----- 上次分析结果提示 ----- */
    const continueRegion = h('div', { class: 'notice is-pine imp-continue', attrs: { role: 'region', 'aria-label': '上次分析结果' }, hidden: true });
    function updateContinueNotice() {
      const available = Boolean(state.plan && !state.planStale && state.items.length && !state.analyzing);
      continueRegion.hidden = !available;
      if (!available) { mount(continueRegion); return; }
      mount(continueRegion, icon('eye', 16),
        h('div', { class: 'imp-continue-body' },
          h('span', null, `上次的分析结果还在：共 ${state.items.length} 篇待检查。`),
          h('button', { class: 'btn btn-soft btn-sm', type: 'button', on: { click: () => continueReview() } }, icon('arrowRight', 14), '继续检查上次结果')));
    }

    /* ----- 刷新文件列表与按钮 ----- */
    function refreshFiles() {
      const n = state.files.length;
      const totalSize = state.files.reduce((sum, entry) => sum + entry.size, 0);
      if (!n) {
        mount(filesRegion, h('p', { class: 'imp-files-empty' }, icon('inbox', 16), '还没有选择文件。可以一次选择多篇 Markdown、HTML、TXT、ZIP，以及文章引用的本地图片。'));
      } else {
        const rows = state.files.map((entry, index) => {
          const kind = fileKindOf(entry.file);
          return h('li', { class: 'imp-file' },
            h('span', { class: 'imp-file-icon', attrs: { 'aria-hidden': 'true' } }, icon(kind.image ? 'image' : 'fileText', 17)),
            h('div', { class: 'imp-file-main' },
              h('div', { class: 'imp-file-name', attrs: { title: entry.name } }, entry.name),
              h('div', { class: 'imp-file-meta' }, formatBytes(entry.size), kind.image ? ' · 配套图片，用于匹配正文或封面引用' : '')),
            badge(kind.label, kind.tone),
            h('button', {
              class: 'icon-btn icon-btn-sm', type: 'button',
              attrs: { 'aria-label': `移除文件：${entry.name}`, title: '移除文件' },
              on: { click: () => removeFile(index) },
            }, icon('x', 14)));
        });
        mount(filesRegion,
          h('div', { class: 'imp-files-head' },
            h('span', { class: 'imp-files-count' }, `已选 ${n} 个文件 · ${formatBytes(totalSize)}`),
            h('div', { class: 'imp-files-actions' },
              h('button', { class: 'btn btn-ghost btn-sm', type: 'button', on: { click: () => { if (!state.analyzing) fileInput.click(); } } }, icon('plus', 14), '继续添加'),
              h('button', { class: 'btn btn-ghost btn-sm', type: 'button', on: { click: clearFiles } }, icon('trash', 14), '清空'))),
          h('ul', { class: 'imp-file-list' }, rows));
      }
      updateAnalyzeButton();
      updateContinueNotice();
    }

    function updateAnalyzeButton() {
      if (state.analyzing || !analyzeBtn) return;
      const n = state.files.length;
      analyzeBtn.disabled = n === 0;
      mount(analyzeBtn, icon('spark', 17), h('span', { class: 'imp-analyze-label' }, n ? `分析并预览 ${n} 个文件` : '分析并预览'));
      analyzeHint.textContent = n
        ? '分析不会写入博客；下一步可以逐条检查、编辑字段并预览正文。'
        : '请先选择或粘贴至少一个文件。';
    }

    const layout = h('div', { class: 'imp-layout' },
      h('div', { class: 'imp-main-col' }, sourceCard),
      h('aside', { class: 'imp-side-col', attrs: { 'aria-label': '导入选项与说明' } }, optionsCard, helpCard));

    const stepHeading = h('h2', { class: 'sr-only imp-step-heading', attrs: { tabindex: '-1' } }, '第 1 步：选择文件');
    const fieldset = h('fieldset', { class: 'imp-fieldset imp-step1-fs', disabled: analyzing }, layout);
    const cancelRow = analyzing
      ? h('div', { class: 'imp-analyze-cancel-row' },
        h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => cancelAnalyze() } }, icon('x', 15), '取消分析'))
      : null;

    mount(root, stepHeading, continueRegion, fieldset, cancelRow);
    refreshFiles();
    updateContinueNotice();
    return root;
  }

  function cancelAnalyze() {
    analyzeSeq += 1;
    if (analyzeAbort) { try { analyzeAbort.abort(); } catch { /* noop */ } analyzeAbort = null; }
    state.analyzing = false;
    renderStep();
    toast('已取消本次分析，已选文件仍然保留。', { type: 'info' });
  }

  async function runAnalyze() {
    if (state.analyzing) return;
    if (!state.files.length) return;
    state.analyzing = true;
    state.analyzeError = '';
    state.analyzeErrorCode = '';
    const mySeq = ++analyzeSeq;
    const controller = new AbortController();
    analyzeAbort = controller;
    renderStep();

    const files = state.files.map((entry) => entry.file);
    const options = currentOptions();
    try {
      const plan = await api.analyzeImport(files, options, controller.signal);
      if (disposed || mySeq !== analyzeSeq) return;
      if (!plan || typeof plan !== 'object' || !plan.batchId || !Array.isArray(plan.items)) {
        throw new Error('分析结果格式异常，请稍后重试。');
      }
      const prevBatch = state.plan?.batchId;
      if (prevBatch && prevBatch !== plan.batchId) {
        try { api.discardImport(prevBatch).catch(() => {}); } catch { /* 忽略 */ }
      }
      state.plan = plan;
      state.planStale = false;
      state.items = plan.items.map((raw) => makeItem(raw));
      state.expanded.clear();
      previewCache.clear();
      state.result = null;
      state.commitError = null;
      state.analyzing = false;
      state.analyzeError = '';
      state.analyzeErrorCode = '';
      state.step = 2;
      renderStep();
      window.scrollTo({ top: 0, behavior: 'smooth' });
      announce(`分析完成，共 ${state.items.length} 篇文章待检查。`);
    } catch (err) {
      if (disposed || mySeq !== analyzeSeq) return;
      state.analyzing = false;
      if (err?.name === 'AbortError') { return; }
      const message = err?.message || '分析失败，请稍后重试。';
      state.analyzeError = message;
      state.analyzeErrorCode = err?.code || '';
      renderStep();
      toast(message, { type: 'error' });
    } finally {
      if (analyzeAbort === controller) analyzeAbort = null;
      if (mySeq === analyzeSeq) state.analyzing = false;
    }
  }

  function currentOptions() {
    return {
      target: state.options.target === 'library' ? 'library' : 'draft',
      conflict: ['rename', 'skip', 'overwrite'].includes(state.options.conflict) ? state.options.conflict : 'rename',
      downloadRemoteImages: Boolean(state.options.downloadRemoteImages),
      inferMetadata: Boolean(state.options.inferMetadata),
      extractDescription: Boolean(state.options.extractDescription),
      stripTitleHeading: Boolean(state.options.stripTitleHeading),
      folderPrefix: String(state.options.folderPrefix || '').trim(),
    };
  }

  function makeItem(raw) {
    const item = {
      ...raw,
      title: raw.title == null ? '' : String(raw.title),
      description: raw.description == null ? '' : String(raw.description),
      date: raw.date == null ? '' : String(raw.date),
      id: raw.id == null ? '' : String(raw.id),
      target: raw.target === 'library' ? 'library' : 'draft',
      conflict: ['rename', 'skip', 'overwrite'].includes(raw.conflict) ? raw.conflict : (state.options.conflict || 'rename'),
      type: raw.type === 'story' ? 'story' : 'tech',
      categories: Array.isArray(raw.categories) ? raw.categories.filter((c) => typeof c === 'string' && c.trim()).map((c) => c.trim()) : [],
      tags: Array.isArray(raw.tags) ? raw.tags.filter((t) => typeof t === 'string' && t.trim()).map((t) => t.trim()) : [],
      recommend: Number.isFinite(Number(raw.recommend)) ? Math.max(0, Math.min(99, Math.trunc(Number(raw.recommend)))) : 0,
      image: raw.image == null ? '' : String(raw.image),
      warnings: Array.isArray(raw.warnings) ? raw.warnings.filter((w) => typeof w === 'string' && w) : [],
      errors: Array.isArray(raw.errors) ? raw.errors.filter((e) => typeof e === 'string' && e) : [],
      images: Array.isArray(raw.images) ? raw.images : [],
      metadataSources: Array.isArray(raw.metadataSources) ? raw.metadataSources.filter((s) => typeof s === 'string' && s) : [],
      included: raw.included !== false && !(Array.isArray(raw.errors) && raw.errors.length > 0),
      _fieldErrors: {},
      _touched: false,
    };
    item._fieldErrors = validateItemFields(item);
    // 分析结果里已有不合规字段（如标题为空）时，一开始就把字段错误显示出来，方便定位。
    item._touched = Object.keys(item._fieldErrors).length > 0;
    return item;
  }

  function hasServerErrors(item) { return Array.isArray(item.errors) && item.errors.length > 0; }
  function hasLocalErrors(item) { return Object.keys(item._fieldErrors || {}).length > 0; }
  function hasBlocking(item) { return hasServerErrors(item) || hasLocalErrors(item); }
  function effectiveIncluded(item) { return Boolean(item.included) && !hasBlocking(item); }

  function itemStatus(item) {
    if (hasBlocking(item)) return { label: '无法导入', tone: 'red' };
    if (!item.included) return { label: '已跳过', tone: 'neutral' };
    if (item.conflictState === 'exists') return { label: '路径冲突', tone: 'amber' };
    if (item.conflictState === 'batch_duplicate') return { label: '批次内重名', tone: 'amber' };
    if (item.duplicateOf) return { label: '疑似重复', tone: 'amber' };
    return { label: '可导入', tone: 'green' };
  }
  function itemStatusBadge(item) {
    const meta = itemStatus(item);
    return badge(meta.label, meta.tone, { dot: true });
  }

  /* ================================================================ */
  /* Step 2 — 检查与调整                                               */
  /* ================================================================ */

  function noticeBlock(tone, iconName, title, body) {
    return h('div', { class: `notice is-${tone} imp-inline-notice`, attrs: tone === 'red' ? { role: 'alert' } : {} },
      icon(iconName, 16),
      h('div', { class: 'imp-inline-notice-body' },
        title ? h('strong', null, title) : null,
        body ? h('div', { class: 'imp-inline-notice-text' }, body) : null));
  }

  function warningListBlock(warnings, title = '解析提示') {
    if (!Array.isArray(warnings) || !warnings.length) return null;
    return h('section', { class: 'imp-side-block' },
      h('h4', { class: 'imp-side-title' }, icon('alert', 14), title, h('span', { class: 'imp-count' }, String(warnings.length))),
      h('ul', { class: 'imp-warn-list' }, warnings.map((w) => h('li', null, icon('alert', 13), h('span', null, w)))));
  }

  function imagesBlock(item) {
    const images = Array.isArray(item.images) ? item.images : [];
    return h('section', { class: 'imp-side-block' },
      h('h4', { class: 'imp-side-title' }, icon('image', 14), '图片处理', h('span', { class: 'imp-count' }, String(images.length))),
      images.length
        ? h('ul', { class: 'imp-image-list' }, images.map((img) => {
          const st = IMAGE_STATUS[img.status] || { label: img.status || '未知状态', tone: 'neutral' };
          return h('li', { class: 'imp-image-item' },
            h('div', { class: 'imp-image-orig', attrs: { title: img.original || '' } },
              icon(img.kind === 'remote' ? 'link' : img.kind === 'missing' ? 'imageOff' : 'image', 13),
              h('span', { class: 'mono' }, truncateMiddle(img.original || '（未知引用）', 56))),
            h('div', { class: 'imp-image-meta' },
              badge(st.label, st.tone),
              img.kind ? h('span', { class: 'imp-kind' }, IMAGE_KINDS[img.kind] || img.kind) : null,
              img.fileName ? h('span', { class: 'imp-kind' }, truncateMiddle(img.fileName, 32)) : null),
            img.message ? h('p', { class: 'imp-image-msg' }, img.message) : null);
        }))
        : h('p', { class: 'imp-muted-note imp-side-pad' }, '正文没有引用图片。'));
  }

  function sourcesBlock(item) {
    const sources = Array.isArray(item.metadataSources) ? item.metadataSources : [];
    if (!sources.length) return null;
    return h('section', { class: 'imp-side-block' },
      h('h4', { class: 'imp-side-title' }, icon('spark', 14), '字段来源'),
      h('div', { class: 'imp-source-chips' }, sources.map((s) => h('span', { class: 'imp-source-chip' }, s))));
  }

  function buildItemCard(item) {
    const domId = `imp-${sanitizeDomId(item.sourceId)}`;
    const fmt = formatMeta(item.format);

    const statusEl = h('span', { class: 'imp-item-status' }, itemStatusBadge(item));
    const titleEl = h('span', { class: 'imp-item-title' }, item.title.trim() || '（未命名文章）');
    const idEl = h('span', { class: 'imp-item-id mono', attrs: { title: '文章路径 ID' } }, item.id.trim() || '（未填写路径）');
    const targetEl = h('span', { class: 'imp-meta-pill imp-target-pill' }, icon('folder', 12), targetLabel(item.target));

    const check = h('input', {
      type: 'checkbox', class: 'imp-item-check', checked: item.included, disabled: hasServerErrors(item),
      attrs: { 'aria-label': `选择导入：${item.title || item.fileName || '未命名文章'}` },
    });
    check.addEventListener('click', (e) => e.stopPropagation());
    check.addEventListener('change', () => setItemIncluded(item, check.checked));

    const summary = h('summary', { class: 'imp-item-summary' },
      h('span', {
        class: 'imp-item-check-wrap',
        on: {
          click: (e) => e.stopPropagation(),
          // 空格/回车在复选框上只切换勾选，不让 <summary> 顺带展开或折叠卡片
          keydown: (e) => { if (e.key === ' ' || e.key === 'Enter') e.stopPropagation(); },
        },
      }, check),
      h('span', { class: 'imp-item-chev', attrs: { 'aria-hidden': 'true' } }, icon('chevronDown', 16)),
      h('span', { class: 'imp-item-format' }, badge(fmt.label, fmt.tone)),
      h('span', { class: 'imp-item-headmain' },
        h('span', { class: 'imp-item-titlerow' }, titleEl, statusEl),
        h('span', { class: 'imp-item-subrow' },
          idEl,
          h('span', { class: 'dot-sep', attrs: { 'aria-hidden': 'true' } }, '·'),
          h('span', { class: 'imp-item-filename', attrs: { title: item.relativePath || item.fileName || '' } },
            item.fileName || item.relativePath || '未命名文件'),
          item.sourceDraft ? h('span', { class: 'imp-item-flag' }, '源文件标记草稿') : null)),
      h('span', { class: 'imp-item-meta' },
        targetEl,
        h('span', { class: 'imp-meta-pill' }, icon('article', 12), `${formatNumber(Number(item.wordCount) || 0)} 字`),
        h('span', { class: 'imp-meta-pill' }, icon('clock', 12), `${Number(item.readingMinutes) || 0} 分钟`),
        (Array.isArray(item.images) && item.images.length ? h('span', { class: 'imp-meta-pill' }, icon('image', 12), `${item.images.length} 图`) : null),
        (Array.isArray(item.warnings) && item.warnings.length ? h('span', { class: 'imp-meta-pill is-amber' }, icon('alert', 12), `${item.warnings.length} 警告`) : null)));

    /* ----- 表单字段 ----- */
    const refs = { inputs: {}, errors: {} };

    function wrapField(key, label, control, { hint = '', full = false, required = false, extraClass = '' } = {}) {
      control.id = `${domId}-${key}`;
      control.setAttribute('aria-describedby', `${domId}-${key}-error`);
      if (required) control.setAttribute('aria-required', 'true');
      refs.inputs[key] = control;
      const errorEl = h('p', { class: 'field-error imp-field-error', attrs: { id: `${domId}-${key}-error` } });
      refs.errors[key] = errorEl;
      return h('div', { class: `field imp-field${full ? ' is-full' : ''}${extraClass ? ` ${extraClass}` : ''}`, dataset: { field: key } },
        h('label', { class: 'field-label', attrs: { for: control.id } },
          label, required ? h('span', { class: 'imp-req', attrs: { 'aria-hidden': 'true' } }, ' *') : null),
        control,
        hint ? h('p', { class: 'field-hint' }, hint) : null,
        errorEl);
    }

    function makeSelect(value, options) {
      const sel = h('select', { class: 'select' }, options.map((o) => h('option', { value: o.value }, o.label)));
      sel.value = value;
      return sel;
    }

    const titleInput = h('input', {
      class: 'input', type: 'text', value: item.title, placeholder: '文章标题',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });
    const idInput = h('input', {
      class: 'input is-mono', type: 'text', value: item.id, placeholder: '2026/hello-world',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });
    const dateInput = h('input', {
      class: 'input', type: 'datetime-local', value: toDatetimeLocal(item.date),
      attrs: { autocomplete: 'off' },
    });
    const descInput = h('textarea', {
      class: 'textarea imp-textarea', rows: '3', placeholder: '可选的摘要（最多 300 字）…',
      attrs: { spellcheck: 'false' },
    }, item.description);
    descInput.value = item.description;
    const typeSelect = makeSelect(item.type, [
      { value: 'tech', label: '技术 / tech' },
      { value: 'story', label: '随笔 / story' },
    ]);
    const targetSelect = makeSelect(item.target, [
      { value: 'draft', label: '草稿箱（draft）' },
      { value: 'library', label: '文章库（library）' },
    ]);
    if (item.sourceDraft) {
      const libOption = targetSelect.querySelector('option[value="library"]');
      if (libOption) libOption.disabled = true;
      targetSelect.value = 'draft';
    }
    const conflictSelect = makeSelect(item.conflict, CONFLICTS.map((c) => ({ value: c.value, label: c.label })));
    const categoriesInput = h('input', {
      class: 'input', type: 'text', value: item.categories.join(', '), placeholder: '如 代码, 随笔',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });
    const tagsInput = h('input', {
      class: 'input', type: 'text', value: item.tags.join(', '), placeholder: '如 Java, 后端',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });
    const recommendInput = h('input', {
      class: 'input', type: 'number', value: String(Number.isFinite(Number(item.recommend)) ? item.recommend : 0),
      placeholder: '0–99', attrs: { min: '0', max: '99', step: '1', inputmode: 'numeric' },
    });
    const imageInput = h('input', {
      class: 'input', type: 'text', value: item.image, placeholder: 'https://… 或留空',
      attrs: { autocomplete: 'off', spellcheck: 'false' },
    });

    const form = h('div', { class: 'imp-form-grid' },
      wrapField('title', '标题', titleInput, { full: true, required: true, hint: `必填，最多 ${MAX_TITLE} 个字符。` }),
      wrapField('id', '路径 ID', idInput, { full: true, required: true, hint: '不含 .md；用 / 分隔目录，如 2026/hello-world。' }),
      wrapField('date', '发布日期', dateInput, { hint: '留空时由服务端取当前时间；提交时转为 yyyy-MM-dd HH:mm:ss。' }),
      wrapField('type', '文章类型', typeSelect, { hint: 'tech 技术 / story 随笔。' }),
      wrapField('target', '导入目标', targetSelect, {
        hint: item.sourceDraft ? '源文件标记为草稿（draft: true），始终写入草稿箱。' : '决定最终写入草稿箱还是文章库。',
      }),
      wrapField('conflict', '冲突策略', conflictSelect, {
        hint: item.conflictState === 'exists'
          ? '当前路径已存在；提交时按此策略处理（覆盖前会先备份）。'
          : '仅当目标位置已存在同 ID 内容时生效。',
        extraClass: `imp-conflict-field${item.conflictState && item.conflictState !== 'none' ? ' is-alert' : ''}`,
      }),
      wrapField('description', '摘要', descInput, { full: true, hint: `最多 ${MAX_DESC} 个字符；留空则保持分析结果。` }),
      wrapField('categories', '分类', categoriesInput, { hint: '逗号分隔，最多 10 个；如 代码, 随笔。' }),
      wrapField('tags', '标签', tagsInput, { hint: '逗号分隔，最多 20 个；如 Java, 后端。' }),
      wrapField('recommend', '推荐值', recommendInput, { hint: '0–99 的整数，越大越靠前。' }),
      wrapField('image', '封面图 URL', imageInput, { full: true, hint: '可选；封面 / 头图地址，留空则不设置封面图。' }));

    /* ----- 校验与提交状态 ----- */
    function applyFieldErrors() {
      const errors = item._fieldErrors || {};
      for (const key of Object.keys(refs.errors)) {
        const msg = item._touched ? (errors[key] || '') : '';
        const el = refs.errors[key];
        el.textContent = msg;
        if (msg) el.setAttribute('role', 'alert'); else el.removeAttribute('role');
        const input = refs.inputs[key];
        if (input) {
          if (msg) input.setAttribute('aria-invalid', 'true'); else input.removeAttribute('aria-invalid');
        }
      }
    }

    function onInput(key, el) {
      item._touched = true;
      switch (key) {
        case 'title': item.title = el.value; break;
        case 'id': item.id = el.value; break;
        case 'description': item.description = el.value; break;
        case 'date': item.date = fromDatetimeLocal(el.value); break;
        case 'type': item.type = el.value === 'story' ? 'story' : 'tech'; break;
        case 'target': item.target = el.value === 'library' ? 'library' : 'draft'; break;
        case 'conflict': item.conflict = ['rename', 'skip', 'overwrite'].includes(el.value) ? el.value : 'rename'; break;
        case 'categories': item.categories = parseListInput(el.value); break;
        case 'tags': item.tags = parseListInput(el.value); break;
        case 'recommend': item.recommend = el.value.trim() === '' ? NaN : Number(el.value); break;
        case 'image': item.image = el.value; break;
        default: break;
      }
      item._fieldErrors = validateItemFields(item);
      applyFieldErrors();
      updateItemCard(item);
      recalcStep2();
    }

    const bindText = (key, el) => {
      el.addEventListener('input', () => onInput(key, el));
      el.addEventListener('change', () => onInput(key, el));
    };
    bindText('title', titleInput);
    bindText('id', idInput);
    bindText('date', dateInput);
    bindText('description', descInput);
    bindText('type', typeSelect);
    bindText('target', targetSelect);
    bindText('conflict', conflictSelect);
    bindText('categories', categoriesInput);
    bindText('tags', tagsInput);
    bindText('recommend', recommendInput);
    bindText('image', imageInput);

    /* ----- 提示条 ----- */
    const serverErrors = item.errors.length
      ? noticeBlock('red', 'alert', '无法导入',
        h('ul', { class: 'imp-notice-list' }, item.errors.map((e) => h('li', null, e))))
      : null;
    const existingStatus = item.existingStatus === 'PUBLISHED' ? '已发布' : item.existingStatus === 'DRAFT' ? '草稿' : '';
    const conflictNotice = item.conflictState === 'exists'
      ? noticeBlock('amber', 'alert', '路径冲突',
        `已有同 ID 内容：《${item.existingTitle || item.existingId || '未命名'}》${existingStatus ? `（${existingStatus}）` : ''}${item.existingId ? ` · ${item.existingId}` : ''}。当前策略：${conflictLabel(item.conflict)}。`)
      : item.conflictState === 'batch_duplicate'
        ? noticeBlock('amber', 'alert', '批次内重名', '本批次中前面的条目已经占用了这个路径 ID；提交时会按所选冲突策略处理（先写入的条目占据该 ID）。')
        : null;
    const duplicateNotice = item.duplicateOf
      ? noticeBlock('amber', 'copy', '疑似重复内容',
        `与《${item.duplicateTitle || item.duplicateOf}》内容相似${item.duplicateReason ? `：${item.duplicateReason}` : ''}。如非有意重复，建议先核对后再导入。`)
      : null;
    const excludedNote = h('div', { class: 'imp-excluded-note', hidden: effectiveIncluded(item) }, icon('info', 15),
      h('span', null, '此条目目前不会导入：可能未勾选、与已有内容冲突并按「跳过」处理，或有字段需要修正；未勾选的状态不会写入博客。'));

    /* ----- 预览面板 ----- */
    const previewStatus = h('span', { class: 'imp-preview-state' }, '展开后加载预览');
    const previewBody = h('div', { class: 'markdown-body imp-preview-body' },
      h('p', { class: 'preview-placeholder imp-preview-placeholder' }, '展开后自动加载正文预览。'));
    const previewPanel = h('section', { class: 'imp-side-block imp-preview-panel' },
      h('div', { class: 'imp-preview-head' },
        h('h4', { class: 'imp-side-title' }, icon('eye', 14), '正文预览', h('span', { class: 'imp-preview-hint' }, '提交时不改正文')),
        previewStatus),
      previewBody);

    const imagesPanel = imagesBlock(item);
    const sourcesPanel = sourcesBlock(item);
    const warningsPanel = warningListBlock(item.warnings, '解析提示');

    const body = h('div', { class: 'imp-item-body', attrs: { id: `${domId}-body` } },
      h('div', { class: 'imp-item-form-col' },
        h('div', { class: 'imp-item-notices' }, serverErrors, conflictNotice, duplicateNotice, excludedNote),
        form),
      h('div', { class: 'imp-item-side-col' }, previewPanel, imagesPanel, sourcesPanel, warningsPanel));

    const card = h('details', {
      class: `imp-item${item.included ? '' : ' is-excluded'}${hasBlocking(item) ? ' is-error' : ''}`,
      dataset: { sourceId: item.sourceId },
      open: state.expanded.has(item.sourceId),
    }, summary, body);

    card.addEventListener('toggle', () => {
      if (card.open) {
        state.expanded.add(item.sourceId);
        schedulePreview(item);
      } else {
        state.expanded.delete(item.sourceId);
        cancelPreviewTask(item.sourceId);
      }
    });

    step2Ui.cards.set(item.sourceId, {
      card, check, titleEl, idEl, statusEl, targetEl, excludedNote,
      inputs: refs.inputs, errors: refs.errors,
      previewBody, previewStatus,
    });
    applyFieldErrors();
    return card;
  }

  function renderStep2() {
    clearPreviewTasks();
    step2Ui = null;
    const root = h('div', { class: 'imp-step2' });
    const items = state.items;

    if (!items.length) {
      step2Ui = { root, cards: new Map() };
      mount(root,
        h('h2', { class: 'sr-only imp-step-heading', attrs: { tabindex: '-1' } }, '第 2 步：检查与调整'),
        h('div', { class: 'card' }, h('div', { class: 'card-body' },
          emptyState({
            iconName: 'inbox',
            title: '没有解析出可导入的条目',
            description: '所选文件里没有可识别的文章。可以返回重新选择文件，或检查 ZIP 内是否包含 .md / .html / .txt 文件。',
            action: h('button', { class: 'btn btn-primary', type: 'button', on: { click: () => goStep1() } }, icon('chevronLeft', 16), '返回重新选择'),
          }),
          Array.isArray(state.plan?.warnings) && state.plan.warnings.length
            ? h('div', { class: 'notice is-amber imp-batch-notice' }, icon('alert', 16),
              h('div', { class: 'imp-inline-notice-body' }, h('strong', null, '解析提示'),
                h('ul', { class: 'imp-notice-list' }, state.plan.warnings.map((w) => h('li', null, w)))))
            : null)));
      return root;
    }

    const summaryStats = h('div', { class: 'imp-summary-stats' });
    const summaryLive = h('span', { class: 'sr-only', attrs: { 'aria-live': 'polite', 'aria-atomic': 'true' } });
    const summaryBar = h('section', { class: 'imp-summary-bar', attrs: { 'aria-label': '导入计划摘要' } },
      h('div', { class: 'imp-summary-main' }, summaryStats, summaryLive),
      h('p', { class: 'imp-summary-note' }, `批次 ${state.plan?.batchId || '—'} · 分析于 ${formatDateTime(state.plan?.createdAt)}`));

    const batchWarnings = Array.isArray(state.plan?.warnings) ? state.plan.warnings : [];
    const batchNotice = batchWarnings.length
      ? h('div', { class: 'notice is-amber imp-batch-notice' }, icon('alert', 16),
        h('div', { class: 'imp-inline-notice-body' },
          h('strong', null, '解析时发现以下批次提示'),
          h('ul', { class: 'imp-notice-list' }, batchWarnings.map((w) => h('li', null, w)))))
      : null;

    const selectAll = h('input', { type: 'checkbox', id: 'imp-select-all', attrs: { 'aria-label': '全选可导入的条目' } });
    const selectAllLabel = h('label', { class: 'check imp-select-all', attrs: { for: 'imp-select-all' } }, selectAll, h('span', null, '全选'));
    const commitErrorRegion = h('div', { class: 'imp-commit-error', attrs: { role: 'alert' }, hidden: true });
    const commitHint = h('span', { class: 'imp-commit-hint', attrs: { 'aria-live': 'polite' } });
    const commitBtn = h('button', { class: 'btn btn-primary btn-lg imp-commit-btn', type: 'button', on: { click: () => runCommit() } });
    const toolbar = h('div', { class: 'imp-toolbar' },
      h('div', { class: 'imp-toolbar-left' }, selectAllLabel),
      h('div', { class: 'imp-toolbar-actions' },
        h('button', { class: 'btn btn-secondary', type: 'button', on: { click: () => goStep1() } }, icon('chevronLeft', 16), '返回重新选择'),
        h('button', { class: 'btn btn-ghost', type: 'button', on: { click: () => restartFromStep2() } }, icon('undo', 15), '重新开始'),
        commitHint,
        commitBtn));

    const list = h('div', { class: 'imp-item-list' });

    step2Ui = {
      root, cards: new Map(), summaryStats, summaryLive, selectAll, commitHint, commitBtn, commitErrorRegion,
      refreshCommitBtn: () => {
        const count = state.items.filter(effectiveIncluded).length;
        commitBtn.disabled = count === 0 || state.committing;
        commitBtn.classList.remove('is-busy');
        commitBtn.removeAttribute('aria-busy');
        // 仅在数字变化时重建子节点：标题输入框失焦触发的 recalc 若重建按钮子节点，
        // 会让紧接着落在按钮上的第一次点击被浏览器吞掉（mousedown 目标已被替换）。
        const labelKey = `${count}|${state.committing ? '1' : '0'}`;
        if (commitBtn.dataset.labelKey === labelKey) return;
        commitBtn.dataset.labelKey = labelKey;
        mount(commitBtn, icon('download', 17), h('span', { class: 'imp-commit-label' }, `开始导入 ${count} 篇`));
      },
    };

    mount(list, items.map((item) => buildItemCard(item)));
    mount(root,
      h('h2', { class: 'sr-only imp-step-heading', attrs: { tabindex: '-1' } }, '第 2 步：检查与调整'),
      summaryBar, batchNotice, commitErrorRegion, toolbar, list);

    selectAll.addEventListener('change', () => {
      if (state.committing) return;
      const eligible = state.items.filter((item) => !hasBlocking(item));
      if (selectAll.checked) {
        for (const item of eligible) item.included = true;
      } else {
        for (const item of state.items) item.included = false;
      }
      for (const item of state.items) updateItemCard(item);
      recalcStep2();
      announce(selectAll.checked ? `已全选 ${eligible.length} 篇可导入的文章。` : '已取消全选。');
    });

    recalcStep2();
    for (const item of items) {
      if (state.expanded.has(item.sourceId)) schedulePreview(item);
    }
    return root;
  }

  function recalcStep2() {
    const ui = step2Ui;
    if (!ui || !ui.summaryStats) return;
    const items = state.items;
    const total = items.length;
    const willImport = items.filter(effectiveIncluded).length;
    // 冲突/重复数量与后端 plan.summary 口径一致：统计所有条目，而不仅是当前勾选的。
    const conflicts = items.filter((i) => i.conflictState === 'exists' || i.conflictState === 'batch_duplicate').length;
    const duplicates = items.filter((i) => i.duplicateOf).length;
    const warningCount = items.reduce((n, i) => n + (i.warnings?.length || 0), 0) + (state.plan?.warnings?.length || 0);
    const errorCount = items.filter((i) => hasBlocking(i)).length;
    const includedInvalid = items.filter((i) => i.included && hasBlocking(i)).length;

    if (ui.summaryStats) {
      mount(ui.summaryStats,
        h('span', { class: 'imp-sum-chip' }, h('span', { class: 'imp-sum-label' }, '共'), h('strong', null, String(total)), h('span', { class: 'imp-sum-label' }, '篇')),
        h('span', { class: 'imp-sum-chip is-primary' }, h('span', { class: 'imp-sum-label' }, '将导入'), h('strong', null, String(willImport)), h('span', { class: 'imp-sum-label' }, '篇')),
        h('span', { class: `imp-sum-chip${conflicts ? ' is-amber' : ''}` }, h('span', { class: 'imp-sum-label' }, '冲突'), h('strong', null, String(conflicts))),
        h('span', { class: `imp-sum-chip${duplicates ? ' is-amber' : ''}` }, h('span', { class: 'imp-sum-label' }, '重复'), h('strong', null, String(duplicates))),
        h('span', { class: `imp-sum-chip${warningCount ? ' is-amber' : ''}` }, h('span', { class: 'imp-sum-label' }, '警告'), h('strong', null, String(warningCount))),
        h('span', { class: `imp-sum-chip${errorCount ? ' is-red' : ''}` }, h('span', { class: 'imp-sum-label' }, '无法导入'), h('strong', null, String(errorCount))));
    }
    if (ui.summaryLive) {
      ui.summaryLive.textContent = `将导入 ${willImport} 篇，共 ${total} 篇；冲突 ${conflicts}，疑似重复 ${duplicates}，警告 ${warningCount}${errorCount ? `，无法导入 ${errorCount}` : ''}。`;
    }

    const eligible = items.filter((item) => !hasBlocking(item));
    const includedEligible = eligible.filter((item) => item.included).length;
    if (ui.selectAll) {
      ui.selectAll.disabled = eligible.length === 0 || state.committing;
      ui.selectAll.checked = eligible.length > 0 && includedEligible === eligible.length;
      ui.selectAll.indeterminate = includedEligible > 0 && includedEligible < eligible.length;
    }

    let hint = '';
    if (state.committing) hint = '正在写入，请稍候…';
    else if (willImport === 0) hint = items.some((i) => i.included) ? '勾选的条目还有字段问题：请先修正或取消勾选。' : '请至少勾选一篇没有错误的文章。';
    else if (includedInvalid > 0) hint = `另有 ${includedInvalid} 篇勾选的文章有字段问题，提交时不会导入，请先修正。`;
    if (ui.commitHint) {
      ui.commitHint.textContent = hint;
      ui.commitHint.classList.toggle('is-warn', Boolean(hint));
    }
    if (typeof ui.refreshCommitBtn === 'function') ui.refreshCommitBtn();
  }

  function applyItemValidation(item, refs = step2Ui?.cards.get(item.sourceId)) {
    if (!refs) return;
    const errors = item._fieldErrors || {};
    for (const key of Object.keys(refs.errors)) {
      const msg = item._touched ? (errors[key] || '') : '';
      const el = refs.errors[key];
      if (!el) continue;
      el.textContent = msg;
      if (msg) el.setAttribute('role', 'alert'); else el.removeAttribute('role');
      const input = refs.inputs[key];
      if (input) {
        if (msg) input.setAttribute('aria-invalid', 'true'); else input.removeAttribute('aria-invalid');
      }
    }
  }

  function updateItemCard(item) {
    const refs = step2Ui?.cards.get(item.sourceId);
    if (!refs) return;
    refs.titleEl.textContent = String(item.title || '').trim() || '（未命名文章）';
    refs.idEl.textContent = String(item.id || '').trim() || '（未填写路径）';
    refs.check.checked = Boolean(item.included);
    refs.check.disabled = hasServerErrors(item) || state.committing;
    refs.check.setAttribute('aria-label', `选择导入：${item.title || item.fileName || '未命名文章'}`);
    refs.card.classList.toggle('is-excluded', !item.included);
    refs.card.classList.toggle('is-error', hasBlocking(item));
    if (refs.excludedNote) refs.excludedNote.hidden = effectiveIncluded(item);
    mount(refs.statusEl, itemStatusBadge(item));
    refs.targetEl.replaceChildren(icon('folder', 12), document.createTextNode(targetLabel(item.target)));
  }

  function setItemIncluded(item, checked) {
    if (hasServerErrors(item)) checked = false;
    item.included = Boolean(checked);
    const refs = step2Ui?.cards.get(item.sourceId);
    if (refs) {
      refs.check.checked = item.included;
      updateItemCard(item);
    }
    recalcStep2();
    announce(item.included ? `已勾选《${item.title || item.fileName || '未命名文章'}》。` : `已取消勾选《${item.title || item.fileName || '未命名文章'}》。`);
  }

  function focusFirstInvalid(item) {
    const refs = step2Ui?.cards.get(item.sourceId);
    if (!refs) return;
    if (!refs.card.open) refs.card.open = true;
    const order = ['title', 'id', 'date', 'description', 'recommend', 'categories', 'tags', 'image'];
    const key = order.find((k) => item._fieldErrors?.[k]) || 'title';
    const input = refs.inputs[key];
    if (input) {
      requestAnimationFrame(() => {
        try { input.focus({ preventScroll: true }); input.scrollIntoView({ block: 'center', behavior: 'smooth' }); } catch { /* noop */ }
      });
    }
  }

  function toDecision(item) {
    return {
      sourceId: item.sourceId,
      included: effectiveIncluded(item),
      title: String(item.title ?? '').trim(),
      description: String(item.description ?? '').trim(),
      date: String(item.date ?? '').trim(),
      id: String(item.id ?? '').trim(),
      target: item.target === 'library' ? 'library' : 'draft',
      conflict: ['rename', 'skip', 'overwrite'].includes(item.conflict) ? item.conflict : 'rename',
      type: item.type === 'story' ? 'story' : 'tech',
      categories: Array.isArray(item.categories) ? item.categories.slice() : [],
      tags: Array.isArray(item.tags) ? item.tags.slice() : [],
      recommend: Number.isFinite(Number(item.recommend)) ? Math.trunc(Number(item.recommend)) : 0,
      image: String(item.image ?? '').trim(),
    };
  }

  function showCommitError(message, code = '') {
    state.commitError = { message, code };
    renderCommitError();
  }
  function clearCommitError() {
    if (!state.commitError) return;
    state.commitError = null;
    renderCommitError();
  }
  function renderCommitError() {
    const region = step2Ui?.commitErrorRegion;
    if (!region) return;
    const ce = state.commitError;
    if (!ce) { region.hidden = true; mount(region); return; }
    region.hidden = false;
    const actions = [];
    if (ce.code === 'IMPORT_ALREADY_COMMITTED') {
      actions.push(h('button', {
        class: 'btn btn-secondary btn-sm', type: 'button',
        on: { click: () => showHistory() },
      }, icon('history', 14), '刷新导入记录'));
    }
    if (ce.code === 'IMPORT_BATCH_NOT_FOUND') {
      actions.push(h('button', { class: 'btn btn-secondary btn-sm', type: 'button', on: { click: () => goStep1() } }, icon('chevronLeft', 14), '返回重新选择'));
    }
    mount(region, h('div', { class: 'notice is-red imp-commit-error-inner' }, icon('alert', 16),
      h('div', { class: 'imp-inline-notice-body' },
        h('strong', null, '导入没有完成'),
        h('div', { class: 'imp-inline-notice-text' }, ce.message),
        actions.length ? h('div', { class: 'imp-notice-actions' }, actions) : null)));
  }

  async function runCommit() {
    if (state.committing || !state.plan) return;
    const ui = step2Ui;
    let included = state.items.filter((item) => item.included);
    if (!included.length) {
      showCommitError('请至少勾选一篇要导入的文章。');
      return;
    }
    // 字段有问题的条目「禁用该条导入」：自动取消勾选并跳过，其余有效条目仍可继续提交。
    const blocking = included.filter(hasBlocking);
    if (blocking.length) {
      for (const item of blocking) {
        item._touched = true;
        item.included = false;
        applyItemValidation(item);
        updateItemCard(item);
      }
      recalcStep2();
      toast(`已跳过 ${blocking.length} 篇有字段问题的文章，修正后可重新勾选导入。`, { type: 'warning' });
      announce(`已跳过 ${blocking.length} 篇有字段问题的文章。`);
    }
    included = state.items.filter(effectiveIncluded);
    if (!included.length) {
      showCommitError('勾选的条目都有字段问题，请先修正标红的字段后再提交。');
      focusFirstInvalid(blocking[0]);
      return;
    }
    const overwrites = included.filter((item) => item.conflict === 'overwrite');
    if (overwrites.length) {
      const ok = await confirmDialog({
        title: '确认覆盖同 ID 的内容？',
        message: [
          `有 ${overwrites.length} 篇文章选择了「覆盖同 ID」策略：`,
          ...overwrites.map((item) => `《${item.title || item.fileName || '未命名'}》 → ${item.id}`),
          '旧文件会先备份到 data/trash/imports/…，但仍是替换操作，请确认。',
        ],
        confirmText: `确认覆盖并导入 ${included.length} 篇`,
        cancelText: '再检查一下',
        tone: 'warning',
        iconName: 'alert',
      });
      if (!ok) return;
    }
    clearCommitError();
    state.committing = true;
    const btn = ui?.commitBtn;
    if (btn) {
      btn.disabled = true;
      btn.classList.add('is-busy');
      btn.setAttribute('aria-busy', 'true');
      mount(btn, spinner('sm', '正在导入'), `正在导入 ${included.length} 篇…`);
    }
    if (ui?.root) {
      ui.root.setAttribute('aria-busy', 'true');
      try { ui.root.inert = true; } catch { /* noop */ }
    }
    announce(`正在导入 ${included.length} 篇文章…`);

    const payload = {
      batchId: state.plan.batchId,
      options: currentOptions(),
      items: state.items.map(toDecision),
    };
    try {
      const result = await api.commitImport(payload);
      if (disposed) return;
      state.committing = false;
      state.result = result && typeof result === 'object' ? result : {};
      state.step = 3;
      state.plan = null;
      state.items = [];
      state.expanded.clear();
      previewCache.clear();
      state.commitError = null;
      renderStep();
      window.scrollTo({ top: 0, behavior: 'smooth' });
      announce(`导入完成：成功 ${Number(state.result.imported) || 0} 篇，跳过 ${Number(state.result.skipped) || 0} 篇，失败 ${Number(state.result.failed) || 0} 篇。`);
      try { refreshPending(); } catch { /* 忽略 */ }
      await loadHistory({ force: true });
    } catch (err) {
      if (disposed) return;
      state.committing = false;
      if (ui?.root) {
        ui.root.removeAttribute('aria-busy');
        try { ui.root.inert = false; } catch { /* noop */ }
      }
      const code = err?.code || '';
      const message = err?.message || '导入失败，请稍后重试。';
      showCommitError(message, code);
      if (code === 'IMPORT_ALREADY_COMMITTED' || err?.status === 409) {
        toast('该批次已经导入完成，可查看导入记录。', { type: 'warning' });
        loadHistory({ force: true });
      } else if (code === 'IMPORT_BATCH_NOT_FOUND' || err?.status === 404) {
        toast('暂存批次已失效，请返回重新选择文件并重新分析。', { type: 'error' });
      } else {
        toast(message, { type: 'error' });
      }
      recalcStep2();
    }
  }

  async function restartFromStep2() {
    if (state.committing) return;
    const ok = await confirmDialog({
      title: '重新开始导入？',
      message: ['当前的分析结果、已修改的字段与已选文件都会被清空，暂存批次也会被丢弃（不会写入任何文章）。'],
      confirmText: '重新开始',
      cancelText: '继续检查',
      tone: 'warning',
      iconName: 'undo',
    });
    if (!ok) return;
    resetAll({ discard: true });
  }

  /* ================================================================ */
  /* Step 3 — 完成                                                     */
  /* ================================================================ */

  function renderOutcome(o) {
    const meta = OUTCOME_META[o.status] || { label: o.status || '未知状态', tone: 'neutral' };
    const importedStatus = ['imported', 'renamed', 'overwritten'].includes(o.status);
    const editHref = o.editUrl || (importedStatus && o.id
      ? (o.target === 'library' ? `/admin/articles/edit?key=${encodeURIComponent(o.id)}` : `/admin/drafts/edit?key=${encodeURIComponent(o.id)}`)
      : null);
    const editLabel = o.target === 'library' ? '编辑文章' : '打开草稿';
    const warnings = Array.isArray(o.warnings) ? o.warnings.filter(Boolean) : [];
    const images = Array.isArray(o.images) ? o.images : [];
    return h('article', { class: `imp-outcome is-${o.status || 'unknown'}` },
      h('div', { class: 'imp-outcome-head' },
        badge(meta.label, meta.tone, { dot: true }),
        h('h3', { class: 'imp-outcome-title' }, o.title || '（无标题）'),
        o.fileName ? h('span', { class: 'imp-outcome-file', attrs: { title: o.fileName } }, icon('fileText', 12), o.fileName) : null),
      h('p', { class: 'imp-outcome-id' }, icon('folder', 13), h('span', { class: 'mono' }, o.id || '—')),
      o.message ? h('p', { class: 'imp-outcome-msg' }, o.message) : null,
      (editHref || o.publicUrl || (o.target === 'library' && importedStatus))
        ? h('div', { class: 'imp-outcome-actions' },
          editHref ? h('a', { class: 'btn btn-secondary btn-sm', href: editHref }, icon('edit', 14), editLabel) : null,
          o.target === 'library' && importedStatus
            ? h('a', { class: 'btn btn-ghost btn-sm', href: '/admin/publish' }, icon('publish', 14), '去发布中心')
            : null,
          o.publicUrl
            ? h('a', { class: 'btn btn-ghost btn-sm', href: o.publicUrl, target: '_blank', rel: 'noopener noreferrer', attrs: { 'data-native': 'true' } }, icon('external', 14), '查看线上')
            : null)
        : null,
      warnings.length
        ? h('details', { class: 'imp-outcome-warnings' },
          h('summary', null, icon('alert', 13), ` ${warnings.length} 条提示`),
          h('ul', { class: 'imp-notice-list' }, warnings.map((w) => h('li', null, w))))
        : null,
      images.length ? h('p', { class: 'imp-outcome-images hint-inline' }, icon('image', 12), ` 涉及 ${images.length} 张图片`) : null);
  }

  function renderStep3() {
    const r = state.result || {};
    const outcomes = Array.isArray(r.outcomes) ? r.outcomes : [];
    const fallback = { imported: 0, created: 0, renamed: 0, overwritten: 0, skipped: 0, failed: 0 };
    for (const o of outcomes) {
      if (o.status === 'imported') fallback.created += 1;
      else if (o.status === 'renamed') fallback.renamed += 1;
      else if (o.status === 'overwritten') fallback.overwritten += 1;
      else if (o.status === 'skipped') fallback.skipped += 1;
      else if (o.status === 'failed') fallback.failed += 1;
    }
    fallback.imported = fallback.created + fallback.renamed + fallback.overwritten;
    const num = (value, fallbackValue) => (Number.isFinite(Number(value)) ? Number(value) : fallbackValue);
    const imported = num(r.imported, fallback.imported);
    const created = num(r.created, fallback.created);
    const renamed = num(r.renamed, fallback.renamed);
    const overwritten = num(r.overwritten, fallback.overwritten);
    const skipped = num(r.skipped, fallback.skipped);
    const failed = num(r.failed, fallback.failed);
    const imagesUploaded = num(r.imagesUploaded, 0);
    const total = num(r.total, outcomes.length);
    const batchWarnings = Array.isArray(r.warnings) ? r.warnings.filter(Boolean) : [];
    const hasLibrary = outcomes.some((o) => o.target === 'library');

    const hero = h('section', { class: `card imp-result-hero${failed ? ' has-failures' : ''}`, attrs: { 'aria-labelledby': 'imp-result-title' } },
      h('div', { class: 'imp-result-main' },
        h('span', { class: `imp-result-mark${failed ? ' is-warn' : ''}`, attrs: { 'aria-hidden': 'true' } }, icon(failed ? 'alert' : 'check', 30)),
        h('div', { class: 'imp-result-copy' },
          h('p', { class: 'imp-result-eyebrow' }, 'Import Complete · 导入完成'),
          h('h2', { class: 'imp-result-title imp-step-heading', attrs: { id: 'imp-result-title', tabindex: '-1' } },
            failed ? `导入完成，其中 ${failed} 篇未成功` : (imported ? `成功导入 ${imported} 篇文章` : '本次导入已处理完成')),
          h('p', { class: 'imp-result-desc' }, `批次 ${r.batchId || '—'} · ${formatDateTime(r.finishedAt)} · 共处理 ${total} 篇`))),
      h('div', { class: 'imp-result-stats' },
        h('div', { class: 'imp-result-stat is-primary' },
          h('span', { class: 'imp-result-stat-label' }, '成功导入'),
          h('strong', { class: 'imp-result-stat-value' }, String(imported)),
          h('span', { class: 'imp-result-stat-note' }, `新增 ${created} · 改名 ${renamed} · 覆盖 ${overwritten}`)),
        h('div', { class: 'imp-result-stat' },
          h('span', { class: 'imp-result-stat-label' }, '跳过'),
          h('strong', { class: 'imp-result-stat-value' }, String(skipped)),
          h('span', { class: 'imp-result-stat-note' }, skipped ? '按冲突策略跳过' : '没有跳过条目')),
        h('div', { class: `imp-result-stat${failed ? ' is-red' : ''}` },
          h('span', { class: 'imp-result-stat-label' }, '失败'),
          h('strong', { class: 'imp-result-stat-value' }, String(failed)),
          h('span', { class: 'imp-result-stat-note' }, failed ? '可查看下方原因' : '全部成功')),
        h('div', { class: 'imp-result-stat' },
          h('span', { class: 'imp-result-stat-label' }, '图片转存'),
          h('strong', { class: 'imp-result-stat-value' }, String(imagesUploaded)),
          h('span', { class: 'imp-result-stat-note' }, '张图片写入图床'))));

    const libraryNotice = hasLibrary
      ? h('div', { class: 'notice is-amber imp-result-notice' }, icon('info', 16),
        h('span', null, '已写入文章库的条目仍需到 ', h('a', { class: 'link-btn', href: '/admin/publish' }, '发布中心'), ' 正式发布才会更新线上。'))
      : null;

    const warningsNotice = batchWarnings.length
      ? h('div', { class: 'notice is-amber imp-result-notice' }, icon('alert', 16),
        h('div', { class: 'imp-inline-notice-body' }, h('strong', null, '批次提示'),
          h('ul', { class: 'imp-notice-list' }, batchWarnings.map((w) => h('li', null, w)))))
      : null;

    const outcomesSection = h('section', { class: 'imp-outcomes', attrs: { 'aria-labelledby': 'imp-outcomes-title' } },
      h('div', { class: 'imp-section-head' },
        h('h2', { class: 'imp-section-title', attrs: { id: 'imp-outcomes-title' } }, icon('layers', 17), '逐条结果', h('span', { class: 'imp-section-count' }, String(outcomes.length))),
        h('p', { class: 'imp-section-desc' }, '失败的条目不会影响其他条目；可以到草稿箱或文章库继续编辑。')),
      outcomes.length
        ? h('div', { class: 'imp-outcome-list' }, outcomes.map((o) => renderOutcome(o)))
        : h('div', { class: 'card' }, h('div', { class: 'card-body' },
          emptyState({ iconName: 'inbox', title: '没有逐条结果', description: '服务端没有返回本轮导入的条目结果，可以查看导入历史确认。', compact: true }))));

    const actions = h('div', { class: 'imp-result-actions' },
      h('button', { class: 'btn btn-primary btn-lg', type: 'button', on: { click: () => resetAll({ discard: false }) } }, icon('undo', 17), '再导入一批'),
      h('a', { class: 'btn btn-secondary btn-lg', href: '/admin/drafts' }, icon('drafts', 16), '去草稿箱'),
      h('a', { class: 'btn btn-secondary btn-lg', href: '/admin/publish' }, icon('publish', 16), '去发布中心'),
      h('a', { class: 'btn btn-ghost btn-lg', href: '/admin/articles' }, icon('article', 16), '查看文章库'));

    return h('div', { class: 'imp-step3' }, hero, libraryNotice, warningsNotice, actions, outcomesSection);
  }

  /* ================================================================ */
  /* 预览：防抖 400ms / AbortController / 缓存 / 折叠不请求               */
  /* ================================================================ */

  function previewContent(item) {
    return String(item.previewBody ?? item.body ?? '');
  }

  function setPreviewIdle(refs) {
    if (!refs) return;
    refs.previewBody.classList.remove('is-loading');
    refs.previewBody.removeAttribute('aria-busy');
    mount(refs.previewBody, h('p', { class: 'preview-placeholder imp-preview-placeholder' }, '展开后自动加载正文预览。'));
    refs.previewStatus.className = 'imp-preview-state';
    mount(refs.previewStatus, '展开后加载预览');
  }

  function setPreviewLoading(refs) {
    if (!refs) return;
    refs.previewBody.classList.add('is-loading');
    refs.previewBody.setAttribute('aria-busy', 'true');
    mount(refs.previewBody, h('div', { class: 'imp-preview-loading', attrs: { role: 'status' } },
      spinner('sm', '正在生成预览'), h('span', null, '正在生成正文预览…')));
    refs.previewStatus.className = 'imp-preview-state is-loading';
    mount(refs.previewStatus, spinner('xs'), '正在渲染…');
  }

  function renderPreviewHtml(refs, html) {
    if (!refs) return;
    refs.previewBody.classList.remove('is-loading');
    refs.previewBody.removeAttribute('aria-busy');
    // 仅此处使用 innerHTML：内容来自服务端清理后的 api.previewMarkdown 响应。
    refs.previewBody.innerHTML = typeof html === 'string' ? html : '';
    if (!refs.previewBody.innerHTML.trim()) {
      mount(refs.previewBody, h('p', { class: 'preview-placeholder imp-preview-placeholder' }, '正文为空，暂无预览内容。'));
    }
    refs.previewStatus.className = 'imp-preview-state is-ok';
    mount(refs.previewStatus, icon('check', 12), '预览已更新');
  }

  function renderPreviewError(refs, message, onRetry) {
    if (!refs) return;
    refs.previewBody.classList.remove('is-loading');
    refs.previewBody.removeAttribute('aria-busy');
    mount(refs.previewBody, h('div', { class: 'imp-preview-error', attrs: { role: 'alert' } },
      icon('alert', 18),
      h('div', { class: 'imp-preview-error-copy' },
        h('strong', null, '预览生成失败'),
        h('p', null, message || '预览服务暂时不可用，请稍后重试。')),
      h('button', { class: 'btn btn-secondary btn-sm', type: 'button', on: { click: onRetry } }, icon('refresh', 13), '重试')));
    refs.previewStatus.className = 'imp-preview-state is-error';
    mount(refs.previewStatus, icon('alert', 12), '预览失败');
  }

  function cancelPreviewTask(sourceId, { keepState = false } = {}) {
    const task = previewTasks.get(sourceId);
    if (task) {
      if (task.timer) { clearTimeout(task.timer); task.timer = null; }
      if (task.controller) { try { task.controller.abort(); } catch { /* noop */ } task.controller = null; }
      task.seq += 1;
      previewTasks.delete(sourceId);
    }
    if (!keepState) {
      const refs = step2Ui?.cards.get(sourceId);
      if (refs) setPreviewIdle(refs);
    }
  }

  function clearPreviewTasks() {
    for (const sourceId of Array.from(previewTasks.keys())) cancelPreviewTask(sourceId, { keepState: true });
    previewTasks.clear();
  }

  function schedulePreview(item, { immediate = false } = {}) {
    if (disposed) return;
    const refs = step2Ui?.cards.get(item.sourceId);
    if (!refs) return;
    const content = previewContent(item);
    const cacheKey = simpleHash(content);
    const cached = previewCache.get(item.sourceId);
    cancelPreviewTask(item.sourceId, { keepState: true });
    if (cached && cached.key === cacheKey) {
      renderPreviewHtml(refs, cached.html);
      return;
    }
    setPreviewLoading(refs);
    const task = { timer: null, controller: null, seq: 0 };
    previewTasks.set(item.sourceId, task);
    const run = async () => {
      task.timer = null;
      if (disposed || previewTasks.get(item.sourceId) !== task) return;
      const controller = new AbortController();
      task.controller = controller;
      const seq = ++task.seq;
      try {
        const res = await api.previewMarkdown(content, controller.signal);
        if (disposed || task.seq !== seq || previewTasks.get(item.sourceId) !== task) return;
        if (!state.expanded.has(item.sourceId)) return;
        const html = typeof res?.html === 'string' ? res.html : '';
        previewCache.set(item.sourceId, { key: cacheKey, html });
        const liveRefs = step2Ui?.cards.get(item.sourceId);
        if (liveRefs) renderPreviewHtml(liveRefs, html);
      } catch (err) {
        if (err?.name === 'AbortError') return;
        if (disposed || task.seq !== seq || previewTasks.get(item.sourceId) !== task) return;
        if (!state.expanded.has(item.sourceId)) return;
        const liveRefs = step2Ui?.cards.get(item.sourceId);
        if (liveRefs) renderPreviewError(liveRefs, err?.message || '预览生成失败，请稍后重试。', () => schedulePreview(item, { immediate: true }));
      } finally {
        if (task.controller === controller) task.controller = null;
      }
    };
    if (immediate) run();
    else task.timer = setTimeout(run, 400);
  }

  /* ================================================================ */
  /* 步骤切换与重置                                                    */
  /* ================================================================ */

  function goStep1() {
    if (state.committing) return;
    state.step = 1;
    state.analyzing = false;
    state.commitError = null;
    clearPreviewTasks();
    renderStep();
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  function continueReview() {
    if (state.analyzing || state.committing) return;
    if (!state.plan || !state.items.length) return;
    state.step = 2;
    renderStep();
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }

  function resetAll({ discard = true } = {}) {
    const batchId = state.plan?.batchId;
    if (discard && batchId) {
      try { api.discardImport(batchId).catch(() => {}); } catch { /* 忽略：服务端 12h 后自动清理 */ }
    }
    clearPreviewTasks();
    state.step = 1;
    state.files = [];
    state.pasteText = '';
    state.sourceTab = 'files';
    state.plan = null;
    state.planStale = false;
    state.items = [];
    state.expanded.clear();
    previewCache.clear();
    state.result = null;
    state.analyzing = false;
    state.committing = false;
    state.analyzeError = '';
    state.analyzeErrorCode = '';
    state.commitError = null;
    state.options = { ...DEFAULT_OPTIONS };
    if (analyzeAbort) { try { analyzeAbort.abort(); } catch { /* noop */ } analyzeAbort = null; }
    analyzeSeq += 1;
    renderStep();
    window.scrollTo({ top: 0, behavior: 'smooth' });
    announce('已重置，可以开始导入新的一批文件。');
  }

  /* ================================================================ */
  /* 导入历史                                                          */
  /* ================================================================ */

  function renderHistoryEntry(result, index = 0) {
    const outcomes = Array.isArray(result?.outcomes) ? result.outcomes : [];
    const imported = Number(result?.imported) || 0;
    const skipped = Number(result?.skipped) || 0;
    const failed = Number(result?.failed) || 0;
    const images = Number(result?.imagesUploaded) || 0;
    const targets = { draft: 0, library: 0 };
    for (const o of outcomes) { if (targets[o.target] !== undefined) targets[o.target] += 1; }
    let targetSummary = '';
    if (targets.draft || targets.library) {
      targetSummary = [targets.draft ? `草稿箱 ${targets.draft} 篇` : '', targets.library ? `文章库 ${targets.library} 篇` : ''].filter(Boolean).join(' · ');
    } else {
      targetSummary = targetLabel(result?.options?.target);
    }
    return h('details', { class: 'card imp-history-entry', open: index === 0 },
      h('summary', { class: 'imp-history-summary' },
        h('span', { class: 'imp-history-time' }, icon('clock', 14), formatDateTime(result?.finishedAt)),
        h('span', { class: 'imp-history-counts' },
          badge(`成功 ${imported}`, imported ? 'green' : 'neutral'),
          skipped ? badge(`跳过 ${skipped}`, 'neutral') : null,
          failed ? badge(`失败 ${failed}`, 'red') : null),
        h('span', { class: 'imp-history-target' }, targetSummary, images ? ` · 图片 ${images} 张` : ''),
        h('span', { class: 'imp-history-chev', attrs: { 'aria-hidden': 'true' } }, icon('chevronDown', 15))),
      h('div', { class: 'imp-history-body' },
        outcomes.length
          ? h('ul', { class: 'imp-history-outcomes' }, outcomes.map((o) => {
            const meta = OUTCOME_META[o.status] || { label: o.status || '未知状态', tone: 'neutral' };
            return h('li', { class: 'imp-history-outcome' },
              badge(meta.label, meta.tone, { dot: true }),
              h('span', { class: 'imp-history-outcome-title' }, o.title || '（无标题）'),
              h('span', { class: 'imp-history-outcome-id mono', attrs: { title: o.id || '' } }, o.id || '—'),
              o.editUrl ? h('a', { class: 'link-btn', href: o.editUrl }, o.target === 'library' ? '编辑文章' : '打开草稿') : null,
              o.message ? h('span', { class: 'imp-history-outcome-msg' }, o.message) : null);
          }))
          : h('p', { class: 'imp-muted-note' }, '这次批次的报告里没有逐条结果。'),
        h('div', { class: 'imp-history-links' },
          h('a', { class: 'link-btn', href: '/admin/drafts' }, '去草稿箱', icon('arrowRight', 13)),
          h('a', { class: 'link-btn', href: '/admin/publish' }, '去发布中心', icon('arrowRight', 13)))));
  }

  function renderHistoryRegion() {
    if (!historyRegion) return;
    if (state.history === null) {
      if (historyLoading || historyRefreshing) {
        historyRegion.hidden = false;
        mount(historyRegion, h('div', { class: 'card imp-history-loading', attrs: { 'aria-busy': 'true' } },
          h('div', { class: 'loading-block' }, spinner('sm', '正在读取导入记录'), h('span', null, '正在读取导入记录…'))));
      } else {
        historyRegion.hidden = true;
        mount(historyRegion);
      }
      return;
    }
    const list = Array.isArray(state.history) ? state.history.slice(0, 5) : [];
    historyRegion.hidden = false;
    const header = h('div', { class: 'imp-history-head' },
      h('div', { class: 'imp-history-headcopy' },
        h('h2', { class: 'imp-section-title', attrs: { id: 'imp-history-title' } }, icon('history', 18), '最近导入'),
        h('p', { class: 'imp-section-desc' }, '确认过的导入会留下报告；这里展示最近 5 条记录。')),
      h('button', {
        class: 'btn btn-secondary btn-sm', type: 'button', disabled: historyRefreshing,
        attrs: { 'aria-label': '刷新导入历史' },
        on: { click: () => loadHistory({ force: true }) },
      }, historyRefreshing ? spinner('xs', '正在刷新') : icon('refresh', 14), historyRefreshing ? '刷新中…' : '刷新'));
    const body = list.length
      ? h('div', { class: 'imp-history-list' }, list.map((r, i) => renderHistoryEntry(r, i)))
      : h('div', { class: 'card imp-history-empty' }, emptyState({
        iconName: 'history', title: '还没有导入记录',
        description: '完成第一次导入后，这份报告会保存在这里，方便回看导入结果。', compact: true,
      }));
    const more = state.history.length > 5
      ? h('p', { class: 'imp-history-more hint-inline' }, `还有 ${state.history.length - 5} 条更早的记录未展示。`)
      : null;
    mount(historyRegion, header, body, more);
  }

  async function loadHistory({ force = false } = {}) {
    if (disposed) return;
    if (!force && (state.history !== null || historyLoading)) { renderHistoryRegion(); return; }
    const seq = ++historySeq;
    historyLoading = true;
    historyRefreshing = state.history !== null;
    renderHistoryRegion();
    try {
      const res = await api.getImportHistory(10);
      if (disposed || seq !== historySeq) return;
      state.history = Array.isArray(res?.items) ? res.items : [];
      state.historyError = false;
    } catch (err) {
      if (disposed || seq !== historySeq) return;
      // 静默降级：不弹错误提示；首次失败时整个历史区域保持隐藏，已有数据则保留旧值。
      state.historyError = true;
    } finally {
      if (!disposed && seq === historySeq) {
        historyLoading = false;
        historyRefreshing = false;
        renderHistoryRegion();
      }
    }
  }

  async function showHistory() {
    try { await loadHistory({ force: true }); } catch { /* 静默降级 */ }
    if (disposed) return;
    try { historyRegion.scrollIntoView({ behavior: 'smooth', block: 'start' }); } catch { /* noop */ }
  }

  /* ================================================================ */
  /* 总渲染                                                            */
  /* ================================================================ */

  function renderStep() {
    if (disposed) return;
    clearPreviewTasks();
    step2Ui = null;
    renderStepBar();
    if (state.step === 1) mount(stepRegion, renderStep1());
    else if (state.step === 2) mount(stepRegion, renderStep2());
    else mount(stepRegion, renderStep3());
    renderHistoryRegion();
    requestAnimationFrame(() => {
      if (disposed) return;
      const heading = stepRegion.querySelector('.imp-step-heading');
      if (heading) { try { heading.focus({ preventScroll: true }); } catch { /* noop */ } }
    });
  }

  mount(contentEl(), page);
  renderStep();
  loadHistory();

  return () => {
    disposed = true;
    analyzeSeq += 1;
    historySeq += 1;
    if (analyzeAbort) { try { analyzeAbort.abort(); } catch { /* noop */ } analyzeAbort = null; }
    clearPreviewTasks();
    previewCache.clear();
    step2Ui = null;
  };
}
