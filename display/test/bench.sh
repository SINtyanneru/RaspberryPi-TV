#!/bin/sh
#合成ベンチをビルドして実行する（CPU経路の旧式 vs Vulkan経路、1080p代表シーン）
set -e
cd "$(dirname "$0")/.."
CC=${CC:-clang}
VK_CFLAGS=""
VK_LIBS="-lvulkan"
if pkg-config --exists vulkan 2>/dev/null; then
	VK_CFLAGS=$(pkg-config --cflags vulkan)
	VK_LIBS=$(pkg-config --libs vulkan)
fi
$CC -std=c11 -Wall -Wextra -Wno-unused-parameter -O3 -march=native -g -pthread \
	-Isrc $VK_CFLAGS -o /tmp/rtv-bench test/bench.c src/vk_render.c $VK_LIBS -lm
/tmp/rtv-bench "$@"
