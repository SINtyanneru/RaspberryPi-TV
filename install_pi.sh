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

#systemdデーモンのセットアップ（rootで実行する前提なのでUser=は指定しない）
cat > /etc/systemd/system/raspberrypi-tv.service <<'EOF'
[Unit]
Description=RaspberryPi TV
After=getty@tty1.service

[Service]
Type=idle
WorkingDirectory=/opt/raspberrypi-tv/build
ExecStart=/usr/bin/java -jar /opt/raspberrypi-tv/build/raspberrypi_tv-1.0-full.jar
RuntimeDirectory=raspberrypi-tv
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
Restart=no

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable raspberrypi-tv.service

echo "installed: raspberrypi-tv"

#最後に再起動する
echo "再起動します..."
reboot
