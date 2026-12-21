# 博客发布台 · API 契约

## v1.1 可视化初始化与配置

空配置可启动。新实例默认 admin / BlogAdmin123!，首次登录必须改密。GET /api/auth/me 增加 passwordChangeRequired 与 setupRequired；前者为真时除认证与健康检查外返回 403 PASSWORD_CHANGE_REQUIRED，后者为真时业务接口返回 409 SETUP_REQUIRED，配置接口仍可访问。改密注销会话，需重新登录获取 CSRF。

以下接口均需管理员登录，写操作需要 X-XSRF-TOKEN：

| 接口 | 行为 |
| --- | --- |
| GET /api/instance | configured、settings、githubConnected、warning，永不返回令牌 |
| PUT /api/instance | 校验并保存 workspaceRoot、siteUrl、imageBaseUrl、git、deploy，立即生效并持久化 |
| GET /api/instance/folders?path= | 浏览服务器文件夹 |
| POST /api/instance/demo | 创建独立演示 Git 博客及三张配图，返回 workspaceRoot |
| POST /api/instance/github | {token} 验证 GitHub 并私有保存令牌 |
| DELETE /api/instance/github | 删除保存的令牌 |
| GET /api/instance/github/repos | 最近更新的 100 个可访问仓库 |
| POST /api/instance/clone | {repository,branch} 从 GitHub HTTPS 克隆到独立工作区 |
| GET /api/instance/images | 检测当前已保存博客的独立图床仓库与分支 |
| POST /api/instance/images/clone | {repository,branch} 将 GitHub 图床克隆到空 images；已有文件返回 409 IMAGES_NOT_EMPTY，发布期间返回 409 JOB_RUNNING |
| POST /api/instance/remote | {repository} 为已保存博客连接 GitHub 发布仓库，不覆盖远端历史 |

新增 deploy.mode（git / custom）、testCommand、buildCommand、healthUrl。Git 模式不需要 deploy.sh，正式发布捕获源码提交，在另一隔离克隆中检查与构建，通过后推送固定的源码提交；构建生成的受管理文件不进入推送，命令可读取 BLOG_REVISION，DRY_RUN 不推送，VERIFY 只检查 HTTP 可访问性，不验证线上修订号。下方旧版发布说明涉及 deploy.sh 的行为仅适用于 custom 模式。

网页设置优先恢复，启动环境不会重置已经修改的密码。草稿和导入缓存按博客隔离；下方示例中的 data/drafts 为逻辑草稿目录，实际路径由 WorkspaceService 决定。


> 版本：v1.1（2026-12-20，新增「文章导入」接口；编辑器格式工具栏与图片粘贴/拖拽上传复用既有 `/api/preview` 与 `/api/images`）
> 所有接口同源、JSON 编码 UTF-8。除特别说明外都需要登录（Session Cookie）。
> 变更类请求（POST/PUT/PATCH/DELETE）必须携带请求头 `X-XSRF-TOKEN`，值取自 `GET /api/auth/me` 返回的 `csrfToken`。
> 未登录访问 `/api/**` 返回 `401` JSON；权限/CSRF 失败返回 `403` JSON。
> 错误响应统一为：`{ "code": "错误码", "message": "中文提示", "details": {}, "timestamp": "ISO-8601" }`。

## 1. 认证

### GET `/api/auth/me`（免登录）
```json
{ "authenticated": true, "username": "admin", "displayName": "管理员", "csrfToken": "..." }
```
未登录时 `authenticated=false`（仍返回 `csrfToken`，用于登录请求）。

### POST `/api/auth/login`（免登录，无需 CSRF）
请求：`{ "username": "admin", "password": "..." }`
成功：`{ "authenticated": true, "username": "admin", "displayName": "管理员" }`。前端登录成功后重新调用 `/api/auth/me` 获取新的 `csrfToken`。
失败：`401 { "code": "INVALID_CREDENTIALS", "message": "用户名或密码不正确" }`；`429 TOO_MANY_ATTEMPTS` 表示尝试过于频繁。

### POST `/api/auth/logout`
成功 `200 { "ok": true }`。

### POST `/api/auth/password`
请求：`{ "currentPassword": "...", "newPassword": "..." }`（新密码至少 8 位）
成功：`{ "ok": true, "message": "密码已更新" }`。失败：`400 INVALID_CURRENT_PASSWORD` / `WEAK_PASSWORD`。

## 2. 文章与草稿

