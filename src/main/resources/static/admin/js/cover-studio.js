/**
 * cover-studio.js — 封面工坊（文章编辑器内的可视化封面工具）。
 *
 * 上传或从图床选择图片后，手动选择 Phosphor 图标并填写主/副标题，
 * 实时预览与博客 /articles 列表一致的封面效果，可一键应用到文章封面，
 * 或下载烘焙好文字的 960×600 合成图。全程不依赖 OpenAI。
 */
import * as api from './api.js';
import { h, icon, openDialog, dialogHeader, toast } from './ui.js';
import { openImagePicker } from './image-picker.js';
import { COVER_ICONS, COVER_ICON_MAP } from './cover-icons.js';

const COVER_LIMITS = {
  title: 24,
  subtitle: 32,
  focusMin: 0,
  focusMax: 100,
  maxUploadBytes: 50 * 1024 * 1024,
};

const DEFAULT_COVER = {
  title: '封面',
  subtitle: '记录与思考',
  icon: 'ph:image-square',
  focus: 50,
};

const COVER_WIDTH = 960;
const COVER_HEIGHT = 600;

// 与博客 /articles 在 1440px 桌面宽度下的真实封面排版保持一致：
// article-row 内容宽 700px，封面占 46%（322px），容器查询单位 cqi = 7px。
const COVER_REFERENCE = {
  panelWidth: 322,
  rowWidth: 700,
  iconSize: 47.6,
  titleSize: 25.55,
  subtitleSize: 13.3,
  gap: 12.8,
  topicGap: 4,
  lineHeight: 1.2,
  marginLeftRatio: 0.09,
  fadeStop: 0.4,
  topicRightInset: 18,
};

const COVER_THEMES = {
  light: {
    fade: 'rgba(255, 253, 249, 0.92)',
    fadeClear: 'rgba(255, 253, 249, 0)',
    ring: 'rgba(48, 36, 20, 0.07)',
  },
  dark: {
    fade: 'rgba(22, 24, 29, 0.92)',
    fadeClear: 'rgba(22, 24, 29, 0)',
    ring: 'rgba(0, 0, 0, 0.40)',
  },
};

const FONT_STACK = '"Fira Code", "Maple Mono CN", "Maple Mono CN Extra", "PingFang SC", "Microsoft YaHei", monospace';

// 与 blog/shared/utils/cover.ts 保持一致：按常见主题用本地规则预填，不调用任何模型。
const COVER_RULES = [
  { pattern: /oceanbase|ob数据库/, cover: { title: 'OceanBase', subtitle: '分布式数据库', icon: 'ph:database' } },
  { pattern: /spring[ -]?ai/, cover: { title: 'Spring AI', subtitle: '接入大模型', icon: 'ph:sparkle' } },
  { pattern: /webmagic/, cover: { title: 'WebMagic', subtitle: 'Java 网页采集', icon: 'ph:graph' } },
  { pattern: /ruoyi|若依/, cover: { title: 'RuoYi', subtitle: '前后端分离实践', icon: 'ph:squares-four' } },
  { pattern: /cursor/, cover: { title: 'Cursor', subtitle: 'AI 编程实践', icon: 'ph:cursor-fill' } },
  { pattern: /deepseek/, cover: { title: 'DeepSeek', subtitle: '模型接入实践', icon: 'ph:sparkle' } },
  { pattern: /weather|天气|气温|预报/, cover: { title: 'Weather', subtitle: '实时天气', icon: 'ph:cloud-rain' } },
  { pattern: /carousel|轮播/, cover: { title: 'Carousel', subtitle: '精选文章轮播', icon: 'ph:slideshow' } },
  { pattern: /(^|[^a-z0-9])(ai|aigc)([^a-z0-9]|$)|人工智能|大模型|智能体|提示词|ai编程|ai工具/, cover: { title: 'AI 实践', subtitle: '模型与应用', icon: 'ph:sparkle' } },
  { pattern: /mysql|oracle|tidb|redis|mongodb|postgres|sql|数据库|存储/, cover: { title: '数据库', subtitle: '存储与查询实践', icon: 'ph:database' } },
  { pattern: /java(?!script)|jvm|spring|mybatis|微服务|后端/, cover: { title: 'Java 后端', subtitle: '服务与工程实践', icon: 'ph:code' } },
  { pattern: /vue|nuxt|react|前端|网页|javascript|typescript|html|css/, cover: { title: '前端开发', subtitle: '界面与交互', icon: 'ph:brackets-angle' } },
  { pattern: /爬虫|采集|抓取|scrapy/, cover: { title: '网页采集', subtitle: '自动化数据获取', icon: 'ph:graph' } },
  { pattern: /docker|linux|vercel|nginx|部署|运维|服务器|云原生|发布/, cover: { title: '部署与运维', subtitle: '上线与稳定性', icon: 'ph:rocket-launch' } },
  { pattern: /博客|建站|主题|魔改|hexo|hugo/, cover: { title: '博客折腾', subtitle: '主题与功能记录', icon: 'ph:gear-six' } },
  { pattern: /性能|优化|压测|缓存|并发|高可用/, cover: { title: '性能优化', subtitle: '诊断与调优', icon: 'ph:lightning' } },
  { pattern: /安全|漏洞|权限|加密/, cover: { title: '安全实践', subtitle: '风险与防护', icon: 'ph:shield-check' } },
  { pattern: /阅读|读书|书单|笔记|学习|教程/, cover: { title: '阅读笔记', subtitle: '输入与思考', icon: 'ph:book-open' } },
  { pattern: /设计|视觉|配色|排版|封面|(^|[^a-z0-9])ui([^a-z0-9]|$)|(^|[^a-z0-9])ux([^a-z0-9]|$)/, cover: { title: '视觉设计', subtitle: '排版与表达', icon: 'ph:palette' } },
  { pattern: /摄影|相机|旅行|风景|照片/, cover: { title: '影像记录', subtitle: '镜头里的世界', icon: 'ph:camera' } },
  { pattern: /音乐|歌单|钢琴|民谣/, cover: { title: '音乐', subtitle: '声音与日常', icon: 'ph:music-notes' } },
  { pattern: /算法|leetcode|数据结构/, cover: { title: '算法笔记', subtitle: '思路与练习', icon: 'ph:brain' } },
  { pattern: /架构|系统设计/, cover: { title: '系统设计', subtitle: '架构与实践', icon: 'ph:squares-four' } },
  { pattern: /工作|职场|面试/, cover: { title: '工作记录', subtitle: '工程与成长', icon: 'ph:briefcase' } },
  { pattern: /网络|http|tcp|dns|协议|网关/, cover: { title: '网络笔记', subtitle: '协议与实践', icon: 'ph:globe-hemisphere-west' } },
  { pattern: /数据|统计|分析|图表/, cover: { title: '数据笔记', subtitle: '观察与分析', icon: 'ph:chart-line-up' } },
  { pattern: /生活|日常|life|咖啡|通勤|随笔|心情/, cover: { title: '日常', subtitle: '工作与生活之间', icon: 'ph:coffee' } },
  { pattern: /思考|感悟|成长/, cover: { title: '随笔', subtitle: '记录与思考', icon: 'ph:pen-nib' } },
  { pattern: /经验分享/, cover: { title: '经验分享', subtitle: '实践与复盘', icon: 'ph:sparkle' } },
  { pattern: /代码|编程|开发/, cover: { title: '代码实践', subtitle: '开发与记录', icon: 'ph:code' } },
];

