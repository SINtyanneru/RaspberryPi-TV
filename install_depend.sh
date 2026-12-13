#!/bin/sh
#RaspberryPi-TVの依存パッケージをインストールする。
#Debian（trixie想定）用。Raspberry Pi OSでもそのまま使える。
#依存パッケージが増えたら、ここにインストールコマンドを足すこと。
set -e
cd "$(dirname "$0")"

sudo apt-get update
sudo apt-get install -y \
	clang gcc pkg-config \
	libwayland-dev libwayland-bin \
	libvulkan-dev mesa-vulkan-drivers \
	libdrm-dev \
	libfreetype-dev libfontconfig-dev \
	libcec-dev libp8-platform-dev libudev-dev \
	openjdk-25-jdk-headless maven \
	cargo rustc \
	git \
	ffmpeg python3-pip \
	curl unzip fontconfig \
	fonts-noto-cjk fonts-noto-core

#libp8-platform-devとlibudev-devは、libcec.pcのRequiresを
#pkg-configで解決するために必要（無くてもbuild.sh側で回避はできる）。

#VAAPIドライバ（Intel GPUのハードウェアデコード用。partymodeが使う）
#i965-va-driverはamd64専用パッケージなので、arm64（Pi）では入れない
if [ "$(dpkg --print-architecture)" = "amd64" ]; then
	sudo apt-get install -y i965-va-driver vainfo
fi

#ffmpegはpartymodeの再生・字幕抽出に必須（無いと起動しない）。
#yt-dlpはpartymodeが初回起動時にpipで自動インストールするので、
#ここではpython3-pipだけを用意する。
#音声出力はffmpegのALSA出力でHDMIへ直接出す（PipeWire経由では音が出なかったため、音声サーバーは使わない）。
#音量はコアがCECでテレビ側を操作する。

#フォールバックフォント（上のapt行のfonts-noto-cjk / fonts-noto-core）:
#UDEV Gothicに無い文字はdisplayがfontconfigでその文字を持つフォントを探して描く。
#fonts-noto-cjk=韓国語・中国語簡体字/繁体字、fonts-noto-core=アラビア語・ヘブライ語・拡張ラテン文字（エスペラント語のĉやフランス語のœなど）。

#UDEV Gothic（テキスト描画用フォント。aptには無いのでGitHubから入れる）
#通常版は全角スペースが可視化されるので、可視化されない版(HS)を使う
#実機用にrootで実行した場合は/var/raspberrypi-tv配下へ、開発用に一般ユーザーで実行した場合はホームへ入れる
if [ "$(id -u)" = "0" ]; then
	FONT_DIR="/var/raspberrypi-tv/.local/share/fonts"
else
	FONT_DIR="$HOME/.local/share/fonts"
fi
#入っているフォントがHS版かどうかはファイルの有無ではなくファミリー名で判定する
#（通常版が入っている実機でも、更新時にHS版へ入れ替わるように）
FONT_HS=""
if [ -f "$FONT_DIR/UDEVGothic-Regular.ttf" ] && fc-scan --format '%{family}' "$FONT_DIR/UDEVGothic-Regular.ttf" 2>/dev/null | grep -q "UDEV Gothic HS"; then
	FONT_HS="1"
fi
if [ -z "$FONT_HS" ]; then
	TMP_DIR=$(mktemp -d)
	curl -L -o "$TMP_DIR/udev.zip" https://github.com/yuru7/udev-gothic/releases/download/v2.2.0/UDEVGothic_HS_v2.2.0.zip
	unzip -o -j "$TMP_DIR/udev.zip" \
		"UDEVGothic_HS_v2.2.0/UDEVGothicHS-Regular.ttf" \
		"UDEVGothic_HS_v2.2.0/UDEVGothicHS-Bold.ttf" \
		-d "$TMP_DIR"
	mkdir -p "$FONT_DIR"
	#display側はUDEVGothic-Regular.ttfという名前で探すので、HS版もその名前で入れる
	cp "$TMP_DIR/UDEVGothicHS-Regular.ttf" "$FONT_DIR/UDEVGothic-Regular.ttf"
	cp "$TMP_DIR/UDEVGothicHS-Bold.ttf" "$FONT_DIR/UDEVGothic-Bold.ttf"
	fc-cache -f "$FONT_DIR"
	rm -rf "$TMP_DIR"
	echo "installed: UDEV Gothic HS"
fi
#display(rtv-display)はfontconfig経由でも探すので、rootのときはfontconfigから見える場所へも置く
if [ "$(id -u)" = "0" ] && [ -f "$FONT_DIR/UDEVGothic-Regular.ttf" ] && ! cmp -s "$FONT_DIR/UDEVGothic-Regular.ttf" /usr/local/share/fonts/UDEVGothic-Regular.ttf 2>/dev/null; then
	mkdir -p /usr/local/share/fonts
	cp "$FONT_DIR/UDEVGothic-Regular.ttf" "$FONT_DIR/UDEVGothic-Bold.ttf" /usr/local/share/fonts/
	fc-cache -f /usr/local/share/fonts
	echo "installed: UDEV Gothic (system)"
fi

echo "setup done"
