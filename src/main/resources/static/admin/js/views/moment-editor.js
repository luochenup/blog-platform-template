/**
 * views/moment-editor.js — 新建 / 编辑说说（生活手记）
 * 路由：
 *   /admin/moments/new              新建（保存时 POST /api/moments）
 *   /admin/moments/edit?key=<id>    编辑（PUT /api/moments/{id}）
 *
 * 数据直接写入博客工作区 content/novel/<id>.md。保存后需到发布中心正式发布才会上线。
 */
import * as api from '../api.js';
import {
  h, icon, mount, toast, badge, confirmDialog, openDialog, dialogHeader, debounce,
  formatDateTime, emptyState, errorState, withButtonBusy, truncate,
} from '../ui.js';
import { replaceUrl, navigate, setLeaveGuard } from '../router.js';
import { contentEl, updateShell } from '../shell.js';
import { refreshPending } from '../pending.js';
import { openImagePicker } from '../image-picker.js';

function pad2(n) { return String(n).padStart(2, '0'); }
function nowDateTimeString() {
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
function fromInputDateTime(value) {
  if (!value) return '';
  const m = String(value).match(/^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/);
  return m ? `${m[1]}-${m[2]}-${m[3]} ${m[4]}:${m[5]}:00` : value;
}

function deriveImagePath(url) {
  const value = String(url || '').trim();
  if (!value || /^(?:data:|blob:|\/api\/)/i.test(value)) return '';
  try {
    const parsed = new URL(value, window.location.origin);
    const marker = '/images/';
    const index = parsed.pathname.indexOf(marker);
    if (index < 0) return '';
    let path = parsed.pathname.slice(index + marker.length).replace(/^\/+/, '');
    try { path = decodeURIComponent(path); } catch { /* keep the encoded path */ }
    return path;
  } catch {
    return '';
  }
}

/**
 * 图床公网地址在托管平台完成部署前可能短暂返回 404。编辑页若已有本地文件，
 * 先用同源 raw 接口加载；只有本地读取失败时才回退到公网 URL。
 */
function createPreviewImage({ url, path, alt, onError }) {
  const publicUrl = String(url || '').trim();
  const localPath = String(path || deriveImagePath(publicUrl)).trim();
  const localUrl = localPath ? api.rawImageUrl(localPath) : '';
  let fallbackTried = !localUrl;
  const img = h('img', { src: localUrl || publicUrl, alt, decoding: 'async' });
  img.addEventListener('error', () => {
    if (!fallbackTried) {
      fallbackTried = true;
      img.src = publicUrl;
      return;
    }
    onError();
  });
  return img;
}

/** 极简标签输入：回车/逗号添加，退格删除。values 回调可直接读写。 */
function createTagField({ initial = [], suggestions = [], max = 16 } = {}) {
  let values = [...initial];
  let composing = false;
  const input = h('input', {
    type: 'text', id: 'moment-tags-input', placeholder: '输入标签后回车…',
    autocomplete: 'off', spellcheck: 'false', attrs: { 'aria-label': '说说标签' },
  });
  const wrap = h('div', { class: 'chips-input' });
  const sugWrap = h('div', { class: 'suggest-list' });
  const errorEl = h('p', { class: 'field-error' });
  let onChange = null;
  const emit = () => { if (onChange) onChange([...values]); };
  function add(raw) {
    const v = String(raw || '').trim().replace(/^#/, '');
    if (!v) return false;
    if (v.length > 30) { errorEl.textContent = '单个标签请控制在 30 字以内'; return false; }
    if (values.includes(v)) { input.value = ''; return false; }
    if (values.length >= max) { errorEl.textContent = `最多添加 ${max} 个标签`; return false; }
    errorEl.textContent = '';
    values.push(v);
    input.value = '';
    render();
    emit();
    return true;
  }
  function remove(v) { values = values.filter((x) => x !== v); render(); emit(); }
  function openCustomDialog() {
    let added = false;
    const customInput = h('input', {
      class: 'input', id: 'custom-moment-tag-input', type: 'text', maxlength: '30',
      placeholder: '输入自定义标签…',
      attrs: { 'aria-label': '自定义标签', autocomplete: 'off', spellcheck: 'false' },
    });
    const dialogError = h('p', { class: 'field-error' });
    const cancelBtn = h('button', { class: 'btn btn-secondary', type: 'button' }, '取消');
    const addBtn = h('button', { class: 'btn btn-primary', type: 'submit' }, icon('plus', 14), '添加标签');
    const form = h('form', { class: 'custom-taxonomy-form', attrs: { novalidate: 'true' } },
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'custom-moment-tag-input' } }, '自定义标签'),
        customInput,
        h('p', { class: 'field-hint' }, `输入新的标签名称后回车，最多 ${max} 个。`),
        dialogError),
      h('div', { class: 'dialog-actions' }, cancelBtn, addBtn));
    const { body, close, dialog, titleId } = openDialog({
      className: 'dialog-sm',
      closeOnBackdrop: false,
      initialFocus: customInput,
    });
    dialog.setAttribute('aria-labelledby', titleId);
    mount(body, dialogHeader('添加自定义标签', {
      subtitle: '也可以直接在输入框中输入后回车添加。',
      iconName: 'hash',
    }), form);
    customInput.addEventListener('input', () => { dialogError.textContent = ''; });
    const submit = () => {
      const raw = customInput.value.trim().replace(/^#/, '');
      if (!raw) { dialogError.textContent = '请输入标签名称'; customInput.focus(); return; }
      if (raw.length > 30) { dialogError.textContent = '单个标签请控制在 30 字以内'; return; }
      if (values.includes(raw)) { dialogError.textContent = `「${raw}」已经添加过了`; customInput.select(); return; }
      if (values.length >= max) { dialogError.textContent = `最多添加 ${max} 个标签`; return; }
      added = true;
      close();
      if (add(raw)) input.focus();
    };
    form.addEventListener('submit', (e) => { e.preventDefault(); submit(); });
    cancelBtn.addEventListener('click', () => { if (!added) close(); });
  }
  function render() {
    const chips = values.map((v) => h('span', { class: 'chip is-tag' },
      h('span', null, `# ${v}`),
      h('button', { type: 'button', attrs: { 'aria-label': `移除 ${v}`, tabindex: '-1' }, on: { click: () => remove(v) } }, icon('x', 11))));
    wrap.replaceChildren(...chips, input);
    renderSuggestions();
  }
  function renderSuggestions() {
    const rest = suggestions.filter((s) => !values.includes(s)).slice(0, 8);
    const customChip = h('button', {
      class: 'suggest-chip is-custom', type: 'button',
      attrs: { 'aria-label': '添加自定义标签' },
      on: { click: () => openCustomDialog() },
    }, '+ 自定义');
    sugWrap.replaceChildren(...rest.map((s) => h('button', {
      class: 'suggest-chip', type: 'button', attrs: { 'aria-label': `添加标签 ${s}` },
      on: { click: () => add(s) },
    }, `+ ${s}`)), customChip);
  }
  input.addEventListener('compositionstart', () => { composing = true; });
  input.addEventListener('compositionend', () => { composing = false; });
  input.addEventListener('keydown', (e) => {
    if (e.isComposing || e.keyCode === 229 || composing) return;
    if (e.key === 'Enter' || e.key === ',' || e.key === '，') {
      if (input.value.trim()) { e.preventDefault(); add(input.value); }
    } else if (e.key === 'Backspace' && !input.value && values.length) {
      remove(values[values.length - 1]);
    }
  });
  input.addEventListener('blur', () => { if (input.value.trim()) add(input.value); });
  wrap.addEventListener('click', (e) => { if (e.target === wrap) input.focus(); });
  render();
  return {
    el: wrap, suggestionsEl: sugWrap, errorEl, input,
    getValues: () => [...values],
    setValues: (next) => { values = [...next]; render(); },
    onChange: (fn) => { onChange = fn; },
  };
}

