#!/bin/sh
#プロジェクト全体のビルド入口。成果物はbuild/へ集める。
set -e
cd "$(dirname "$0")"

if [ "$1" = "clean" ]; then
	./display/build.sh clean
	./hdmi-cec/build.sh clean
	if command -v cargo >/dev/null 2>&1; then
		(cd core-rs && cargo clean)
	fi
	rm -rf build
	exit 0
fi

mkdir -p build
./display/build.sh
./hdmi-cec/build.sh

#core（Rust）をcargoでビルドし、バイナリをbuild/へコピーする
if command -v cargo >/dev/null 2>&1; then
	(cd core-rs && cargo build --release)
	cp core-rs/target/release/raspberrypi-tv-core build/
	echo "built: raspberrypi-tv-core"
else
	echo "core: cargo not found; skipping raspberrypi-tv-core"
fi

#アプリをビルド
./app/build.sh