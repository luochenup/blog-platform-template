/**
 * api.js — 与 Spring Boot 后端的唯一通信层。
 * 所有请求同源；非 GET 请求自动附带 X-XSRF-TOKEN；401 统一交给全局处理器。
 */

let csrfToken = null;
let unauthorizedHandler = null;

export function setCsrfToken(token) {
  csrfToken = token || null;
}
export function getCsrfToken() {
  return csrfToken;
}
export function setUnauthorizedHandler(handler) {
  unauthorizedHandler = handler || null;
}

export class ApiError extends Error {
  constructor(message, { status = 0, code = 'REQUEST_FAILED', details = null, payload = null } = {}) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.details = details;
    this.payload = payload;
  }
}

/** 文章 / 草稿 ID 逐段 encodeURIComponent，但保留 `/` 分隔符。
 *  例：'2023/OceanBase 介绍' → '2023/OceanBase%20%E4%BB%8B%E7%BB%8D' */
export function articlePath(id) {
  return String(id ?? '')
    .split('/')
    .map((segment) => encodeURIComponent(segment))
    .join('/');
}

/** 注意：这里保留裸斜杠的语义由模板字符串 `.../articles/${articlePath(id)}` 完成。
 *  为方便调试/复用，额外提供完整路径构造函数（不用于请求行，仅用于展示）。 */
export function articleApiPath(id) {
  return `/api/articles/${articlePath(id)}`;
}

function qs(params) {
  if (!params) return '';
  const usp = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === '') continue;
    usp.set(key, String(value));
  }
  const s = usp.toString();
  return s ? `?${s}` : '';
}

async function parseBody(res) {
  const contentType = res.headers.get('content-type') || '';
  if (res.status === 204) return null;
  if (contentType.includes('json')) {
    try { return await res.json(); } catch { return null; }
  }
  const text = await res.text().catch(() => '');
  if (!text) return null;
  try { return JSON.parse(text); } catch { return { message: text.slice(0, 300) }; }
}

function notifyUnauthorized() {
  if (typeof unauthorizedHandler === 'function') {
    try { unauthorizedHandler(); } catch (err) { console.error(err); }
  }
}

/**
 * 核心请求函数。
 * @param {string} method
 * @param {string} url
 * @param {{query?: object, body?: any, formData?: FormData, signal?: AbortSignal, authRedirect?: boolean, headers?: object}} options
 */
export async function request(method, url, { query, body, formData, signal, authRedirect = true, headers: extraHeaders } = {}) {
  const upper = method.toUpperCase();
  const headers = { Accept: 'application/json', ...(extraHeaders || {}) };
  let payload;
  if (formData) {
    payload = formData;
  } else if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  // 登录接口无需 CSRF（契约明确免 CSRF），其余非 GET 请求统一携带
  const skipCsrf = url === '/api/auth/login';
  if (upper !== 'GET' && upper !== 'HEAD' && csrfToken && !skipCsrf) {
    headers['X-XSRF-TOKEN'] = csrfToken;
  }
  let res;
  try {
    res = await fetch(`${url}${qs(query)}`, {
      method: upper,
      headers,
      credentials: 'same-origin',
      body: payload,
      signal,
      cache: 'no-store',
    });
  } catch (err) {
    if (err && err.name === 'AbortError') throw err;
    throw new ApiError('无法连接发布台服务，请确认服务正在运行后重试。', { status: 0, code: 'NETWORK_ERROR' });
  }

  if (res.status === 401) {
    const data = await parseBody(res);
    if (authRedirect) notifyUnauthorized();
    throw new ApiError(data?.message || '登录状态已失效，请重新登录。', {
      status: 401, code: data?.code || 'UNAUTHORIZED', details: data?.details ?? null, payload: data,
    });
  }

  if (!res.ok) {
    const data = await parseBody(res);
    let message = data?.message || '';
    if (!message) {
      if (res.status === 403) message = '没有权限执行此操作，或安全令牌已失效，请刷新页面后重试。';
      else if (res.status === 404) message = '请求的内容不存在。';
      else if (res.status === 409) message = '当前状态不允许执行此操作。';
      else if (res.status === 413) message = '文件超过大小限制。';
      else if (res.status >= 500) message = '服务暂时不可用，请稍后重试。';
      else message = `请求失败（${res.status}）`;
    }
    throw new ApiError(message, {
      status: res.status,
      code: data?.code || `HTTP_${res.status}`,
      details: data?.details ?? null,
      payload: data,
    });
  }

  if (res.status === 204) return null;
  try {
    return await res.json();
  } catch {
    throw new ApiError('服务返回了无法解析的数据，请稍后重试。', { status: res.status, code: 'INVALID_RESPONSE' });
  }
}

