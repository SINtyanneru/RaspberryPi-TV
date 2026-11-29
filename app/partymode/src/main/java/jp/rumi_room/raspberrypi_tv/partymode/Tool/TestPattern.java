package jp.rumi_room.raspberrypi_tv.partymode.Tool;

import java.time.LocalTime;
import java.util.Arrays;

//RCK-2 瑠海式テストパターン
//本家のリポジトリはプライベートで本番から参照できないため、Rust版(desktop)の描画処理をここへ移植した。
//キャンバスへ1ドットずつ確定的に書くので、継ぎ目のフチは出ない。
public class TestPattern {
	private final static int WHITE = 0xFFFFFF;
	private final static int BLACK = 0x000000;

	//色は0x00RRGGBBで扱う
	private static int rgbf(float r, float g, float b) {
		int rr = clamp255(r);
		int gg = clamp255(g);
		int bb = clamp255(b);
		return (rr << 16) | (gg << 8) | bb;
	}

	private static int clamp255(float v) {
		int n = Math.round(v * 255.0f);
		if (n < 0) {
			return 0;
		}
		if (n > 255) {
			return 255;
		}
		return n;
	}

	private static int grayf(float v) {
		return rgbf(v, v, v);
	}

	//キャンバス(int配列への描画。αは不透明固定)
	private static class Canvas {
		int[] buf;
		int w;
		int h;

		Canvas(int[] buf, int w, int h) {
			this.buf = buf;
			this.w = w;
			this.h = h;
		}

		void set(int x, int y, int c) {
			if (x >= 0 && y >= 0 && x < this.w && y < this.h) {
				this.buf[y * this.w + x] = 0xFF000000 | c;
			}
		}

		//塗りつぶし矩形。座標は仮想座標(小数可)で、ピクセル単位に丸めて塗る
		void fill_rect(float x, float y, float w, float h, int c) {
			int x0 = Math.round(x);
			int y0 = Math.round(y);
			int x1 = Math.round(x + w);
			int y1 = Math.round(y + h);
			int cx0 = Math.max(x0, 0);
			int cy0 = Math.max(y0, 0);
			int cx1 = Math.min(x1, this.w);
			int cy1 = Math.min(y1, this.h);
			if (cx0 >= cx1 || cy0 >= cy1) {
				return;
			}
			int value = 0xFF000000 | c;
			for (int yy = cy0; yy < cy1; yy++) {
				Arrays.fill(this.buf, yy * this.w + cx0, yy * this.w + cx1, value);
			}
		}

		//枠(内側に太さlwで描く)
		void stroke_rect(float x, float y, float w, float h, float lw, int c) {
			fill_rect(x, y, w, lw, c);
			fill_rect(x, y + h - lw, w, lw, c);
			fill_rect(x, y, lw, h, c);
			fill_rect(x + w - lw, y, lw, h, c);
		}

		//塗りつぶし三角形(バウンディングボックス内の重心判定)
		void fill_triangle(float x1, float y1, float x2, float y2, float x3, float y3, int c) {
			int minx = (int) Math.floor(Math.min(x1, Math.min(x2, x3)));
			int maxx = (int) Math.ceil(Math.max(x1, Math.max(x2, x3)));
			int miny = (int) Math.floor(Math.min(y1, Math.min(y2, y3)));
			int maxy = (int) Math.ceil(Math.max(y1, Math.max(y2, y3)));
			float d = (y2 - y3) * (x1 - x3) + (x3 - x2) * (y1 - y3);
			if (d == 0.0f) {
				return;
			}
			for (int yy = miny; yy <= maxy; yy++) {
				for (int xx = minx; xx <= maxx; xx++) {
					float px = xx + 0.5f;
					float py = yy + 0.5f;
					float a = ((y2 - y3) * (px - x3) + (x3 - x2) * (py - y3)) / d;
					float b = ((y3 - y1) * (px - x3) + (x1 - x3) * (py - y3)) / d;
					float cc = 1.0f - a - b;
					if (a >= 0.0f && b >= 0.0f && cc >= 0.0f) {
						set(xx, yy, c);
					}
				}
			}
		}

		//円の輪郭(行ごとに内外の弦を塗る)
		void circle_outline(float cx, float cy, float r, float lw, int c) {
			circle_outline_rows(cx, cy, r, lw, c, Integer.MIN_VALUE, Integer.MAX_VALUE);
		}