文章 ID 为 `content/posts` 下相对路径去掉 `.md`，例如 `2025/ruoyi`、`2023/OceanBase 介绍`。草稿 ID 为平台数据目录 `data/drafts` 下相对路径去掉 `.md`。路径中的每一段需要做 URL 编码，但保留 `/` 分隔符。

### 数据结构
`ArticleSummary`：
```json
{
  "id": "2025/ruoyi", "slug": "ruoyi", "title": "若依框架", "description": "...",
  "date": "2025-08-24 01:16:02", "updated": "2025-08-24 03:27:42",
  "image": "https://images.example.com/covers/...", "categories": ["代码"], "tags": ["后端"],
  "type": "tech", "recommend": 1, "status": "PUBLISHED", "origin": "repo",
  "wordCount": 1234, "readingMinutes": 5,
  "fileModifiedAt": "2026-12-19T14:00:00Z", "gitStatus": "M",
  "urlPath": "/2025/ruoyi", "publicUrl": "https://blog.example.com/2025/ruoyi",
  "needsPublish": true
}
```
- `status`: `PUBLISHED` | `DRAFT`；`origin`: `repo`（content/posts）| `local`（平台数据目录 data/drafts）。
- 本地草稿 `status=DRAFT`, `origin=local`, `publicUrl=null`, `gitStatus=null`, `needsPublish=true`。
- 已发布文章：`gitStatus` 非空（`M`/`??` 等）时 `needsPublish=true`。
- `cover` 仅在详情中返回：`{ "title": "...", "subtitle": "...", "icon": "ph:leaf-fill", "focus": 24 }`（可能为 null）。

`ArticleDetail` = `ArticleSummary` + `body`（Markdown 正文）+ `cover` + `extra` 不返回。

`ArticleRequest`：
```json
{
  "id": "2026/hello-world", "title": "标题", "description": "摘要", "date": "2026-12-19 22:00:00",
  "image": "https://images.example.com/images/xxx.webp", "type": "tech",
  "categories": ["代码"], "tags": ["Java"], "recommend": 1,
  "cover": { "title": "Hello", "subtitle": "副标题", "icon": "ph:leaf-fill", "focus": 40 },
  "body": "## Markdown 正文"
}
```
- `title` 必填；`body` 可为空字符串；`date` 省略时使用当前时间；`updated` 由服务端保存时更新。
- `categories` 为空时默认 `["未分类"]`；`tags` 默认 `[]`；`type` 仅 `tech`/`story`；`recommend` 0–99。
- `cover` 可为 null。若填写，`title`/`subtitle`/`icon` 必须非空，`focus` 0–100。
- `id` 只在创建草稿（PUT `/api/drafts/{id}`）时可由前端指定；路径必须安全，禁止 `..`、绝对路径、以 `.` 开头的段。`content/posts/test.md` 被 `.gitignore` 忽略，禁止使用。

### 文章接口
- `GET /api/articles?status=all|published|draft&q=&category=&sort=updated_desc|date_desc|title_asc&page=1&size=10`
  → `{ "items": [ArticleSummary], "total": 8, "page": 1, "size": 10 }`（`size` 最大 100）
- `GET /api/articles/{id}` → `ArticleDetail`（不存在 `404 ARTICLE_NOT_FOUND`）
- `PUT /api/articles/{id}`，请求 `ArticleRequest` → `ArticleDetail`。仅更新已存在文章；不存在返回 `404`。
- `DELETE /api/articles/{id}` → `{ "deleted": true, "id": "..." }`。删除前会把原文件备份到平台数据目录 `data/trash/`，并在 Git 中形成删除变更，需发布才生效。
- `POST /api/articles/{id}/unpublish` → `{ "draft": ArticleDetail }`：把已发布文章移入草稿箱（下次发布后线上下线）。

### 草稿接口
- `GET /api/drafts?q=&page=1&size=50` → `{ "items": [ArticleSummary], "total": 0, "page": 1, "size": 50 }`
- `GET /api/drafts/{id}` → `ArticleDetail`
- `PUT /api/drafts/{id}`，请求 `ArticleRequest` → `ArticleDetail`。若 `content/posts` 已存在同 ID 文章，返回 `409 ARTICLE_EXISTS`。
- `DELETE /api/drafts/{id}` → `{ "deleted": true, "id": "..." }`
- `POST /api/drafts/{id}/publish` → `{ "article": ArticleDetail }`：把草稿写入 `content/posts/{id}.md` 并删除草稿文件。若目标已存在返回 `409 ARTICLE_EXISTS`。