/* ---------------------------- 认证 ---------------------------- */

export const auth = {
  me: () => request('GET', '/api/auth/me', { authRedirect: false }),
  login: (username, password) => request('POST', '/api/auth/login', {
    body: { username, password }, authRedirect: false,
  }),
  logout: () => request('POST', '/api/auth/logout'),
  changePassword: (currentPassword, newPassword) => request('POST', '/api/auth/password', {
    body: { currentPassword, newPassword },
  }),
};

/* ---------------------------- 概览 / 体检 / 系统 ---------------------------- */

export const getDashboard = () => request('GET', '/api/dashboard');
export const getHealthcheck = () => request('GET', '/api/healthcheck');
export const getSystemInfo = () => request('GET', '/api/system/info');
export const getAudit = (params = {}) => request('GET', '/api/audit', { query: { page: 1, size: 20, ...params } });
export const getTaxonomy = () => request('GET', '/api/taxonomy');

/* ---------------------------- 文章 ---------------------------- */

export const getArticles = (params = {}) => request('GET', '/api/articles', { query: params });
export const getArticle = (id) => request('GET', `/api/articles/${articlePath(id)}`);
export const updateArticle = (id, payload) => request('PUT', `/api/articles/${articlePath(id)}`, { body: payload });
export const deleteArticle = (id) => request('DELETE', `/api/articles/${articlePath(id)}`);
export const unpublishArticle = (id) => request('POST', `/api/articles/${articlePath(id)}/unpublish`);

/* ---------------------------- 说说 ---------------------------- */

export const getMoments = (params = {}) => request('GET', '/api/moments', { query: params });
export const getMoment = (id) => request('GET', `/api/moments/${articlePath(id)}`);
export const createMoment = (payload) => request('POST', '/api/moments', { body: payload });
export const updateMoment = (id, payload) => request('PUT', `/api/moments/${articlePath(id)}`, { body: payload });
export const deleteMoment = (id) => request('DELETE', `/api/moments/${articlePath(id)}`);

/* ---------------------------- 草稿 ---------------------------- */

export const getDrafts = (params = {}) => request('GET', '/api/drafts', { query: params });
export const getDraft = (id) => request('GET', `/api/drafts/${articlePath(id)}`);
export const saveDraft = (id, payload) => request('PUT', `/api/drafts/${articlePath(id)}`, { body: payload });
export const deleteDraft = (id) => request('DELETE', `/api/drafts/${articlePath(id)}`);
export const publishDraftToLibrary = (id) => request('POST', `/api/drafts/${articlePath(id)}/publish`);

/* ---------------------------- Markdown 预览 ---------------------------- */

export const previewMarkdown = (body, signal) => request('POST', '/api/preview', { body: { body }, signal });

/* ---------------------------- 图床 ---------------------------- */

export const getImages = (params = {}) => request('GET', '/api/images', { query: params });

export function rawImageUrl(path) {
  return `/api/images/raw?path=${encodeURIComponent(path)}`;
}

export const uploadImage = (file, folder) => {
  const fd = new FormData();
  fd.append('file', file);
  if (folder && String(folder).trim()) fd.append('folder', String(folder).trim());
  return request('POST', '/api/images', { formData: fd });
};

/**
 * 带上传进度的图床文件上传（XHR 才能获得 upload.onprogress）。
 * 返回 { promise, abort }，promise resolve 为响应 JSON。
 */
