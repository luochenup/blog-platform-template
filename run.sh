#!/usr/bin/env bash
# 博客发布台 · 一键启动（独立项目，不写入博客仓库）。
# 用法：
#   ./run.sh                                     # 8080 端口，使用 .env 中配置的博客工作区
#   SERVER_PORT=9090 ./run.sh
#   PLATFORM_WORKSPACE_ROOT=/path/to/blog ./run.sh
#   PLATFORM_ADMIN_PASSWORD='your-password' ./run.sh
set -Eeuo pipefail

PLATFORM_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "${PLATFORM_DIR}"

if [[ -f "${PLATFORM_DIR}/.env" ]]; then
    set -a
    # shellcheck disable=SC1091
    source "${PLATFORM_DIR}/.env"
    set +a
fi

if ! command -v mvn >/dev/null 2>&1; then
    echo "未找到 Maven，请先安装 Maven 3.9+，或直接用 IntelliJ IDEA 打开本目录后运行 Blog Platform。" >&2
    exit 1
fi

exec mvn -f "${PLATFORM_DIR}/pom.xml" spring-boot:run "$@"
