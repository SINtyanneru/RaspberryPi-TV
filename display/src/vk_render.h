#ifndef RTV_VK_RENDER_H
#define RTV_VK_RENDER_H
//Vulkan合成レンダラ。オフスクリーンのカラーターゲットへ描き、
//結果を既存のフレームバッファ（XRGB8888）へ読み戻す。
//ターゲットはフレームをまたいで保持されるので、部分再描画（clip範囲だけ
//描き直して読み戻す）がそのまま使える。GPUが無い環境ではlavapipe等の
//ソフトウェア実装でも動く。
#include <stdint.h>

struct vk_renderer;

//画像の合成方法
enum vk_image_mode {
	VK_IMAGE_OPAQUE,	//アルファを無視して上書き（XRGB8888サーフェス、映像）
	VK_IMAGE_ALPHA,		//画素のアルファで合成（ARGB8888サーフェス、字幕）
};

//Vulkanデバイスを用意する。使えるデバイスが無ければNULL
struct vk_renderer *vk_renderer_create(void);
void vk_renderer_destroy(struct vk_renderer *renderer);
const char *vk_renderer_device_name(struct vk_renderer *renderer);

//描画開始。target_idは0=プライマリ面、1=上位キャンバス。
//premul=1ならアルファも含めたプリマルチプライド合成（上位キャンバス用）。
//clip範囲の外は描かれない（scissor）。
void vk_begin(struct vk_renderer *renderer, int target_id, int width, int height, int premul,
	int64_t clip_x0, int64_t clip_y0, int64_t clip_x1, int64_t clip_y1);
//範囲を単色で埋める（合成ではなく上書き。背景・透明化・黒埋め用）
void vk_clear_rect(struct vk_renderer *renderer, int64_t x0, int64_t y0, int64_t x1, int64_t y1, uint32_t color);
void vk_draw_rect(struct vk_renderer *renderer, int64_t x, int64_t y, int64_t width, int64_t height,
	uint8_t r, uint8_t g, uint8_t b, uint8_t a);
void vk_draw_triangle(struct vk_renderer *renderer,
	int64_t x0, int64_t y0, int64_t x1, int64_t y1, int64_t x2, int64_t y2,
	uint8_t r, uint8_t g, uint8_t b, uint8_t a);
void vk_draw_line(struct vk_renderer *renderer, int64_t x0, int64_t y0, int64_t x1, int64_t y1,
	uint8_t r, uint8_t g, uint8_t b, uint8_t a);
void vk_draw_circle(struct vk_renderer *renderer, int64_t cx, int64_t cy, int64_t radius,
	uint8_t r, uint8_t g, uint8_t b, uint8_t a);
//画像（BGRAバイト並び＝ARGB8888/XRGB8888ワード）を最近傍リサイズで描く
void vk_draw_image(struct vk_renderer *renderer, int64_t x, int64_t y, int64_t width, int64_t height,
	const void *pixels, int src_width, int src_height, int src_stride, enum vk_image_mode mode,
	uint8_t r, uint8_t g, uint8_t b, uint8_t a);
//テキストカバレッジ（1画素1バイト）を色付きで描く。実効アルファはa*coverage/255
void vk_draw_coverage(struct vk_renderer *renderer, int64_t x, int64_t y, int width, int height,
	const uint8_t *coverage, int stride, uint8_t r, uint8_t g, uint8_t b, uint8_t a);
//描画終了。clip範囲をdst（XRGB8888、strideは画素数）へ読み戻す
void vk_end(struct vk_renderer *renderer, uint32_t *dst, int dst_stride);

#endif
