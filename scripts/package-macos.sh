#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mvn --batch-mode --no-transfer-progress -DskipTests package
mkdir -p target/package-input
cp target/blog-platform.jar target/package-input/blog-platform.jar
PACKAGE_DIR="$(mktemp -d /tmp/blog-platform-package.XXXXXX)"
trap 'rm -rf -- "$PACKAGE_DIR"' EXIT
jpackage --type app-image --name 'Blog Platform' --app-version 1.1.1 --vendor 'Blog Platform' --description '博客发布台 · 在网页中完成配置与发布' --input target/package-input --main-jar blog-platform.jar --dest "$PACKAGE_DIR/desktop" --java-options '-Dplatform.desktop=true' --add-modules java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.instrument,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.unsupported,jdk.management
cp docs/开始使用.html "$PACKAGE_DIR/desktop/开始使用.html"
ditto "$PACKAGE_DIR/desktop" target/desktop
ditto -c -k --sequesterRsrc --keepParent "$PACKAGE_DIR/desktop" "target/blog-platform-macOS-$(uname -m).zip"
