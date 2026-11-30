#!/bin/sh
#プロジェクト全体のビルド入口。成果物はbuild/へ集める。
set -e
cd "$(dirname "$0")"

if [ "$1" = "clean" ]; then
	./display/build.sh clean
	./hdmi-cec/build.sh clean
	if command -v cargo >/dev/null 2>&1; then
		(cd core && cargo clean)
	fi
	rm -rf build
	exit 0
fi

mkdir -p build
./display/build.sh
./hdmi-cec/build.sh

#core（Rust）をcargoでビルドし、バイナリをbuild/へコピーする
#アップデート中は旧coreがbuild/raspberrypi-tv-coreを実行中なので、
#cpで直接上書きするとText file busyで失敗する。別名で置いてからrenameで差し替える
if command -v cargo >/dev/null 2>&1; then
	(cd core && cargo build --release)
	cp core/target/release/raspberrypi-tv-core build/.raspberrypi-tv-core.tmp
	mv build/.raspberrypi-tv-core.tmp build/raspberrypi-tv-core
	echo "built: raspberrypi-tv-core"
else
	echo "core: cargo not found; skipping raspberrypi-tv-core"
fi

#アプリをビルド
./app/build.sh