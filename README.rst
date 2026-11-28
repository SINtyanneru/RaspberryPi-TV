RaspberryPi-TV
==============

Raspberry PiをスマートTV化するシステム。
Java製のコアが全体を統括し、描画は自作のWaylandコンポジタ、
テレビとの連携はHDMI-CECで行う。

構成
----

core/
	コア本体（Java）。メニュー表示、子アプリの起動・管理、
	リモコン代わりのWebUI（ポート80）を持つ。

display/
	描画コンポーネント（C、Waylandコンポジタ）。
	コアとはstdioのバイナリプロトコルで通信する。

hdmi-cec/
	HDMI-CECコンポーネント（Objective-C++、libcec）。
	テレビの電源・音量・リモコンキーをコアへ中継する。

app/partymode/
	子アプリ第1弾。YouTubeの動画をキューに積んで皆で観るアプリ。
	WebUIはポート81。

ビルド
------

プロジェクトルートで::

	./build.sh

成果物は ``build/`` へ集約される。

依存パッケージ
--------------

依存パッケージが増えた場合は、``install_depend.sh`` に
インストールコマンドを書くこと。

ブランチ
--------

develop
	開発用。普段のコミットはここへ。

master
	リリース用。