		//円の輪郭のうち、行範囲[row_min, row_max]だけを描く
		void circle_outline_rows(float cx, float cy, float r, float lw, int c, int row_min, int row_max) {
			float ri = r - lw;
			int y0 = Math.max((int) Math.floor(cy - r), row_min);
			int y1 = Math.min((int) Math.ceil(cy + r), row_max);
			for (int yy = y0; yy <= y1; yy++) {
				float dy = yy + 0.5f - cy;
				float rem_o = r * r - dy * dy;
				if (rem_o < 0.0f) {
					continue;
				}
				float dxo = (float) Math.sqrt(rem_o);
				float rem_i = ri * ri - dy * dy;
				if (rem_i <= 0.0f) {
					fill_rect(cx - dxo, yy, dxo * 2.0f, 1.0f, c);
				} else {
					float dxi = (float) Math.sqrt(rem_i);
					fill_rect(cx - dxo, yy, dxo - dxi, 1.0f, c);
					fill_rect(cx + dxi, yy, dxo - dxi, 1.0f, c);
				}
			}
		}
	}

	//7セグメント風の数字
	private static void draw_digit(Canvas cv, float x, float y, float w, float h, int d, int c) {
		final int[] SEG = new int[]{0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F};
		int s = SEG[d % 10];
		float hh = h / 2.0f;
		float t = 2.0f;
		if ((s & 0x01) != 0) {
			cv.fill_rect(x, y, w, t, c);
		}
		if ((s & 0x02) != 0) {
			cv.fill_rect(x + w - t, y, t, hh, c);
		}
		if ((s & 0x04) != 0) {
			cv.fill_rect(x + w - t, y + hh, t, hh, c);
		}
		if ((s & 0x08) != 0) {
			cv.fill_rect(x, y + h - t, w, t, c);
		}
		if ((s & 0x10) != 0) {
			cv.fill_rect(x, y + hh, t, hh, c);
		}
		if ((s & 0x20) != 0) {
			cv.fill_rect(x, y, t, hh, c);
		}
		if ((s & 0x40) != 0) {
			cv.fill_rect(x, y + hh - t / 2.0f, w, t, c);
		}
	}

	private static void draw_number(Canvas cv, float x, float y, float w, float h, int n, boolean full, int c) {
		if (full || n >= 10) {
			draw_digit(cv, x, y, w, h, n / 10, c);
			draw_digit(cv, x + w * 1.5f, y, w, h, n % 10, c);
		} else {
			draw_digit(cv, x, y, w, h, n, c);
		}
	}

	//グラデーション(左が明るい。rev=trueで右が明るい)
	private static void draw_gradient(Canvas cv, float x, float y, float w, float h, int color, boolean rev) {
		float r = ((color >> 16) & 0xFF) / 255.0f;
		float g = ((color >> 8) & 0xFF) / 255.0f;
		float b = (color & 0xFF) / 255.0f;
		float px = 0.0f;
		while (px < w) {
			float t = px / w;
			float v = rev ? t : 1.0f - t;
			cv.fill_rect(x + px, y, 1.0f, h, rgbf(r * v, g * v, b * v));
			px += 1.0f;
		}
	}

	//マルチバースト(白基準+1〜5MHz、境目に帯)
	private static void draw_multiburst(Canvas cv, float x, float y, float w, float h, int seam_color, float seam_w) {
		float[] mhz = new float[]{1.0f, 2.0f, 3.0f, 4.0f, 5.0f};
		float bw = w / 6.0f;
		cv.fill_rect(x, y, bw, h, WHITE);
		for (int b = 0; b < 5; b++) {
			float bx = x + bw * (b + 1.0f);
			float period = cv.w / (52.0f * mhz[b]);
			float px = 0.0f;
			while (px < bw) {
				float v = 0.5f + 0.5f * (float) Math.sin(2.0 * Math.PI * px / period);
				cv.fill_rect(bx + px, y, 1.0f, h, grayf(v));
				px += 1.0f;
			}
		}
		for (int b = 0; b <= 6; b++) {
			float sx = x + bw * b - seam_w / 2.0f;
			float swd = seam_w;
			if (sx < x) {
				swd -= x - sx;
				sx = x;
			}
			if (sx + swd > x + w) {
				swd = x + w - sx;
			}
			cv.fill_rect(sx, y, swd, h, seam_color);
		}
	}