/* ------------------------------------------------------------------ */
/* 文本、图标与本地规则                                                  */
/* ------------------------------------------------------------------ */

function cleanText(value) {
  return String(value ?? '').replace(/[\u0000-\u001F\u007F]/g, ' ').replace(/\s+/g, ' ').trim();
}

function limitText(value, maxLength) {
  return Array.from(cleanText(value)).slice(0, maxLength).join('').trim();
}

function clampFocus(value) {
  const parsed = typeof value === 'number' ? value : Number.parseFloat(String(value ?? ''));
  if (!Number.isFinite(parsed)) return null;
  return Math.round(Math.min(COVER_LIMITS.focusMax, Math.max(COVER_LIMITS.focusMin, parsed)));
}

function normalizeTheme(value) {
  return String(value ?? '').toLowerCase() === 'dark' ? 'dark' : 'light';
}

function iconBaseName(value) {
  return cleanText(value)
    .toLowerCase()
    .replace(/^i-/, '')
    .replace(/^(?:phosphor|ph)[:_/-]/, '')
    .replace(/-(?:bold|fill|duotone|light|thin|regular)$/, '');
}

function findIconOption(value) {
  const base = iconBaseName(value);
  if (base && COVER_ICON_MAP.has(base)) return COVER_ICON_MAP.get(base);
  return COVER_ICON_MAP.get('image-square');
}

function normalizeIconValue(value) {
  const raw = cleanText(value).toLowerCase();
  if (/^ph:[a-z0-9-]+$/.test(raw)) return raw;
  const base = iconBaseName(raw);
  return COVER_ICON_MAP.has(base) ? `ph:${base}` : '';
}

function inferIcon(text) {
  const normalized = cleanText(text).normalize('NFKC').toLowerCase();
  return COVER_RULES.find((rule) => rule.pattern.test(normalized))?.cover.icon || DEFAULT_COVER.icon;
}

function filenameFromUrl(url) {
  if (!url) return '';
  try {
    const pathname = new URL(url, window.location.origin).pathname;
    const last = pathname.split('/').filter(Boolean).pop() || '';
    const decoded = decodeURIComponent(last);
    return decoded.replace(/\.[^.]+$/, '');
  } catch {
    return '';
  }
}

function inferCoverFromHints(hints = {}) {
  const combined = [hints.articleTitle, hints.description, hints.category, hints.filename].filter(Boolean).join(' ');
  const normalized = combined.normalize('NFKC').toLowerCase();
  const matched = COVER_RULES.find((rule) => rule.pattern.test(normalized));
  if (matched) {
    return { ...matched.cover, focus: 50 };
  }
  const source = limitText(hints.articleTitle, 80) || limitText(hints.filename, 80);
  const category = limitText(hints.category, 12);
  if (!source) {
    return {
      ...DEFAULT_COVER,
      subtitle: category ? `${category}记录` : DEFAULT_COVER.subtitle,
      icon: inferIcon(combined),
    };
  }
  const clause = source.split(/[：:，,。.!！?？/\\|·]+/).map(cleanText).find(Boolean) || source;
  return {
    title: limitText(clause, 16) || DEFAULT_COVER.title,
    subtitle: category ? `${category}记录` : DEFAULT_COVER.subtitle,
    icon: inferIcon(combined),
    focus: 50,
  };
}

