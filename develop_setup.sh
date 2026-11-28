#!/bin/sh
#開発環境のセットアップ。ビルドとデバッグに必要なパッケージを入れる。
#Debian（trixie想定）用。Raspberry Piでもそのまま使える。
set -e
cd "$(dirname "$0")"

#共通の依存パッケージはinstall_depend.shに任せる
./install_depend.sh

#開発用に追加で必要なもの（windowバックエンドのテスト用）
sudo apt-get install -y \
	weston

echo "setup done"
