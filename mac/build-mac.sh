#!/bin/bash
# macOS 版构建脚本：纯 swiftc，不依赖 Xcode。
# 产物：mac/build/ZCodeRemote.app（ad-hoc 签名，本机可直接 open 运行）。
# 依赖：Command Line Tools（swiftc / codesign），macOS 14+ SDK；首次构建联网下载 Sparkle 更新框架。
set -euo pipefail

# 任何一步失败都给出可读的提示（编译器原始输出在上方），不让 set -e 静默退出。
trap 'echo "✗ mac 构建失败（退出码 $?），详见上方输出。排查：swiftc 报错看文件行号；codesign 失败确认本机可写 mac/build。" >&2' ERR

MAC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_DIR="$MAC_DIR/Sources"
APP_DIR="$MAC_DIR/build/ZCodeRemote.app"
CONTENTS_DIR="$APP_DIR/Contents"
MACOS_DIR="$CONTENTS_DIR/MacOS"

# Sparkle 更新框架：官方预编译发行包（自带 XPC 服务与安装器，swiftc 产不出来），按固定哈希校验后缓存在 build 目录
SPARKLE_VERSION=2.10.1
SPARKLE_SHA256=1a856d2a9edb8e628de88121d7be04cf0e2167f8641650b78fca00b14244cf27
SPARKLE_DIR="$MAC_DIR/build/sparkle"
SPARKLE_ROOT="$SPARKLE_DIR/Sparkle-$SPARKLE_VERSION"
SPARKLE_TARBALL="$SPARKLE_DIR/Sparkle-$SPARKLE_VERSION.tar.xz"
SPARKLE_FRAMEWORK="$SPARKLE_ROOT/Sparkle.framework"

prepare_sparkle() {
    [ -f "$SPARKLE_FRAMEWORK/Sparkle" ] && return
    mkdir -p "$SPARKLE_DIR"
    if [ ! -f "$SPARKLE_TARBALL" ]; then
        echo "→ 下载 Sparkle $SPARKLE_VERSION"
        curl -fsSL --retry 3 -o "$SPARKLE_TARBALL" \
            "https://github.com/sparkle-project/Sparkle/releases/download/$SPARKLE_VERSION/Sparkle-$SPARKLE_VERSION.tar.xz"
    fi
    if ! echo "$SPARKLE_SHA256  $SPARKLE_TARBALL" | shasum -a 256 -c - >/dev/null; then
        echo "✗ Sparkle 发行包哈希不符，已删除：$SPARKLE_TARBALL（检查网络代理是否替换了下载内容）" >&2
        rm -f "$SPARKLE_TARBALL"
        exit 1
    fi
    rm -rf "$SPARKLE_ROOT"
    mkdir -p "$SPARKLE_ROOT"
    tar -xJf "$SPARKLE_TARBALL" -C "$SPARKLE_ROOT"
}

# 收集全部源码（模块按目录划分，但编译为单一目标，模块边界靠 CONTRACT.md 约定）。
sources=()
while IFS= read -r -d '' f; do
    sources+=("$f")
done < <(find "$SRC_DIR" -type f -name '*.swift' -print0 | sort -z)

if [ "${#sources[@]}" -eq 0 ]; then
    echo "✗ 未找到任何 .swift：$SRC_DIR 为空，构建中止。" >&2
    exit 1
fi

prepare_sparkle

echo "→ 编译 ${#sources[@]} 个源文件 → $MACOS_DIR/ZCodeRemote"
mkdir -p "$MACOS_DIR"
# -swift-version 5：沿用 iOS 版代码风格（避免 Swift 6 并发检查误伤移植代码）。
# 运行时从 app 包内的 Frameworks 目录加载 Sparkle，所以把该目录写进 rpath。
swiftc -swift-version 5 -o "$MACOS_DIR/ZCodeRemote" \
    -F "$SPARKLE_ROOT" -framework Sparkle \
    -Xlinker -rpath -Xlinker '@executable_path/../Frameworks' \
    "${sources[@]}"

echo "→ 复制 Info.plist"
cp "$MAC_DIR/Info.plist" "$CONTENTS_DIR/Info.plist"

echo "→ 安装图标"
mkdir -p "$CONTENTS_DIR/Resources"
cp "$MAC_DIR/Resources/AppIcon.icns" "$CONTENTS_DIR/Resources/AppIcon.icns"

echo "→ 嵌入 Sparkle 更新框架"
mkdir -p "$CONTENTS_DIR/Frameworks"
ditto "$SPARKLE_FRAMEWORK" "$CONTENTS_DIR/Frameworks/Sparkle.framework"

echo "→ ad-hoc 签名"
codesign --force --sign - "$APP_DIR"

echo "✓ 构建完成：$APP_DIR"