### 其他
- `GET /api/taxonomy` → `{ "categories": [{"name": "代码", "count": 4}], "tags": [{"name": "Java", "count": 2}] }`
- `POST /api/preview`：`{ "body": "Markdown 内容" }` → `{ "html": "<h2>…</h2>", "wordCount": 123, "readingMinutes": 1 }`。HTML 已做安全清理。

## 2b. 说说（生活手记）

说说对应博客的 Nuxt Content collection `novel`（文件在 `<博客工作区>/content/novel/*.md`，页面 `/novel`）。
它和文章一样是**内容**：保存后进入待发布清单，需要在发布中心正式发布后才会更新线上。

### 数据结构 `Moment`
```json
{
  "id": "2025-08-30-1730",
  "title": "", "content": "昨晚被 oncall 折腾到天亮…",
  "description": "", "date": "2025-08-30T17:30:00", "updated": "2025-08-30T17:30:00",
  "location": "郑州", "mood": "", "weather": "",
  "tags": [], "image": "", "video": [], "videoPosters": [],
  "body": "", "gitStatus": "??", "needsPublish": true,
  "fileModifiedAt": "2026-12-20T10:00:00Z",
  "urlPath": "/novel#moment-date-2025-08-30",
  "publicUrl": "https://blog.example.com/novel#moment-date-2025-08-30"
}
```
- `id` 即 `content/novel` 下相对路径去掉 `.md`；新建时文件名由日期自动生成（`yyyy-MM-dd-HHmm`，同分钟再追加 `-2`、`-3`）。
- `date` 使用 `yyyy-MM-ddTHH:mm:ss`（也接受 `yyyy-MM-dd HH:mm`、`yyyy-MM-dd`），与博客 `/novel` 的 `toDate` 兼容。
- `content` 是说说短文（必填，最多 5000 字）；`title`、`description`、`mood`、`weather`、`location`、`tags`、`image`、`video`、`videoPosters` 可选。`body` 为文件末尾的可选 Markdown 正文。

### 接口
- `GET /api/moments?q=&tag=&sort=date_desc|date_asc|updated_desc&page=1&size=20`
  → `{ "items": [Moment], "total": 7, "page": 1, "size": 20, "tags": ["咖啡", "生活"], "all": 7 }`（`all` 为未筛选总数，`tags` 为全部标签）
- `GET /api/moments/{id}` → `Moment`；不存在 `404 MOMENT_NOT_FOUND`；非法路径 `400 INVALID_ID`。
- `POST /api/moments` → `201 Moment`。请求体字段同 `MomentRequest`：`content`（必填）、`title`、`description`、`date`、`mood`、`weather`、`location`、`tags`、`image`、`video`、`videoPosters`。`date` 为空时用当前时间。
- `PUT /api/moments/{id}` → `Moment`。**部分更新语义**：只提交想改的字段；请求中缺省的字段保留原值，显式传空字符串/空数组会清空该字段（`date` 为空时保留原日期）。未知 front matter 字段（如 `recommend`、`hideInfo`）会原样保留。
- `DELETE /api/moments/{id}` → `{ "deleted": true, "id": "..." }`。原文件先备份到 `data/trash/content/novel/`。
- 变更在发布中心归类为 `kind: "moment"`，`pending.moments` 单独计数；`content/novel/*.md` 计入「说说」，不再算「其他文件」。

## 2c. 文章导入

导入中心的两阶段接口：`analyze` 只暂存并返回可审阅的计划，不写博客仓库；`commit` 才真正写入草稿箱或文章库。详细产品说明见 README「文章导入中心」。

### POST `/api/imports/analyze`（multipart/form-data）
- `files`：一个或多个文件（可重复字段）。支持 `.md .markdown .mdx .txt .html .htm .zip` 及配套图片。
- `text`：可选，粘贴的 Markdown 文本（与 files 可同时提供，视为 `粘贴内容.md`）。
- `options`：可选 JSON 字符串：`{ "target":"draft", "conflict":"rename", "downloadRemoteImages":false, "inferMetadata":true, "extractDescription":true, "stripTitleHeading":true, "folderPrefix":"" }`。
  - `target`: `draft`（默认）| `library`；`conflict`: `rename`（默认）| `skip` | `overwrite`；`folderPrefix` 可强制统一 ID 前缀（如 `2026`、`imports/2026`）。