function normalizeCover(input = {}, fallback = DEFAULT_COVER) {
  const source = input && typeof input === 'object' ? input : {};
  return {
    title: limitText(source.title, COVER_LIMITS.title) || limitText(fallback.title, COVER_LIMITS.title) || DEFAULT_COVER.title,
    subtitle: limitText(source.subtitle, COVER_LIMITS.subtitle) || limitText(fallback.subtitle, COVER_LIMITS.subtitle) || DEFAULT_COVER.subtitle,
    icon: normalizeIconValue(source.icon) || normalizeIconValue(fallback.icon) || DEFAULT_COVER.icon,
    focus: clampFocus(source.focus) ?? clampFocus(fallback.focus) ?? 50,
  };
}

/* ------------------------------------------------------------------ */
/* Phosphor SVG                                                       */
/* ------------------------------------------------------------------ */

function createPhosphorSvg(iconOption, size = 22) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 256 256');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('fill', 'currentColor');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  const option = iconOption || COVER_ICON_MAP.get('image-square');
  for (const d of option.paths) {
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('d', d);
    svg.appendChild(path);
  }
  return svg;
}

/* ------------------------------------------------------------------ */
/* Canvas 合成导出                                                     */
/* ------------------------------------------------------------------ */

function loadImageElement(src, crossOrigin = null) {
  return new Promise((resolve, reject) => {
    const img = new Image();
    if (crossOrigin) img.crossOrigin = crossOrigin;
    img.decoding = 'async';
    img.onload = () => resolve(img);
    img.onerror = () => reject(new Error('图片加载失败'));
    img.src = src;
  });
}

function deriveImagePath(url) {
  const value = cleanText(url);
  if (!value || value.startsWith('/api/') || value.startsWith('data:') || value.startsWith('blob:')) return '';
  try {
    const parsed = new URL(value, window.location.origin);
    const marker = parsed.pathname.indexOf('/images/');
    if (marker >= 0) {
      let path = parsed.pathname.slice(marker + '/images/'.length);
      try { path = decodeURIComponent(path); } catch { /* keep raw */ }
      return path;
    }
  } catch { /* not a URL */ }
  if (value.startsWith('/') && !value.startsWith('//')) {
    let path = value.slice(1);
    if (path.startsWith('images/')) path = path.slice('images/'.length);
    try { path = decodeURIComponent(path); } catch { /* keep raw */ }
    return path;
  }
  return '';
}

async function loadCoverImage(url) {
  if (/^(blob:|data:)/.test(url)) {
    const img = await loadImageElement(url);
    return { img, revoke: () => {} };
  }
  try {
    const path = deriveImagePath(url);
    const fetchUrl = path ? `/api/images/raw?path=${encodeURIComponent(path)}` : url;
    const res = await fetch(fetchUrl, { credentials: 'same-origin', cache: 'no-store' });
    if (!res.ok) throw new Error(`图片读取失败（${res.status}）`);
    const blob = await res.blob();
    const objectUrl = URL.createObjectURL(blob);
    const img = await loadImageElement(objectUrl);
    return { img, revoke: () => URL.revokeObjectURL(objectUrl) };
  } catch {
    try {
      const img = await loadImageElement(url, 'anonymous');
      return { img, revoke: () => {} };
    } catch {
      throw new Error('图片无法读取或存在跨域限制，暂时不能导出合成图；仍可直接应用到文章封面。');
    }
  }
}

function createAngledGradient(context, width, height, angle) {
  const radians = (angle * Math.PI) / 180;
  const dx = Math.sin(radians);
  const dy = -Math.cos(radians);
  const half = (Math.abs(width * dx) + Math.abs(height * dy)) / 2;
  const centerX = width / 2;
  const centerY = height / 2;
  return context.createLinearGradient(
    centerX - dx * half,
    centerY - dy * half,
    centerX + dx * half,
    centerY + dy * half,
  );
}

function fitCoverText(context, text, maxWidth) {
  if (!text) return '';
  if (context.measureText(text).width <= maxWidth) return text;
  const chars = Array.from(text);
  while (chars.length) {
    chars.pop();
    const candidate = `${chars.join('').trimEnd()}…`;
    if (context.measureText(candidate).width <= maxWidth) return candidate;
  }
  return '…';
}

async function ensureCoverFonts(sampleText = '') {
  if (typeof document === 'undefined') return;
  const sample = `${sampleText} Cover 0123`;
  if (document.fonts?.load) {
    const faces = [
      '650 32px "Fira Code"',
      '600 32px "Maple Mono CN"',
      '400 16px "Maple Mono CN"',
      '600 32px "Maple Mono CN Extra"',
      '400 16px "Maple Mono CN Extra"',
    ];
    await Promise.allSettled(faces.map((font) => document.fonts.load(font, sample)));
  }
  if (document.fonts?.ready) await document.fonts.ready;
}

function drawLineBoxText(context, text, x, lineTop, lineHeight, fontSize) {
  if (!text) return;
  context.textBaseline = 'alphabetic';
  const metrics = context.measureText(text);
  const ascent = Number.isFinite(metrics.fontBoundingBoxAscent)
    ? metrics.fontBoundingBoxAscent
    : fontSize * 0.88;
  const descent = Number.isFinite(metrics.fontBoundingBoxDescent)
    ? metrics.fontBoundingBoxDescent
    : fontSize * 0.24;
  const halfLeading = (lineHeight - ascent - descent) / 2;
  // Canvas 会把文字基线吸附到整数像素，减 0.5px 可贴近 CSS 亚像素排版的视觉基线。
  const baseline = lineTop + halfLeading + ascent - 0.5;
  context.fillText(text, x, baseline);
}