export function uploadImageWithProgress(file, folder, onProgress) {
  let xhr = null;
  const abort = () => { try { xhr?.abort(); } catch { /* noop */ } };
  const promise = new Promise((resolve, reject) => {
    xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/images', true);
    xhr.withCredentials = true;
    xhr.setRequestHeader('Accept', 'application/json');
    if (csrfToken) xhr.setRequestHeader('X-XSRF-TOKEN', csrfToken);
    xhr.upload.onprogress = (evt) => {
      if (typeof onProgress === 'function' && evt.lengthComputable) {
        onProgress(Math.min(100, Math.round((evt.loaded / evt.total) * 100)));
      }
    };
    xhr.onerror = () => reject(new ApiError('上传中断，请检查网络后重试。', { status: 0, code: 'NETWORK_ERROR' }));
    xhr.onabort = () => reject(new ApiError('上传已取消。', { status: 0, code: 'ABORTED' }));
    xhr.onload = () => {
      let data = null;
      try { data = xhr.responseText ? JSON.parse(xhr.responseText) : null; } catch { data = null; }
      if (xhr.status >= 200 && xhr.status < 300) {
        resolve(data);
        return;
      }
      if (xhr.status === 401) notifyUnauthorized();
      let message = data?.message || '';
      if (!message) message = xhr.status === 413 ? '文件超过 50 MB 大小限制。' : `上传失败（${xhr.status}）`;
      reject(new ApiError(message, {
        status: xhr.status,
        code: data?.code || `HTTP_${xhr.status}`,
        details: data?.details ?? null,
        payload: data,
      }));
    };
    const fd = new FormData();
    fd.append('file', file);
    if (folder && String(folder).trim()) fd.append('folder', String(folder).trim());
    xhr.send(fd);
  });
  return { promise, abort };
}

export const deleteImage = (path, force = false) => request('DELETE', '/api/images', {
  query: { path, force: force ? 'true' : 'false' },
});

export const renameImage = (path, name) => request('PATCH', '/api/images', {
  query: { path },
  body: { name },
});

/* ---------------------------- 发布中心 ---------------------------- */

export const getPublishState = () => request('GET', '/api/publish/state');
export const getPublishJobs = (params = {}) => request('GET', '/api/publish/jobs', { query: { page: 1, size: 20, ...params } });
export const getPublishJob = (id) => request('GET', `/api/publish/jobs/${encodeURIComponent(id)}`);
export const getPublishJobLog = (id, offset = 0, signal) => request('GET', `/api/publish/jobs/${encodeURIComponent(id)}/log`, {
  query: { offset }, signal,
});
export const startPublishJob = (type, { includeOtherChanges = false } = {}) => {
  const body = { type };
  // 仅正式发布且确有其他改动时才附带该字段；其余类型不传（快速发布不允许代码/配置改动）
  if (type === 'PUBLISH' && includeOtherChanges) body.includeOtherChanges = true;
  return request('POST', '/api/publish', { body });
};
export const cancelPublishJob = (id) => request('POST', `/api/publish/jobs/${encodeURIComponent(id)}/cancel`);
/** 重新运行失败诊断（读取任务日志、Git 与线上状态）。 */
export const diagnosePublishJob = (id) => request('POST', `/api/publish/jobs/${encodeURIComponent(id)}/diagnose`);
/** 按诊断结果执行安全修复：已推送的版本只做只读核验，必要时重新发布。 */
export const repairPublishJob = (id, { includeOtherChanges = false } = {}) => request(
  'POST', `/api/publish/jobs/${encodeURIComponent(id)}/repair`,
  { body: { includeOtherChanges: Boolean(includeOtherChanges) } },
);

/* ---------------------------- 导入中心 ---------------------------- */

/** 分析导入：files 为 File[]，options 为 ImportOptions；可选 signal 用于页面离开时取消 */
export function analyzeImport(files, options = {}, signal) {
  const fd = new FormData();
  for (const file of files) fd.append('files', file, file.name || '粘贴内容.md');
  fd.append('options', JSON.stringify(options || {}));
  return request('POST', '/api/imports/analyze', { formData: fd, signal });
}
export const commitImport = (payload) => request('POST', '/api/imports/commit', { body: payload });
export const discardImport = (batchId) => request('POST', '/api/imports/discard', { body: { batchId } });
export const getImportHistory = (limit = 10) => request('GET', '/api/imports/history', { query: { limit } });
