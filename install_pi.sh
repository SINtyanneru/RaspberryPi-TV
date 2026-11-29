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
#音声用PipeWire一式:コアと同じXDG_RUNTIME_DIRで動かし、Pulse互換ソケットをサービス内から使えるようにする
cat > /etc/systemd/system/raspberrypi-tv-pipewire.service <<'EOF'
[Unit]
Description=RaspberryPi TV PipeWire
Before=raspberrypi-tv.service

[Service]
Type=simple
ExecStart=/usr/bin/pipewire
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
Restart=no

[Install]
WantedBy=multi-user.target
EOF

cat > /etc/systemd/system/raspberrypi-tv-wireplumber.service <<'EOF'
[Unit]
Description=RaspberryPi TV WirePlumber
After=raspberrypi-tv-pipewire.service
Before=raspberrypi-tv.service

[Service]
Type=simple
#WirePlumberはセッションD-Busが無いと起動直後に終了してしまうので、専用のバスを抱かせる
ExecStart=/usr/bin/dbus-run-session -- /usr/bin/wireplumber
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
Restart=no

[Install]
WantedBy=multi-user.target
EOF

cat > /etc/systemd/system/raspberrypi-tv-pipewire-pulse.service <<'EOF'
[Unit]
Description=RaspberryPi TV PipeWire Pulse
After=raspberrypi-tv-pipewire.service
Before=raspberrypi-tv.service

[Service]
Type=simple
ExecStart=/usr/bin/pipewire-pulse
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
Restart=no

[Install]
WantedBy=multi-user.target
EOF

cat > /etc/systemd/system/raspberrypi-tv.service <<'EOF'
[Unit]
Description=RaspberryPi TV
After=getty@tty1.service raspberrypi-tv-pipewire.service raspberrypi-tv-wireplumber.service raspberrypi-tv-pipewire-pulse.service
Wants=raspberrypi-tv-pipewire.service raspberrypi-tv-wireplumber.service raspberrypi-tv-pipewire-pulse.service

[Service]
Type=idle
WorkingDirectory=/opt/raspberrypi-tv/build
ExecStart=/usr/bin/java -jar /opt/raspberrypi-tv/build/raspberrypi_tv-1.0-full.jar
Environment=XDG_RUNTIME_DIR=/run/raspberrypi-tv
Restart=no

[Install]
WantedBy=multi-user.target
EOF

#音声のデフォルト出力先をテレビ(HDMI)に固定する。
#Pi 4にはファームウェア側の音声(mailbox)もあり、そちらがデフォルトに選ばれるとテレビから音が出ないため、
#vc4のHDMI0シンクをWirePlumberの既定として指定しておく（コア側でもpactlで同じ指定をする保険あり）
mkdir -p /etc/wireplumber/wireplumber.conf.d
cat > /etc/wireplumber/wireplumber.conf.d/50-rtv-default-sink.conf <<'EOF'
wireplumber.settings = {
  default.configured.audio.sink = "alsa_output.platform-fef00700.hdmi.hdmi-stereo"
}

#出力ノードをサスペンドしない(サスペンドするとストリームが来ても復帰せず無音になるため)
monitor.alsa.rules = [
  {
    matches = [
      {
        node.name = "~alsa_output.*"
      }
    ]
    actions = {
      update-props = {
        session.suspend-timeout-seconds = 0
      }
    }
  },
  {
    #HDMIシンクはS16LE/48kHzに固定する(既定のS32LEだとvc4のMAI経由で無音になるため。
    #speaker-testのplughw(S16LE変換)では鳴ることを実機で確認済み)
    matches = [
      {
        node.name = "alsa_output.platform-fef00700.hdmi.hdmi-stereo"
      }
    ]
    actions = {
      update-props = {
        audio.format = "S16LE"
        audio.rate = 48000
      }
    }
  }
]
EOF

systemctl daemon-reload
systemctl enable raspberrypi-tv-pipewire.service raspberrypi-tv-wireplumber.service raspberrypi-tv-pipewire-pulse.service raspberrypi-tv.service

echo "installed: raspberrypi-tv"

#最後に再起動する
echo "再起動します..."
reboot