成功 `200 ImportPlan`：
```json
{
  "batchId": "imp-20261220-a1b2c3", "createdAt": "2026-12-20T04:00:00Z",
  "options": { "target": "draft", "conflict": "rename", "downloadRemoteImages": false, "inferMetadata": true, "extractDescription": true, "stripTitleHeading": true, "folderPrefix": "" },
  "items": [ ImportItem ], "summary": { "total": 1, "included": 1, "ready": 1, "conflicts": 0, "duplicates": 0, "errors": 0, "images": 2, "warnings": 1 },
  "warnings": ["批次级提示"]
}
```
`ImportItem`：
```json
{
  "sourceId": "s1", "fileName": "hello.md", "relativePath": "bundle/content/posts/2026/hello.md", "format": "markdown",
  "title": "Hello", "description": "摘要", "date": "2026-03-04 08:30:00", "id": "2026/hello", "target": "draft",
  "conflict": "rename", "conflictState": "none", "existingId": null, "existingTitle": null, "existingStatus": null,
  "duplicateOf": null, "duplicateTitle": null, "duplicateReason": null,
  "included": true, "sourceDraft": false, "type": "tech", "categories": ["代码"], "tags": ["Java"], "recommend": 0,
  "image": "", "cover": null, "wordCount": 120, "readingMinutes": 1, "bodyChars": 300,
  "warnings": ["..."], "errors": [], "metadataSources": ["标题来自 front matter"],
  "images": [ { "original": "./images/a.png", "kind": "local", "fileName": "a.png", "status": "pending", "url": null, "message": "已匹配到上传的本地图片，将在导入时转存图床" } ],
  "body": "清理后的 Markdown 正文", "previewBody": "图片地址已替换为 /api/imports/staging/{batchId}/asset/... 的正文"
}
```
- `conflictState`: `none` | `exists`（磁盘已有同 ID）| `batch_duplicate`（本批次前面的条目已占用同 ID）。`conflict=skip` 时冲突条目默认 `included=false`；有 `errors` 的条目默认不勾选。
- `images[].kind`: `local` | `remote` | `data` | `missing`；`status`: `pending`（待转存）| `kept`（保留原样）| `missing`。commit 后的 outcome 里额外可能出现 `uploaded`。数组顺序是封面（若有）后按正文首次引用顺序排列。
- `duplicateReason` 非空表示疑似重复（标题/正文与已有文章或本批次其他条目相同），仅提示、不阻止导入。
- 源文件与图片暂存在 `<dataDir>/imports/staging/{batchId}/`，12 小时过期。错误：`400 IMPORT_EMPTY` / `IMPORT_BAD_OPTIONS` / `413 FILE_TOO_LARGE`。

### POST `/api/imports/commit`
请求：
```json
{ "batchId": "imp-20261220-a1b2c3", "options": { "target": "draft", "conflict": "rename" },
  "items": [ { "sourceId": "s1", "included": true, "title": "…", "description": "…", "date": "2026-03-04 08:30:00",
    "id": "2026/hello", "target": "draft", "conflict": "rename", "type": "tech",
    "categories": ["代码"], "tags": ["Java"], "recommend": 0, "image": "" } ] }
```
未提供的字段沿用 analyze 阶段的建议值；提交时按最新磁盘状态重新判定冲突（批次内先前写入的条目也算占用）。单条校验失败不影响其他条目。每篇文章的 pending 图片在服务端以阻塞式串行循环处理：上一张图片保存并完成图床同步（或失败回退）后，才会开始下一张，不会并行上传。

成功 `200 ImportResult`：
```json
{ "batchId": "…", "actor": "admin", "finishedAt": "…", "options": { "…" },
  "outcomes": [ { "sourceId": "s1", "fileName": "hello.md", "title": "Hello", "id": "2026/hello", "target": "draft",
      "status": "imported", "message": "已保存到草稿箱", "editUrl": "/admin/drafts/edit?key=2026%2Fhello",
      "urlPath": null, "publicUrl": null, "warnings": [], "images": [ { "…": "…", "status": "uploaded", "url": "https://images.example.com/images/imports/…" } ] } ],
  "total": 1, "imported": 1, "created": 1, "renamed": 0, "overwritten": 0, "skipped": 0, "failed": 0,
  "imagesUploaded": 1, "warnings": [] }
```
- `status`: `imported` | `renamed` | `overwritten` | `skipped` | `failed`；`imported = created + renamed + overwritten`。
- `editUrl`：草稿 `/admin/drafts/edit?key=<encodeURIComponent(id)>`；文章库 `/admin/articles/edit?key=…`。
- 覆盖时旧文件备份到 `data/trash/<timestamp>/imports/...`；成功后暂存目录清理，结果持久化到 `data/imports/history/`，并写 `IMPORT_COMMIT` 审计。
- 错误：`400 IMPORT_BAD_REQUEST` / `VALIDATION_ERROR` / `INVALID_DATE` / `INVALID_ID`（整批级）；`404 IMPORT_BATCH_NOT_FOUND`（不存在或过期）；`409 IMPORT_ALREADY_COMMITTED`（批次已导入，查看历史）。