async function createCompositeBlob({ url, cover, format = 'webp', theme = 'light' }) {
  const width = COVER_WIDTH;
  const height = COVER_HEIGHT;
  const themeKey = normalizeTheme(theme);
  const palette = COVER_THEMES[themeKey] || COVER_THEMES.light;
  const { img, revoke } = await loadCoverImage(url);
  try {
    await ensureCoverFonts(`${cover.title || ''} ${cover.subtitle || ''}`);
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    const context = canvas.getContext('2d');
    if (!context) throw new Error('当前浏览器无法导出图片');

    const unit = width / COVER_REFERENCE.panelWidth;
    const zoom = 1.035;
    const focus = Math.min(100, Math.max(0, cover.focus)) / 100;
    const scale = Math.max(width / img.naturalWidth, height / img.naturalHeight);
    const drawWidth = img.naturalWidth * scale;
    const drawHeight = img.naturalHeight * scale;
    const offsetX = (width - drawWidth) * focus;
    const offsetY = (height - drawHeight) * 0.5;

    context.fillStyle = '#53616A';
    context.fillRect(0, 0, width, height);
    context.save();
    context.beginPath();
    context.rect(0, 0, width, height);
    context.clip();
    context.translate(width / 2, height / 2);
    context.scale(zoom, zoom);
    context.translate(-width / 2, -height / 2);
    if ('filter' in context) context.filter = `blur(${(1.25 * unit).toFixed(2)}px)`;
    context.drawImage(img, offsetX, offsetY, drawWidth, drawHeight);
    context.restore();

    const darkOverlay = createAngledGradient(context, width, height, 100);
    darkOverlay.addColorStop(0, 'rgba(8, 17, 28, 0.15)');
    darkOverlay.addColorStop(0.58, 'rgba(8, 17, 28, 0.56)');
    darkOverlay.addColorStop(1, 'rgba(8, 17, 28, 0.34)');
    context.fillStyle = darkOverlay;
    context.fillRect(0, 0, width, height);

    const fadeOverlay = createAngledGradient(context, width, height, 90);
    fadeOverlay.addColorStop(0, palette.fade);
    fadeOverlay.addColorStop(COVER_REFERENCE.fadeStop, palette.fadeClear);
    context.fillStyle = fadeOverlay;
    context.fillRect(0, 0, width, height);

    const iconSize = COVER_REFERENCE.iconSize * unit;
    const iconGap = COVER_REFERENCE.gap * unit;
    const titleSize = COVER_REFERENCE.titleSize * unit;
    const subtitleSize = COVER_REFERENCE.subtitleSize * unit;
    const topicGap = COVER_REFERENCE.topicGap * unit;
    const titleLineHeight = titleSize * COVER_REFERENCE.lineHeight;
    const subtitleLineHeight = subtitleSize * COVER_REFERENCE.lineHeight;
    const marginLeft = width * COVER_REFERENCE.marginLeftRatio;
    const maxTopicWidth = Math.max(
      24 * unit,
      width - marginLeft - iconSize - iconGap - COVER_REFERENCE.topicRightInset * unit,
    );
    const titleFont = `650 ${titleSize}px ${FONT_STACK}`;
    const subtitleFont = `500 ${subtitleSize}px ${FONT_STACK}`;

    context.save();
    context.font = titleFont;
    const title = fitCoverText(context, cleanText(cover.title) || DEFAULT_COVER.title, maxTopicWidth);
    const titleWidth = context.measureText(title).width;
    context.font = subtitleFont;
    const rawSubtitle = cleanText(cover.subtitle);
    const subtitle = rawSubtitle ? fitCoverText(context, rawSubtitle, maxTopicWidth) : '';
    const subtitleWidth = subtitle ? context.measureText(subtitle).width : 0;
    context.restore();

    const topicWidth = Math.max(titleWidth, subtitleWidth);
    const captionWidth = iconSize + iconGap + topicWidth;
    // 与真实 .cover-panel（grid place-items:center）+.cover-caption（margin-left:9%）一致：
    // 先扣除左外边距再居中，而不是把图标固定贴在 9% 的位置。
    const captionX = (width + marginLeft - captionWidth) / 2;
    const iconX = captionX;
    const textX = iconX + iconSize + iconGap;
    const hasSubtitle = subtitle.length > 0;
    const topicHeight = titleLineHeight + (hasSubtitle ? topicGap + subtitleLineHeight : 0);
    const captionHeight = Math.max(iconSize, topicHeight);
    const captionY = (height - captionHeight) / 2;
    const iconY = captionY + (captionHeight - iconSize) / 2;
    const topicY = captionY + (captionHeight - topicHeight) / 2;

    const iconOption = findIconOption(cover.icon);
    if (iconOption) {
      context.save();
      context.shadowColor = 'rgba(0, 0, 0, 0.22)';
      context.shadowBlur = 5 * unit;
      context.shadowOffsetY = 2 * unit;
      context.shadowOffsetX = 0;
      context.translate(iconX, iconY);
      context.scale(iconSize / 256, iconSize / 256);
      context.fillStyle = '#FFFFFF';
      context.fill(new Path2D(iconOption.paths.join(' ')));
      context.restore();
    }

    context.save();
    context.fillStyle = '#FFFFFF';
    context.textAlign = 'left';
    context.shadowColor = 'rgba(0, 0, 0, 0.35)';
    context.shadowBlur = 6 * unit;
    context.shadowOffsetX = 0;
    context.shadowOffsetY = 1 * unit;

    context.font = titleFont;
    drawLineBoxText(context, title, textX, topicY, titleLineHeight, titleSize);
    if (hasSubtitle) {
      context.font = subtitleFont;
      drawLineBoxText(
        context,
        subtitle,
        textX,
        topicY + titleLineHeight + topicGap,
        subtitleLineHeight,
        subtitleSize,
      );
    }
    context.restore();

    const mime = format === 'png' ? 'image/png' : 'image/webp';
    const blob = await new Promise((resolve, reject) => {
      canvas.toBlob((result) => (result ? resolve(result) : reject(new Error('封面导出失败'))), mime, 0.9);
    });
    const extension = blob.type === 'image/png' ? 'png' : blob.type === 'image/webp' ? 'webp' : 'png';
    return { blob, extension };
  } finally {
    revoke();
  }
}

