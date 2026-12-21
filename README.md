# 博客发布台 · Blog Platform

一个可以独立运行的博客管理后台，提供 Markdown 文章编辑、草稿、图片管理、内容导入、说说、内容检查、Git 状态和线上发布入口。项目针对包含 `content/posts/` 与 `images/` 的文件型博客工作区设计，可在自己的博客仓库中继续使用现有构建和托管方式。

发布台源码与博客仓库分开。安装时显式指定你的博客仓库路径，文章和图片写入该工作区；数据库、草稿、发布日志、导入历史和回收备份保存在发布台自己的 `data/` 目录。

## 快速开始

需要 JDK 21+、Maven 3.9+、Git。发布脚本可按你的博客技术栈自行要求 Node.js、pnpm 或其他工具。

```bash
git clone https://github.com/luochenup/blog-platform-template.git blog-platform
cd blog-platform
cp .env.example .env
```

编辑 `.env`，至少设置 `PLATFORM_WORKSPACE_ROOT` 为自己的博客仓库绝对路径。博客仓库需要有 `content/posts/` 与 `images/` 目录，并已通过 Git clone 到本机。

```bash
./run.sh
```

打开 <http://localhost:8080/admin/>。首次启动会生成随机管理员密码并打印在终端，同时写入 `data/initial-admin-password.txt`。登录后可在「系统」里修改密码。

`run.sh` 会自动读取项目根目录的 `.env`。也可以直接在 shell 或服务管理器中设置环境变量。`.env`、`data/`、`workspace-path.txt` 都已加入忽略规则，不会被提交。

## 接入自己的 GitHub 和博客

平台通过博客工作区里的 Git 命令与远端交互。它不会要求 GitHub Personal Access Token，也不会把 GitHub 凭据保存到数据库。请先在运行平台的操作系统用户下配置 GitHub SSH key 或 Git Credential Manager，再把你的博客仓库 clone 到本机，并确认 `git remote -v` 指向你自己的仓库。

在 `.env` 中配置这些变量：

| 变量 | 用途 | 示例 |
| --- | --- | --- |
| `PLATFORM_WORKSPACE_ROOT` | 博客 Git 仓库本地目录 | `/Users/me/sites/my-blog` |
| `PLATFORM_GIT_REMOTE_NAME` | 博客仓库 remote 名称 | `origin` |
| `PLATFORM_GIT_BRANCH` | 发布分支 | `main` 或 `master` |
| `PLATFORM_SITE_URL` | 文章公开 URL 的站点根地址 | `https://blog.example.com` |
| `PLATFORM_IMAGE_BASE_URL` | 图片公开 URL 的根地址 | `https://cdn.example.com` |
| `PLATFORM_GIT_AUTHOR_NAME` | 平台直接提交图片时的 Git 作者名 | `Blog Admin` |
| `PLATFORM_GIT_AUTHOR_EMAIL` | 平台直接提交图片时的 Git 作者邮箱 | `you@example.com` |

如果你已经有博客仓库，但 Git remote 指错，可在博客仓库里修正：

```bash
cd /path/to/your/blog
git remote set-url origin git@github.com:YOUR_NAME/YOUR_BLOG_REPOSITORY.git
git fetch origin
git switch main
```

部署服务器或后台进程必须使用有权访问该 GitHub 仓库的系统账号。不要把 PAT 写进 `.env`、README、命令参数或发布脚本日志。Git SSH key、credential helper 或托管平台 CLI 的登录状态由你在部署主机上管理。

## 配置发布

发布中心在博客工作区目录下执行命令，因此你可以沿用自己的 `deploy.sh`，也可以设置成其他脚本或命令。仓库提供 [通用发布钩子示例](docs/templates/publish-hook.sh)，可复制到博客仓库并按 Astro、Nuxt、Hexo、Hugo、Jekyll 或自己的托管服务调整。通常的工作步骤是运行测试/构建、提交工作区改动、推送到自己的 GitHub 仓库，再由 GitHub Actions 或托管平台部署。

配置并单独测试自己的钩子后，再在 `.env` 中设置：

```dotenv
PLATFORM_DEPLOY_ENABLED=true
PLATFORM_PUBLISH_COMMAND=./deploy.sh
PLATFORM_FAST_PUBLISH_COMMAND=./deploy.sh --fast
PLATFORM_DRY_RUN_COMMAND=./deploy.sh --dry-run
PLATFORM_VERIFY_COMMAND=./deploy.sh --verify
PLATFORM_DEPLOY_TIMEOUT_MINUTES=30
PLATFORM_DEPLOY_AUTO_REPAIR=false
```

