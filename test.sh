#!/usr/bin/env bash
# 运行发布台测试（使用临时工作区与内存数据库，不会修改博客内容或触发任何发布）。
set -Eeuo pipefail

PLATFORM_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
cd "${PLATFORM_DIR}"
exec mvn -f "${PLATFORM_DIR}/pom.xml" test "$@"