export async function renderMomentEditor(ctx) {
  const container = contentEl();
  const isNew = ctx.mode === 'new';
  const key = (ctx.query.key || '').trim();
  let currentId = key;
  let existing = null;
  let disposed = false;
  let saving = false;
  let dirty = false;
  let savedSnapshot = '';
  let initialSnapshot = '';

  if (!isNew && !key) {
    mount(container, errorState('缺少说说标识（key 参数），无法打开编辑。', () => navigate('/admin/moments')));
    return () => {};
  }

  mount(container, h('div', { class: 'editor-loading' },
    h('div', { style: { display: 'grid', gap: '10px', marginBottom: '18px' } },
      h('span', { class: 'skeleton-line', style: { width: '120px', height: '10px' } }),
      h('span', { class: 'skeleton-line', style: { width: '46%', height: '34px' } }),
      h('span', { class: 'skeleton-line', style: { width: '320px', height: '12px' } })),
    h('div', { class: 'card skeleton-card' }, h('span', { class: 'skeleton-line', style: { width: '100%', height: '280px' } }))));

  let tagsHint = [];
  try {
    const jobs = [api.getMoments({ page: 1, size: 1 }).catch(() => null)];
    if (!isNew) jobs.push(api.getMoment(key));
    const [listRes, moment] = await Promise.all(jobs);
    if (listRes && Array.isArray(listRes.tags)) tagsHint = listRes.tags;
    if (!isNew) existing = moment;
    if (disposed) return () => {};
  } catch (err) {
    mount(container, errorState(err?.message || '说说加载失败。', () => ctx.reload()));
    return () => {};
  }

  const state = {
    title: existing?.title || '',
    content: existing?.content || '',
    description: existing?.description || '',
    date: existing?.date || nowDateTimeString(),
    mood: existing?.mood || '',
    weather: existing?.weather || '',
    location: existing?.location || '',
    tags: Array.isArray(existing?.tags) ? existing.tags : [],
    image: existing?.image || '',
    video: Array.isArray(existing?.video) ? existing.video : [],
    videoPosters: Array.isArray(existing?.videoPosters) ? existing.videoPosters : [],
  };
  let imagePath = deriveImagePath(state.image);

  const snapshot = () => JSON.stringify({ ...state, date: toInputDateTime(state.date) });
  initialSnapshot = snapshot();
  savedSnapshot = initialSnapshot;

  /* ---------- 顶部 ---------- */
  const titleInput = h('input', {
    class: 'input moment-title-input', id: 'moment-title', type: 'text', value: state.title,
    placeholder: '标题（可选）', maxlength: '80', autocomplete: 'off',
    attrs: { 'aria-label': '说说标题（可选）' },
  });
  titleInput.addEventListener('input', () => { state.title = titleInput.value; markDirty(); });

  const statusLine = h('div', { class: 'editor-status-line' });
  const dirtyDot = h('span', { class: 'dirty-dot is-clean' });
  const saveStateEl = h('span', { class: 'save-state' }, isNew ? '尚未保存' : `上次保存 ${formatDateTime(existing?.updated || existing?.date)}`);
  const backLink = h('a', { class: 'back-link', href: '/admin/moments' }, icon('chevronLeft', 15), '返回说说列表');

  const saveBtn = h('button', { class: 'btn btn-primary', type: 'button' }, icon('save', 16), isNew ? '发布这条说说' : '保存修改');
  const deleteBtn = h('button', { class: 'btn btn-secondary', type: 'button', hidden: isNew }, icon('trash', 15), '删除');

  statusLine.append(dirtyDot, saveStateEl);

  /* ---------- 正文（必填） ---------- */
  const contentInput = h('textarea', {
    class: 'textarea moment-content-input', id: 'moment-content', rows: 6,
    placeholder: '此刻在想什么？写一段近况、随想或路上的见闻……',
    maxlength: '5000', spellcheck: 'false', attrs: { 'aria-label': '说说内容（必填）' },
  });
  contentInput.value = state.content;
  const contentError = h('p', { class: 'field-error', attrs: { id: 'moment-content-error' } });
  const contentCount = h('span', { class: 'moment-count' }, `${state.content.length} / 5000`);
  contentInput.addEventListener('input', () => {
    state.content = contentInput.value;
    contentCount.textContent = `${contentInput.value.length} / 5000`;
    contentError.textContent = '';
    contentInput.removeAttribute('aria-invalid');
    markDirty();
  });

  /* ---------- 日期 ---------- */
  const dateInput = h('input', {
    class: 'input', id: 'moment-date', type: 'datetime-local', value: toInputDateTime(state.date),
    attrs: { 'aria-label': '说说日期与时间' },
  });
  dateInput.addEventListener('input', () => { state.date = fromInputDateTime(dateInput.value); markDirty(); });

  /* ---------- 标签 ---------- */
  const tagField = createTagField({ initial: state.tags, suggestions: tagsHint });
  tagField.onChange((vals) => { state.tags = vals; markDirty(); });

  /* ---------- 图片 ---------- */
  const imageInput = h('input', {
    class: 'input', id: 'moment-image', type: 'text', value: state.image,
    placeholder: 'https://images.example.com/…', autocomplete: 'off', spellcheck: 'false',
    attrs: { 'aria-label': '说说图片 URL' },
  });
  const imagePreview = h('div', { class: 'moment-cover-preview' });
  function renderImagePreview() {
    const url = imageInput.value.trim();
    if (!url) {
      imagePreview.classList.remove('is-filled');
      imagePreview.replaceChildren(h('span', { class: 'cover-empty' }, icon('image', 22), '尚未添加图片'));
      return;
    }
    imagePreview.classList.add('is-filled');
    imagePreview.replaceChildren(createPreviewImage({
      url, path: imagePath, alt: '说说图片预览',
      onError: () => {
        imagePreview.classList.remove('is-filled');
        imagePreview.replaceChildren(h('span', { class: 'cover-empty' }, icon('alert', 20), '图片加载失败，请检查 URL'));
      },
    }));
  }
  imageInput.addEventListener('input', () => {
    state.image = imageInput.value;
    imagePath = deriveImagePath(state.image);
    renderImagePreview();
    markDirty();
  });

  const pickBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('image', 14), '从图床选择');
  pickBtn.addEventListener('click', async () => {
    const url = await openImagePicker({ currentUrl: imageInput.value.trim() || null });
    if (url) {
      imagePath = deriveImagePath(url);
      imageInput.value = url; state.image = url; renderImagePreview(); markDirty();
      toast('已选择说说图片。', { type: 'success', duration: 2200 });
    }
  });
  const uploadFile = h('input', { type: 'file', accept: 'image/jpeg,image/png,image/gif,image/webp,image/avif', hidden: true, attrs: { 'aria-label': '上传说说图片' } });
  const uploadBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('upload', 14), '上传新图');
  uploadBtn.addEventListener('click', () => uploadFile.click());
  uploadFile.addEventListener('change', async () => {
    const file = uploadFile.files && uploadFile.files[0];
    uploadFile.value = '';
    if (!file) return;
    const label = uploadBtn.innerHTML;
    uploadBtn.disabled = true;
    uploadBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('上传中…'));
    try {
      const res = await api.uploadImage(file, 'moments');
      const url = res?.item?.url;
      if (url) {
        imagePath = res?.item?.path || deriveImagePath(url);
        imageInput.value = url; state.image = url; renderImagePreview(); markDirty();
        if (res?.synced === false) {
          toast(`图片已上传，但同步 GitHub 图床失败：${res?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5000 });
        } else {
          toast(res?.duplicate ? '图床已有相同图片，已复用并同步该地址。' : '图片已上传并同步到 GitHub 图床。', { type: 'success' });
        }
        refreshPending();
      }
    } catch (err) {
      toast(err?.message || '上传失败，请稍后重试。', { type: 'error' });
    } finally {
      uploadBtn.disabled = false;
      uploadBtn.innerHTML = label;
    }
  });
  const clearImageBtn = h('button', { class: 'btn btn-ghost btn-sm', type: 'button' }, icon('x', 14), '清除');
  clearImageBtn.addEventListener('click', () => { imagePath = ''; imageInput.value = ''; state.image = ''; renderImagePreview(); markDirty(); });

  /* ---------- 心情 / 天气 / 地点 ---------- */
  const moodInput = h('input', { class: 'input', id: 'moment-mood', type: 'text', value: state.mood, placeholder: '如 平静、兴奋', maxlength: '40', autocomplete: 'off', attrs: { 'aria-label': '心情' } });
  moodInput.addEventListener('input', () => { state.mood = moodInput.value; markDirty(); });
  const weatherInput = h('input', { class: 'input', id: 'moment-weather', type: 'text', value: state.weather, placeholder: '如 晴天', maxlength: '40', autocomplete: 'off', attrs: { 'aria-label': '天气' } });
  weatherInput.addEventListener('input', () => { state.weather = weatherInput.value; markDirty(); });
  const locationInput = h('input', { class: 'input', id: 'moment-location', type: 'text', value: state.location, placeholder: '如 郑州、家里', maxlength: '80', autocomplete: 'off', attrs: { 'aria-label': '地点' } });
  locationInput.addEventListener('input', () => { state.location = locationInput.value; markDirty(); });

  /* ---------- 视频（折叠，可选） ---------- */
  const videoInput = h('textarea', {
    class: 'textarea', id: 'moment-video', rows: 2, spellcheck: 'false',
    placeholder: '一行一个视频地址（可选）', attrs: { 'aria-label': '视频地址，一行一个' },
  });
  videoInput.value = state.video.join('\n');
  const videoPostersInput = h('textarea', {
    class: 'textarea', id: 'moment-video-posters', rows: 2, spellcheck: 'false',
    placeholder: '一行一个视频封面图地址（与视频顺序对应，可选）', attrs: { 'aria-label': '视频封面地址，一行一个' },
  });
  videoPostersInput.value = state.videoPosters.join('\n');
  const lines = (text) => String(text || '').split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
  videoInput.addEventListener('input', () => { state.video = lines(videoInput.value); markDirty(); });
  videoPostersInput.addEventListener('input', () => { state.videoPosters = lines(videoPostersInput.value); markDirty(); });

  const videoDetails = h('details', { class: 'moment-video-details' },
    h('summary', null, icon('play', 14), '视频（可选）'),
    h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'moment-video' } }, '视频地址'), videoInput),
    h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'moment-video-posters' } }, '视频封面'), videoPostersInput));
  if (state.video.length || state.videoPosters.length) videoDetails.open = true;

  /* ---------- 预览卡片 ---------- */
  const previewTitle = h('strong', { class: 'moment-preview-title' });
  const previewContent = h('p', { class: 'moment-preview-content' });
  const previewMeta = h('div', { class: 'moment-preview-meta' });
  const previewImageWrap = h('div', { class: 'moment-preview-image' });
  const previewTags = h('div', { class: 'moment-preview-tags' });
  function renderPreview() {
    previewTitle.textContent = state.title.trim() || '未填写标题';
    previewContent.textContent = state.content.trim() || '这里会显示说说正文…';
    previewContent.classList.toggle('is-empty', !state.content.trim());
    const bits = [];
    if (state.mood.trim()) bits.push(h('span', null, icon('spark', 12), state.mood.trim()));
    if (state.weather.trim()) bits.push(h('span', null, icon('sun', 12), state.weather.trim()));
    if (state.location.trim()) bits.push(h('span', null, icon('pin', 12), state.location.trim()));
    previewMeta.replaceChildren(...bits);
    previewMeta.hidden = bits.length === 0;
    const url = state.image.trim();
    if (url) {
      previewImageWrap.replaceChildren(createPreviewImage({
        url, path: imagePath, alt: '说说图片',
        onError: () => previewImageWrap.replaceChildren(h('span', { class: 'moment-preview-imgfail' }, icon('imageOff', 18), '图片加载失败')),
      }));
      previewImageWrap.hidden = false;
    } else {
      previewImageWrap.replaceChildren();
      previewImageWrap.hidden = true;
    }
    previewTags.replaceChildren(...state.tags.slice(0, 5).map((t) => h('span', { class: 'tag-chip' }, `# ${t}`)));
  }

  /* ---------- 脏状态 / 保存 ---------- */
  function refreshDirty() {
    const next = snapshot();
    dirty = next !== savedSnapshot;
    dirtyDot.classList.toggle('is-clean', !dirty);
    if (dirty) {
      saveStateEl.textContent = '有未保存的修改';
    } else if (savedSnapshot !== initialSnapshot) {
      saveStateEl.replaceChildren(icon('check', 13), `已保存于 ${formatDateTime(new Date(), { seconds: true })}`);
    } else {
      saveStateEl.textContent = isNew ? '尚未保存' : `上次保存 ${formatDateTime(existing?.updated || existing?.date)}`;
    }
  }
  function markDirty() { refreshDirty(); renderPreview(); }

  function buildPayload() {
    return {
      title: state.title.trim(),
      content: state.content.trim(),
      description: state.description,
      date: state.date,
      mood: state.mood.trim(),
      weather: state.weather.trim(),
      location: state.location.trim(),
      tags: state.tags,
      image: state.image.trim(),
      video: state.video,
      videoPosters: state.videoPosters,
    };
  }

  async function save({ silent = false } = {}) {
    if (saving) return false;
    if (!state.content.trim()) {
      contentError.textContent = '请填写说说内容';
      contentInput.setAttribute('aria-invalid', 'true');
      contentInput.focus();
      if (!silent) toast('请先填写说说内容。', { type: 'error' });
      return false;
    }
    saving = true;
    saveBtn.disabled = true;
    const wasNew = isNew && !existing;
    saveBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('保存中…'));
    let created = false;
    try {
      const payload = buildPayload();
      let saved;
      if (wasNew) {
        saved = await api.createMoment(payload);
        existing = saved;
        currentId = saved.id;
        created = true;
        // 新建后切到编辑地址：后续保存走 PUT
        replaceUrl(`/admin/moments/edit?key=${encodeURIComponent(currentId)}`);
        updateShell({ name: 'moment-edit', query: { key: currentId } }, '说说 · 编辑');
        document.title = '编辑说说 · 博客发布台';
      } else {
        saved = await api.updateMoment(currentId, payload);
      }
      toast('说说已保存，去发布中心上线后才会出现在博客。', { type: 'success', duration: 4500 });
      if (saved) {
        state.tags = Array.isArray(saved.tags) ? saved.tags : state.tags;
        state.date = saved.date || state.date;
        state.updated = saved.updated;
        savedSnapshot = snapshot();
        refreshDirty();
        await refreshPending();
      }
      return true;
    } catch (err) {
      toast(err?.message || '保存失败，请稍后重试。', { type: 'error' });
      return false;
    } finally {
      saving = false;
      saveBtn.disabled = false;
      saveBtn.replaceChildren(icon('save', 16), document.createTextNode(created || !wasNew ? '保存修改' : '发布这条说说'));
      deleteBtn.removeAttribute('hidden');
    }
  }

  async function removeMoment() {
    if (!existing) return;
    const ok = await confirmDialog({
      title: '删除这条说说？',
      message: ['删除后原文件会先备份到回收站，随后从 content/novel 移除。', '线上说说不会立即消失，需在发布中心正式发布后才会移除。'],
      confirmText: '删除说说', cancelText: '取消', tone: 'danger', iconName: 'trash',
    });
    if (!ok) return;
    try {
      await api.deleteMoment(currentId);
      toast('说说已删除，需正式发布后线上才会移除。', { type: 'success' });
      dirty = false;
      await refreshPending();
      await navigate('/admin/moments', { skipGuard: true });
    } catch (err) {
      toast(err?.message || '删除失败，请稍后重试。', { type: 'error' });
    }
  }

  /* ---------- 页面结构 ---------- */
  const headEl = h('div', { class: 'editor-head' },
    h('div', { class: 'editor-head-left' },
      h('h1', { class: 'sr-only' }, isNew ? '新建说说' : '编辑说说'),
      backLink,
      titleInput,
      statusLine),
    h('div', { class: 'editor-head-actions' }, deleteBtn, saveBtn));

  const contentCard = h('section', { class: 'card card-flush moment-edge-card' },
    h('div', { class: 'card-body' },
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'moment-content' } }, '说说内容', h('span', { class: 'optional' }, '必填 · 最多 5000 字')),
        contentInput, contentError,
        h('div', { class: 'moment-count-row' }, contentCount,
          h('span', { class: 'hint-inline' }, 'It’s the little things. 记录此刻。'))),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'moment-date' } }, '日期与时间', h('span', { class: 'optional' }, '决定时间线排序')),
        dateInput)));

  const mediaCard = h('section', { class: 'card card-flush moment-edge-card' },
    h('div', { class: 'card-body' },
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'moment-image' } }, '图片', h('span', { class: 'optional' }, '可选 · 1 张')),
        imagePreview,
        h('div', { class: 'cover-url-row' }, imageInput, pickBtn),
        h('div', { class: 'flex-row', style: { gap: '6px', marginTop: '4px' } }, uploadBtn, clearImageBtn, uploadFile)),
      videoDetails));

  const metaCard = h('section', { class: 'card card-flush moment-edge-card' },
    h('div', { class: 'card-body' },
      h('div', { class: 'moment-meta-grid' },
        h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'moment-mood' } }, '心情'), moodInput),
        h('div', { class: 'field' }, h('label', { class: 'field-label', attrs: { for: 'moment-weather' } }, '天气'), weatherInput)),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'moment-location' } }, '地点'),
        locationInput),
      h('div', { class: 'field' },
        h('label', { class: 'field-label', attrs: { for: 'moment-tags-input' } }, '标签', h('span', { class: 'optional' }, '回车添加')),
        tagField.el, tagField.suggestionsEl, tagField.errorEl)));

  const previewCard = h('section', { class: 'card moment-preview-card' },
    h('div', { class: 'card-head' },
      h('h2', { class: 'card-head-title' }, h('span', { class: 'head-icon' }, icon('eye', 17)), '说说预览'),
      h('span', { class: 'hint-inline' }, '发布后的示意')),
    h('div', { class: 'card-body' },
      h('div', { class: 'moment-preview' },
        previewTitle, previewContent, previewMeta, previewImageWrap, previewTags,
        h('div', { class: 'moment-preview-foot' },
          h('span', null, 'Blog Platform'), h('span', null, '·'), h('span', null, '刚刚')))));

  const sideNote = h('p', { class: 'notice is-pine moment-editor-note' },
    icon('info', 15),
    h('span', null, isNew ? '保存后会写入博客的 content/novel 目录，并出现在待发布清单。' : '修改会直接写入 content/novel；到发布中心正式发布后，线上 /novel 才会更新。'));

  const layout = h('div', { class: 'moment-editor-layout' },
    h('div', { class: 'moment-editor-main' }, contentCard, mediaCard, metaCard, sideNote),
    h('aside', { class: 'moment-editor-aside' }, previewCard));

  mount(container, h('div', { class: 'page moment-editor-page' }, headEl, layout));

  /* ---------- 事件 ---------- */
  saveBtn.addEventListener('click', () => save());
  deleteBtn.addEventListener('click', () => withButtonBusy(deleteBtn, removeMoment));

  function onGlobalKey(e) {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
      if (document.querySelector('dialog[open]')) return;
      e.preventDefault();
      save();
    }
  }
  document.addEventListener('keydown', onGlobalKey);

  setLeaveGuard(async () => {
    if (!dirty || disposed) return true;
    const answer = await promptUnsaved();
    if (answer === 'stay') return false;
    if (answer === 'discard') return true;
    if (answer === 'save') return save({ silent: false });
    return false;
  });

  const beforeUnloadHandler = (e) => {
    if (!dirty || disposed) return;
    e.preventDefault();
    e.returnValue = '';
  };
  window.addEventListener('beforeunload', beforeUnloadHandler);

  renderImagePreview();
  renderPreview();
  refreshDirty();

  return () => {
    disposed = true;
    dirty = false;
    document.removeEventListener('keydown', onGlobalKey);
    window.removeEventListener('beforeunload', beforeUnloadHandler);
  };
}

function promptUnsaved() {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (val) => { if (settled) return; settled = true; resolve(val); close(); };
    const { body, close, titleId } = openDialog({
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
      h('p', { class: 'confirm-msg' }, '当前说说还有修改没有保存。离开后这些修改会丢失。'),
      h('div', { class: 'dialog-actions' }, stayBtn, discardBtn, saveBtn));
    stayBtn.addEventListener('click', () => finish('stay'));
    discardBtn.addEventListener('click', () => finish('discard'));
    saveBtn.addEventListener('click', () => finish('save'));
    requestAnimationFrame(() => stayBtn.focus());
  });
}