### 其他导入接口
- `POST /api/imports/discard`，`{ "batchId": "…" }` → `{ "discarded": true, "batchId": "…" }`（幂等，删除暂存）。
- `GET /api/imports/history?limit=10` → `{ "items": [ImportResult] }`（倒序，最多 20 条）。
- `GET /api/imports/staging/{batchId}/asset/{相对路径}` → 暂存图片原始字节（需登录，供第二步预览用）。

## 3. 图床

### `ImageItem`
```json
{
  "path": "covers/2026-12-natural-v1/ruoyi-960.webp", "name": "ruoyi-960.webp",
  "url": "https://images.example.com/images/covers/2026-12-natural-v1/ruoyi-960.webp",
  "markdown": "![ruoyi-960.webp](https://images.example.com/images/covers/2026-12-natural-v1/ruoyi-960.webp)",
  "sizeBytes": 123456, "width": 960, "height": 600, "type": "webp",
  "modifiedAt": "2026-12-19T14:00:00Z", "gitStatus": null,
  "references": 1, "referencedBy": ["content/posts/2025/ruoyi.md"], "unused": false
}
```
- 引用统计覆盖：`content/**/*.md`、平台数据目录 `data/drafts/**/*.md`、`blog.config.ts`、`app/friends.ts`、`shared/post-images.ts`。草稿引用在 `referencedBy` 中显示为 `drafts/<id>.md`。
- `gitStatus` 为 `null`（干净）或 `??`（新文件，尚未同步）等；已删除文件不会出现在列表。列表请求会按节流间隔（默认 30 秒）拉取独立图床仓库远端更新，PicGo 上传的图片也会被纳入。

### 接口
- `GET /api/images?q=&filter=all|unused|referenced|new&sort=modified_desc|name_asc|size_desc&page=1&size=24`（`size` 最大 200）
  → `{ "items": [ImageItem], "total": 129, "page": 1, "size": 24, "folders": ["", "covers"], "stats": { "total": 129, "totalBytes": 55555555, "referenced": 80, "unused": 49, "unusedBytes": 1234567, "newCount": 2 } }`
- `POST /api/images`（`multipart/form-data`：`file` 必填，`folder` 可选，如 `covers/2026-12`）
  → `201 { "item": ImageItem, "duplicate": false, "originalName": "xxx.png", "synced": true, "syncMessage": "已同步到 GitHub 图床，托管平台 将自动部署", "commit": "abc1234..." }`
  - 仅支持 `jpg/jpeg/png/gif/webp/avif`；校验扩展名 + 文件魔数；单文件上限 50MB（超限 `413 FILE_TOO_LARGE`）。
  - 同名同内容文件自动去重（`duplicate=true` 返回已有项）；同名不同内容自动在文件名后加短哈希。
  - 检测到独立图床仓库（`images/.git`）时，只提交并推送该图片到 `配置的远端发布分支` 触发 托管平台 部署；同步失败时本地文件仍保留，响应返回 `synced=false` 与 `syncMessage`。
  - 其他错误：`400 UNSUPPORTED_IMAGE_TYPE`、`400 EMPTY_FILE`、`400 INVALID_FOLDER`。
- `DELETE /api/images?path={相对 images 的路径}&force=false`
  → `200 { "deleted": true, "path": "...", "synced": true, "syncMessage": "已同步到 GitHub 图床，托管平台 将自动部署", "commit": "abc1234..." }`
  - 若图片被引用且 `force=false`：`409 IMAGE_IN_USE`，`details` 为 `{ "references": 2, "referencedBy": ["..."] }`。
  - `force=true` 可强制删除；文件会移动到平台数据目录 `data/trash/images/` 备份。
  - 删除后只提交该路径并从图床仓库推送删除；同步失败时本地删除与备份仍生效，响应返回 `synced=false`。
