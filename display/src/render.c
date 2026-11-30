#include "display_internal.h"

uint32_t now_msec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint32_t)(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

uint64_t now_usec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000 + (uint64_t)ts.tv_nsec / 1000;
}

uint64_t now_nsec(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000000 + (uint64_t)ts.tv_nsec;
}

//同期モニタ用の共有スロット(tmpfs)へ、描画時刻と最終フレーム到着時刻、
//入れ替わったフレームの累計を書く。各プロセスが時刻を取得するたびに自分の
//スロットへ書いておき、partymodeのWebUIが読み比べて「各プロセスが生きて
//時刻を取り続けているか」を見せる。描画が無い間も古く見えないよう、
//main.cのタイマーからも100msごとに呼ばれる
void write_sync_slot(uint64_t render_ns) {
	mkdir("/dev/shm/rtv-sync", 0777);
	FILE *fp = fopen("/dev/shm/rtv-sync/display.tmp", "w");
	if (fp == NULL) {
		return;
	}
	fprintf(fp, "%llu %llu %llu", (unsigned long long)render_ns, (unsigned long long)last_frame_nsec, (unsigned long long)frame_count);
	fclose(fp);
	rename("/dev/shm/rtv-sync/display.tmp", "/dev/shm/rtv-sync/display");
}

//--- 合成 -----------------------------------------------------------------

//座標計算用にu64をint64へ飽和させる（画面より遥かに大きい値は丸めてよい）
static int64_t sat_coord(int64_t value) {
	if (value > (1 << 24)) {
		return 1 << 24;
	}
	if (value < -(1 << 24)) {
		return -(1 << 24);
	}
	return value;
}

static uint64_t isqrt_u64(uint64_t value) {
	uint64_t root = (uint64_t)sqrt((double)value);
	while ((root + 1) * (root + 1) <= value) {
		root++;
	}
	while (root * root > value) {
		root--;
	}
	return root;
}