function coverFileStem(value) {
  const stem = cleanText(value).toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '-').replace(/^-+|-+$/g, '');
  return Array.from(stem).slice(0, 48).join('') || 'cover';
}

function downloadBlob(blob, filename) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.rel = 'noopener';
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

/* ------------------------------------------------------------------ */
/* 封面工坊对话框                                                      */
/* ------------------------------------------------------------------ */

function openCoverStudioDialog({ state, hints, onApply }) {
  return new Promise((resolve) => {
    let settled = false;
    let previewResizeObserver = null;

    const { dialog, body, close, titleId } = openDialog({
      className: 'dialog-xl cover-studio-dialog',
      onClose: () => finish(null),
    });

    const finish = (result) => {
      if (settled) return;
      settled = true;
      previewResizeObserver?.disconnect();
      window.removeEventListener('resize', syncPreviewScale);
      resolve(result);
      close();
    };

    const header = dialogHeader('封面工坊', {
      subtitle: '上传封面图，选择图标并填写文字，按博客文章列表的真实字体、遮罩和排版实时预览。全程本地完成，无需配置 OpenAI。',
      iconName: 'wand',
    });
    header.querySelector('.dialog-title')?.setAttribute('id', titleId);

    /* ---------- 预览区 ---------- */
    const previewImg = h('img', {
      class: 'cs-cover-img', alt: '',
      on: {
        error: () => {
          previewImg.hidden = true;
          coverPanel.classList.add('is-error');
        },
        load: () => {
          previewImg.hidden = false;
          coverPanel.classList.remove('is-error');
        },
      },
    });
    const coverIconSlot = h('span', { class: 'cs-cover-icon' });
    const coverTitleEl = h('strong', null, state.title);
    const coverSubtitleEl = h('span', null, state.subtitle);
    const coverPanel = h('div', { class: 'cs-cover-panel' },
      previewImg,
      h('div', { class: 'cs-cover-empty' },
        icon('imagePlus', 26),
        h('span', null, '上传封面图后在这里预览')),
      h('div', { class: 'cs-cover-caption' },
        coverIconSlot,
        h('div', { class: 'cs-cover-topic' }, coverTitleEl, coverSubtitleEl)));

    const articleTitle = cleanText(hints.articleTitle) || '文章标题';
    const articleDesc = cleanText(hints.description) || '这里会显示文章摘要，封面图会在文章列表右侧展示图标、主标题和说明文字。';
    const articleCategory = cleanText(hints.category) || '未分类';
    const articleCard = h('div', { class: 'cs-article-card' },
      h('div', { class: 'cs-article-text' },
        h('strong', { class: 'cs-article-title' }, articleTitle),
        h('p', { class: 'cs-article-desc' }, articleDesc),
        h('div', { class: 'cs-article-meta' },
          h('span', { class: 'cs-chip' }, articleCategory),
          h('span', null, '约 5 分钟'))),
      coverPanel);

    const compactImg = h('img', { class: 'cs-compact-img', alt: '' });
    const compactIconSlot = h('span', { class: 'cs-compact-icon' });
    const compactTitleEl = h('strong', null, state.title);
    const compactSubtitleEl = h('span', null, state.subtitle);
    const compactTopic = h('div', { class: 'cs-compact-topic' }, compactTitleEl, compactSubtitleEl);
    const compactCover = h('div', { class: 'cs-compact-cover' },
      compactImg,
      h('div', { class: 'cs-compact-caption' }, compactIconSlot, compactTopic));

    const uploadInput = h('input', {
      type: 'file', accept: 'image/jpeg,image/png,image/gif,image/webp,image/avif', hidden: true,
      attrs: { 'aria-label': '上传封面图' },
    });
    const uploadBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('upload', 14), '上传图片');
    const pickBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('image', 14), '从图床选择');
    const removeBtn = h('button', { class: 'btn btn-ghost btn-sm', type: 'button' }, icon('x', 14), '移除');
    const imageUrlEl = h('span', { class: 'cs-image-url' });
    const imageRow = h('div', { class: 'cs-image-row' },
      h('div', { class: 'cs-image-actions' }, uploadBtn, pickBtn, removeBtn, uploadInput),
      imageUrlEl);
    const dropHint = h('p', { class: 'cs-drop-hint' }, '支持 JPG、PNG、GIF、WebP、AVIF，单张不超过 50 MB；也可以把图片直接拖到预览区。');

    const themeLightBtn = h('button', {
      class: 'cs-theme-btn', type: 'button', dataset: { theme: 'light' },
      attrs: { 'aria-pressed': 'true', title: '浅色列表遮罩' },
    }, '浅色');
    const themeDarkBtn = h('button', {
      class: 'cs-theme-btn', type: 'button', dataset: { theme: 'dark' },
      attrs: { 'aria-pressed': 'false', title: '深色列表遮罩' },
    }, '深色');
    const themeSwitch = h('div', {
      class: 'cs-theme-switch',
      attrs: { role: 'group', 'aria-label': '列表预览与下载图主题' },
    }, themeLightBtn, themeDarkBtn);

    const previewCol = h('div', { class: 'cs-preview-col' },
      h('div', { class: 'cs-col-head' },
        h('span', { class: 'cs-col-title' }, '文章列表实时预览'),
        h('div', { class: 'cs-preview-tools' },
          h('span', { class: 'cs-col-tag' }, '与 /articles 一致'),
          themeSwitch)),
      articleCard,
      h('div', { class: 'cs-compact-row' },
        compactCover,
        h('div', null,
          h('strong', null, '精选文章小图'),
          h('p', null, '同一份配置会自动收缩为小图标和标题，窄屏只保留主标题。'))),
      h('div', { class: 'cs-image-bar' }, imageRow, dropHint));

    /* ---------- 右侧编辑区 ---------- */
    const iconLabelEl = h('small', null, '');
    const iconButtons = COVER_ICONS.map((option) => h('button', {
      class: 'cs-icon-btn', type: 'button',
      title: option.label,
      dataset: { icon: option.name },
      attrs: { 'aria-label': option.label, 'aria-pressed': 'false' },
      on: { click: () => selectIcon(option.name) },
    }, createPhosphorSvg(option, 20)));
    const iconGrid = h('div', { class: 'cs-icon-grid', attrs: { role: 'group', 'aria-label': '选择封面图标' } }, iconButtons);

    const titleInput = h('input', {
      class: 'input', type: 'text', value: state.title, maxlength: String(COVER_LIMITS.title),
      placeholder: '例如 OceanBase', attrs: { 'aria-label': '封面主标题', autocomplete: 'off' },
    });
    const titleCount = h('small', null, '');
    const subtitleInput = h('input', {
      class: 'input', type: 'text', value: state.subtitle, maxlength: String(COVER_LIMITS.subtitle),
      placeholder: '例如 分布式数据库', attrs: { 'aria-label': '封面说明文字', autocomplete: 'off' },
    });
    const subtitleCount = h('small', null, '');
    const focusInput = h('input', {
      type: 'range', min: '0', max: '100', step: '1', value: String(state.focus),
      attrs: { 'aria-label': '封面水平聚焦位置' },
    });
    const focusOut = h('span', { class: 'cs-range-out' }, `${state.focus}%`);
    const prefillBtn = h('button', { class: 'btn btn-soft btn-sm', type: 'button' }, icon('spark', 14), '按文章标题本地填充');

    const controlsCol = h('div', { class: 'cs-controls-col' },
      h('div', { class: 'cs-field' },
        h('div', { class: 'cs-field-head' },
          h('span', null, '图标标识'),
          iconLabelEl),
        iconGrid),
      h('div', { class: 'cs-field-grid' },
        h('label', { class: 'cs-field' },
          h('span', { class: 'cs-field-head' }, h('span', null, '主标题'), titleCount),
          titleInput),
        h('label', { class: 'cs-field' },
          h('span', { class: 'cs-field-head' }, h('span', null, '说明文字'), subtitleCount),
          subtitleInput)),
      h('label', { class: 'cs-field' },
        h('span', { class: 'cs-field-head' }, h('span', null, '水平聚焦位置'), focusOut),
        focusInput,
        h('div', { class: 'cs-focus-scale', attrs: { 'aria-hidden': 'true' } },
          h('span', null, '左侧'), h('span', null, '居中'), h('span', null, '右侧'))),
      h('div', { class: 'cs-prefill-row' },
        prefillBtn,
        h('p', { class: 'cs-prefill-hint' }, '不调用任何接口：根据文章标题、分类或文件名匹配常用主题，填入后仍可手动修改。')));

    /* ---------- 底部操作区 ---------- */
    const footNote = h('span', { class: 'cs-foot-note' });
    const downloadWebpBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('download', 14), '下载 WebP');
    const downloadPngBtn = h('button', { class: 'btn btn-secondary btn-sm', type: 'button' }, icon('download', 14), 'PNG');
    const applyBtn = h('button', { class: 'btn btn-primary btn-sm', type: 'button' }, icon('check', 15), '应用到文章封面');
    const footActions = h('div', { class: 'cs-foot-actions' }, downloadWebpBtn, downloadPngBtn, applyBtn);
    const foot = h('div', { class: 'cs-foot' }, footNote, footActions);

    const layout = h('div', { class: 'cs-layout' }, previewCol, controlsCol);
    body.append(header, layout, foot);

    function syncPreviewScale() {
      const width = coverPanel.clientWidth;
      if (width > 0) {
        coverPanel.style.setProperty('--cs-scale', String(width / COVER_REFERENCE.panelWidth));
      }
    }

    if ('ResizeObserver' in window) {
      previewResizeObserver = new ResizeObserver(syncPreviewScale);
      previewResizeObserver.observe(coverPanel);
    }
    window.addEventListener('resize', syncPreviewScale);
    requestAnimationFrame(syncPreviewScale);

    /* ---------- 状态同步 ---------- */
    function refreshIconSlots() {
      const option = findIconOption(state.icon);
      coverIconSlot.replaceChildren(createPhosphorSvg(option, 36));
      compactIconSlot.replaceChildren(createPhosphorSvg(option, 15));
      iconLabelEl.textContent = `${option.label} · ${state.icon}`;
      const activeBase = iconBaseName(state.icon);
      for (const btn of iconButtons) {
        const on = btn.dataset.icon === activeBase;
        btn.classList.toggle('active', on);
        btn.setAttribute('aria-pressed', on ? 'true' : 'false');
      }
    }

    function updatePreview() {
      const url = cleanText(state.url);
      const hasImage = Boolean(url);
      coverPanel.dataset.theme = state.theme;
      compactCover.dataset.theme = state.theme;
      previewImg.hidden = !hasImage;
      coverPanel.classList.toggle('is-empty', !hasImage);
      coverPanel.classList.toggle('is-error', false);
      if (hasImage && previewImg.getAttribute('src') !== url) {
        previewImg.src = url;
        compactImg.src = url;
      }
      if (!hasImage) {
        previewImg.removeAttribute('src');
        compactImg.removeAttribute('src');
      }
      const position = `${state.focus}% center`;
      previewImg.style.objectPosition = position;
      compactImg.style.objectPosition = position;

      coverTitleEl.textContent = state.title || DEFAULT_COVER.title;
      coverSubtitleEl.textContent = state.subtitle || '';
      compactTitleEl.textContent = state.title || DEFAULT_COVER.title;
      compactSubtitleEl.textContent = state.subtitle || '';
      compactCover.classList.toggle('has-subtitle', Boolean(state.subtitle));
      titleCount.textContent = `${Array.from(state.title).length}/${COVER_LIMITS.title}`;
      subtitleCount.textContent = `${Array.from(state.subtitle).length}/${COVER_LIMITS.subtitle}`;
      focusOut.textContent = `${state.focus}%`;
      focusInput.value = String(state.focus);
      for (const btn of [themeLightBtn, themeDarkBtn]) {
        const on = btn.dataset.theme === state.theme;
        btn.classList.toggle('active', on);
        btn.setAttribute('aria-pressed', on ? 'true' : 'false');
      }
      imageUrlEl.textContent = hasImage ? url : '尚未选择封面图片';
      imageUrlEl.title = hasImage ? url : '';
      removeBtn.hidden = !hasImage;
      downloadWebpBtn.disabled = !hasImage;
      downloadPngBtn.disabled = !hasImage;
      applyBtn.disabled = !hasImage;
      footNote.textContent = hasImage
        ? '应用到文章后记得保存草稿，文章列表会实时叠加图标和文字。'
        : '请先上传一张封面图，或从图床选择已有图片。';
      refreshIconSlots();
    }

    function syncInputs() {
      titleInput.value = state.title;
      subtitleInput.value = state.subtitle;
      focusInput.value = String(state.focus);
      updatePreview();
    }

    function selectIcon(name) {
      state.icon = `ph:${name}`;
      updatePreview();
    }

    function selectTheme(theme) {
      state.theme = normalizeTheme(theme);
      updatePreview();
    }

    titleInput.addEventListener('input', () => {
      state.title = limitText(titleInput.value, COVER_LIMITS.title);
      if (titleInput.value !== state.title) titleInput.value = state.title;
      updatePreview();
    });
    subtitleInput.addEventListener('input', () => {
      state.subtitle = limitText(subtitleInput.value, COVER_LIMITS.subtitle);
      if (subtitleInput.value !== state.subtitle) subtitleInput.value = state.subtitle;
      updatePreview();
    });
    focusInput.addEventListener('input', () => {
      state.focus = clampFocus(focusInput.value) ?? 50;
      updatePreview();
    });
    themeLightBtn.addEventListener('click', () => selectTheme('light'));
    themeDarkBtn.addEventListener('click', () => selectTheme('dark'));
    prefillBtn.addEventListener('click', () => {
      const inferred = inferCoverFromHints({ ...hints, filename: filenameFromUrl(state.url) || hints.filename });
      state.title = inferred.title;
      state.subtitle = inferred.subtitle;
      state.icon = inferred.icon;
      state.focus = inferred.focus;
      syncInputs();
      toast('已按文章标题和分类本地填充，可继续手动修改。', { type: 'success', duration: 2400 });
    });

    async function handleFile(file) {
      if (!file) return;
      if (!(String(file.type || '').toLowerCase().startsWith('image/') || /\.(jpe?g|png|gif|webp|avif)$/i.test(file.name || ''))) {
        toast('请选择 JPG、PNG、GIF、WebP 或 AVIF 图片。', { type: 'error' });
        return;
      }
      if (file.size > COVER_LIMITS.maxUploadBytes) {
        toast('图片不能超过 50 MB，请压缩后再上传。', { type: 'error' });
        return;
      }
      const label = uploadBtn.innerHTML;
      uploadBtn.disabled = true;
      uploadBtn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('上传中…'));
      try {
        const res = await api.uploadImage(file, 'covers');
        const url = res?.item?.url;
        if (url) {
          state.url = url;
          updatePreview();
          if (res?.synced === false) {
            toast(`图片已上传，但同步 GitHub 图床失败：${res?.syncMessage || '未知原因'}`, { type: 'warning', duration: 5000 });
          } else {
            toast(res?.duplicate ? '图床已有相同图片，已复用该地址。' : '封面图已上传到图床。', { type: 'success' });
          }
        }
      } catch (err) {
        toast(err?.message || '上传失败，请稍后重试。', { type: 'error' });
      } finally {
        uploadBtn.disabled = false;
        uploadBtn.innerHTML = label;
      }
    }

    uploadBtn.addEventListener('click', () => uploadInput.click());
    uploadInput.addEventListener('change', () => {
      const file = uploadInput.files && uploadInput.files[0];
      uploadInput.value = '';
      void handleFile(file);
    });
    removeBtn.addEventListener('click', () => {
      state.url = '';
      updatePreview();
    });
    pickBtn.addEventListener('click', () => finish({ picker: true }));

    previewCol.addEventListener('dragover', (e) => {
      if (e.dataTransfer?.types?.includes('Files')) {
        e.preventDefault();
        previewCol.classList.add('is-dragging');
      }
    });
    previewCol.addEventListener('dragleave', (e) => {
      if (!previewCol.contains(e.relatedTarget)) previewCol.classList.remove('is-dragging');
    });
    previewCol.addEventListener('drop', (e) => {
      e.preventDefault();
      previewCol.classList.remove('is-dragging');
      const file = e.dataTransfer?.files?.[0];
      if (file) void handleFile(file);
    });

    async function download(format) {
      if (!state.url) return;
      const btn = format === 'png' ? downloadPngBtn : downloadWebpBtn;
      const label = btn.innerHTML;
      btn.disabled = true;
      btn.replaceChildren(h('span', { class: 'spinner spinner-xs' }), document.createTextNode('生成中…'));
      try {
        const { blob, extension } = await createCompositeBlob({
          url: state.url,
          cover: { ...state, title: cleanText(state.title) || DEFAULT_COVER.title, subtitle: cleanText(state.subtitle) },
          format,
          theme: state.theme,
        });
        const stem = coverFileStem(hints.articleTitle || filenameFromUrl(state.url) || state.title);
        const name = stem.endsWith('-cover') ? `${stem}.${extension}` : `${stem}-cover.${extension}`;
        downloadBlob(blob, name);
        toast(`已生成 ${COVER_WIDTH}×${COVER_HEIGHT} 封面图。`, { type: 'success' });
      } catch (err) {
        toast(err?.message || '封面生成失败，请稍后重试。', { type: 'error', duration: 4600 });
      } finally {
        btn.disabled = !state.url;
        btn.innerHTML = label;
      }
    }
    downloadWebpBtn.addEventListener('click', () => { void download('webp'); });
    downloadPngBtn.addEventListener('click', () => { void download('png'); });

    applyBtn.addEventListener('click', () => {
      const title = limitText(state.title, COVER_LIMITS.title);
      const subtitle = limitText(state.subtitle, COVER_LIMITS.subtitle);
      const iconValue = normalizeIconValue(state.icon) || DEFAULT_COVER.icon;
      if (!state.url) {
        toast('请先上传或选择一张封面图。', { type: 'warning' });
        return;
      }
      if (!title) {
        toast('请填写封面主标题。', { type: 'warning' });
        titleInput.focus();
        return;
      }
      if (!subtitle) {
        toast('请填写封面说明文字。', { type: 'warning' });
        subtitleInput.focus();
        return;
      }
      if (typeof onApply === 'function') {
        onApply({
          image: state.url,
          cover: {
            title,
            subtitle,
            icon: iconValue,
            focus: clampFocus(state.focus) ?? 50,
          },
        });
      }
      finish({ applied: true });
    });

    // 首次渲染
    if (state.url) {
      previewImg.src = state.url;
      compactImg.src = state.url;
    }
    updatePreview();
    // 弹窗是纵向滚动容器，直接聚焦靠下的标题输入框会把窄屏预览区卷出视野。
    // 桌面端聚焦但阻止滚动，窄屏则保留原生对话框默认焦点在顶部。
    requestAnimationFrame(() => {
      layout.scrollTop = 0;
      if (window.matchMedia('(min-width: 901px)').matches) {
        titleInput.focus({ preventScroll: true });
        layout.scrollTop = 0;
      } else if (!dialog.contains(document.activeElement)) {
        dialog.querySelector('.dialog-close')?.focus({ preventScroll: true });
      }
    });
  });
}

