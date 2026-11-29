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
	libdrm-dev \
	libfreetype-dev libfontconfig-dev \
	libcec-dev libp8-platform-dev libudev-dev \
	openjdk-25-jdk-headless maven \
	git \
	ffmpeg python3-pip pipewire pipewire-pulse wireplumber pulseaudio-utils dbus \
	curl unzip fontconfig

#libp8-platform-devとlibudev-devは、libcec.pcのRequiresを
#pkg-configで解決するために必要（無くてもbuild.sh側で回避はできる）。

#ffmpegはpartymodeの再生・字幕抽出に必須（無いと起動しない）。
#yt-dlpはpartymodeが初回起動時にpipで自動インストールするので、
#ここではpython3-pipだけを用意する。
#音声出力はffmpegのpulse出力を使うため、PulseAudio互換サーバーが要る。
#サービス専用のPipeWire一式（pipewire本体・wireplumber・pipewire-pulse）をsystemdで立てる（install_pi.sh側）。
#pulseaudio-utilsはpactl用（コアがCECの音量操作で使う）。pipewire-pulseだけではpactlが入らない。
#dbusはwireplumberをdbus-run-sessionで起動するために要る。

#UDEV Gothic（テキスト描画用フォント。aptには無いのでGitHubから入れる）
#実機用にrootで実行した場合は/var/raspberrypi-tv配下へ、開発用に一般ユーザーで実行した場合はホームへ入れる
if [ "$(id -u)" = "0" ]; then
	FONT_DIR="/var/raspberrypi-tv/.local/share/fonts"
else
	FONT_DIR="$HOME/.local/share/fonts"
fi
if [ ! -f "$FONT_DIR/UDEVGothic-Regular.ttf" ]; then
	TMP_DIR=$(mktemp -d)
	curl -L -o "$TMP_DIR/udev.zip" https://github.com/yuru7/udev-gothic/releases/download/v2.2.0/UDEVGothic_v2.2.0.zip
	unzip -o -j "$TMP_DIR/udev.zip" \
		"UDEVGothic_v2.2.0/UDEVGothic-Regular.ttf" \
		"UDEVGothic_v2.2.0/UDEVGothic-Bold.ttf" \
		-d "$TMP_DIR"
	mkdir -p "$FONT_DIR"
	cp "$TMP_DIR/UDEVGothic-Regular.ttf" "$TMP_DIR/UDEVGothic-Bold.ttf" "$FONT_DIR/"
	fc-cache -f "$FONT_DIR"
	rm -rf "$TMP_DIR"
	echo "installed: UDEV Gothic"
fi
#display(rtv-display)はfontconfig経由でも探すので、rootのときはfontconfigから見える場所へも置く
if [ "$(id -u)" = "0" ] && [ -f "$FONT_DIR/UDEVGothic-Regular.ttf" ] && [ ! -f /usr/local/share/fonts/UDEVGothic-Regular.ttf ]; then
	mkdir -p /usr/local/share/fonts
	cp "$FONT_DIR/UDEVGothic-Regular.ttf" "$FONT_DIR/UDEVGothic-Bold.ttf" /usr/local/share/fonts/
	fc-cache -f /usr/local/share/fonts
	echo "installed: UDEV Gothic (system)"
fi

echo "setup done"
