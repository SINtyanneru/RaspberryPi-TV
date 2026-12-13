//合成ベンチ: 1080pの代表シーンをCPU経路（旧render.cの式を写したもの）と
//Vulkan経路（vk_render）で描き、フレーム時間と画素差を比べる。
//使い方: bench [フレーム数]
#define _POSIX_C_SOURCE 200809L
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "vk_render.h"

#define WIDTH 1920
#define HEIGHT 1080
#define SURFACE_WIDTH 1280
#define SURFACE_HEIGHT 720
#define FRAME_SRC_WIDTH 1280
#define FRAME_SRC_HEIGHT 720
#define FRAME_DST_X 160
#define FRAME_DST_Y 90
#define FRAME_DST_WIDTH 1600
#define FRAME_DST_HEIGHT 900
#define TEXT_WIDTH 800
#define TEXT_HEIGHT 60

static uint32_t *cpu_pixels;
static uint32_t *vk_pixels;
static uint32_t *surface_pixels;
static uint32_t *frame_pixels;
static uint8_t *text_coverage;

static uint64_t now_nsec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

//--- CPU経路（旧render.cの合成式そのまま） -----------------------------------

static void cpu_blend_pixel(int64_t x, int64_t y, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0 || x < 0 || y < 0 || x >= WIDTH || y >= HEIGHT) {
		return;
	}
	uint32_t *dst = &cpu_pixels[y * WIDTH + x];
	if (a == 0xFF) {
		*dst = 0xFF000000 | ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
		return;
	}
	uint32_t nr = ((uint32_t)r * a + ((*dst >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
	uint32_t ng = ((uint32_t)g * a + ((*dst >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
	uint32_t nb = ((uint32_t)b * a + (*dst & 0xFF) * (0xFF - a)) / 0xFF;
	*dst = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
}

static void cpu_draw_rect(int64_t x0, int64_t y0, int64_t width, int64_t height, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	int64_t x1 = x0 + width;
	int64_t y1 = y0 + height;
	if (x0 < 0) x0 = 0;
	if (y0 < 0) y0 = 0;
	if (x1 > WIDTH) x1 = WIDTH;
	if (y1 > HEIGHT) y1 = HEIGHT;
	for (int64_t y = y0; y < y1; y++) {
		for (int64_t x = x0; x < x1; x++) {
			uint32_t *dst = &cpu_pixels[y * WIDTH + x];
			if (a == 0xFF) {
				*dst = 0xFF000000 | ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
			} else {
				uint32_t nr = (r * a + ((*dst >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t ng = (g * a + ((*dst >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t nb = (b * a + (*dst & 0xFF) * (0xFF - a)) / 0xFF;
				*dst = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
			}
		}
	}
}

static void cpu_scene(void) {
	//背景
	for (int y = 0; y < HEIGHT; y++) {
		for (int x = 0; x < WIDTH; x++) {
			cpu_pixels[y * WIDTH + x] = 0xFFDCDCDC;
		}
	}
	//Waylandサーフェス（ARGB8888、中央、アルファ合成）
	int dx = (WIDTH - SURFACE_WIDTH) / 2;
	int dy = (HEIGHT - SURFACE_HEIGHT) / 2;
	for (int y = 0; y < SURFACE_HEIGHT; y++) {
		uint32_t *src = &surface_pixels[y * SURFACE_WIDTH];
		for (int x = 0; x < SURFACE_WIDTH; x++) {
			uint32_t px = src[x];
			uint32_t a = px >> 24;
			if (a == 0) {
				continue;
			}
			if (a != 0xFF) {
				uint32_t bg = cpu_pixels[(dy + y) * WIDTH + dx + x];
				uint32_t r = (((px >> 16) & 0xFF) * a + ((bg >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t g = (((px >> 8) & 0xFF) * a + ((bg >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t b = ((px & 0xFF) * a + (bg & 0xFF) * (0xFF - a)) / 0xFF;
				px = 0xFF000000 | (r << 16) | (g << 8) | b;
			}
			cpu_pixels[(dy + y) * WIDTH + dx + x] = px | 0xFF000000;
		}
	}
	//フレームバッファー映像（最近傍リサイズ、不透明）
	for (int y = 0; y < FRAME_DST_HEIGHT; y++) {
		uint64_t sy = (uint64_t)y * FRAME_SRC_HEIGHT / FRAME_DST_HEIGHT;
		for (int x = 0; x < FRAME_DST_WIDTH; x++) {
			uint64_t sx = (uint64_t)x * FRAME_SRC_WIDTH / FRAME_DST_WIDTH;
			uint32_t src = frame_pixels[sy * FRAME_SRC_WIDTH + sx];
			cpu_pixels[(FRAME_DST_Y + y) * WIDTH + FRAME_DST_X + x] = src | 0xFF000000;
		}
	}
	//半透明の矩形20枚
	for (int i = 0; i < 20; i++) {
		cpu_draw_rect(40 + i * 90, 40 + (i % 5) * 30, 300, 120,
			(uint8_t)(30 + i * 10), (uint8_t)(200 - i * 8), 90, 160);
	}
	//円
	{
		int64_t cx = 1500;
		int64_t cy = 800;
		int64_t radius = 200;
		for (int64_t y = cy - radius; y <= cy + radius; y++) {
			int64_t ddy = y - cy;
			uint64_t rest = (uint64_t)(radius * radius - ddy * ddy);
			uint64_t ddx = 0;
			while ((ddx + 1) * (ddx + 1) <= rest) {
				ddx++;
			}
			for (int64_t x = cx - (int64_t)ddx; x <= cx + (int64_t)ddx; x++) {
				cpu_blend_pixel(x, y, 200, 60, 60, 200);
			}
		}
	}
	//三角形
	{
		int64_t vx[3] = {200, 700, 450};
		int64_t vy[3] = {900, 900, 600};
		for (int64_t y = 600; y <= 900; y++) {
			for (int64_t x = 200; x <= 700; x++) {
				int64_t e0 = (x - vx[0]) * (vy[1] - vy[0]) - (y - vy[0]) * (vx[1] - vx[0]);
				int64_t e1 = (x - vx[1]) * (vy[2] - vy[1]) - (y - vy[1]) * (vx[2] - vx[1]);
				int64_t e2 = (x - vx[2]) * (vy[0] - vy[2]) - (y - vy[2]) * (vx[0] - vx[2]);
				int inside = (e0 >= 0 && e1 >= 0 && e2 >= 0) || (e0 <= 0 && e1 <= 0 && e2 <= 0);
				if (inside) {
					cpu_blend_pixel(x, y, 60, 60, 220, 180);
				}
			}
		}
	}
	//テキストカバレッジ
	for (int row = 0; row < TEXT_HEIGHT; row++) {
		for (int col = 0; col < TEXT_WIDTH; col++) {
			uint8_t coverage = text_coverage[row * TEXT_WIDTH + col];
			if (coverage == 0) {
				continue;
			}
			uint8_t alpha = (uint8_t)((uint32_t)255 * coverage / 0xFF);
			cpu_blend_pixel(100 + col, 980 + row, 20, 20, 20, alpha);
		}
	}
}

//--- Vulkan経路 ---------------------------------------------------------------

static struct vk_renderer *renderer;

static void vk_scene(void) {
	vk_begin(renderer, 0, WIDTH, HEIGHT, 0, 0, 0, WIDTH, HEIGHT);
	vk_clear_rect(renderer, 0, 0, WIDTH, HEIGHT, 0xFFDCDCDC);
	int dx = (WIDTH - SURFACE_WIDTH) / 2;
	int dy = (HEIGHT - SURFACE_HEIGHT) / 2;
	vk_draw_image(renderer, dx, dy, SURFACE_WIDTH, SURFACE_HEIGHT,
		surface_pixels, SURFACE_WIDTH, SURFACE_HEIGHT, SURFACE_WIDTH * 4, VK_IMAGE_ALPHA, 0, 0, 0, 0);
	vk_draw_image(renderer, FRAME_DST_X, FRAME_DST_Y, FRAME_DST_WIDTH, FRAME_DST_HEIGHT,
		frame_pixels, FRAME_SRC_WIDTH, FRAME_SRC_HEIGHT, FRAME_SRC_WIDTH * 4, VK_IMAGE_OPAQUE, 0, 0, 0, 0);
	for (int i = 0; i < 20; i++) {
		vk_draw_rect(renderer, 40 + i * 90, 40 + (i % 5) * 30, 300, 120,
			(uint8_t)(30 + i * 10), (uint8_t)(200 - i * 8), 90, 160);
	}
	vk_draw_circle(renderer, 1500, 800, 200, 200, 60, 60, 200);
	vk_draw_triangle(renderer, 200, 900, 700, 900, 450, 600, 60, 60, 220, 180);
	vk_draw_coverage(renderer, 100, 980, TEXT_WIDTH, TEXT_HEIGHT, text_coverage, TEXT_WIDTH, 20, 20, 20, 255);
	vk_end(renderer, vk_pixels, WIDTH);
}

int main(int argc, char **argv) {
	int frame_count = 60;
	if (argc > 1) {
		frame_count = atoi(argv[1]);
	}
	cpu_pixels = malloc(sizeof(uint32_t) * WIDTH * HEIGHT);
	vk_pixels = malloc(sizeof(uint32_t) * WIDTH * HEIGHT);
	surface_pixels = malloc(sizeof(uint32_t) * SURFACE_WIDTH * SURFACE_HEIGHT);
	frame_pixels = malloc(sizeof(uint32_t) * FRAME_SRC_WIDTH * FRAME_SRC_HEIGHT);
	text_coverage = malloc(TEXT_WIDTH * TEXT_HEIGHT);
	for (int y = 0; y < SURFACE_HEIGHT; y++) {
		for (int x = 0; x < SURFACE_WIDTH; x++) {
			uint32_t a = (uint32_t)((x + y) % 256);
			surface_pixels[y * SURFACE_WIDTH + x] = (a << 24) | ((uint32_t)(x % 256) << 16) | ((uint32_t)(y % 256) << 8) | 128;
		}
	}
	for (int y = 0; y < FRAME_SRC_HEIGHT; y++) {
		for (int x = 0; x < FRAME_SRC_WIDTH; x++) {
			frame_pixels[y * FRAME_SRC_WIDTH + x] = ((uint32_t)((x * 255) / FRAME_SRC_WIDTH) << 16) |
				((uint32_t)((y * 255) / FRAME_SRC_HEIGHT) << 8) | (uint32_t)((x ^ y) % 256);
		}
	}
	for (int i = 0; i < TEXT_WIDTH * TEXT_HEIGHT; i++) {
		text_coverage[i] = (uint8_t)((i * 37) % 256);
	}

	//CPU経路
	cpu_scene();
	uint64_t cpu_start = now_nsec();
	for (int i = 0; i < frame_count; i++) {
		cpu_scene();
	}
	uint64_t cpu_elapsed = now_nsec() - cpu_start;
	printf("cpu: %.3f ms/frame (%d frames)\n", (double)cpu_elapsed / frame_count / 1000000.0, frame_count);

	//Vulkan経路
	renderer = vk_renderer_create();
	if (renderer == NULL) {
		printf("vk: renderer create failed\n");
		return 1;
	}
	printf("vk device: %s\n", vk_renderer_device_name(renderer));
	vk_scene();
	uint64_t vk_start = now_nsec();
	for (int i = 0; i < frame_count; i++) {
		vk_scene();
	}
	uint64_t vk_elapsed = now_nsec() - vk_start;
	printf("vk: %.3f ms/frame (%d frames)\n", (double)vk_elapsed / frame_count / 1000000.0, frame_count);

	//画素比較
	int diff_count = 0;
	int max_diff = 0;
	for (int i = 0; i < WIDTH * HEIGHT; i++) {
		uint32_t a = cpu_pixels[i];
		uint32_t b = vk_pixels[i];
		if (a == b) {
			continue;
		}
		diff_count++;
		for (int shift = 0; shift < 32; shift += 8) {
			int d = (int)((a >> shift) & 0xFF) - (int)((b >> shift) & 0xFF);
			if (d < 0) d = -d;
			if (d > max_diff) max_diff = d;
		}
	}
	printf("pixel diff: %d / %d pixels, max channel diff %d\n", diff_count, WIDTH * HEIGHT, max_diff);
	vk_renderer_destroy(renderer);
	return 0;
}