/**
 * 打开封面工坊。
 * @param {{
 *   imageUrl?: string,
 *   cover?: { title?: string, subtitle?: string, icon?: string, focus?: number } | null,
 *   articleTitle?: string,
 *   description?: string,
 *   category?: string,
 *   onApply?: (result: { image: string, cover: { title: string, subtitle: string, icon: string, focus: number } }) => void
 * }} options
 */
export async function openCoverStudio(options = {}) {
  const imageUrl = cleanText(options.imageUrl);
  const hints = {
    articleTitle: cleanText(options.articleTitle),
    description: cleanText(options.description),
    category: cleanText(options.category),
    filename: filenameFromUrl(imageUrl),
  };
  const fallback = inferCoverFromHints(hints);
  const initialCover = normalizeCover(options.cover || fallback, fallback);
  const state = {
    url: imageUrl,
    title: initialCover.title,
    subtitle: initialCover.subtitle,
    icon: initialCover.icon,
    focus: initialCover.focus,
    theme: normalizeTheme(options.theme),
  };

  while (true) {
    const result = await openCoverStudioDialog({
      state,
      hints,
      onApply: options.onApply,
    });
    if (result?.picker) {
      const picked = await openImagePicker({ currentUrl: state.url || null });
      if (picked) state.url = picked;
      continue;
    }
    break;
  }
}