- `PATCH /api/images?path={相对 images 的路径}`，`{ "name": "new-name.png" }`
  → `200 { "item": ImageItem, "oldPath": "covers/old-name.png", "renamed": true, "updatedReferences": 3, "updatedFiles": ["content/posts/2025/hello-world.md"], "synced": true, "syncMessage": "已同步图片改名到 GitHub 图床，托管平台 将自动部署", "commit": "abc1234..." }`
  - 只修改文件名，目录保持不变；扩展名不可更改，`name` 可省略原扩展名，服务端会保留它。非法字符会按上传规则安全化。
  - 自动改写文章、草稿及相关配置中的旧图片引用，同时保留每处原有的 URL/path 前缀；引用文件写入失败会回滚。
  - 目标名称已存在：`409 IMAGE_NAME_CONFLICT`；尝试修改扩展名：`400 IMAGE_EXTENSION_CHANGE`；名称为空或包含目录分隔符：`400 INVALID_IMAGE_NAME`。
  - 检测到独立图床仓库时只提交并推送旧、新两个路径；同步失败时本地重命名与引用更新仍保留，响应返回 `synced=false`。名称未变化时返回 `renamed=false`。
- `GET /api/images/raw?path={相对路径}` → 图片二进制（供管理界面预览；`Content-Type` 正确，SVG 带 sandbox 响应头；需要登录会话）。

## 4. 发布中心

发布任务会在博客工作区执行由使用者配置的命令。该命令可运行测试与构建、推送至配置的 Git remote，并调用托管平台。任务实时记录日志，同一时间只允许一个任务；自动修复默认关闭。

`PublishJob`：
```json
{
  "id": 12, "type": "PUBLISH", "status": "RUNNING",
  "commitBefore": "a5a1948...", "commitAfter": null,
  "operator": "admin", "exitCode": null, "errorMessage": null,
  "summary": "正在发布…", "createdAt": "2026-12-19T14:00:00Z",
  "startedAt": "2026-12-19T14:00:00.100Z", "finishedAt": null, "durationMs": null,
  "diagnosis": null, "repairOf": null, "autoRepair": null, "autoRepairAttempt": null
}
```
- `type`: `PUBLISH`（正式发布上线）| `FAST_PUBLISH`（快速发布：仅内容改动，跳过本地生产构建但保留测试与完整线上核验）| `DRY_RUN`（隔离构建预演，不推送）| `VERIFY`（只核验线上版本）。
- `status`: `QUEUED` | `RUNNING` | `SUCCESS` | `FAILED` | `CANCELLED`。终态为后三者。
- 失败任务的 `diagnosis` 形如：
```json
{
  "category": "INTERRUPTED_RESTART",
  "title": "平台重启中断了任务，但新版其实已经上线",
  "detail": "……自动修复只会执行只读线上核验，把这次发布补记为成功。",
  "evidence": ["任务记录：…", "任务日志：已推送 abc1234567 到远端发布分支", "Git：…", "线上探测：…"],
  "repairable": true,
  "repairAction": "VERIFY"
}
```
  - `category`：`INTERRUPTED_RESTART`（平台重启打断）、`VERIFY_INCOMPLETE`（已推送但线上核验未完成 / 网关波动）、`BUILD_OR_TEST_FAILED`（构建或测试失败，需人工修复）、`FAST_CONTENT_ONLY`（快速发布检测到非内容改动，需改用正式发布）、`BRANCH_NOT_MAIN`、`NODE_VERSION`、`REMOTE_DIVERGED`、`WORKSPACE_CHANGED`、`PUSH_NETWORK`、`ENV_MISSING`、`UNKNOWN` 等。
  - `repairAction`：`VERIFY`（只读线上核验，不重新构建或推送）| `PUBLISH`（重新发布，需确认无关改动）| `null`（不可自动修复）。
  - `repairOf` 指向被修复的原任务；`autoRepair=true` 表示由平台自动发起；`autoRepairAttempt` 是自动修复序号。

### 接口
- `GET /api/publish/state`
```json
{
  "running": false, "activeJob": null, "lastSuccess": {PublishJob}, "lastFailure": {PublishJob},
  "pending": {
    "total": 5, "articles": 1, "images": 2, "moments": 1, "other": 1,
    "changes": [ { "path": "content/posts/2026/hello.md", "status": "??", "kind": "article" },
                 { "path": "content/novel/2026-12-20-1830.md", "status": "??", "kind": "moment" },
                 { "path": "本地提交 · a1b2c3d 修改首页样式", "status": "LOCAL", "kind": "other" } ]
  },
  "deployEnabled": true, "branch": "main", "commitShort": "a5a1948",
  "siteUrl": "https://blog.example.com"
}
```
- `GET /api/publish/jobs?page=1&size=20` → `{ "items": [PublishJob], "total": 1, "page": 1, "size": 20 }`（按创建时间倒序）
- `GET /api/publish/jobs/{id}` → `PublishJob`
- `GET /api/publish/jobs/{id}/log?offset=0` → `{ "jobId": 12, "content": "...", "nextOffset": 1234, "done": false, "status": "RUNNING" }`
  - 前端每 1.2 秒带上 `nextOffset` 轮询，直到 `done=true`。
