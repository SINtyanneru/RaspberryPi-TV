#ifndef RTV_DISPLAY_INTERNAL_H
#define RTV_DISPLAY_INTERNAL_H
//rtv-display: ラズパイTV用の最小Waylandコンポジタ。
//wl_compositor / wl_shm / wl_output / xdg-shell を実装し、
//クライアントのサーフェスを画面中央に1枚だけ合成するキオスク型。
//標準出力は将来のJava本体とのバイナリプロトコル用に空けるため、
//ログはすべて標準エラーへ出すこと。
#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <wayland-server.h>

#ifdef HAVE_TEXT
#include <ft2build.h>
#include FT_FREETYPE_H
#ifdef HAVE_FONTCONFIG
#include <fontconfig/fontconfig.h>
#endif
#endif

#include "backend.h"
#include "vk_render.h"
#include "xdg-shell-protocol.h"

//rtv-displayのバージョン(--versionで標準出力へ出す。coreの「これについて」画面が読む)
#define RTV_DISPLAY_VERSION "1.2.1"

#define BACKGROUND_COLOR 0xFFDCDCDC
#define WINDOW_WIDTH_FRACTION 2
#define WINDOW_HEIGHT_FRACTION 2

//coreとのバイナリプロトコル（標準入出力）
//要求: [u8 コマンド][u8 引数の数]([u8 サイズ][データ])の繰り返し
//応答: [u8 ステータス]
#define STATUS_OK 0x20
#define STATUS_ERROR 0xFF
#define COMMAND_INIT 0x00
#define COMMAND_CREATE_OBJECT 0x01
#define COMMAND_UPDATE_OBJECT 0x02
#define COMMAND_DELETE_OBJECT 0x03
#define COMMAND_DELETE_ALL_OBJECTS 0x04
#define COMMAND_GET_SIZE 0x05
#define OBJECT_TYPE_RECT 0x01
#define OBJECT_TYPE_TRIANGLE 0x02
#define OBJECT_TYPE_LINE 0x03
#define OBJECT_TYPE_CIRCLE 0x04
#define OBJECT_TYPE_TEXT 0x05
#define OBJECT_TYPE_FRAMEBUFFER 0x06
#define MAX_ARGS 255
#define IN_BUFFER_SIZE 65536

struct proto_arg {
	const uint8_t *data;
	uint8_t size;
};

//coreから作られたオブジェクト。IDとの対応表はこのプロセスが持つ。
//座標フィールドの使い方は種類による:
// 四角形: x,y=左上、width,height
// 三角形: (x,y),(x2,y2),(x3,y3)=3頂点
// 直線: (x,y)=始点、(x2,y2)=終点
// 円: x,y=中心、radius=半径
// テキスト: x,y=左上、size=ピクセルサイズ、text=文字列(UTF-8)
// フレームバッファー: x,y=表示位置、width,height=表示サイズ、
//   src_width,src_height=映像のサイズ(BGRAをソケットから受ける)
struct display_object {
	uint64_t id;
	uint8_t type;
	//重なり順。大きいほど手前に描く。同点なら作成順（seqの小さい順）。
	int64_t z;
	uint64_t seq;
	//座標は符号付き。画面外へはみ出す位置（負の座標）も扱うため
	int64_t x;
	int64_t y;
	uint64_t width;
	uint64_t height;
	int64_t x2;
	int64_t y2;
	int64_t x3;
	int64_t y3;
	uint64_t radius;
	uint64_t size;
	char *text;
	//テキスト用: ラスタライズ済みカバレッジのキャッシュ（毎フレームFreeTypeで描き直すと重いので保持する）
	uint8_t *text_cache;
	int text_cache_width;
	int text_cache_height;
	int64_t text_cache_dx;	//オブジェクトのxからキャッシュ左端までのずれ
	uint64_t text_cache_font_size;	//キャッシュを作ったときのフォントサイズ
	uint64_t src_width;
	uint64_t src_height;
	//フレームバッファー用: 映像受け入れソケットとダブルバッファ
	struct server *server;
	int listen_fd;
	int client_fd;
	struct wl_event_source *listen_source;
	struct wl_event_source *client_source;
	uint8_t *frame_front;
	uint8_t *frame_back;
	size_t frame_size;
	size_t frame_received;
	int has_frame;
	//フレームバッファー用: 受け取り専用スレッド。描画の速さに関係なく読み続けるので、
	//書き込み側（ffmpeg）は描画待ちで止まらない。表示が追いつかないフレームは上書きされる
	pthread_t reader_thread;
	int reader_active;
	int disconnect_pending;	//スレッド側が切断を検知した（後始末はイベントループ側）
	int frame_dirty;	//まだ表示していない新しいフレームがある
	//フレームバッファー用: 1なら画素ごとのアルファで合成する
	//（ハードウェアプレーンは使わず、ソフトウェア描画になる）
	int fb_alpha;
	//フレームバッファー用: ハードウェアプレーン（使える場合だけ）
	struct backend_plane *plane;
	int plane_layer;
	uint8_t *plane_pixels[2];
	uint32_t plane_stride;
	int plane_next;
	uint64_t plane_src_width;
	uint64_t plane_src_height;
	uint8_t r;
	uint8_t g;
	uint8_t b;
	uint8_t a;
	//部分再描画用: 前回描画した時点の見た目の控え（変化検出と比較用）
	int prev_valid;
	uint8_t prev_type;
	int64_t prev_z;
	int64_t prev_x;
	int64_t prev_y;
	uint64_t prev_width;
	uint64_t prev_height;
	int64_t prev_x2;
	int64_t prev_y2;
	int64_t prev_x3;
	int64_t prev_y3;
	uint64_t prev_radius;
	uint64_t prev_size;
	uint64_t prev_src_width;
	uint64_t prev_src_height;
	int prev_fb_alpha;
	uint8_t prev_r;
	uint8_t prev_g;
	uint8_t prev_b;
	uint8_t prev_a;
	uint64_t prev_text_hash;
	int64_t prev_bbox_x0;
	int64_t prev_bbox_y0;
	int64_t prev_bbox_x1;
	int64_t prev_bbox_y1;
	struct wl_list link;
};