//1画素をアルファ合成で描く（範囲外・完全透明なら何もしない）
static void blend_pixel(struct server *server, int64_t x, int64_t y, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	struct backend *backend = server->backend;
	if (a == 0 || x < 0 || y < 0 || x >= backend->width || y >= backend->height) {
		return;
	}
	//部分再描画中は、変更範囲の外は描かない
	if (server->clip_valid && (x < server->clip_x0 || x >= server->clip_x1 || y < server->clip_y0 || y >= server->clip_y1)) {
		return;
	}
	uint32_t *dst = &backend->pixels[y * backend->width + x];
	if (a == 0xFF) {
		*dst = 0xFF000000 | ((uint32_t)r << 16) | ((uint32_t)g << 8) | b;
		return;
	}
	if (server->premul) {
		//上位キャンバス用: 下地はプリマルチプライド済みとして、アルファも含めて合成する
		uint32_t ia = 0xFF - a;
		uint32_t na = a + ((*dst >> 24) * ia) / 0xFF;
		uint32_t nr = ((uint32_t)r * a + ((*dst >> 16) & 0xFF) * ia) / 0xFF;
		uint32_t ng = ((uint32_t)g * a + ((*dst >> 8) & 0xFF) * ia) / 0xFF;
		uint32_t nb = ((uint32_t)b * a + (*dst & 0xFF) * ia) / 0xFF;
		*dst = (na << 24) | (nr << 16) | (ng << 8) | nb;
		return;
	}
	uint32_t nr = ((uint32_t)r * a + ((*dst >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
	uint32_t ng = ((uint32_t)g * a + ((*dst >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
	uint32_t nb = ((uint32_t)b * a + (*dst & 0xFF) * (0xFF - a)) / 0xFF;
	*dst = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
}

static void draw_rect(struct server *server, struct display_object *object) {
	struct backend *backend = server->backend;
	int64_t width = backend->width;
	int64_t height = backend->height;
	int64_t x0 = sat_coord(object->x);
	int64_t y0 = sat_coord(object->y);
	int64_t x1 = x0 + sat_coord((int64_t)object->width);
	int64_t y1 = y0 + sat_coord((int64_t)object->height);
	//画面と重なる部分だけに切り取る（負の座標で左・上にはみ出していても描く）
	if (x1 <= 0 || y1 <= 0 || x0 >= width || y0 >= height) {
		return;
	}
	if (x0 < 0) {
		x0 = 0;
	}
	if (y0 < 0) {
		y0 = 0;
	}
	if (x1 > width) {
		x1 = width;
	}
	if (y1 > height) {
		y1 = height;
	}
	if (server->clip_valid) {
		if (x0 < server->clip_x0) {
			x0 = server->clip_x0;
		}
		if (y0 < server->clip_y0) {
			y0 = server->clip_y0;
		}
		if (x1 > server->clip_x1) {
			x1 = server->clip_x1;
		}
		if (y1 > server->clip_y1) {
			y1 = server->clip_y1;
		}
		if (x0 >= x1 || y0 >= y1) {
			return;
		}
	}
	for (int64_t y = y0; y < y1; y++) {
		for (int64_t x = x0; x < x1; x++) {
			uint32_t *dst = &backend->pixels[y * width + x];
			if (object->a == 0xFF) {
				*dst = 0xFF000000 | ((uint32_t)object->r << 16) | ((uint32_t)object->g << 8) | object->b;
			} else if (server->premul) {
				//上位キャンバス用: 下地はプリマルチプライド済みとして、アルファも含めて合成する
				uint32_t a = object->a;
				uint32_t ia = 0xFF - a;
				uint32_t na = a + ((*dst >> 24) * ia) / 0xFF;
				uint32_t r = (object->r * a + ((*dst >> 16) & 0xFF) * ia) / 0xFF;
				uint32_t g = (object->g * a + ((*dst >> 8) & 0xFF) * ia) / 0xFF;
				uint32_t b = (object->b * a + (*dst & 0xFF) * ia) / 0xFF;
				*dst = (na << 24) | (r << 16) | (g << 8) | b;
			} else {
				uint32_t a = object->a;
				uint32_t r = (object->r * a + ((*dst >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t g = (object->g * a + ((*dst >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
				uint32_t b = (object->b * a + (*dst & 0xFF) * (0xFF - a)) / 0xFF;
				*dst = 0xFF000000 | (r << 16) | (g << 8) | b;
			}
		}
	}
}

static int64_t edge_function(int64_t ax, int64_t ay, int64_t bx, int64_t by, int64_t px, int64_t py) {
	return (px - ax) * (by - ay) - (py - ay) * (bx - ax);
}

static void draw_triangle(struct server *server, struct display_object *object) {
	struct backend *backend = server->backend;
	int64_t vx[3];
	int64_t vy[3];
	vx[0] = sat_coord(object->x);
	vy[0] = sat_coord(object->y);
	vx[1] = sat_coord(object->x2);
	vy[1] = sat_coord(object->y2);
	vx[2] = sat_coord(object->x3);
	vy[2] = sat_coord(object->y3);
	int64_t min_x = vx[0];
	int64_t max_x = vx[0];
	int64_t min_y = vy[0];
	int64_t max_y = vy[0];
	for (int i = 1; i < 3; i++) {
		if (vx[i] < min_x) min_x = vx[i];
		if (vx[i] > max_x) max_x = vx[i];
		if (vy[i] < min_y) min_y = vy[i];
		if (vy[i] > max_y) max_y = vy[i];
	}
	if (min_x < 0) min_x = 0;
	if (min_y < 0) min_y = 0;
	if (max_x > backend->width - 1) max_x = backend->width - 1;
	if (max_y > backend->height - 1) max_y = backend->height - 1;
	for (int64_t y = min_y; y <= max_y; y++) {
		for (int64_t x = min_x; x <= max_x; x++) {
			int64_t e0 = edge_function(vx[0], vy[0], vx[1], vy[1], x, y);
			int64_t e1 = edge_function(vx[1], vy[1], vx[2], vy[2], x, y);
			int64_t e2 = edge_function(vx[2], vy[2], vx[0], vy[0], x, y);
			int inside = (e0 >= 0 && e1 >= 0 && e2 >= 0) || (e0 <= 0 && e1 <= 0 && e2 <= 0);
			if (inside) {
				blend_pixel(server, x, y, object->r, object->g, object->b, object->a);
			}
		}
	}
}

static void draw_line(struct server *server, struct display_object *object) {
	struct backend *backend = server->backend;
	int64_t x0 = sat_coord(object->x);
	int64_t y0 = sat_coord(object->y);
	int64_t x1 = sat_coord(object->x2);
	int64_t y1 = sat_coord(object->y2);
	int64_t dx = x1 - x0;
	int64_t dy = y1 - y0;
	int64_t adx = dx < 0 ? -dx : dx;
	int64_t ady = dy < 0 ? -dy : dy;
	int64_t steps = adx > ady ? adx : ady;
	if (steps == 0) {
		blend_pixel(server, x0, y0, object->r, object->g, object->b, object->a);
		return;
	}
	//Liang-Barsky法で、画面内に入る区間[t0,t1]だけを描く
	double t0 = 0.0;
	double t1 = 1.0;
	double p[4] = {-(double)dx, (double)dx, -(double)dy, (double)dy};
	double q[4] = {(double)x0, (double)(backend->width - 1 - x0), (double)y0, (double)(backend->height - 1 - y0)};
	for (int i = 0; i < 4; i++) {
		if (p[i] == 0.0) {
			if (q[i] < 0.0) {
				return;
			}
			continue;
		}
		double t = q[i] / p[i];
		if (p[i] < 0.0) {
			if (t > t1) {
				return;
			}
			if (t > t0) {
				t0 = t;
			}
		} else {
			if (t < t0) {
				return;
			}
			if (t < t1) {
				t1 = t;
			}
		}
	}
	int64_t i_from = (int64_t)ceil(t0 * (double)steps);
	int64_t i_to = (int64_t)floor(t1 * (double)steps);
	for (int64_t i = i_from; i <= i_to; i++) {
		int64_t x = x0 + (int64_t)llround((double)dx * (double)i / (double)steps);
		int64_t y = y0 + (int64_t)llround((double)dy * (double)i / (double)steps);
		blend_pixel(server, x, y, object->r, object->g, object->b, object->a);
	}
}

static void draw_circle(struct server *server, struct display_object *object) {
	struct backend *backend = server->backend;
	int64_t cx = sat_coord(object->x);
	int64_t cy = sat_coord(object->y);
	int64_t radius = sat_coord(object->radius);
	int64_t y_from = cy - radius;
	if (y_from < 0) {
		y_from = 0;
	}
	int64_t y_to = cy + radius;
	if (y_to > backend->height - 1) {
		y_to = backend->height - 1;
	}
	if (server->clip_valid) {
		if (y_from < server->clip_y0) {
			y_from = server->clip_y0;
		}
		if (y_to > server->clip_y1 - 1) {
			y_to = server->clip_y1 - 1;
		}
	}
	for (int64_t y = y_from; y <= y_to; y++) {
		int64_t dy = y - cy;
		uint64_t dx = isqrt_u64((uint64_t)(radius * radius - dy * dy));
		int64_t x_from = cx - (int64_t)dx;
		if (x_from < 0) {
			x_from = 0;
		}
		int64_t x_to = cx + (int64_t)dx;
		if (x_to > backend->width - 1) {
			x_to = backend->width - 1;
		}
		if (server->clip_valid) {
			if (x_from < server->clip_x0) {
				x_from = server->clip_x0;
			}
			if (x_to > server->clip_x1 - 1) {
				x_to = server->clip_x1 - 1;
			}
		}
		for (int64_t x = x_from; x <= x_to; x++) {
			blend_pixel(server, x, y, object->r, object->g, object->b, object->a);
		}
	}
}

#ifdef HAVE_TEXT
//フォントファイルの場所を探す。環境変数RTV_FONT、fontconfig(UDEV Gothic)、
//決め打ちパスの順に探し、見つけたら静的バッファへ入れて返す。
static const char *find_font_path(void) {
	static char buffer[1024];
	buffer[0] = '\0';
	const char *env = getenv("RTV_FONT");
	if (env != NULL && env[0] != '\0') {
		snprintf(buffer, sizeof(buffer), "%s", env);
		return buffer;
	}
#ifdef HAVE_FONTCONFIG
	FcPattern *pattern = FcNameParse((const FcChar8 *)"UDEV Gothic");
	if (pattern != NULL) {
		FcConfigSubstitute(NULL, pattern, FcMatchPattern);
		FcDefaultSubstitute(pattern);
		FcResult result;
		FcPattern *matched = FcFontMatch(NULL, pattern, &result);
		if (matched != NULL) {
			FcChar8 *file = NULL;
			FcChar8 *family = NULL;
			//FcFontMatchは見つからなくても代替フォントを返すので、本当にUDEV Gothicのときだけ採用する
			if (FcPatternGetString(matched, FC_FAMILY, 0, &family) == FcResultMatch && family != NULL && strstr((const char *)family, "UDEV Gothic") != NULL && FcPatternGetString(matched, FC_FILE, 0, &file) == FcResultMatch && file != NULL) {
				snprintf(buffer, sizeof(buffer), "%s", (const char *)file);
			}
			FcPatternDestroy(matched);
		}
		FcPatternDestroy(pattern);
	}
	if (buffer[0] != '\0') {
		return buffer;
	}
#endif
	char home_path[1024];
	home_path[0] = '\0';
	const char *home = getenv("HOME");
	if (home != NULL) {
		snprintf(home_path, sizeof(home_path), "%s/.local/share/fonts/UDEVGothic-Regular.ttf", home);
	}
	const char *candidates[] = {
		"/usr/share/fonts/truetype/udev-gothic/UDEVGothic-Regular.ttf",
		"/usr/share/fonts/opentype/udev-gothic/UDEVGothic-Regular.ttf",
		"/var/raspberrypi-tv/.local/share/fonts/UDEVGothic-Regular.ttf",
		home_path,
		"UDEVGothic-Regular.ttf",
		NULL,
	};
	for (int i = 0; candidates[i] != NULL; i++) {
		if (candidates[i][0] != '\0' && access(candidates[i], R_OK) == 0) {
			snprintf(buffer, sizeof(buffer), "%s", candidates[i]);
			return buffer;
		}
	}
	return NULL;
}

//フォントを読み込む（初回だけ）。成功したら1。
int ensure_font(struct server *server) {
	if (server->ft_face != NULL) {
		return 1;
	}
	if (server->ft_failed) {
		return 0;
	}
	server->ft_failed = 1;
	if (FT_Init_FreeType(&server->ft_library) != 0) {
		fprintf(stderr, "rtv-display: FT_Init_FreeType failed\n");
		return 0;
	}
	const char *path = find_font_path();
	if (path == NULL) {
		fprintf(stderr, "rtv-display: UDEV Gothic font not found\n");
		return 0;
	}
	if (FT_New_Face(server->ft_library, path, 0, &server->ft_face) != 0) {
		fprintf(stderr, "rtv-display: failed to load font: %s\n", path);
		server->ft_face = NULL;
		return 0;
	}
	fprintf(stderr, "rtv-display: font loaded: %s\n", path);
	server->ft_failed = 0;
	return 1;
}

//その文字を描くフェイスを選ぶ。主フォント(UDEV Gothic)に無い文字は、
//fontconfigでその文字を持つフォントを探してフォールバックする
//（韓国語・中国語簡体字/繁体字・アラビア語・ヘブライ語・拡張ラテン文字など）。
//見つけたフェイスは貯めて使い回す。どのフォントにも無ければ主フォントを返す
//（.notdefで描かれる）。
static FT_Face pick_face(struct server *server, uint32_t cp, uint64_t size) {
	FT_Face main_face = server->ft_face;
	if (FT_Get_Char_Index(main_face, cp) != 0) {
		return main_face;
	}
	for (int i = 0; i < server->ft_fallback_count; i++) {
		FT_Face face = server->ft_fallback_list[i].face;
		if (FT_Get_Char_Index(face, cp) != 0) {
			if (server->ft_fallback_list[i].size != size) {
				FT_Set_Pixel_Sizes(face, 0, (FT_UInt)size);
				server->ft_fallback_list[i].size = size;
			}
			return face;
		}
	}
#ifdef HAVE_FONTCONFIG
	if (server->ft_fallback_count < 16) {
		FT_Face face = NULL;
		FcCharSet *charset = FcCharSetCreate();
		FcCharSetAddChar(charset, cp);
		FcPattern *pattern = FcPatternCreate();
		FcPatternAddCharSet(pattern, FC_CHARSET, charset);
		FcConfigSubstitute(NULL, pattern, FcMatchPattern);
		FcDefaultSubstitute(pattern);
		FcResult result;
		FcPattern *matched = FcFontMatch(NULL, pattern, &result);
		if (matched != NULL) {
			FcChar8 *file = NULL;
			int index = 0;
			FcPatternGetInteger(matched, FC_INDEX, 0, &index);
			if (FcPatternGetString(matched, FC_FILE, 0, &file) == FcResultMatch && file != NULL && FT_New_Face(server->ft_library, (const char *)file, index, &face) == 0) {
				//FcFontMatchはその文字を持たないフォントを返すこともあるので、実際に持っているか確かめる
				if (FT_Get_Char_Index(face, cp) == 0) {
					FT_Done_Face(face);
					face = NULL;
				}
			} else {
				face = NULL;
			}
			FcPatternDestroy(matched);
		}
		FcPatternDestroy(pattern);
		FcCharSetDestroy(charset);
		if (face != NULL) {
			int slot = server->ft_fallback_count++;
			server->ft_fallback_list[slot].face = face;
			server->ft_fallback_list[slot].size = size;
			FT_Set_Pixel_Sizes(face, 0, (FT_UInt)size);
			fprintf(stderr, "rtv-display: fallback font loaded for U+%04X\n", cp);
			return face;
		}
	}
#endif
	return main_face;
}

//UTF-8を1文字読んでポインタを進める。不正な並びはU+FFFDにする。
static uint32_t utf8_decode(const uint8_t **cursor) {
	const uint8_t *p = *cursor;
	uint32_t cp;
	int extra;
	if (p[0] < 0x80) {
		cp = p[0];
		extra = 0;
	} else if ((p[0] & 0xE0) == 0xC0) {
		cp = p[0] & 0x1F;
		extra = 1;
	} else if ((p[0] & 0xF0) == 0xE0) {
		cp = p[0] & 0x0F;
		extra = 2;
	} else if ((p[0] & 0xF8) == 0xF0) {
		cp = p[0] & 0x07;
		extra = 3;
	} else {
		*cursor = p + 1;
		return 0xFFFD;
	}
	for (int i = 0; i < extra; i++) {
		if ((p[1 + i] & 0xC0) != 0x80) {
			*cursor = p + 1;
			return 0xFFFD;
		}
		cp = (cp << 6) | (p[1 + i] & 0x3F);
	}
	*cursor = p + 1 + extra;
	return cp;
}

//テキストをその場でラスタライズして描く（キャッシュが作れない場合の予備）
static void draw_text_direct(struct server *server, struct display_object *object) {
	if (object->text == NULL || object->size == 0) {
		return;
	}
	if (!ensure_font(server)) {
		return;
	}
	FT_Face face = server->ft_face;
	uint64_t size = object->size;
	if (size > 2048) {
		size = 2048;
	}
	FT_Set_Pixel_Sizes(face, 0, (FT_UInt)size);
	int64_t pen_x = sat_coord(object->x);
	//yはテキストの上端。ベースラインはアセント分だけ下。
	int64_t baseline = sat_coord(object->y) + (face->size->metrics.ascender >> 6);
	const uint8_t *cursor = (const uint8_t *)object->text;
	while (*cursor != '\0') {
		uint32_t cp = utf8_decode(&cursor);
		FT_Face char_face = pick_face(server, cp, size);
		if (FT_Load_Char(char_face, cp, FT_LOAD_RENDER) != 0) {
			continue;
		}
		FT_GlyphSlot glyph = char_face->glyph;
		FT_Bitmap *bitmap = &glyph->bitmap;
		int64_t gx = pen_x + glyph->bitmap_left;
		int64_t gy = baseline - glyph->bitmap_top;
		for (unsigned int row = 0; row < bitmap->rows; row++) {
			for (unsigned int col = 0; col < bitmap->width; col++) {
				uint8_t coverage = bitmap->buffer[row * (unsigned int)bitmap->pitch + col];
				if (coverage == 0) {
					continue;
				}
				uint8_t alpha = (uint8_t)((uint32_t)object->a * coverage / 0xFF);
				blend_pixel(server, gx + (int64_t)col, gy + (int64_t)row, object->r, object->g, object->b, alpha);
			}
		}
		pen_x += glyph->advance.x >> 6;
	}
}

//テキストを一度だけラスタライズして、カバレッジ（0-255）のキャッシュを作る。成功したら1
static int build_text_cache(struct server *server, struct display_object *object, uint64_t size) {
	FT_Face face = server->ft_face;
	FT_Set_Pixel_Sizes(face, 0, (FT_UInt)size);
	int64_t ascender = face->size->metrics.ascender >> 6;
	int64_t descender = face->size->metrics.descender >> 6;
	int64_t height = ascender - descender;
	if (height <= 0) {
		return 0;
	}
	//1パス目: 描画範囲（左端と右端）を求める
	int64_t pen_x = 0;
	int64_t min_x = 0;
	int64_t max_x = 0;
	int found = 0;
	const uint8_t *cursor = (const uint8_t *)object->text;
	while (*cursor != '\0') {
		uint32_t cp = utf8_decode(&cursor);
		FT_Face char_face = pick_face(server, cp, size);
		if (FT_Load_Char(char_face, cp, FT_LOAD_RENDER) != 0) {
			continue;
		}
		FT_GlyphSlot glyph = char_face->glyph;
		int64_t gx = pen_x + glyph->bitmap_left;
		int64_t gx2 = gx + (int64_t)glyph->bitmap.width;
		if (found == 0 || gx < min_x) {
			min_x = gx;
		}
		if (found == 0 || gx2 > max_x) {
			max_x = gx2;
		}
		found = 1;
		pen_x += glyph->advance.x >> 6;
	}
	int64_t width = max_x - min_x;
	//異常に大きいキャッシュは作らない（その場描画に倒す）
	if (width < 0 || width > 8192 || height > 2048 || width * height > 16777216) {
		return 0;
	}
	uint8_t *cache = calloc((size_t)(width > 0 ? width : 1) * (size_t)height, 1);
	if (cache == NULL) {
		return 0;
	}
	//2パス目: グリフのカバレッジを重ねる（重なりは最大値を取る）
	cursor = (const uint8_t *)object->text;
	pen_x = 0;
	while (*cursor != '\0') {
		uint32_t cp = utf8_decode(&cursor);
		FT_Face char_face = pick_face(server, cp, size);
		if (FT_Load_Char(char_face, cp, FT_LOAD_RENDER) != 0) {
			continue;
		}
		FT_GlyphSlot glyph = char_face->glyph;
		FT_Bitmap *bitmap = &glyph->bitmap;
		int64_t gx = pen_x + glyph->bitmap_left - min_x;
		int64_t gy = ascender - glyph->bitmap_top;
		for (unsigned int row = 0; row < bitmap->rows; row++) {
			int64_t cy = gy + (int64_t)row;
			if (cy < 0 || cy >= height) {
				continue;
			}
			for (unsigned int col = 0; col < bitmap->width; col++) {
				int64_t cx = gx + (int64_t)col;
				if (cx < 0 || cx >= width) {
					continue;
				}
				uint8_t coverage = bitmap->buffer[row * (unsigned int)bitmap->pitch + col];
				uint8_t *dst = &cache[cy * width + cx];
				if (coverage > *dst) {
					*dst = coverage;
				}
			}
		}
		pen_x += glyph->advance.x >> 6;
	}
	object->text_cache = cache;
	object->text_cache_width = (int)width;
	object->text_cache_height = (int)height;
	object->text_cache_dx = min_x;
	object->text_cache_font_size = size;
	return 1;
}

static void draw_text(struct server *server, struct display_object *object) {
	if (object->text == NULL || object->size == 0) {
		return;
	}
	if (!ensure_font(server)) {
		return;
	}
	uint64_t size = object->size;
	if (size > 2048) {
		size = 2048;
	}
	if (object->text_cache == NULL || object->text_cache_font_size != size) {
		text_cache_clear(object);
		if (build_text_cache(server, object, size) == 0) {
			//キャッシュを作れない場合は従来どおりその場で描く
			draw_text_direct(server, object);
			return;
		}
	}
	//キャッシュを貼る（キャッシュの上端はオブジェクトのy、左端はx+dx）
	int64_t base_x = sat_coord(object->x) + object->text_cache_dx;
	int64_t base_y = sat_coord(object->y);
	int row_from = 0;
	int row_to = object->text_cache_height;
	int col_from = 0;
	int col_to = object->text_cache_width;
	if (server->clip_valid) {
		if (server->clip_y0 - base_y > row_from) {
			row_from = (int)(server->clip_y0 - base_y);
		}
		if (server->clip_y1 - base_y < row_to) {
			row_to = (int)(server->clip_y1 - base_y);
		}
		if (server->clip_x0 - base_x > col_from) {
			col_from = (int)(server->clip_x0 - base_x);
		}
		if (server->clip_x1 - base_x < col_to) {
			col_to = (int)(server->clip_x1 - base_x);
		}
	}
	for (int row = row_from; row < row_to; row++) {
		for (int col = col_from; col < col_to; col++) {
			uint8_t coverage = object->text_cache[row * object->text_cache_width + col];
			if (coverage == 0) {
				continue;
			}
			uint8_t alpha = (uint8_t)((uint32_t)object->a * coverage / 0xFF);
			blend_pixel(server, base_x + col, base_y + row, object->r, object->g, object->b, alpha);
		}
	}
}

//部分再描画の範囲計算のために、テキストのキャッシュを先に用意する。
//キャッシュが作れない（その場描きに落ちる）場合は0を返し、呼び出し側は全面描画に倒す
static int ensure_text_cache(struct server *server, struct display_object *object) {
	if (object->text == NULL || object->size == 0) {
		return 1;
	}
	if (!ensure_font(server)) {
		return 1;	//フォントが無い環境ではテキスト自体が描かれない
	}
	uint64_t size = object->size;
	if (size > 2048) {
		size = 2048;
	}
	if (object->text_cache == NULL || object->text_cache_font_size != size) {
		text_cache_clear(object);
		if (build_text_cache(server, object, size) == 0) {
			return 0;
		}
	}
	return 1;
}
#else
int ensure_font(struct server *server) {
	(void)server;
	return 0;
}

static void draw_text(struct server *server, struct display_object *object) {
	//FreeType無しでビルドした場合はテキストを描かない（作成時点でエラーにしている）
	(void)server;
	(void)object;
}

static int ensure_text_cache(struct server *server, struct display_object *object) {
	(void)server;
	(void)object;
	return 1;
}
#endif

static void draw_framebuffer(struct server *server, struct display_object *object) {
	struct backend *backend = server->backend;
	int64_t width = backend->width;
	int64_t height = backend->height;
	if (object->width == 0 || object->height == 0 || object->src_width == 0 || object->src_height == 0) {
		return;
	}
	//表示に使う表バッファを取り出す（入れ替えだけMutexで守る。中身は受け取りスレッドに上書きされ得る）
	pthread_mutex_lock(&server->frame_mutex);
	uint8_t *frame_front = object->frame_front;
	pthread_mutex_unlock(&server->frame_mutex);
	//原点は切り取らずに保持する（ソース座標の対応付けに使う）
	int64_t x0 = sat_coord(object->x);
	int64_t y0 = sat_coord(object->y);
	int64_t x1 = x0 + sat_coord((int64_t)object->width);
	int64_t y1 = y0 + sat_coord((int64_t)object->height);
	if (x1 <= 0 || y1 <= 0 || x0 >= width || y0 >= height) {
		return;
	}
	int64_t cx0 = x0 < 0 ? 0 : x0;
	int64_t cy0 = y0 < 0 ? 0 : y0;
	int64_t cx1 = x1 > width ? width : x1;
	int64_t cy1 = y1 > height ? height : y1;
	if (server->clip_valid) {
		if (cx0 < server->clip_x0) {
			cx0 = server->clip_x0;
		}
		if (cy0 < server->clip_y0) {
			cy0 = server->clip_y0;
		}
		if (cx1 > server->clip_x1) {
			cx1 = server->clip_x1;
		}
		if (cy1 > server->clip_y1) {
			cy1 = server->clip_y1;
		}
		if (cx0 >= cx1 || cy0 >= cy1) {
			return;
		}
	}
	if (object->plane != NULL) {
		//映像はハードウェアプレーン側にある。プライマリ側は透明にして透かすだけなので、行ごとに0で埋める
		for (int64_t y = cy0; y < cy1; y++) {
			memset(&backend->pixels[y * width + cx0], 0, (size_t)(cx1 - cx0) * 4);
		}
		return;
	}
	if (object->plane == NULL && object->has_frame && frame_front != NULL &&
		!object->fb_alpha &&
		object->width == object->src_width && object->height == object->src_height) {
		//1:1表示の高速パス: 画素ごとの割り算をやめて、行ごとに流し込む
		for (int64_t y = cy0; y < cy1; y++) {
			const uint32_t *src_row = (const uint32_t *)frame_front + (size_t)(y - y0) * object->src_width + (size_t)(cx0 - x0);
			uint32_t *dst_row = &backend->pixels[y * width + cx0];
			int64_t count = cx1 - cx0;
			for (int64_t x = 0; x < count; x++) {
				dst_row[x] = src_row[x] | 0xFF000000;
			}
		}
		return;
	}
	if (object->plane == NULL && object->has_frame && frame_front != NULL &&
		object->fb_alpha &&
		object->width == object->src_width && object->height == object->src_height) {
		//1:1表示の高速パス(アルファ有効): 座標の割り算をやめ、完全透明な画素は読み飛ばす。
		//字幕のように大半が透明なフレームでは、従来パス(画素ごとの割り算+合成)が支配的だった
		for (int64_t y = cy0; y < cy1; y++) {
			const uint32_t *src_row = (const uint32_t *)frame_front + (size_t)(y - y0) * object->src_width + (size_t)(cx0 - x0);
			uint32_t *dst_row = &backend->pixels[y * width + cx0];
			int64_t count = cx1 - cx0;
			for (int64_t x = 0; x < count; x++) {
				uint32_t src = src_row[x];
				uint32_t a = src >> 24;
				if (a == 0) {
					continue;
				}
				if (a == 0xFF) {
					//完全不透明なら合成結果は元の画素そのもの（premul側でも同じ）
					dst_row[x] = src | 0xFF000000;
					continue;
				}
				blend_pixel(server, cx0 + x, y, (uint8_t)(src >> 16), (uint8_t)(src >> 8), (uint8_t)src, (uint8_t)a);
			}
		}
		return;
	}
	for (int64_t y = cy0; y < cy1; y++) {
		//表示サイズへリサイズ（最近傍）しながら描く
		uint64_t sy = (uint64_t)(y - y0) * object->src_height / object->height;
		for (int64_t x = cx0; x < cx1; x++) {
			uint32_t *dst = &backend->pixels[y * width + x];
			if (object->plane != NULL) {
				//映像はハードウェアプレーン側にある。ここは透明にして透かす。
				*dst = 0;
				continue;
			}
			if (!object->has_frame || frame_front == NULL) {
				if (object->fb_alpha) {
					//アルファ有効時は、映像が来る前は透明（下を透かす）
					continue;
				}
				//まだ映像が来ていない間は黒で埋める
				*dst = 0xFF000000;
				continue;
			}
			uint64_t sx = (uint64_t)(x - x0) * object->src_width / object->width;
			uint32_t src = ((const uint32_t *)frame_front)[sy * object->src_width + sx];
			if (object->fb_alpha) {
				//BGRAのアルファで下と合成する
				blend_pixel(server, x, y,
					(uint8_t)(src >> 16), (uint8_t)(src >> 8), (uint8_t)src,
					(uint8_t)(src >> 24));
				continue;
			}
			//BGRAのバイト並びはXRGB8888のワードと一致する
			*dst = src | 0xFF000000;
		}
	}
}

static void draw_object(struct server *server, struct display_object *object) {
	if (object->a == 0) {
		return;
	}
	switch (object->type) {
	case OBJECT_TYPE_RECT:
		draw_rect(server, object);
		break;
	case OBJECT_TYPE_TRIANGLE:
		draw_triangle(server, object);
		break;
	case OBJECT_TYPE_LINE:
		draw_line(server, object);
		break;
	case OBJECT_TYPE_CIRCLE:
		draw_circle(server, object);
		break;
	case OBJECT_TYPE_TEXT:
		draw_text(server, object);
		break;
	case OBJECT_TYPE_FRAMEBUFFER:
		draw_framebuffer(server, object);
		break;
	default:
		break;
	}
}

//描画順の比較: zの小さい順、同点なら作成順（seqの小さい順）。
int compare_objects(const void *a, const void *b) {
	struct display_object *object_a = *(struct display_object *const *)a;
	struct display_object *object_b = *(struct display_object *const *)b;
	if (object_a->z != object_b->z) {
		return object_a->z < object_b->z ? -1 : 1;
	}
	if (object_a->seq != object_b->seq) {
		return object_a->seq < object_b->seq ? -1 : 1;
	}
	return 0;
}

//分割描画の境界より上（上位キャンバス側）のオブジェクトかどうか
static int is_above_split(struct server *server, struct display_object *object) {
	if (!server->split_valid) {
		return 0;
	}
	if (object->z != server->split_z) {
		return object->z > server->split_z;
	}
	return object->seq > server->split_seq;
}

//上位キャンバスへ、境界より上のオブジェクトを描いて表示する。
//下地は透明で、合成はプリマルチプライド前提（premul）にする。
static void render_top_canvas(struct server *server, struct display_object **order, int object_count) {
	struct backend *backend = server->backend;
	int width = backend->width;
	int height = backend->height;
	//部分再描画中は、変更範囲の行だけを消して描き直す
	int64_t clear_x0 = 0;
	int64_t clear_x1 = width;
	int64_t clear_y0 = 0;
	int64_t clear_y1 = height;
	if (server->clip_valid) {
		clear_x0 = server->clip_x0;
		clear_x1 = server->clip_x1;
		clear_y0 = server->clip_y0;
		clear_y1 = server->clip_y1;
	}
	for (int64_t y = clear_y0; y < clear_y1; y++) {
		memset(server->top_shadow + (size_t)y * width + clear_x0, 0, (size_t)(clear_x1 - clear_x0) * 4);
	}
	uint32_t *saved_pixels = backend->pixels;
	backend->pixels = server->top_shadow;
	server->premul = 1;
	for (int i = 0; i < object_count; i++) {
		struct display_object *object = order[i];
		if (!is_above_split(server, object)) {
			continue;
		}
		if (object->type == OBJECT_TYPE_FRAMEBUFFER && object->plane != NULL) {
			//映像はハードウェアプレーン側にある。キャンバスには描かない
			continue;
		}
		draw_object(server, object);
	}
	server->premul = 0;
	backend->pixels = saved_pixels;
	//シャドウ（密なストライド）からプレーンバッファ（pitch付き）へコピーしてフリップ
	uint8_t *dst = server->top_pixels[server->top_next];
	for (int64_t y = clear_y0; y < clear_y1; y++) {
		memcpy(dst + (size_t)y * server->top_stride + (size_t)clear_x0 * 4, server->top_shadow + (size_t)y * width + clear_x0, (size_t)(clear_x1 - clear_x0) * 4);
	}
	if (backend_plane_flip(backend, server->top_canvas, dst) == 0) {
		server->top_next ^= 1;
	}
}

//--- 部分再描画 -------------------------------------------------------------

//テキスト内容のハッシュ（変化検出用）
static uint64_t text_hash(const char *text) {
	if (text == NULL) {
		return 0;
	}
	uint64_t hash = 1469598103934665603ULL;
	for (const uint8_t *p = (const uint8_t *)text; *p != 0; p++) {
		hash ^= *p;
		hash *= 1099511628211ULL;
	}
	return hash;
}

//オブジェクトが画面上で占める範囲を返す（画面で切り取った後の座標。範囲が無ければx0>=x1）
static void object_bbox(struct server *server, struct display_object *object, int64_t *x0, int64_t *y0, int64_t *x1, int64_t *y1) {
	struct backend *backend = server->backend;
	int64_t bx0 = 0, by0 = 0, bx1 = 0, by1 = 0;
	switch (object->type) {
	case OBJECT_TYPE_RECT:
	case OBJECT_TYPE_FRAMEBUFFER:
		bx0 = sat_coord(object->x);
		by0 = sat_coord(object->y);
		bx1 = bx0 + sat_coord((int64_t)object->width);
		by1 = by0 + sat_coord((int64_t)object->height);
		break;
	case OBJECT_TYPE_TRIANGLE: {
		int64_t ax = sat_coord(object->x), ay = sat_coord(object->y);
		int64_t bx = sat_coord(object->x2), by = sat_coord(object->y2);
		int64_t cx = sat_coord(object->x3), cy = sat_coord(object->y3);
		bx0 = ax < bx ? (ax < cx ? ax : cx) : (bx < cx ? bx : cx);
		by0 = ay < by ? (ay < cy ? ay : cy) : (by < cy ? by : cy);
		bx1 = (ax > bx ? (ax > cx ? ax : cx) : (bx > cx ? bx : cx)) + 1;
		by1 = (ay > by ? (ay > cy ? ay : cy) : (by > cy ? by : cy)) + 1;
		break;
	}
	case OBJECT_TYPE_LINE: {
		int64_t ax = sat_coord(object->x), ay = sat_coord(object->y);
		int64_t bx = sat_coord(object->x2), by = sat_coord(object->y2);
		bx0 = (ax < bx ? ax : bx) - 1;
		by0 = (ay < by ? ay : by) - 1;
		bx1 = (ax > bx ? ax : bx) + 2;
		by1 = (ay > by ? ay : by) + 2;
		break;
	}
	case OBJECT_TYPE_CIRCLE: {
		int64_t cx = sat_coord(object->x), cy = sat_coord(object->y);
		int64_t radius = sat_coord(object->radius);
		bx0 = cx - radius;
		by0 = cy - radius;
		bx1 = cx + radius + 1;
		by1 = cy + radius + 1;
		break;
	}
	case OBJECT_TYPE_TEXT:
		if (object->text_cache != NULL) {
			bx0 = sat_coord(object->x) + object->text_cache_dx;
			by0 = sat_coord(object->y);
			bx1 = bx0 + object->text_cache_width;
			by1 = by0 + object->text_cache_height;
		}
		break;
	default:
		break;
	}
	if (bx0 < 0) {
		bx0 = 0;
	}
	if (by0 < 0) {
		by0 = 0;
	}
	if (bx1 > backend->width) {
		bx1 = backend->width;
	}
	if (by1 > backend->height) {
		by1 = backend->height;
	}
	if (bx1 < bx0) {
		bx1 = bx0;
	}
	if (by1 < by0) {
		by1 = by0;
	}
	*x0 = bx0;
	*y0 = by0;
	*x1 = bx1;
	*y1 = by1;
}

//前回描画した時点から、オブジェクトの見た目が変わったかを返す
static int object_changed(struct display_object *object) {
	if (object->type != object->prev_type || object->z != object->prev_z ||
		object->x != object->prev_x || object->y != object->prev_y ||
		object->width != object->prev_width || object->height != object->prev_height ||
		object->x2 != object->prev_x2 || object->y2 != object->prev_y2 ||
		object->x3 != object->prev_x3 || object->y3 != object->prev_y3 ||
		object->radius != object->prev_radius || object->size != object->prev_size ||
		object->src_width != object->prev_src_width || object->src_height != object->prev_src_height ||
		object->fb_alpha != object->prev_fb_alpha ||
		object->r != object->prev_r || object->g != object->prev_g ||
		object->b != object->prev_b || object->a != object->prev_a) {
		return 1;
	}
	if (object->type == OBJECT_TYPE_TEXT && text_hash(object->text) != object->prev_text_hash) {
		return 1;
	}
	return 0;
}

//現在の見た目を、次回の変化検出用に控える
static void object_snapshot(struct server *server, struct display_object *object) {
	object->prev_type = object->type;
	object->prev_z = object->z;
	object->prev_x = object->x;
	object->prev_y = object->y;
	object->prev_width = object->width;
	object->prev_height = object->height;
	object->prev_x2 = object->x2;
	object->prev_y2 = object->y2;
	object->prev_x3 = object->x3;
	object->prev_y3 = object->y3;
	object->prev_radius = object->radius;
	object->prev_size = object->size;
	object->prev_src_width = object->src_width;
	object->prev_src_height = object->src_height;
	object->prev_fb_alpha = object->fb_alpha;
	object->prev_r = object->r;
	object->prev_g = object->g;
	object->prev_b = object->b;
	object->prev_a = object->a;
	object->prev_text_hash = text_hash(object->text);
	object_bbox(server, object, &object->prev_bbox_x0, &object->prev_bbox_y0, &object->prev_bbox_x1, &object->prev_bbox_y1);
	object->prev_valid = 1;
}

static void render(struct server *server) {
	if (server->backend == NULL) {
		//初期化コマンド前は画面が無い
		return;
	}
	write_sync_slot(now_nsec());
	//プレーン表示のフレームバッファーは、新しいフレームをここでプレーンへ移す
	update_framebuffer_planes(server);
	struct backend *backend = server->backend;
	int width = backend->width;
	int height = backend->height;

	//前回から変わった範囲（dirty）を集める。全面描画が必要な理由があるか、
	//テキストのキャッシュを用意できない場合は全面に倒す
	int full = server->force_full_render || server->prev_clip_valid == 0;
	int64_t dirty_x0 = 0, dirty_y0 = 0, dirty_x1 = 0, dirty_y1 = 0;
	int have_dirty = 0;
	if (full == 0) {
		struct display_object *object;
		wl_list_for_each(object, &server->objects, link) {
			int changed = object->prev_valid == 0 || object_changed(object);
			if (changed && object->type == OBJECT_TYPE_TEXT) {
				if (ensure_text_cache(server, object) == 0) {
					full = 1;
					break;
				}
			}
			int include = changed;
			if (include == 0 && object->type == OBJECT_TYPE_FRAMEBUFFER && object->plane == NULL && object->frame_dirty) {
				include = 1;
			}
			if (include == 0) {
				continue;
			}
			int64_t bx0, by0, bx1, by1;
			if (object->prev_valid) {
				bx0 = object->prev_bbox_x0;
				by0 = object->prev_bbox_y0;
				bx1 = object->prev_bbox_x1;
				by1 = object->prev_bbox_y1;
				if (bx0 < bx1 && by0 < by1) {
					if (have_dirty == 0) {
						dirty_x0 = bx0; dirty_y0 = by0; dirty_x1 = bx1; dirty_y1 = by1; have_dirty = 1;
					} else {
						if (bx0 < dirty_x0) dirty_x0 = bx0;
						if (by0 < dirty_y0) dirty_y0 = by0;
						if (bx1 > dirty_x1) dirty_x1 = bx1;
						if (by1 > dirty_y1) dirty_y1 = by1;
					}
				}
			}
			object_bbox(server, object, &bx0, &by0, &bx1, &by1);
			if (bx0 < bx1 && by0 < by1) {
				if (have_dirty == 0) {
					dirty_x0 = bx0; dirty_y0 = by0; dirty_x1 = bx1; dirty_y1 = by1; have_dirty = 1;
				} else {
					if (bx0 < dirty_x0) dirty_x0 = bx0;
					if (by0 < dirty_y0) dirty_y0 = by0;
					if (bx1 > dirty_x1) dirty_x1 = bx1;
					if (by1 > dirty_y1) dirty_y1 = by1;
				}
			}
		}
		if (full == 0 && server->surface_dirty) {
			struct surface *surface;
			wl_list_for_each(surface, &server->surfaces, link) {
				if (surface->buffer == NULL) {
					continue;
				}
				struct wl_shm_buffer *shm = wl_shm_buffer_get(surface->buffer);
				if (shm == NULL) {
					continue;
				}
				int bw = wl_shm_buffer_get_width(shm);
				int bh = wl_shm_buffer_get_height(shm);
				int64_t bx0 = (width - bw) / 2;
				int64_t by0 = (height - bh) / 2;
				int64_t bx1 = bx0 + bw;
				int64_t by1 = by0 + bh;
				if (bx0 < 0) bx0 = 0;
				if (by0 < 0) by0 = 0;
				if (bx1 > width) bx1 = width;
				if (by1 > height) by1 = height;
				if (bx0 < bx1 && by0 < by1) {
					if (have_dirty == 0) {
						dirty_x0 = bx0; dirty_y0 = by0; dirty_x1 = bx1; dirty_y1 = by1; have_dirty = 1;
					} else {
						if (bx0 < dirty_x0) dirty_x0 = bx0;
						if (by0 < dirty_y0) dirty_y0 = by0;
						if (bx1 > dirty_x1) dirty_x1 = bx1;
						if (by1 > dirty_y1) dirty_y1 = by1;
					}
				}
			}
		}
	}

	//今回描く範囲: 変更範囲と前回の変更範囲の和集合（ダブルバッファでは、
	//書き込む側のバッファは前々回の状態のままなので、前回分の変更も描き直す）
	int64_t clip_x0 = 0, clip_y0 = 0, clip_x1 = width, clip_y1 = height;
	if (full == 0) {
		if (have_dirty == 0) {
			//何も変わっていない。描画自体を省く
			server->force_full_render = 0;
			server->surface_dirty = 0;
			return;
		}
		clip_x0 = dirty_x0;
		clip_y0 = dirty_y0;
		clip_x1 = dirty_x1;
		clip_y1 = dirty_y1;
		if (server->prev_clip_valid) {
			if (server->prev_clip_x0 < clip_x0) clip_x0 = server->prev_clip_x0;
			if (server->prev_clip_y0 < clip_y0) clip_y0 = server->prev_clip_y0;
			if (server->prev_clip_x1 > clip_x1) clip_x1 = server->prev_clip_x1;
			if (server->prev_clip_y1 > clip_y1) clip_y1 = server->prev_clip_y1;
		}
	}
	server->clip_x0 = clip_x0;
	server->clip_y0 = clip_y0;
	server->clip_x1 = clip_x1;
	server->clip_y1 = clip_y1;
	server->clip_valid = 1;

	for (int64_t y = clip_y0; y < clip_y1; y++) {
		for (int64_t x = clip_x0; x < clip_x1; x++) {
			backend->pixels[y * width + x] = BACKGROUND_COLOR;
		}
	}
	struct surface *surface;
	wl_list_for_each(surface, &server->surfaces, link) {
		if (surface->buffer == NULL) {
			continue;
		}
		struct wl_shm_buffer *shm = wl_shm_buffer_get(surface->buffer);
		if (shm == NULL) {
			continue;
		}
		int bw = wl_shm_buffer_get_width(shm);
		int bh = wl_shm_buffer_get_height(shm);
		int stride = wl_shm_buffer_get_stride(shm);
		uint32_t format = wl_shm_buffer_get_format(shm);
		int dx = (width - bw) / 2;
		int dy = (height - bh) / 2;
		wl_shm_buffer_begin_access(shm);
		uint8_t *data = wl_shm_buffer_get_data(shm);
		int y_from = 0;
		int y_to = bh;
		if (dy + y_from < clip_y0) {
			y_from = (int)(clip_y0 - dy);
		}
		if (dy + y_to > clip_y1) {
			y_to = (int)(clip_y1 - dy);
		}
		for (int y = y_from; y < y_to; y++) {
			int fy = dy + y;
			if (fy < 0 || fy >= height) {
				continue;
			}
			uint32_t *src = (uint32_t *)(data + (size_t)y * stride);
			int x_from = 0;
			int x_to = bw;
			if (dx + x_from < clip_x0) {
				x_from = (int)(clip_x0 - dx);
			}
			if (dx + x_to > clip_x1) {
				x_to = (int)(clip_x1 - dx);
			}
			for (int x = x_from; x < x_to; x++) {
				int fx = dx + x;
				if (fx < 0 || fx >= width) {
					continue;
				}
				uint32_t px = src[x];
				if (format == WL_SHM_FORMAT_ARGB8888) {
					uint32_t a = px >> 24;
					if (a == 0) {
						continue;
					}
					if (a != 0xFF) {
						uint32_t bg = backend->pixels[fy * width + fx];
						uint32_t r = (((px >> 16) & 0xFF) * a + ((bg >> 16) & 0xFF) * (0xFF - a)) / 0xFF;
						uint32_t g = (((px >> 8) & 0xFF) * a + ((bg >> 8) & 0xFF) * (0xFF - a)) / 0xFF;
						uint32_t b = ((px & 0xFF) * a + (bg & 0xFF) * (0xFF - a)) / 0xFF;
						px = 0xFF000000 | (r << 16) | (g << 8) | b;
					}
				}
				backend->pixels[fy * width + fx] = px | 0xFF000000;
			}
		}
		wl_shm_buffer_end_access(shm);
	}
	//オブジェクト（UI）はサーフェスの上に、zの小さい順（同点は作成順）に描く。
	//分割描画が有効な間は、境界以下のオブジェクトだけをプライマリ面へ描き、
	//境界より上は上位キャンバスへ描く（render_top_canvas）。
	int object_count = 0;
	struct display_object *object;
	wl_list_for_each(object, &server->objects, link) {
		object_count++;
	}
	struct display_object **order = NULL;
	if (object_count > 0) {
		order = malloc(sizeof(*order) * (size_t)object_count);
		if (order != NULL) {
			int i = 0;
			wl_list_for_each(object, &server->objects, link) {
				order[i] = object;
				i++;
			}
			qsort(order, (size_t)object_count, sizeof(*order), compare_objects);
			for (i = 0; i < object_count; i++) {
				if (is_above_split(server, order[i])) {
					continue;
				}
				draw_object(server, order[i]);
			}
		} else {
			wl_list_for_each(object, &server->objects, link) {
				if (is_above_split(server, object)) {
					continue;
				}
				draw_object(server, object);
			}
		}
	}
	backend->present(backend);
	if (server->split_valid && server->top_canvas != NULL && order != NULL) {
		render_top_canvas(server, order, object_count);
	}
	if (order != NULL) {
		free(order);
	}

	//次回のために、今回の変更範囲と各オブジェクトの見た目を控える
	server->clip_valid = 0;
	if (full) {
		server->prev_clip_x0 = 0;
		server->prev_clip_y0 = 0;
		server->prev_clip_x1 = width;
		server->prev_clip_y1 = height;
	} else {
		server->prev_clip_x0 = dirty_x0;
		server->prev_clip_y0 = dirty_y0;
		server->prev_clip_x1 = dirty_x1;
		server->prev_clip_y1 = dirty_y1;
	}
	server->prev_clip_valid = 1;
	server->force_full_render = 0;
	server->surface_dirty = 0;
	wl_list_for_each(object, &server->objects, link) {
		object_snapshot(server, object);
	}
}

static int render_timer_callback(void *data) {
	struct server *server = data;
	struct wl_event_source *source = server->render_timer_source;
	server->render_timer_source = NULL;
	if (source != NULL) {
		wl_event_source_remove(source);
	}
	render(server);
	return 0;
}

//再描画を予約する。コマンドが連続して届いても最大で約60fpsに
//間引いて描く（1コマンドごとの全画面再描画を避ける）。
//応答は予約せずに即座に返すので、クライアントは待たされない。
void schedule_render(struct server *server) {
	if (server->backend == NULL) {
		//初期化前は描く画面が無い
		return;
	}
	if (server->render_timer_source != NULL) {
		return;
	}
	struct wl_event_loop *loop = wl_display_get_event_loop(server->display);
	server->render_timer_source = wl_event_loop_add_timer(loop, render_timer_callback, server);
	if (server->render_timer_source == NULL) {
		render(server);
		return;
	}
	wl_event_source_timer_update(server->render_timer_source, 16);
}

void send_frame_callbacks(struct surface *surface) {
	uint32_t time = now_msec();
	struct wl_resource *callback;
	struct wl_resource *tmp;
	wl_resource_for_each_safe(callback, tmp, &surface->frame_callbacks) {
		wl_callback_send_done(callback, time);
		wl_resource_destroy(callback);
	}
}

//--- wl_surface -------------------------------------------------------------