四个命令都可以按你的部署流程设置。每次任务会显示实时日志；发布会检查是否存在其他代码改动，并在后台要求显式确认。只有内容改动时才开放快速发布。发布平台是否等待线上版本、以及怎样验证线上版本，由你自己的脚本决定。自动修复默认关闭。

`PLATFORM_IMAGE_GIT_SYNC_ENABLED` 默认为 `false`。只有当博客仓库里的 `images/` 目录本身是另一个独立 Git 仓库，并且你希望上传、改名或删除图片后立即将对应文件推送到远端时，才设置为 `true`。图片仓库的 remote 和分支可用 `PLATFORM_IMAGE_GIT_REMOTE_NAME`、`PLATFORM_IMAGE_GIT_BRANCH` 配置。普通博客仓库不需要开启。

## 主要功能

- Spring Boot 管理后台，登录会话、CSRF 防护、密码哈希和失败限流。
- 文章列表、Markdown 编辑器、实时预览、草稿箱、说说和批量文章导入。
- 图片上传、重命名、引用检查、删除保护与误删备份。
- 内容体检、Git 改动清单、发布任务状态与可追踪日志。
- 站点公开地址、图片地址、Git remote/分支和发布命令由每个使用者自行配置。
- OpenAPI 文档：`/swagger-ui.html`；JSON：`/v3/api-docs`。

## 配置参考

主要变量已列在 [.env.example](.env.example)。常用项：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `SERVER_PORT` | `8080` | 管理后台端口 |
| `PLATFORM_WORKSPACE_ROOT` | 必填 | 你的博客工作区绝对路径；不配置时拒绝启动，不会自动挑选附近目录 |
| `PLATFORM_DATA_DIR` | `./data` | 发布台自身数据目录 |
| `PLATFORM_DATABASE_URL` | 空 | 默认使用 data 目录中的 H2 文件库 |
| `PLATFORM_ADMIN_USERNAME` | `admin` | 初始管理员用户名 |
| `PLATFORM_ADMIN_PASSWORD` | 空 | 留空则首次启动生成随机密码 |
| `PLATFORM_SITE_URL` | `https://blog.example.com` | 你的博客根域名 |
| `PLATFORM_IMAGE_BASE_URL` | `https://images.example.com` | 你的图片根域名 |
| `PLATFORM_GIT_REMOTE_NAME` | `origin` | 博客 Git remote 名称 |
| `PLATFORM_GIT_BRANCH` | `main` | 博客发布分支 |
| `PLATFORM_DEPLOY_ENABLED` | `false` | 是否允许从后台启动发布任务 |
| `PLATFORM_IMAGE_GIT_SYNC_ENABLED` | `false` | 是否自动推送独立图床仓库 |
| `PLATFORM_DEPLOY_AUTO_REPAIR` | `false` | 是否自动创建发布修复任务 |

如果更想用文件指定工作区，把 `workspace-path.example.txt` 复制为 `workspace-path.txt`，写入你的博客仓库路径；环境变量 `PLATFORM_WORKSPACE_ROOT` 优先级更高。

## 本地验证

```bash
./test.sh
```

GitHub Actions 会在推送和 Pull Request 时运行 Maven 测试。CI 只验证平台代码，不会访问你的博客仓库、GitHub 凭据或部署服务。

## 数据和凭据

不要提交 `.env`、管理员初始密码、博客仓库文件、发布日志、运行数据库、SSH 私钥或 GitHub token。公开仓库只包含通用平台源码与不含个人数据的导入样例。

本平台会读写 `PLATFORM_WORKSPACE_ROOT` 中的文章和图片；部署钩子还可以提交、推送或调用云平台。发布默认关闭，并且工作区不会自动发现。启动前请在 `.env` 中确认工作区路径，启用发布前先在该博客仓库里手动测试钩子。

## 兼容范围

平台针对文件型博客工作区编写，文章以 Markdown 文件保存在 `content/posts/`，图片在 `images/`。不同博客对 front matter、说说目录和图片 URL 的处理方式可能不同；可修改发布台的字段映射或在博客构建项目中添加兼容。线上发布使用你自己的命令和 GitHub 权限。