- `POST /api/publish`：`{ "type": "PUBLISH", "includeOtherChanges": false }` → `202 { "job": PublishJob }`
  - `type`: `PUBLISH`（正式上线）、`FAST_PUBLISH`（快速上线：仅内容改动，执行 `./deploy.sh --fast`，跳过本地生产构建，但仍运行测试、推送并完成同样的完整线上核验）、`DRY_RUN`（隔离预演）、`VERIFY`（线上核验）。
  - 有任务运行时 `409 JOB_RUNNING`（`details.activeJob`）；未启用 `409 DEPLOY_DISABLED`；没有待发布改动时 `409 NOTHING_TO_PUBLISH`。
  - 待发布类型 `kind`：`article`（`content/posts/**/*.md`）、`moment`（`content/novel/**/*.md`，说说）、`image`（`images/**`）、`other`（其余代码/配置与本地提交）。
  - 当工作区存在文章/说说/图片以外的改动（`pending.other > 0`，如前端代码、配置修改，或领先于 `配置的远端发布分支` 的本地提交），正式发布必须显式传 `includeOtherChanges: true`，否则返回 `409 UNRELATED_CHANGES`（`details.other`、`details.changes`），避免误发布无关改动。预演和核验不受此限制。
  - `FAST_PUBLISH` 为保证准确性只允许纯内容改动：若 `pending.other > 0`，无论是否传 `includeOtherChanges` 都返回 `409 FAST_PUBLISH_REQUIRES_FULL`（`details.other`、`details.changes`），必须改用 `PUBLISH` 先完成本地完整构建校验。`deploy.sh --fast` 本身也会再次检查本次推送快照是否只包含 `content/posts/`、`content/novel/`、`images/` 下的改动。
  - `pending.changes` 中本地提交条目的 `status` 为 `LOCAL`、`kind` 为 `other`、`path` 形如 `本地提交 · a1b2c3d 提交说明`；它们也会被 `deploy.sh` 推送。
- `POST /api/publish/jobs/{id}/cancel` → `200 { "job": PublishJob }`；非运行中 `409 JOB_NOT_RUNNING`。
- `POST /api/publish/jobs/{id}/diagnose` → `200 PublishJob`：重新读取任务日志、Git 与线上页面，刷新该任务的 `diagnosis`（不启动新任务）。
- `POST /api/publish/jobs/{id}/repair`：`{ "includeOtherChanges": false }` → `202 { "job": PublishJob, "diagnosis": PublishDiagnosis }`
  - 按诊断的 `repairAction` 创建修复任务：`VERIFY` 只做线上核验；`PUBLISH` 重新发布当前待发布改动（若含代码/配置改动，必须显式传 `includeOtherChanges: true`，否则 `409 UNRELATED_CHANGES`）。
  - 有任务运行时 `409 JOB_RUNNING`；已修复成功 `409 ALREADY_REPAIRED`（`details.repairJob`）；不可自动修复 `409 JOB_NOT_REPAIRABLE`；已取消 `409 JOB_CANCELLED`。
  - 修复任务成功后会回写原任务为 `SUCCESS`，摘要为「已自动修复并确认上线」，并记录 `PUBLISH_REPAIR_SUCCESS` 审计日志。
  - 同一原任务连续自动修复最多 `platform.deploy.auto-repair-max-attempts` 次（默认 2），之后只保留诊断结论，等待人工处理。
- 服务启动时 `recoverInterruptedJobs` 会把仍在 `QUEUED/RUNNING` 的任务标记为失败，并自动诊断；最近一次失败若可安全修复且 `platform.deploy.auto-repair=true`，会自动创建修复任务（`VERIFY` 优先，避免重复推送）。`BUILD_OR_TEST_FAILED` 等需要修代码的失败不会自动重试。

## 5. 概览、体检、系统

