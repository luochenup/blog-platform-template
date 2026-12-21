import { h, mount } from '../ui.js';
import { request } from '../api.js';
import { loadMe, session, logout } from '../session.js';
import { navigate } from '../router.js';
import { contentEl } from '../shell.js';

export async function renderSetup({ standalone = false } = {}) {
  document.title = '连接与配置 · 博客发布台';
  const container = standalone ? document.getElementById('app') : contentEl();
  const page = h('main', { class: standalone ? 'onboarding-screen' : 'page setup-page' });
  const body = h('div', { class: 'setup-body' });
  mount(container, page);
  page.append(body);
  const status = h('p', { class: 'setup-status', role: 'status', attrs: { 'aria-live': 'polite' } });
  body.append(h('p', { class: 'setup-kicker' }, 'YOUR BLOG / YOUR CONTROL'), h('h1', { class: 'page-title' }, standalone ? '连接您的博客' : '连接与配置'),
    h('p', { class: 'page-desc' }, '选择博客、连接 GitHub、设置发布方式。保存后立即生效，下次启动自动恢复。'), status);
  let info;
  try { info = await request('GET', '/api/instance'); }
  catch (err) { status.textContent = err.message; return; }
  if (info.warning) status.textContent = info.warning;
  const settings = info.settings;
  const git = settings.git;
  const deploy = settings.deploy;
  const controls = [];
  const field = (title, input, hint) => { controls.push(input); return h('label', { class: 'field' }, h('span', { class: 'field-label' }, title), input, hint ? h('small', { class: 'hint-inline' }, hint) : null); };
  const input = (value = '', type = 'text') => h('input', { class: 'input', type, value: value || '' });
  const select = (items, value) => h('select', { class: 'input', value }, items.map(([key, text]) => h('option', { value: key, selected: key === value }, text)));
  const checkbox = (checked, text) => h('label', { class: 'setup-check' }, h('input', { type: 'checkbox', checked }), h('span', null, text));
  const card = (step, title, desc, ...nodes) => h('section', { class: 'card setup-card' }, h('div', { class: 'setup-card-heading' }, h('span', { class: 'setup-number' }, step), h('div', null, h('h2', null, title), h('p', { class: 'page-desc' }, desc))), ...nodes);
  let busy = false;
  async function action(task) {
    if (busy) return;
    busy = true; status.textContent = '正在处理，请稍候…'; status.classList.remove('is-error');
    const buttons = Array.from(body.querySelectorAll('button'));
    buttons.forEach(b => b.disabled = true);
    try { await task(); }
    catch (err) { status.textContent = err.message || '操作失败，请重试'; status.classList.add('is-error'); status.scrollIntoView({ block: 'nearest' }); }
    finally { busy = false; buttons.forEach(b => b.disabled = false); }
  }
  const button = (text, task, primary = false) => h('button', { class: primary ? 'btn btn-primary' : 'btn btn-secondary', type: 'button', on: { click: () => action(task) } }, text);
  const root = input(settings.workspaceRoot); root.readOnly = true; root.placeholder = '尚未选择博客';
  const branch = input(git.branch || 'main');
  const folders = h('div', { class: 'setup-folders', hidden: true });
  async function browse(path = '') {
    const result = await request('GET', '/api/instance/folders', { query: { path } });
    folders.hidden = false;
    const list = h('div', { class: 'setup-folder-list' });
    const choose = button('使用这个文件夹', async () => { root.value = result.path; folders.hidden = true; status.textContent = '已选择博客，请检查后保存。'; });
    mount(folders, h('strong', null, '浏览服务器上的文件夹'), h('p', { class: 'setup-path' }, result.path),
      h('div', { class: 'setup-actions' }, result.parent ? button('返回上一级', () => browse(result.parent)) : null, choose, button('关闭', async () => { folders.hidden = true; status.textContent = ''; })), list);
    result.items.forEach(item => list.append(button((item.blog ? '📗 ' : '📁 ') + item.name, () => browse(item.path))));
    status.textContent = '打开博客所在文件夹，然后点击「使用这个文件夹」。';
  }
  const repoUrl = input('', 'url'); repoUrl.placeholder = 'https://github.com/用户名/博客仓库';
  const repoSelect = select([['', '连接后可选择可访问的仓库']], '');
  let repos = [];
  repoSelect.addEventListener('change', () => { const r = repos.find(r => r.url === repoSelect.value); if (r) { repoUrl.value = r.url; branch.value = r.branch; } });
  async function listRepos() {
    repos = await request('GET', '/api/instance/github/repos');
    mount(repoSelect, h('option', { value: '' }, '选择博客仓库'), repos.map(r => h('option', { value: r.url }, r.name)));
    status.textContent = '已读取仓库列表（最近更新的 100 个，也可以直接填入仓库地址）。';
  }
  const token = input('', 'password'); token.autocomplete = 'off'; token.placeholder = '粘贴 GitHub 访问令牌，仅保存在此实例';
  const connected = h('span', { class: 'setup-badge' }, info.githubConnected ? 'GitHub 已连接' : '尚未连接 GitHub');
  const connection = card('01', '选择博客来源', '可以使用服务器已有博客、从 GitHub 克隆，或先体验独立演示。',
    h('div', { class: 'setup-actions' }, button('浏览已有博客', () => browse()), button('创建演示博客', async () => {
      const result = await request('POST', '/api/instance/demo'); root.value = result.workspaceRoot; branch.value = result.branch; status.textContent = result.message;
    })), field('当前博客工作区', root), folders,
    h('details', { class: 'setup-details', open: !info.configured }, h('summary', null, '从 GitHub 连接博客'),
      h('p', { class: 'hint-inline' }, '适用于 content/posts 格式的博客。令牌只需要授权所选仓库的 Contents 读写权限。'),
      h('a', { class: 'link-btn', href: 'https://github.com/settings/personal-access-tokens/new', target: '_blank', rel: 'noopener noreferrer' }, '在 GitHub 网页创建令牌 ↗'),
      field('GitHub 访问令牌', token), h('div', { class: 'setup-actions' }, connected, button('保存并连接', async () => {
        const result = await request('POST', '/api/instance/github', { body: { token: token.value } }); token.value = ''; connected.textContent = '已连接 ' + result.login; await listRepos();
      }), button('读取仓库', listRepos), button('断开连接', async () => { await request('DELETE', '/api/instance/github'); connected.textContent = '已断开'; mount(repoSelect, h('option', { value: '' }, '连接后选择仓库')); status.textContent = '已删除本实例保存的 GitHub 令牌。'; })),
      field('选择仓库', repoSelect), field('或填写仓库地址（也支持公开仓库）', repoUrl), field('仓库与发布分支', branch),
      h('a', { class: 'link-btn', href: 'https://github.com/new', target: '_blank', rel: 'noopener noreferrer' }, '在 GitHub 网页新建仓库 ↗'),
      button('将已保存的博客连接到这个仓库', async () => { if (!info.configured || root.value !== settings.workspaceRoot) throw new Error('请先保存当前博客配置，再连接发布仓库。已有仓库不会被覆盖，分支有冲突时推送会中止。'); await request('POST', '/api/instance/remote', { body: { repository: repoUrl.value, branch: branch.value } }); status.textContent = '当前博客已连接此仓库，检查发布分支后保存即可发布。'; }),
      button('克隆到独立工作区', async () => { const result = await request('POST', '/api/instance/clone', { body: { repository: repoUrl.value, branch: branch.value } }); root.value = result.workspaceRoot; status.textContent = result.message; })));
  const siteUrl = input(settings.siteUrl, 'url');
  const imageUrl = input(settings.imageBaseUrl, 'url');
  const remote = input(git.remoteName || 'origin');
  const author = input(git.authorName);
  const email = input(git.authorEmail, 'email');
  const imageSync = checkbox(git.imageSyncEnabled, '图片使用独立 Git 仓库（images 本身必须是独立仓库）');
  const imageRemote = input(git.imageRemoteName || 'origin'); const imageBranch = input(git.imageBranch || 'main');
  const imageRepositoryUrl = input('', 'url'); imageRepositoryUrl.placeholder = 'https://github.com/用户名/图床仓库';
  const imageStatus = h('p', { class: 'hint-inline' }, '仅连接当前已保存博客的空 images 文件夹，不会覆盖已有图片。');
  if (info.configured) {
    try {
      const existing = await request('GET', '/api/instance/images');
      if (existing.independent) { imageRepositoryUrl.value = existing.repository; imageStatus.textContent = '已检测到独立图床 · ' + existing.branch + '。已有图片保留，无需重新克隆。'; }
    } catch (err) { imageStatus.textContent = err.message; }
  }
  const imageAdvanced = h('details', { class: 'setup-details' }, h('summary', null, '图片独立仓库与同步'),
    field('独立图床 GitHub 仓库', imageRepositoryUrl), imageStatus,
    button('连接独立图床', async () => {
      if (!info.configured || root.value !== settings.workspaceRoot) throw new Error('请先保存当前博客配置，再连接独立图床。');
      const result = await request('POST', '/api/instance/images/clone', { body: { repository: imageRepositoryUrl.value, branch: imageBranch.value } });
      imageSync.querySelector('input').checked = true; imageRemote.value = 'origin';
      status.textContent = result.message; imageStatus.textContent = result.message;
    }), imageSync, field('图片远端', imageRemote), field('图片分支', imageBranch),
    h('p', { class: 'hint-inline' }, '图片与文章在同一仓库时无需开启独立同步，正式发布会一并推送。上传后可在编辑器中直接选图。'));
  const urls = card('02', '站点与图床', '填写读者实际访问的地址，系统会自动生成文章和图片链接。',
    h('div', { class: 'setup-grid' }, field('博客地址', siteUrl), field('图片站点地址', imageUrl, '填写站点根地址，系统自动追加 /images/。同仓库图片可填写博客地址。')),
    h('details', { class: 'setup-details' }, h('summary', null, '提交身份与 Git 设置'), h('div', { class: 'setup-grid' }, field('提交者姓名', author), field('提交者邮箱', email), field('博客远端', remote))), imageAdvanced);
  const enabled = checkbox(deploy.enabled, '开启线上发布');
  const mode = select([['git', 'Git 推送 · 自动提交并推送到托管平台'], ['custom', '已有发布流程 · 自定义命令']], info.configured ? deploy.mode : 'git');
  const preset = select([['none', '仅推送（由 GitHub Actions / Vercel / Netlify 构建）'], ['npm', 'Node / Nuxt / Astro · npm'], ['pnpm', 'Node / Nuxt / Astro · pnpm'], ['hugo', 'Hugo'], ['hexo', 'Hexo'], ['custom', '自行设置检查与构建']], 'custom');
  const test = input(deploy.testCommand); const build = input(deploy.buildCommand);
  preset.addEventListener('change', () => { const values = { none: ['', ''], npm: ['npm ci', 'npm run build'], pnpm: ['pnpm install --frozen-lockfile', 'pnpm run build'], hugo: ['', 'hugo --minify'], hexo: ['npm ci', 'npx hexo generate'] }[preset.value]; if (values) [test.value, build.value] = values; });
  const health = input(deploy.healthUrl, 'url'); health.placeholder = 'https://您的博客/';
  const timeout = input(deploy.timeoutMinutes || 30, 'number'); timeout.min = 1; timeout.max = 120;
  const customFields = ['publishCommand', 'fastPublishCommand', 'dryRunCommand', 'verifyCommand'].map(k => input(deploy[k]));
  const managedFields = h('div', null, field('本地构建预设', preset), h('div', { class: 'setup-grid' }, field('检查 / 安装（可留空）', test), field('构建（可留空）', build)));
  const custom = h('div', null, h('p', { class: 'hint-inline' }, '已有自动化流程可以在网页中设置。命令以服务进程身份执行，仅应由实例管理员配置。'), customFields.map((el, i) => field(['正式发布', '快速发布', '隔离预演', '线上核验'][i] + '命令', el)));
  function updateMode() { managedFields.hidden = mode.value !== 'git'; custom.hidden = mode.value !== 'custom'; }
  mode.addEventListener('change', updateMode); updateMode();
  const publish = card('03', '发布方式', 'Git 推送模式会构建独立快照，检查通过后推送；GitHub Actions、Vercel 等按仓库配置继续部署。', enabled, field('发布模式', mode), managedFields, custom,
    h('div', { class: 'setup-grid' }, field('线上检查地址（可选）', health, '只验证站点可访问，不代表新版本已完成部署。'), field('任务超时（分钟）', timeout)));
  const save = button('保存配置，进入工作台', async () => {
    if (!root.value) throw new Error('请先选择或创建博客');
    await request('PUT', '/api/instance', { body: {
      workspaceRoot: root.value, siteUrl: siteUrl.value.trim(), imageBaseUrl: imageUrl.value.trim(),
      git: { ...git, branch: branch.value.trim(), remoteName: remote.value.trim(), authorName: author.value.trim(), authorEmail: email.value.trim(), imageSyncEnabled: imageSync.querySelector('input').checked, imageRemoteName: imageRemote.value.trim(), imageBranch: imageBranch.value.trim() },
      deploy: { ...deploy, enabled: enabled.querySelector('input').checked, mode: mode.value, testCommand: test.value, buildCommand: build.value, healthUrl: health.value.trim(), timeoutMinutes: Number(timeout.value), autoRepair: false, ...Object.fromEntries(['publishCommand', 'fastPublishCommand', 'dryRunCommand', 'verifyCommand'].map((k, i) => [k, customFields[i].value])) }
    } });
    await loadMe(); await navigate('/admin/', { replace: true });
  }, true);
  body.append(connection, urls, publish, h('div', { class: 'setup-save' }, save, standalone ? button('退出登录', async () => { await logout(); await navigate('/admin/login', { replace: true }); }) : null));
  container.removeAttribute('aria-busy');
}