	//anti-PAL面(2面を横並び。各面は1行おきの横縞)
	private static void draw_anti_pal(Canvas cv, float x, float y, float w, float h) {
		float fw = w / 2.0f;
		int rows = Math.round(h);
		for (int i = 0; i < rows; i++) {
			boolean even = i % 2 == 0;
			cv.fill_rect(x, y + i, fw, 1.0f, even ? 0xCB2860 : 0x009860);
			cv.fill_rect(x + fw, y + i, fw, 1.0f, even ? 0x608500 : 0x603AFF);
		}
	}

	//anti-SECAM的フィールド(Drだけの色とDbだけの色を1行おき)
	private static void draw_anti_secam(Canvas cv, float x, float y, float w, float h) {
		int rows = Math.round(h);
		for (int i = 0; i < rows; i++) {
			cv.fill_rect(x, y + i, w, 1.0f, i % 2 == 0 ? 0xFE0D5E : 0x5F40FF);
		}
	}

	//anti-NTSC的フィールド(グレーの地に飽和色の塊)
	private static void draw_anti_ntsc(Canvas cv, float x, float y, float w, float h) {
		cv.fill_rect(x, y, w, h, 0x808080);
		cv.fill_rect(x, y + h / 4.0f, w, h / 2.0f, 0xFF0000);
	}

	//1px市松(黒で塗ってから白マスだけ描く)
	private static void draw_checker(Canvas cv, float x, float y, float w, float h) {
		cv.fill_rect(x, y, w, h, BLACK);
		int x0 = Math.round(x);
		int y0 = Math.round(y);
		int x1 = Math.round(x + w);
		int y1 = Math.round(y + h);
		for (int yy = y0; yy < y1; yy++) {
			int xx = x0 + (yy - y0) % 2;
			while (xx < x1) {
				cv.set(xx, yy, WHITE);
				xx += 2;
			}
		}
	}

	//クロマ確認(1pxの色線)
	private static void draw_chroma_lines(Canvas cv, float x, float y, float w, float h) {
		float px = 0.0f;
		while (px + 2.0f <= w) {
			cv.fill_rect(x + px, y, 1.0f, h, 0xFF0000);
			cv.fill_rect(x + px + 1.0f, y, 1.0f, h, 0x0000FF);
			px += 2.0f;
		}
	}

	//パターン本体(bufへ1フレーム描く。tは開始からの秒数で、75%バーのスクロールに使う)
	//ベースフレームのキャッシュ(時計と75%カラーバー以外は動かないので、静的部分と
	//囲いと円までを初回だけ描いて使い回す。毎フレームの描画は時計とバーと、
	//バーと重なる部分の描き直しだけになる)
	private static int[] base_buf = null;
	private static int base_width = 0;
	private static int base_height = 0;