struct server {
	struct wl_display *display;
	struct backend *backend;
	struct wl_list surfaces;
	struct wl_list objects;
	uint64_t next_seq;
	uint32_t configure_serial;
	//バックエンド設定（生成は初期化コマンドまで遅延する）
	const char *backend_name;
	const char *dump_path;
	const char *drm_device;
	int width;
	int height;
	//プロトコル受信バッファ
	uint8_t in_buffer[IN_BUFFER_SIZE];
	size_t in_length;
	//再描画の予約（タイマー）。NULLでなければ予約済み
	struct wl_event_source *render_timer_source;
	//部分再描画用。前回描画以降に変わった範囲だけを描き直すための状態
	int force_full_render;	//1なら次回は全面描画する（生成・削除・分割構成の変更時）
	int surface_dirty;	//Waylandサーフェスの内容が変わった
	int clip_valid;	//今回の描画範囲（clip_*）が有効なら1
	int64_t clip_x0;
	int64_t clip_y0;
	int64_t clip_x1;
	int64_t clip_y1;
	int prev_clip_valid;	//前回実際に描いた範囲。ダブルバッファの修復用に今回分と和集合を取る
	int64_t prev_clip_x0;
	int64_t prev_clip_y0;
	int64_t prev_clip_x1;
	int64_t prev_clip_y1;
	//フレームバッファー受け取りスレッドとの連携（表裏バッファの入れ替え保護と起床パイプ）
	pthread_mutex_t frame_mutex;
	int wakeup_fd[2];
	struct wl_event_source *wakeup_source;
	//分割描画（ハードウェアプレーン使用時）。プレーンはプライマリ面より上に
	//置くため、境界（最も下のプレーンFB）より上のオブジェクトは上位キャンバス
	//（最前面のARGBプレーン）へ描き、それ以外は通常のプライマリ面へ描く
	struct backend_plane *top_canvas;
	uint8_t *top_pixels[2];
	uint32_t top_stride;
	int top_next;
	uint32_t *top_shadow;
	int split_valid;
	int64_t split_z;
	uint64_t split_seq;
	//Vulkan合成レンダラ（初回描画時に生成）
	struct vk_renderer *vk;
#ifdef HAVE_TEXT
	//テキスト描画用フォント（UDEV Gothic）。初回利用時に読み込む。
	FT_Library ft_library;
	FT_Face ft_face;
	int ft_failed;
	//主フォントに無い文字用のフォールバックフォント。fontconfigで探して
	//読み込んだものを貯めて使い回す（韓国語・中国語・アラビア語など用）
	struct fallback_font {
		FT_Face face;
		uint64_t size;
	} ft_fallback_list[16];
	int ft_fallback_count;
#endif
};

struct xdg_surface_data;

struct surface {
	struct wl_resource *resource;
	struct wl_resource *buffer;
	struct wl_resource *pending_buffer;
	int has_pending_buffer;
	struct wl_list frame_callbacks;
	struct xdg_surface_data *xdg;
	struct wl_list link;
	struct server *server;
};

struct xdg_surface_data {
	struct wl_resource *resource;
	struct wl_resource *toplevel;
	struct surface *surface;
};


//render.c
uint32_t now_msec(void);
int ensure_font(struct server *server);
int compare_objects(const void *a, const void *b);
void send_frame_callbacks(struct surface *surface);
uint64_t now_usec(void);
uint64_t now_nsec(void);
void schedule_render(struct server *server);

//framebuffer.c: 最後にフレームが表へ入れ替わった時刻(CLOCK_MONOTONIC、ns)
extern uint64_t last_frame_nsec;
//framebuffer.c: 表へ入れ替わったフレームの累計(FPS算出用)
extern uint64_t frame_count;

//render.c: 同期モニタ用スロットへの書き込み(描画時とタイマーから呼ばれる)
void write_sync_slot(uint64_t render_ns);

//framebuffer.c
int framebuffer_wakeup_callback(int fd, uint32_t mask, void *data);
int framebuffer_setup(struct server *server, struct display_object *object);
void framebuffer_close(struct display_object *object);
void update_framebuffer_planes(struct server *server);
void refresh_framebuffer_layers(struct server *server);

//main.c
struct backend *create_backend(struct server *server);

//protocol.c
void text_cache_clear(struct display_object *object);
uint8_t handle_command(struct server *server, uint8_t command, struct proto_arg *args, int argc, uint8_t *payload, size_t *payload_length);
size_t parse_frame(struct server *server, struct proto_arg *args, uint8_t *command_out, int *argc_out);

#endif
