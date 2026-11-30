#!/bin/sh
#RaspberryPi-TVをRaspberry Piへインストールする。
#リポジトリのルートで、rootで実行すること。
set -e
cd "$(dirname "$0")"

INSTALL_DIR="/opt/raspberrypi-tv"

#rootで実行していることの確認
if [ "$(id -u)" != "0" ]; then
	echo "install_pi.sh: rootで実行してください" >&2
	exit 1
fi

#依存パッケージを入れる
./install_depend.sh

#インストール先へ配置する（アップデートでJGitが使うため、.gitごとコピーする）
if [ "$(pwd)" != "$INSTALL_DIR" ]; then
	mkdir -p "$INSTALL_DIR"
	cp -a ./. "$INSTALL_DIR/"
fi

#ビルドする
cd "$INSTALL_DIR"
./build.sh

#データ置き場と設定ディレクトリ（設定ディレクトリはセルフチェックで必須）
mkdir -p /var/raspberrypi-tv
mkdir -p /etc/raspberrypi_tv

#ランタイムディレクトリはtmpfilesで用意する。複数ユニットでRuntimeDirectoryを共有すると、
#1つを再起動したときにディレクトリごと消えて、残りのデーモンのソケットが見えなくなるため
cat > /etc/tmpfiles.d/raspberrypi-tv.conf <<'EOF'
d /run/raspberrypi-tv 0755 root root -
EOF
systemd-tmpfiles --create /etc/tmpfiles.d/raspberrypi-tv.conf

#systemdデーモンのセットアップ（rootで実行する前提なのでUser=は指定しない）
#音声はpartymodeのffmpegがALSAへ直接出すので、音声サーバーは立てない
cat > /etc/systemd/system/raspberrypi-tv.service <<'EOF'
[Unit]
Description=RaspberryPi TV
After=getty@tty1.service

[Service]
Type=idle
WorkingDirectory=/opt/raspberrypi-tv/build
ExecStart=/usr/bin/java -XX:+UseZGC -XX:ConcGCThreads=1 -jar /opt/raspberrypi-tv/build/raspberrypi_tv-1.6.0-full.jar
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
#再生(ffmpeg・display)を邪魔しないよう、この木全体の優先度を上げる
Nice=-15
Restart=no

[Install]
WantedBy=multi-user.target
EOF

#旧バージョンの音声用PipeWire一式が残っていたら止めて撤去する
#（動いているとHDMIのALSAデバイスを掴んだままになり、ffmpegが直接開けなくなるため）
systemctl disable --now raspberrypi-tv-pipewire.service raspberrypi-tv-wireplumber.service raspberrypi-tv-pipewire-pulse.service 2>/dev/null || true
rm -f /etc/systemd/system/raspberrypi-tv-pipewire.service /etc/systemd/system/raspberrypi-tv-wireplumber.service /etc/systemd/system/raspberrypi-tv-pipewire-pulse.service
rm -f /etc/wireplumber/wireplumber.conf.d/50-rtv-default-sink.conf

systemctl daemon-reload
systemctl enable raspberrypi-tv.service

echo "installed: raspberrypi-tv"

#最後に再起動する
echo "再起動します..."
reboot