	public static void draw(int[] buf, int width, int height, double t) {
		if (base_buf == null || base_width != width || base_height != height) {
			base_buf = new int[width * height];
			draw_base(base_buf, width, height);
			base_width = width;
			base_height = height;
		}
		System.arraycopy(base_buf, 0, buf, 0, buf.length);

		Canvas cv = new Canvas(buf, width, height);
		float sw = width;
		float sh = height;
		float scx = sw / 2.0f;
		float gs = sh / 22.0f;
		float band_y = (sh / 2.0f - gs * 7.5f) + gs * 13.0f;

		//時計(12時間表記、AMは+、PMは-)
		LocalTime now = LocalTime.now();
		int hour24 = now.getHour();
		int minute = now.getMinute();
		int second = now.getSecond();
		int hour = hour24 % 12;
		if (hour == 0) {
			hour = 12;
		}
		float dw = gs * 0.28f;
		float dh = gs * 0.56f;
		float gap = dw * 0.9f;
		float clock_w = dw * 7.5f + gap * 2.0f;
		float sign_w = dw * 0.7f;
		float cx0 = scx - (sign_w + gap + clock_w) / 2.0f;
		float cy0 = band_y + (gs - dh) / 2.0f;
		float bar_t = gs * 0.06f;
		cv.fill_rect(cx0, cy0 + dh / 2.0f - bar_t / 2.0f, sign_w, bar_t, WHITE);
		if (hour24 < 12) {
			cv.fill_rect(cx0 + sign_w / 2.0f - bar_t / 2.0f, cy0 + dh / 2.0f - sign_w / 2.0f, bar_t, sign_w, WHITE);
		}
		float nx0 = cx0 + sign_w + gap;
		draw_number(cv, nx0, cy0, dw, dh, hour, true, WHITE);
		draw_number(cv, nx0 + dw * 2.5f + gap, cy0, dw, dh, minute, true, WHITE);
		draw_number(cv, nx0 + dw * 5.0f + gap * 2.0f, cy0, dw, dh, second, true, WHITE);
		float dot = gs * 0.07f;
		for (int c = 0; c < 2; c++) {
			float dot_x = nx0 + dw * 2.5f + gap / 2.0f - dot / 2.0f + (dw * 2.5f + gap) * c;
			cv.fill_rect(dot_x, cy0 + dh * 0.25f - dot / 2.0f, dot, dot, WHITE);
			cv.fill_rect(dot_x, cy0 + dh * 0.75f - dot / 2.0f, dot, dot, WHITE);
		}

		//75%カラーバー(動く)
		int[] bar75 = new int[]{0xC0C0C0, 0xC0C000, 0x00C0C0, 0x00C000, 0xC000C0, 0xC00000, 0x0000C0};
		float bar75_h = gs * 2.0f;
		float bar75_w = gs * 4.0f;
		float bar75_cycle = bar75_w * 7.0f;
		float bar75_off = (float) ((t * 120.0) % bar75_cycle);
		float base = bar75_off - bar75_cycle;
		while (base < sw) {
			for (int i = 0; i < 7; i++) {
				cv.fill_rect(base + i * bar75_w, sh - bar75_h - gs, bar75_w, bar75_h, bar75[i]);
			}
			base += bar75_cycle;
		}

		//バーと重なる部分の囲い(縦の辺)と円を、バーの上から描き直す
		//(囲いと円の全体はベースフレーム側に描いてある)
		int strip_y0 = Math.round(sh - bar75_h - gs);
		int strip_y1 = Math.round(sh - gs);
		float margin = gs / 2.0f;
		cv.fill_rect(0.0f, strip_y0, 2.0f, strip_y1 - strip_y0, WHITE);
		cv.fill_rect(sw - 2.0f, strip_y0, 2.0f, strip_y1 - strip_y0, WHITE);
		cv.fill_rect(margin, strip_y0, 2.0f, strip_y1 - strip_y0, 0xFFFF00);
		cv.fill_rect(sw - margin - 2.0f, strip_y0, 2.0f, strip_y1 - strip_y0, 0xFFFF00);
		cv.circle_outline_rows(scx, sh / 2.0f, sh / 2.1f, 2.0f, WHITE, strip_y0, strip_y1 - 1);
	}

	//ベースフレーム(静的部分+囲い+円。時計と75%カラーバーだけが毎フレーム動く)
	private static void draw_base(int[] buf, int width, int height) {
		draw_static(buf, width, height);
		Canvas cv = new Canvas(buf, width, height);
		float sw = width;
		float sh = height;
		float scx = sw / 2.0f;
		float gs = sh / 22.0f;
		//外側・内側の囲い
		cv.stroke_rect(0.0f, 0.0f, sw, sh, 2.0f, WHITE);
		float margin = gs / 2.0f;
		cv.stroke_rect(margin, margin, sw - margin * 2.0f, sh - margin * 2.0f, 2.0f, 0xFFFF00);
		//円
		cv.circle_outline(scx, sh / 2.0f, sh / 2.1f, 2.0f, WHITE);
	}