### GET `/api/dashboard`
```json
{
  "workspace": { "path": "/.../blog", "branch": "main", "commit": "a5a1948...", "commitShort": "a5a1948", "isRepo": true,
                 "siteUrl": "https://blog.example.com", "imageBaseUrl": "https://images.example.com", "deployEnabled": true },
  "counts": { "published": 8, "drafts": 2, "totalArticles": 10, "moments": 7, "images": 129, "imageBytes": 55555555,
              "unusedImages": 40, "unusedImageBytes": 123456, "pendingFiles": 3 },
  "recentArticles": [ArticleSummary],
  "recentMoments": [Moment],
  "recentJobs": [PublishJob],
  "pending": { "total": 3, "articles": 1, "images": 2, "moments": 0, "other": 0,
               "changes": [ { "path": "...", "status": "M", "kind": "article" } ] },
  "categories": [ { "name": "代码", "count": 4 } ],
  "lastSuccessJob": {PublishJob},
  "generatedAt": "2026-12-19T14:00:00Z"
}
```

### GET `/api/healthcheck`
```json
{
  "generatedAt": "2026-12-19T14:00:00Z",
  "stats": { "articles": 8, "drafts": 2, "moments": 7, "images": 129, "referencesChecked": 42,
             "missingReferences": 0, "unusedImages": 40, "pendingChanges": 3, "warnings": 4, "errors": 0 },
  "issues": [
    { "severity": "WARNING", "code": "MISSING_DESCRIPTION", "title": "缺少文章摘要",
      "message": "《天气模块》没有填写 description。", "articleId": "2025/weather", "imagePath": null, "momentId": null },
    { "severity": "INFO", "code": "MOMENT_CHANGE_PENDING", "title": "说说改动等待发布",
      "message": "说说《咖啡时光》有尚未上线的修改。", "articleId": null, "imagePath": null, "momentId": "咖啡时光" }
  ],
  "unusedImages": [ { "path": "xxx.png", "url": "https://...", "sizeBytes": 1234 } ]
}
```
- `severity`: `ERROR` | `WARNING` | `INFO`。
- 检查项：空正文、缺摘要、缺日期、缺封面、重复标题、本地图床引用文件缺失、未使用图片、待发布改动、草稿数量、分支是否为配置的发布分支。

### GET `/api/system/info`
```json
{
  "version": "1.0.0", "startedAt": "2026-12-19T14:00:00Z",
  "workspace": { "root": "/.../blog", "dataDir": "/.../blog-platform/data", "branch": "main", "commit": "a5a1948...", "commitShort": "a5a1948" },
  "siteUrl": "https://blog.example.com", "imageBaseUrl": "https://images.example.com",
  "deploy": { "enabled": true, "publishCommand": "./deploy.sh", "dryRunCommand": "./deploy.sh --dry-run", "verifyCommand": "./deploy.sh --verify", "timeoutMinutes": 30 },
  "admin": { "username": "admin", "displayName": "管理员", "passwordSource": "environment|saved|default|generated" },
  "runtime": { "javaVersion": "25.0.2", "os": "Mac OS X ..." },
  "docs": { "swagger": "/swagger-ui.html", "api": "/v3/api-docs" }
}
```

### 操作日志
- `GET /api/audit?page=1&size=20` → `{ "items": [ { "id": 1, "at": "ISO", "actor": "admin", "action": "ARTICLE_SAVE", "target": "2025/ruoyi", "detail": "保存文章" } ], "total": 1, "page": 1, "size": 20 }`
- 动作：`LOGIN`, `LOGOUT`, `PASSWORD_CHANGE`, `ARTICLE_SAVE`, `ARTICLE_DELETE`, `ARTICLE_UNPUBLISH`, `DRAFT_SAVE`, `DRAFT_DELETE`, `DRAFT_PUBLISH`, `IMPORT_COMMIT`, `IMAGE_UPLOAD`, `IMAGE_RENAME`, `IMAGE_DELETE`, `PUBLISH_START`, `PUBLISH_CANCEL`, `PUBLISH_FINISH`。

## 6. 其他
- `GET /api/health`（免登录）→ `{ "status": "UP", "service": "blog-platform" }`
- `/actuator/health`、`/swagger-ui.html`、`/v3/api-docs` 可用。
- 前端静态资源位于 `/admin/`，根路径 `/` 重定向到 `/admin/`；`/admin/` 下的无扩展名路径均回退到 SPA（支持直接刷新深链）。
- 发布台是独立的 `blog-platform/` 项目：源码、`pom.xml` 与 `data/` 都在博客仓库之外，天然不会进入 `deploy.sh` 的发布快照，也不会被算作待发布变更。若显式把 `PLATFORM_DATA_DIR` 指到博客仓库内，服务也会动态忽略该目录。