	//静的な部分だけを描く(時計・75%カラーバー・円は含まない)
	private static void draw_static(int[] buf, int width, int height) {
		Canvas cv = new Canvas(buf, width, height);

		float sw = width;
		float sh = height;
		float scx = sw / 2.0f;
		float scy = sh / 2.0f;
		float gs = sh / 22.0f;

		//背景
		cv.fill_rect(0.0f, 0.0f, sw, sh, grayf(0.24f));

		//クロスハッチ
		int hatch = 0x808080;
		float x = scx;
		while (x <= sw) {
			cv.fill_rect(x - 1.0f, 0.0f, 2.0f, sh, hatch);
			x += gs;
		}
		x = scx - gs;
		while (x >= 0.0f) {
			cv.fill_rect(x - 1.0f, 0.0f, 2.0f, sh, hatch);
			x -= gs;
		}
		float y = scy;
		while (y <= sh) {
			cv.fill_rect(0.0f, y - 1.0f, sw, 2.0f, hatch);
			y += gs;
		}
		y = scy - gs;
		while (y >= 0.0f) {
			cv.fill_rect(0.0f, y - 1.0f, sw, 2.0f, hatch);
			y -= gs;
		}

		//中央の四角形
		float center_rect_width = 20.0f;
		float center_rect_height = 15.0f;
		float crx = scx - (gs * center_rect_width) / 2.0f;
		float cry = scy - (gs * center_rect_height) / 2.0f;
		float crw = gs * center_rect_width;
		cv.fill_rect(crx, cry, crw, gs * center_rect_height, WHITE);

		//グレースケール
		float gray_scale_height = 2.0f;
		for (int i = 0; i < 10; i++) {
			float v = i / 9.0f;
			cv.fill_rect(crx + gs * 2.0f * i, cry, gs * 2.0f, gs * gray_scale_height, grayf(v));
		}

		//グラデーション
		draw_gradient(cv, crx, cry + gs * gray_scale_height, crw, gs, 0xFE0D5E, false);
		draw_gradient(cv, crx, cry + gs * (gray_scale_height + 1.0f), crw, gs, 0x00A100, false);
		draw_gradient(cv, crx, cry + gs * (gray_scale_height + 2.0f), crw, gs, 0x5F40FF, false);
		draw_gradient(cv, crx, cry + gs * (gray_scale_height + 3.0f), crw, gs, 0xBD1CBD, false);
		//グラデーション逆
		draw_gradient(cv, crx, cry + gs * (gray_scale_height + 4.0f), crw, gs, 0xFFFFFF, true);
		draw_gradient(cv, crx, cry + gs * (gray_scale_height + 5.0f), crw, gs, 0xFE0D5E, true);

		//マルチバースト
		draw_multiburst(cv, scx - gs * 9.0f, cry + gs * (gray_scale_height + 6.0f), gs * 18.0f, gs, 0x3E3E3E, gs / 2.0f);

		//1px市松
		draw_checker(cv, crx, cry + gs * (gray_scale_height + 7.0f), gs * 4.0f, gs * 4.0f);

		//クロマ確認の細線
		draw_chroma_lines(cv, crx + crw - gs * 4.0f, cry + gs * (gray_scale_height + 7.0f), gs * 4.0f, gs * 4.0f);

		//低周波応答性
		for (int i = 0; i < 5; i++) {
			float w = crw / (i + 2.0f);
			cv.fill_rect(scx - w / 2.0f, cry + gs * (gray_scale_height + 8.0f) + (gs / 2.0f) * i, w, gs / 4.0f, BLACK);
		}

		//ゴースト検知用インパルス三角
		float tri_y = cry + gs * 12.0f;
		cv.fill_triangle(scx, tri_y, scx + gs, tri_y, scx, tri_y + gs, BLACK);

		//100%カラーバー
		float bar100_y = cry + gs * (center_rect_height - 1.0f);
		int[] bar100 = new int[]{0xFF0000, 0x00FF00, 0x0000FF, 0x0DEBEB};
		for (int i = 0; i < bar100.length; i++) {
			cv.fill_rect(crx + gs * 5.0f * i, bar100_y, gs * 5.0f, gs, bar100[i]);
		}

		//黒レベルチェック用
		float band_y = cry + gs * (center_rect_height - 2.0f);
		cv.fill_rect(crx, band_y, crw, gs, BLACK);

		//黒→白の大きな変化の後にリンギングなどがないかチェック
		cv.fill_rect(crx, band_y, gs * 4.0f, gs, WHITE);
		cv.fill_rect(crx + crw - gs * 4.0f, band_y, gs * 4.0f, gs, WHITE);

		//アンチフィールド
		float af_w = gs * 3.0f;
		float af_h = gs * 3.0f;
		draw_anti_ntsc(cv, gs, gs, af_w, af_h);
		draw_anti_pal(cv, sw - gs - af_w, gs, af_w, af_h);
		draw_anti_secam(cv, sw - gs - af_w, sh - gs * 7.0f, af_w, af_h);

		//自由欄
		cv.fill_rect(scx - (gs * 10.0f) / 2.0f, gs, gs * 10.0f, gs * 2.0f, BLACK);
	}
}
