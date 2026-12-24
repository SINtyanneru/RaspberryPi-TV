package jp.rumi_room.raspberrypi_tv.partymode;

import java.awt.*;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.image.*;
import java.io.File;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.*;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

//字幕を映像の上に重ねるフレームバッファ
//VTTのcue設定(line/position/size/align/vertical)と色・装飾、ASSのスタイルと
//上書きタグ、SRTのfont色と{\an}を解釈して、指定通りの場所に指定通りの色で出す
//未指定の字幕は従来通り下部中央に白文字・黒縁取り・半透明の黒背景で出す
public class Subtitle {
	public static class Cue {
		public final long start_ms;
		public final long end_ms;
		public final String text;

		//位置指定。nullは未指定(VTTの既定動作)
		public Double line_percent = null;//縦位置(%)
		public Integer line_number = null;//行番号指定(0が最上行、-1が最下行)
		public String line_align = null;//start/center/end
		public Double position_percent = null;//横位置(%)
		public String position_align = null;//start/center/end
		public Double size_percent = null;//箱の幅(%)
		public String align = null;//left/center/right/start/end
		public String vertical = null;//rl/lr(縦書き)

		//装飾。色はARGB、nullは未指定
		public Integer color_argb = null;
		public Integer background_argb = null;
		public Integer outline_argb = null;
		public boolean bold = false;
		public boolean italic = false;
		public boolean underline = false;
		public double font_scale = 1.0;

		public Cue(long start_ms, long end_ms, String text) {
			this.start_ms = start_ms;
			this.end_ms = end_ms;
			this.text = text;
		}
	}

	private static SocketChannel fb = null;
	private static BufferedImage image;
	private static Graphics2D g;
	private static Font font;

	private static List<Cue> cue_list = new ArrayList<>();
	private static List<Cue> shown_cue_list = new ArrayList<>();

	public static void open_fb(String path) throws IOException {
		fb = SocketChannel.open(UnixDomainSocketAddress.of(path));
		image = new BufferedImage(Main.screen_width, Main.screen_height, BufferedImage.TYPE_INT_ARGB);
		g = image.createGraphics();
		try {
			font = Font.createFont(Font.TRUETYPE_FONT, new File(Main.base_dir.toFile(), ".local/share/fonts/UDEVGothic-Regular.ttf"));
		} catch (Exception ex) {
			font = new Font(Font.SANS_SERIF, Font.PLAIN, 48);
		}
		draw();
	}

	//字幕データを差し替える
	public static synchronized void set_cue_list(List<Cue> list) {
		cue_list = list;
		shown_cue_list = new ArrayList<>();
		draw();
	}

	//字幕を消す
	public static synchronized void clear_cue() {
		cue_list = new ArrayList<>();
		if (shown_cue_list.size() > 0) {
			shown_cue_list = new ArrayList<>();
			draw();
		}
	}

	//再生位置で表示すべきキュー全部(同時字幕は全部出す)
	static List<Cue> active_cue_list(List<Cue> list, long position_ms) {
		List<Cue> active_list = new ArrayList<>();
		for (Cue cue : list) {
			if (position_ms >= cue.start_ms && position_ms < cue.end_ms) {
				active_list.add(cue);
			}
		}
		return active_list;
	}

	//再生位置に合った字幕を表示する(表示が変わる時だけ描き直す)
	public static synchronized void update(long position_ms) {
		if (fb == null) {
			return;
		}
		List<Cue> active_list = active_cue_list(cue_list, position_ms);
		if (active_list.equals(shown_cue_list)) {
			return;
		}
		shown_cue_list = active_list;
		draw();
	}

	private static void draw() {
		if (fb == null) {
			return;
		}

		//全透明でクリア
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC));
		g.setColor(new Color(0, 0, 0, 0));
		g.fillRect(0, 0, Main.screen_width, Main.screen_height);
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER));

		draw_cue_list(g, shown_cue_list, Main.screen_width, Main.screen_height, font);
		redraw();
	}

	//キュー全部を描く。下部既定と上端指定(line:0)の字幕は、
	//横位置が重なる時だけ上下へずらして積む(重ならなければ指定位置のまま)
	static void draw_cue_list(Graphics2D g, List<Cue> list, int screen_width, int screen_height, Font base_font) {
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		List<int[]> placed_list = new ArrayList<>();
		for (Cue cue : list) {
			int[] rect = draw_cue(g, cue, screen_width, screen_height, base_font, placed_list);
			placed_list.add(rect);
		}
	}

	//既に置いた箱と重なるなら、積み上げ対象の字幕だけ上下へ逃がす
	private static int[] avoid_overlap(Cue cue, int[] box, int box_width, int box_height, int screen_height, List<int[]> placed_list) {
		int kind = stack_kind(cue);
		if (kind == 0) {
			return box;
		}
		int gap = screen_height * 8 / 1080;
		boolean moved = true;
		while (moved) {
			moved = false;
			for (int[] placed : placed_list) {
				boolean overlap_x = box[0] < placed[0] + placed[2] && placed[0] < box[0] + box_width;
				boolean overlap_y = box[1] < placed[1] + placed[3] && placed[1] < box[1] + box_height;
				if (overlap_x && overlap_y) {
					if (kind == 1) {
						box[1] = placed[1] - gap - box_height;
					} else {
						box[1] = placed[1] + placed[3] + gap;
					}
					moved = true;
				}
			}
		}
		box[1] = Math.max(0, Math.min(box[1], Math.max(0, screen_height - box_height)));
		return box;
	}

	//積み上げ対象の判定。1=下部既定、2=上端指定、0=指定位置そのまま
	private static int stack_kind(Cue cue) {
		if (cue.vertical != null) {
			return 0;
		}
		if (cue.line_percent == null && cue.line_number == null) {
			return 1;
		}
		if ((cue.line_number != null && cue.line_number == 0) || (cue.line_percent != null && cue.line_percent == 0.0)) {
			return 2;
		}
		return 0;
	}

	//箱の左上座標を求める。stack_offsetは積み上げ分のずらし量(px)
	static int[] box_position(Cue cue, int screen_width, int screen_height, int box_width, int box_height, int line_height, int stack_offset) {
		int margin_bottom = screen_height * 40 / 1080;
		int x;
		int y;
		if (cue.vertical != null) {
			//縦書きは軸が入れ替わる。lineが横位置、positionが縦位置
			double position = cue.position_percent == null ? 50.0 : cue.position_percent;
			y = anchor_position(position, screen_height, box_height, position_align_of(cue));
			if (cue.line_percent != null) {
				x = anchor_position(cue.line_percent, screen_width, box_width, line_align_of(cue, false));
			} else if (cue.line_number != null) {
				x = line_number_position(cue, screen_width, box_width, line_height);
			} else if (cue.vertical.equals("lr")) {
				x = 0;
			} else {
				x = screen_width - box_width;
			}
		} else {
			String align = align_of(cue);
			if (cue.position_percent != null) {
				x = anchor_position(cue.position_percent, screen_width, box_width, position_align_of(cue));
			} else if (align.equals("left") || align.equals("start")) {
				x = 0;
			} else if (align.equals("right") || align.equals("end")) {
				x = screen_width - box_width;
			} else {
				x = (screen_width - box_width) / 2;
			}
			if (cue.line_percent != null) {
				y = anchor_position(cue.line_percent, screen_height, box_height, line_align_of(cue, false));
			} else if (cue.line_number != null) {
				y = line_number_position(cue, screen_height, box_height, line_height);
			} else {
				y = screen_height - margin_bottom - box_height;
			}
			if (stack_kind(cue) == 1) {
				y -= stack_offset;
			} else if (stack_kind(cue) == 2) {
				y += stack_offset;
			}
		}
		//画面からはみ出す分は中へ寄せる(箱自体が画面より大きい時は左上へ)
		x = Math.max(0, Math.min(x, Math.max(0, screen_width - box_width)));
		y = Math.max(0, Math.min(y, Math.max(0, screen_height - box_height)));
		return new int[] { x, y };
	}

	//百分率の位置に、箱のどの点(start/center/end)を合わせるかで左上を求める
	private static int anchor_position(double percent, int screen_size, int box_size, String anchor) {
		int point = (int) Math.round(screen_size * percent / 100.0);
		if (anchor.equals("center")) {
			return point - box_size / 2;
		}
		if (anchor.equals("end")) {
			return point - box_size;
		}
		return point;
	}

	//行番号指定の左上。正は上から、負は下から数える
	private static int line_number_position(Cue cue, int screen_size, int box_size, int line_height) {
		int number = cue.line_number;
		if (number >= 0) {
			int point = number * line_height;
			String anchor = cue.line_align == null ? "start" : cue.line_align;
			if (anchor.equals("center")) {
				return point + line_height / 2 - box_size / 2;
			}
			if (anchor.equals("end")) {
				return point + line_height - box_size;
			}
			return point;
		}
		int point = screen_size + (number + 1) * line_height;
		String anchor = cue.line_align == null ? "end" : cue.line_align;
		if (anchor.equals("center")) {
			return point - line_height / 2 - box_size / 2;
		}
		if (anchor.equals("start")) {
			return point - line_height;
		}
		return point - box_size;
	}

	private static String align_of(Cue cue) {
		return cue.align == null ? "center" : cue.align;
	}

	//positionの合わせ点。未指定ならalignから決まる(VTTのauto)
	private static String position_align_of(Cue cue) {
		if (cue.position_align != null) {
			return cue.position_align;
		}
		String align = align_of(cue);
		if (align.equals("left") || align.equals("start")) {
			return "start";
		}
		if (align.equals("right") || align.equals("end")) {
			return "end";
		}
		return "center";
	}

	private static String line_align_of(Cue cue, boolean vertical) {
		return cue.line_align == null ? "start" : cue.line_align;
	}

	//1キューを描いて箱の矩形{x,y,幅,高さ}を返す
	private static int[] draw_cue(Graphics2D g, Cue cue, int screen_width, int screen_height, Font base_font, List<int[]> placed_list) {
		int font_size = Math.max(8, (int) Math.round(screen_height * 48 / 1080.0 * cue.font_scale));
		int style = Font.PLAIN;
		if (cue.bold) {
			style |= Font.BOLD;
		}
		if (cue.italic) {
			style |= Font.ITALIC;
		}
		Font draw_font = base_font.deriveFont(style, (float) font_size);
		g.setFont(draw_font);
		FontMetrics metrics = g.getFontMetrics();
		int line_height = font_size * 5 / 4;
		int pad_x = font_size / 2;
		int pad_y = font_size / 4;
		Color text_color = cue.color_argb == null ? Color.WHITE : new Color(cue.color_argb, true);
		Color outline_color = cue.outline_argb == null ? default_outline_color(text_color) : new Color(cue.outline_argb, true);
		Color background_color = cue.background_argb == null ? new Color(0, 0, 0, 160) : new Color(cue.background_argb, true);

		if (cue.vertical != null) {
			return draw_cue_vertical(g, cue, screen_width, screen_height, draw_font, font_size, line_height, pad_x, pad_y, text_color, outline_color, background_color);
		}

		//size指定があればその幅、無ければ画面幅いっぱいで折り返す
		int max_text_width;
		if (cue.size_percent != null) {
			max_text_width = (int) (screen_width * cue.size_percent / 100.0) - pad_x * 2;
		} else {
			max_text_width = screen_width - screen_height * 80 / 1080 - pad_x * 2;
		}
		max_text_width = Math.max(font_size, max_text_width);
		List<String> line_list = wrap_text(cue.text, metrics, max_text_width);

		int max_width = 0;
		for (String line : line_list) {
			max_width = Math.max(max_width, metrics.stringWidth(line));
		}
		int box_width = max_width + pad_x * 2;
		int box_height = metrics.getAscent() + metrics.getDescent() + line_height * (line_list.size() - 1) + pad_y * 2;
		int[] box = box_position(cue, screen_width, screen_height, box_width, box_height, line_height, 0);
		box = avoid_overlap(cue, box, box_width, box_height, screen_height, placed_list);
		int box_x = box[0];
		int box_y = box[1];

		if (background_color.getAlpha() > 0) {
			g.setColor(background_color);
			g.fillRect(box_x, box_y, box_width, box_height);
		}

		String align = align_of(cue);
		int base_y = box_y + pad_y + metrics.getAscent();
		for (String line : line_list) {
			if (line.length() > 0) {
				int line_width = metrics.stringWidth(line);
				int x;
				if (align.equals("left") || align.equals("start")) {
					x = box_x + pad_x;
				} else if (align.equals("right") || align.equals("end")) {
					x = box_x + box_width - pad_x - line_width;
				} else {
					x = box_x + (box_width - line_width) / 2;
				}
				draw_outlined_text(g, line, x, base_y, draw_font, font_size, text_color, outline_color);
				if (cue.underline) {
					g.setColor(text_color);
					int underline_y = base_y + Math.max(2, font_size / 12);
					g.fillRect(x, underline_y, line_width, Math.max(1, font_size / 16));
				}
			}
			base_y += line_height;
		}
		return new int[] { box_x, box_y, box_width, box_height };
	}

	//縦書き。列はrlなら右から左へ、lrなら左から右へ進む
	private static int[] draw_cue_vertical(Graphics2D g, Cue cue, int screen_width, int screen_height, Font draw_font, int font_size, int line_height, int pad_x, int pad_y, Color text_color, Color outline_color, Color background_color) {
		String[] column_list = cue.text.split("\n");
		int max_length = 0;
		for (String column : column_list) {
			max_length = Math.max(max_length, column.codePointCount(0, column.length()));
		}
		int box_width = line_height * column_list.length + pad_y * 2;
		int box_height = font_size * max_length + pad_x * 2;
		int[] box = box_position(cue, screen_width, screen_height, box_width, box_height, line_height, 0);
		int box_x = box[0];
		int box_y = box[1];
		if (background_color.getAlpha() > 0) {
			g.setColor(background_color);
			g.fillRect(box_x, box_y, box_width, box_height);
		}
		FontMetrics metrics = g.getFontMetrics();
		String align = align_of(cue);
		for (int i = 0; i < column_list.length; i++) {
			String column = column_list[i];
			int column_index = cue.vertical.equals("lr") ? i : column_list.length - 1 - i;
			int center_x = box_x + pad_y + line_height * column_index + line_height / 2;
			int column_height = font_size * column.codePointCount(0, column.length());
			int start_y;
			if (align.equals("right") || align.equals("end")) {
				start_y = box_y + box_height - pad_x - column_height;
			} else if (align.equals("center")) {
				start_y = box_y + (box_height - column_height) / 2;
			} else {
				start_y = box_y + pad_x;
			}
			int y = start_y;
			int offset = 0;
			while (offset < column.length()) {
				int code_point = column.codePointAt(offset);
				String ch = new String(Character.toChars(code_point));
				int char_width = metrics.stringWidth(ch);
				int base_y = y + metrics.getAscent() - (metrics.getAscent() + metrics.getDescent() - font_size) / 2;
				draw_outlined_text(g, ch, center_x - char_width / 2, base_y, draw_font, font_size, text_color, outline_color);
				y += font_size;
				offset += Character.charCount(code_point);
			}
		}
		return new int[] { box_x, box_y, box_width, box_height };
	}

	//暗い文字には白い縁、明るい文字には黒い縁
	private static Color default_outline_color(Color text_color) {
		int luminance = (text_color.getRed() * 299 + text_color.getGreen() * 587 + text_color.getBlue() * 114) / 1000;
		return luminance < 96 ? Color.WHITE : Color.BLACK;
	}

	//指定幅で折り返す。空白で切れる所は空白で、無ければ文字単位で切る
	static List<String> wrap_text(String text, FontMetrics metrics, int max_width) {
		List<String> result_list = new ArrayList<>();
		for (String paragraph : text.split("\n")) {
			if (metrics.stringWidth(paragraph) <= max_width || paragraph.length() == 0) {
				result_list.add(paragraph);
				continue;
			}
			String rest = paragraph;
			while (rest.length() > 0 && metrics.stringWidth(rest) > max_width) {
				int cut = fit_length(rest, metrics, max_width);
				int space = rest.lastIndexOf(' ', cut);
				int ideographic_space = rest.lastIndexOf('　', cut);
				space = Math.max(space, ideographic_space);
				if (space > cut / 2) {
					result_list.add(rest.substring(0, space));
					rest = rest.substring(space + 1);
				} else {
					result_list.add(rest.substring(0, cut));
					rest = rest.substring(cut);
				}
			}
			if (rest.length() > 0) {
				result_list.add(rest);
			}
		}
		if (result_list.size() == 0) {
			result_list.add("");
		}
		return result_list;
	}

	private static int fit_length(String text, FontMetrics metrics, int max_width) {
		int low = 1;
		int high = text.length();
		while (low < high) {
			int mid = (low + high + 1) / 2;
			if (metrics.stringWidth(text.substring(0, mid)) <= max_width) {
				low = mid;
			} else {
				high = mid - 1;
			}
		}
		return low;
	}

	//縁取り付きで描く
	private static void draw_outlined_text(Graphics2D g, String text, int x, int y, Font draw_font, int font_size, Color text_color, Color outline_color) {
		TextLayout layout = new TextLayout(text, draw_font, g.getFontRenderContext());
		Shape outline = layout.getOutline(AffineTransform.getTranslateInstance(x, y));
		g.setStroke(new BasicStroke(font_size / 8.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
		g.setColor(outline_color);
		g.draw(outline);
		g.setColor(text_color);
		g.fill(outline);
	}

	public static void redraw() {
		int[] pixel_list = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
		ByteBuffer buffer = ByteBuffer.allocateDirect(Main.screen_width * Main.screen_height * 4);
		buffer.order(ByteOrder.nativeOrder());

		try {
			//1フレーム送信(imageに描いた後で呼ぶ)
			buffer.asIntBuffer().put(pixel_list);
			buffer.position(0);
			while (buffer.hasRemaining()) {
				fb.write(buffer);
			}
		} catch (Exception ex) {
		}
	}

	//----共通の色・タグ処理----

	//CSSの色をARGBにする。読めなければnull
	static Integer parse_color(String value) {
		if (value == null) {
			return null;
		}
		String text = value.trim().toLowerCase();
		if (text.equals("transparent")) {
			return 0;
		}
		Integer named = NAMED_COLOR_MAP.get(text);
		if (named != null) {
			return named;
		}
		if (text.startsWith("#")) {
			String hex = text.substring(1);
			try {
				if (hex.length() == 3 || hex.length() == 4) {
					int r = Integer.parseInt(hex.substring(0, 1), 16) * 17;
					int gg = Integer.parseInt(hex.substring(1, 2), 16) * 17;
					int b = Integer.parseInt(hex.substring(2, 3), 16) * 17;
					int a = hex.length() == 4 ? Integer.parseInt(hex.substring(3, 4), 16) * 17 : 255;
					return (a << 24) | (r << 16) | (gg << 8) | b;
				}
				if (hex.length() == 6) {
					return 0xFF000000 | Integer.parseInt(hex, 16);
				}
				if (hex.length() == 8) {
					long rgba = Long.parseLong(hex, 16);
					int r = (int) (rgba >> 24) & 0xFF;
					int gg = (int) (rgba >> 16) & 0xFF;
					int b = (int) (rgba >> 8) & 0xFF;
					int a = (int) rgba & 0xFF;
					return (a << 24) | (r << 16) | (gg << 8) | b;
				}
			} catch (Exception ex) {
				return null;
			}
			return null;
		}
		Matcher matcher = Pattern.compile("rgba?\\(\\s*([0-9]+)%?\\s*,\\s*([0-9]+)%?\\s*,\\s*([0-9]+)%?\\s*(?:,\\s*([0-9.]+)\\s*)?\\)").matcher(text);
		if (matcher.matches()) {
			int r = Math.min(255, Integer.parseInt(matcher.group(1)));
			int gg = Math.min(255, Integer.parseInt(matcher.group(2)));
			int b = Math.min(255, Integer.parseInt(matcher.group(3)));
			int a = 255;
			if (matcher.group(4) != null) {
				a = (int) Math.round(Double.parseDouble(matcher.group(4)) * 255);
				a = Math.max(0, Math.min(255, a));
			}
			return (a << 24) | (r << 16) | (gg << 8) | b;
		}
		return null;
	}

	private static final Map<String, Integer> NAMED_COLOR_MAP = new HashMap<>();
	static {
		Object[][] named_list = {
			{ "white", 0xFFFFFF }, { "black", 0x000000 }, { "red", 0xFF0000 }, { "green", 0x008000 },
			{ "lime", 0x00FF00 }, { "blue", 0x0000FF }, { "yellow", 0xFFFF00 }, { "cyan", 0x00FFFF },
			{ "aqua", 0x00FFFF }, { "magenta", 0xFF00FF }, { "fuchsia", 0xFF00FF }, { "gray", 0x808080 },
			{ "grey", 0x808080 }, { "silver", 0xC0C0C0 }, { "maroon", 0x800000 }, { "olive", 0x808000 },
			{ "purple", 0x800080 }, { "teal", 0x008080 }, { "navy", 0x000080 }, { "orange", 0xFFA500 },
			{ "pink", 0xFFC0CB }, { "brown", 0xA52A2A }, { "gold", 0xFFD700 }, { "violet", 0xEE82EE },
			{ "indigo", 0x4B0082 }, { "coral", 0xFF7F50 }, { "salmon", 0xFA8072 }, { "khaki", 0xF0E68C },
			{ "beige", 0xF5F5DC }, { "ivory", 0xFFFFF0 }, { "turquoise", 0x40E0D0 }, { "skyblue", 0x87CEEB },
			{ "lightblue", 0xADD8E6 }, { "lightgreen", 0x90EE90 }, { "darkblue", 0x00008B }, { "darkgreen", 0x006400 },
			{ "darkred", 0x8B0000 }, { "hotpink", 0xFF69B4 }, { "deeppink", 0xFF1493 }, { "crimson", 0xDC143C },
			{ "tomato", 0xFF6347 }, { "orangered", 0xFF4500 }, { "limegreen", 0x32CD32 }, { "seagreen", 0x2E8B57 },
			{ "royalblue", 0x4169E1 }, { "steelblue", 0x4682B4 }, { "slateblue", 0x6A5ACD }, { "mediumblue", 0x0000CD },
			{ "forestgreen", 0x228B22 }, { "chocolate", 0xD2691E }, { "peru", 0xCD853F }, { "tan", 0xD2B48C },
			{ "plum", 0xDDA0DD }, { "orchid", 0xDA70D6 }, { "lavender", 0xE6E6FA }, { "snow", 0xFFFAFA },
		};
		for (Object[] named : named_list) {
			NAMED_COLOR_MAP.put((String) named[0], 0xFF000000 | (Integer) named[1]);
		}
	}

	//STYLEブロックの1セレクタ分の指定
	private static class CueStyle {
		Integer color_argb = null;
		Integer background_argb = null;
		Boolean bold = null;
		Boolean italic = null;
		Boolean underline = null;
		Double font_scale = null;

		void apply_to(Cue cue, boolean overwrite) {
			if (color_argb != null && (overwrite || cue.color_argb == null)) {
				cue.color_argb = color_argb;
			}
			if (background_argb != null && (overwrite || cue.background_argb == null)) {
				cue.background_argb = background_argb;
			}
			if (bold != null) {
				cue.bold = bold;
			}
			if (italic != null) {
				cue.italic = italic;
			}
			if (underline != null) {
				cue.underline = underline;
			}
			if (font_scale != null) {
				cue.font_scale = font_scale;
			}
		}
	}

	private static CueStyle parse_style_body(String body) {
		CueStyle style = new CueStyle();
		for (String declaration : body.split(";")) {
			int colon = declaration.indexOf(':');
			if (colon < 0) {
				continue;
			}
			String property = declaration.substring(0, colon).trim().toLowerCase();
			String value = declaration.substring(colon + 1).trim().toLowerCase();
			if (property.equals("color")) {
				style.color_argb = parse_color(value);
			} else if (property.equals("background-color") || property.equals("background")) {
				style.background_argb = parse_color(value);
			} else if (property.equals("font-weight")) {
				style.bold = value.equals("bold") || value.equals("bolder") || (value.matches("[0-9]+") && Integer.parseInt(value) >= 600);
			} else if (property.equals("font-style")) {
				style.italic = value.equals("italic") || value.equals("oblique");
			} else if (property.equals("text-decoration") || property.equals("text-decoration-line")) {
				style.underline = value.contains("underline");
			} else if (property.equals("font-size")) {
				style.font_scale = parse_font_size(value);
			}
		}
		return style;
	}

	//font-sizeを倍率にする。%とemは相対、pxは1080p基準の48pxを1とする
	private static Double parse_font_size(String value) {
		try {
			if (value.endsWith("%")) {
				return Double.parseDouble(value.substring(0, value.length() - 1)) / 100.0;
			}
			if (value.endsWith("em")) {
				return Double.parseDouble(value.substring(0, value.length() - 2));
			}
			if (value.endsWith("px")) {
				return Double.parseDouble(value.substring(0, value.length() - 2)) / 48.0;
			}
			if (value.equals("small")) {
				return 0.8;
			}
			if (value.equals("large")) {
				return 1.25;
			}
			if (value.equals("x-large")) {
				return 1.5;
			}
		} catch (Exception ex) {
			return null;
		}
		return null;
	}

	//本文中のタグから装飾を拾い、表示用テキストを返す
	//色は最初に見つかった指定をキュー全体へ適用する(部分ごとの色分けはしない)
	private static String extract_inline_style(String raw_text, Cue cue, Map<String, CueStyle> style_map) {
		String text = raw_text;
		//ルビの読みと括弧は表示しない(本文だけ残す)
		text = text.replaceAll("(?is)<rt[^>]*>.*?</rt>", "");
		text = text.replaceAll("(?is)<rp[^>]*>.*?</rp>", "");

		Matcher tag_matcher = Pattern.compile("<([^>]*)>").matcher(text);
		while (tag_matcher.find()) {
			String tag = tag_matcher.group(1).trim();
			if (tag.startsWith("/")) {
				continue;
			}
			String lower = tag.toLowerCase();
			if (lower.equals("b") || lower.startsWith("b.") || lower.startsWith("b ")) {
				cue.bold = true;
				apply_class_style(tag, cue, style_map);
			} else if (lower.equals("i") || lower.startsWith("i.") || lower.startsWith("i ")) {
				cue.italic = true;
				apply_class_style(tag, cue, style_map);
			} else if (lower.equals("u") || lower.startsWith("u.") || lower.startsWith("u ")) {
				cue.underline = true;
				apply_class_style(tag, cue, style_map);
			} else if (lower.startsWith("c.") || lower.equals("c") || lower.startsWith("c ")) {
				apply_class_style(tag, cue, style_map);
			} else if (lower.startsWith("font")) {
				Matcher color_matcher = Pattern.compile("color\\s*=\\s*\"?([^\"\\s>]+)").matcher(lower);
				if (color_matcher.find() && cue.color_argb == null) {
					cue.color_argb = parse_color(color_matcher.group(1));
				}
			} else if (lower.startsWith("v.") || lower.startsWith("v ")) {
				apply_class_style(tag, cue, style_map);
			}
		}
		text = text.replaceAll("<[^>]*>", "");
		return decode_entities(text);
	}

	//<c.cyan>等のクラス指定。STYLE定義が無くても色名のクラスはその色にする
	//(VTTエディタはSTYLE無しで<c.cyan>形式で書き出すため)
	private static void apply_class_style(String tag, Cue cue, Map<String, CueStyle> style_map) {
		String name_part = tag.split("\\s+")[0];
		String[] part_list = name_part.split("\\.");
		for (int i = 1; i < part_list.length; i++) {
			String class_name = part_list[i].toLowerCase();
			CueStyle style = style_map.get("." + class_name);
			if (style != null) {
				style.apply_to(cue, false);
			} else if (cue.color_argb == null) {
				Integer color = parse_color(class_name);
				if (color != null) {
					cue.color_argb = color;
				}
			}
		}
	}

	private static String decode_entities(String text) {
		return text.replace("&nbsp;", " ")
				.replace("&lrm;", "")
				.replace("&rlm;", "")
				.replace("&lt;", "<")
				.replace("&gt;", ">")
				.replace("&quot;", "\"")
				.replace("&#39;", "'")
				.replace("&apos;", "'")
				.replace("&amp;", "&");
	}

	//----WebVTT----

	private static final Pattern VTT_TIMING_PATTERN = Pattern.compile("([0-9]+(?::[0-9]{2}){1,2}[.,][0-9]+)\\s+-->\\s+([0-9]+(?::[0-9]{2}){1,2}[.,][0-9]+)(.*)");

	public static List<Cue> parse_vtt(String content) {
		List<Cue> list = new ArrayList<>();
		Map<String, CueStyle> style_map = new HashMap<>();
		String normalized = content.replace("\r\n", "\n").replace("\r", "\n");
		if (normalized.startsWith("\uFEFF")) {
			normalized = normalized.substring(1);
		}
		String[] block_list = normalized.split("\n\n+");
		for (String block : block_list) {
			String[] line_list = block.split("\n");
			if (line_list.length == 0) {
				continue;
			}
			String first = line_list[0].trim();
			if (first.startsWith("WEBVTT") || first.equals("NOTE") || first.startsWith("NOTE ") || first.startsWith("REGION")) {
				continue;
			}
			if (first.equals("STYLE")) {
				parse_style_block(block.substring(block.indexOf('\n') + 1), style_map);
				continue;
			}
			//タイミング行を探す(その前はキュー識別子)
			int timing_index = -1;
			Matcher timing_matcher = null;
			for (int i = 0; i < line_list.length; i++) {
				Matcher matcher = VTT_TIMING_PATTERN.matcher(line_list[i].trim());
				if (matcher.matches()) {
					timing_index = i;
					timing_matcher = matcher;
					break;
				}
			}
			if (timing_index < 0) {
				continue;
			}
			try {
				long start_ms = parse_time(timing_matcher.group(1));
				long end_ms = parse_time(timing_matcher.group(2));
				StringBuilder raw_text = new StringBuilder();
				for (int i = timing_index + 1; i < line_list.length; i++) {
					if (raw_text.length() > 0) {
						raw_text.append("\n");
					}
					raw_text.append(line_list[i]);
				}
				Cue cue = new Cue(start_ms, end_ms, "");
				//全体指定(::cue)と識別子指定(::cue(#id))を先に当てる
				CueStyle base_style = style_map.get("");
				if (base_style != null) {
					base_style.apply_to(cue, false);
				}
				if (timing_index > 0) {
					CueStyle id_style = style_map.get("#" + line_list[timing_index - 1].trim());
					if (id_style != null) {
						id_style.apply_to(cue, true);
					}
				}
				parse_cue_settings(timing_matcher.group(3), cue);
				String text = extract_inline_style(raw_text.toString(), cue, style_map);
				Cue added = new Cue(start_ms, end_ms, text);
				copy_cue_setting(cue, added);
				list.add(added);
			} catch (Exception ex) {
				continue;
			}
		}
		return list;
	}

	private static void copy_cue_setting(Cue from, Cue to) {
		to.line_percent = from.line_percent;
		to.line_number = from.line_number;
		to.line_align = from.line_align;
		to.position_percent = from.position_percent;
		to.position_align = from.position_align;
		to.size_percent = from.size_percent;
		to.align = from.align;
		to.vertical = from.vertical;
		to.color_argb = from.color_argb;
		to.background_argb = from.background_argb;
		to.outline_argb = from.outline_argb;
		to.bold = from.bold;
		to.italic = from.italic;
		to.underline = from.underline;
		to.font_scale = from.font_scale;
	}

	private static void parse_style_block(String body, Map<String, CueStyle> style_map) {
		Matcher matcher = Pattern.compile("::cue(\\([^)]*\\))?\\s*\\{([^}]*)\\}").matcher(body);
		while (matcher.find()) {
			String selector = matcher.group(1);
			CueStyle style = parse_style_body(matcher.group(2));
			if (selector == null) {
				style_map.put("", style);
				continue;
			}
			String inner = selector.substring(1, selector.length() - 1).trim();
			//.class / #id / b / i / u / v 等。複合セレクタは最初の要素で引く
			Matcher key_matcher = Pattern.compile("([.#][A-Za-z0-9_-]+|[a-z]+)").matcher(inner);
			if (key_matcher.find()) {
				style_map.put(key_matcher.group(1).toLowerCase(), style);
			}
		}
	}

	//cue設定(line:0 position:20%,end size:60% align:left vertical:rl等)
	private static void parse_cue_settings(String settings, Cue cue) {
		if (settings == null) {
			return;
		}
		for (String token : settings.trim().split("\\s+")) {
			int colon = token.indexOf(':');
			if (colon < 0) {
				continue;
			}
			String key = token.substring(0, colon).toLowerCase();
			String value = token.substring(colon + 1).toLowerCase();
			try {
				if (key.equals("line")) {
					String[] part_list = value.split(",");
					if (part_list[0].endsWith("%")) {
						cue.line_percent = Double.parseDouble(part_list[0].substring(0, part_list[0].length() - 1));
					} else {
						cue.line_number = Integer.parseInt(part_list[0]);
					}
					if (part_list.length > 1) {
						cue.line_align = part_list[1];
					}
				} else if (key.equals("position")) {
					String[] part_list = value.split(",");
					String percent = part_list[0].endsWith("%") ? part_list[0].substring(0, part_list[0].length() - 1) : part_list[0];
					cue.position_percent = Double.parseDouble(percent);
					if (part_list.length > 1 && part_list[1].equals("line-left") == false && part_list[1].equals("line-right") == false) {
						cue.position_align = part_list[1];
					}
				} else if (key.equals("size")) {
					String percent = value.endsWith("%") ? value.substring(0, value.length() - 1) : value;
					cue.size_percent = Double.parseDouble(percent);
				} else if (key.equals("align")) {
					cue.align = value;
				} else if (key.equals("vertical")) {
					cue.vertical = value;
				}
			} catch (Exception ex) {
				continue;
			}
		}
	}

	//----SRT----

	//タイムライン。矢印のハイフンの数やミリ秒の有無など、書き手による揺れを許容する
	private static final Pattern TIMING_PATTERN = Pattern.compile("([0-9]+:[0-9]{2}:[0-9]{2}(?:[.,][0-9]+)?) *-+> *([0-9]+:[0-9]{2}:[0-9]{2}(?:[.,][0-9]+)?).*");

	public static List<Cue> parse_srt(String content) {
		List<Cue> list = new ArrayList<>();
		String[] line_list = content.replace("\r\n", "\n").split("\n");
		int i = 0;
		while (i < line_list.length) {
			Matcher matcher = TIMING_PATTERN.matcher(line_list[i].trim());
			if (matcher.matches() == false) {
				i++;
				continue;
			}
			try {
				long start_ms = parse_time(matcher.group(1));
				long end_ms = parse_time(matcher.group(2));
				i++;
				StringBuilder raw_text = new StringBuilder();
				while (i < line_list.length && line_list[i].length() > 0) {
					if (raw_text.length() > 0) {
						raw_text.append("\n");
					}
					raw_text.append(line_list[i]);
					i++;
				}
				Cue cue = new Cue(start_ms, end_ms, "");
				String text = raw_text.toString();
				//ASS由来の{\an8}形式の位置指定
				Matcher an_matcher = Pattern.compile("\\{\\\\an([1-9])\\}").matcher(text);
				if (an_matcher.find()) {
					apply_an_alignment(cue, Integer.parseInt(an_matcher.group(1)), 0, 0, 0, 384, 288);
				}
				text = text.replaceAll("\\{[^}]*\\}", "");
				text = extract_inline_style(text, cue, new HashMap<>());
				Cue added = new Cue(start_ms, end_ms, text);
				copy_cue_setting(cue, added);
				list.add(added);
			} catch (Exception ex) {
				i++;
			}
		}
		return list;
	}

	//HH:MM:SS,mmm / MM:SS.mmmをミリ秒にする(ミリ秒なし・ドット区切り・桁数の揺れも許容する)
	private static long parse_time(String time) {
		String[] part_list = time.split(":");
		long hour = 0;
		long minute;
		String second_part;
		if (part_list.length == 3) {
			hour = Long.parseLong(part_list[0]);
			minute = Long.parseLong(part_list[1]);
			second_part = part_list[2];
		} else {
			minute = Long.parseLong(part_list[0]);
			second_part = part_list[1];
		}
		String[] sec = second_part.split("[.,]");
		long second = Long.parseLong(sec[0]);
		long ms = 0;
		if (sec.length > 1) {
			String frac = sec[1];
			if (frac.length() > 3) {
				frac = frac.substring(0, 3);
			}
			while (frac.length() < 3) {
				frac = frac + "0";
			}
			ms = Long.parseLong(frac);
		}
		return ((hour * 60 + minute) * 60 + second) * 1000 + ms;
	}

	//----ASS/SSA----

	private static class AssStyle {
		Integer color_argb = null;
		Integer background_argb = null;
		Integer outline_argb = null;
		boolean bold = false;
		boolean italic = false;
		boolean underline = false;
		int alignment = 2;
		int margin_l = 10;
		int margin_r = 10;
		int margin_v = 10;
		double font_size = 0;
	}

	public static List<Cue> parse_ass(String content) {
		List<Cue> list = new ArrayList<>();
		int play_res_x = 384;
		int play_res_y = 288;
		Map<String, AssStyle> style_map = new HashMap<>();
		String[] style_format = null;
		String[] event_format = null;
		String section = "";
		for (String raw_line : content.replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
			String line = raw_line.trim();
			if (line.startsWith("[") && line.endsWith("]")) {
				section = line.toLowerCase();
				continue;
			}
			if (line.length() == 0 || line.startsWith(";")) {
				continue;
			}
			try {
				if (section.equals("[script info]")) {
					if (line.toLowerCase().startsWith("playresx:")) {
						play_res_x = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
					} else if (line.toLowerCase().startsWith("playresy:")) {
						play_res_y = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
					}
				} else if (section.contains("styles]")) {
					if (line.toLowerCase().startsWith("format:")) {
						style_format = split_format(line.substring(line.indexOf(':') + 1));
					} else if (line.toLowerCase().startsWith("style:") && style_format != null) {
						String[] value_list = split_fields(line.substring(line.indexOf(':') + 1), style_format.length);
						AssStyle style = new AssStyle();
						String border_style = "1";
						String name = "";
						for (int i = 0; i < style_format.length && i < value_list.length; i++) {
							String field = style_format[i];
							String value = value_list[i].trim();
							if (field.equals("name")) {
								name = value;
							} else if (field.equals("primarycolour") || field.equals("primarycolor")) {
								style.color_argb = parse_ass_color(value);
							} else if (field.equals("outlinecolour") || field.equals("outlinecolor")) {
								style.outline_argb = parse_ass_color(value);
							} else if (field.equals("backcolour") || field.equals("backcolor")) {
								style.background_argb = parse_ass_color(value);
							} else if (field.equals("bold")) {
								style.bold = parse_ass_bool(value);
							} else if (field.equals("italic")) {
								style.italic = parse_ass_bool(value);
							} else if (field.equals("underline")) {
								style.underline = parse_ass_bool(value);
							} else if (field.equals("alignment")) {
								style.alignment = Integer.parseInt(value);
							} else if (field.equals("marginl")) {
								style.margin_l = Integer.parseInt(value);
							} else if (field.equals("marginr")) {
								style.margin_r = Integer.parseInt(value);
							} else if (field.equals("marginv")) {
								style.margin_v = Integer.parseInt(value);
							} else if (field.equals("fontsize")) {
								style.font_size = Double.parseDouble(value);
							} else if (field.equals("borderstyle")) {
								border_style = value;
							}
						}
						if (border_style.equals("3") == false) {
							//不透明箱(BorderStyle 3)以外は背景色を箱に使わない
							style.background_argb = null;
						}
						style_map.put(name, style);
					}
				} else if (section.equals("[events]")) {
					if (line.toLowerCase().startsWith("format:")) {
						event_format = split_format(line.substring(line.indexOf(':') + 1));
					} else if (line.toLowerCase().startsWith("dialogue:") && event_format != null) {
						String[] value_list = split_fields(line.substring(line.indexOf(':') + 1), event_format.length);
						long start_ms = 0;
						long end_ms = 0;
						String style_name = "Default";
						String text = "";
						int margin_l = 0;
						int margin_r = 0;
						int margin_v = 0;
						for (int i = 0; i < event_format.length && i < value_list.length; i++) {
							String field = event_format[i];
							String value = value_list[i];
							if (field.equals("start")) {
								start_ms = parse_ass_time(value.trim());
							} else if (field.equals("end")) {
								end_ms = parse_ass_time(value.trim());
							} else if (field.equals("style")) {
								style_name = value.trim();
							} else if (field.equals("text")) {
								text = value;
							} else if (field.equals("marginl")) {
								margin_l = parse_int_or_zero(value);
							} else if (field.equals("marginr")) {
								margin_r = parse_int_or_zero(value);
							} else if (field.equals("marginv")) {
								margin_v = parse_int_or_zero(value);
							}
						}
						AssStyle style = style_map.get(style_name);
						if (style == null) {
							style = style_map.get("Default");
						}
						if (style == null) {
							style = new AssStyle();
						}
						Cue cue = new Cue(start_ms, end_ms, "");
						cue.color_argb = style.color_argb;
						cue.background_argb = style.background_argb;
						cue.outline_argb = style.outline_argb;
						cue.bold = style.bold;
						cue.italic = style.italic;
						cue.underline = style.underline;
						if (style.font_size > 0 && play_res_y > 0) {
							//ASSのフォントサイズはPlayRes基準。1080pで48pxを1とする倍率へ
							cue.font_scale = Math.max(0.3, Math.min(3.0, style.font_size * 1080.0 / play_res_y / 48.0));
						}
						int use_margin_l = margin_l != 0 ? margin_l : style.margin_l;
						int use_margin_r = margin_r != 0 ? margin_r : style.margin_r;
						int use_margin_v = margin_v != 0 ? margin_v : style.margin_v;
						apply_an_alignment(cue, style.alignment, use_margin_l, use_margin_r, use_margin_v, play_res_x, play_res_y);
						String plain = apply_ass_override(text, cue, play_res_x, play_res_y);
						Cue added = new Cue(start_ms, end_ms, plain);
						copy_cue_setting(cue, added);
						if (plain.trim().length() > 0) {
							list.add(added);
						}
					}
				}
			} catch (Exception ex) {
				continue;
			}
		}
		return list;
	}

	private static String[] split_format(String text) {
		String[] part_list = text.split(",");
		for (int i = 0; i < part_list.length; i++) {
			part_list[i] = part_list[i].trim().toLowerCase();
		}
		return part_list;
	}

	//最後の欄(Text)はカンマを含みうるので、欄数-1個のカンマで切る
	private static String[] split_fields(String text, int field_count) {
		String[] result_list = new String[field_count];
		int start = 0;
		for (int i = 0; i < field_count - 1; i++) {
			int comma = text.indexOf(',', start);
			if (comma < 0) {
				result_list[i] = text.substring(start);
				for (int j = i + 1; j < field_count; j++) {
					result_list[j] = "";
				}
				return result_list;
			}
			result_list[i] = text.substring(start, comma);
			start = comma + 1;
		}
		result_list[field_count - 1] = text.substring(start);
		return result_list;
	}

	private static int parse_int_or_zero(String value) {
		try {
			return Integer.parseInt(value.trim());
		} catch (Exception ex) {
			return 0;
		}
	}

	private static boolean parse_ass_bool(String value) {
		return value.equals("-1") || value.equalsIgnoreCase("true") || (value.matches("[0-9]+") && Integer.parseInt(value) != 0);
	}

	//ASSの色 &HAABBGGRR (AAは透明度で00が不透明)
	private static Integer parse_ass_color(String value) {
		String text = value.trim().toUpperCase();
		if (text.startsWith("&H")) {
			text = text.substring(2);
		}
		if (text.endsWith("&")) {
			text = text.substring(0, text.length() - 1);
		}
		try {
			long parsed = Long.parseLong(text, 16);
			int alpha = 255;
			int b;
			int gg;
			int r;
			if (text.length() > 6) {
				alpha = 255 - (int) (parsed >> 24 & 0xFF);
				b = (int) (parsed >> 16 & 0xFF);
				gg = (int) (parsed >> 8 & 0xFF);
				r = (int) (parsed & 0xFF);
			} else {
				b = (int) (parsed >> 16 & 0xFF);
				gg = (int) (parsed >> 8 & 0xFF);
				r = (int) (parsed & 0xFF);
			}
			return (alpha << 24) | (r << 16) | (gg << 8) | b;
		} catch (Exception ex) {
			return null;
		}
	}

	//H:MM:SS.cc
	private static long parse_ass_time(String value) {
		String[] part_list = value.split(":");
		long hour = Long.parseLong(part_list[0]);
		long minute = Long.parseLong(part_list[1]);
		String[] sec = part_list[2].split("\\.");
		long second = Long.parseLong(sec[0]);
		long cs = sec.length > 1 ? Long.parseLong((sec[1] + "0").substring(0, 2)) : 0;
		return ((hour * 60 + minute) * 60 + second) * 1000 + cs * 10;
	}

	//ASSの配置番号(テンキー配置)をVTT式の位置指定へ写す
	private static void apply_an_alignment(Cue cue, int alignment, int margin_l, int margin_r, int margin_v, int play_res_x, int play_res_y) {
		int column = (alignment - 1) % 3;//0=左 1=中央 2=右
		int row = (alignment - 1) / 3;//0=下 1=中 2=上
		if (column == 0) {
			cue.align = "left";
			cue.position_percent = play_res_x > 0 ? margin_l * 100.0 / play_res_x : 0.0;
			cue.position_align = "start";
		} else if (column == 2) {
			cue.align = "right";
			cue.position_percent = play_res_x > 0 ? 100.0 - margin_r * 100.0 / play_res_x : 100.0;
			cue.position_align = "end";
		} else {
			cue.align = "center";
			cue.position_percent = 50.0;
			cue.position_align = "center";
		}
		if (row == 2) {
			cue.line_percent = play_res_y > 0 ? margin_v * 100.0 / play_res_y : 0.0;
			cue.line_align = "start";
		} else if (row == 1) {
			cue.line_percent = 50.0;
			cue.line_align = "center";
		} else {
			cue.line_percent = play_res_y > 0 ? 100.0 - margin_v * 100.0 / play_res_y : 100.0;
			cue.line_align = "end";
		}
	}

	//Dialogue本文の上書きタグ{\...}を解釈して表示用テキストを返す
	private static String apply_ass_override(String text, Cue cue, int play_res_x, int play_res_y) {
		Matcher block_matcher = Pattern.compile("\\{([^}]*)\\}").matcher(text);
		while (block_matcher.find()) {
			String block = block_matcher.group(1);
			//\t(...)のアニメーション指定は中身ごと無視する
			block = remove_ass_transform(block);
			Matcher tag_matcher = Pattern.compile("\\\\([a-zA-Z]+[0-9]*)([^\\\\]*)").matcher(block);
			while (tag_matcher.find()) {
				String tag = tag_matcher.group(1).toLowerCase();
				String arg = tag_matcher.group(2).trim();
				try {
					if (tag.equals("an")) {
						int alignment = Integer.parseInt(arg);
						//配置だけ変え、余白は今の位置指定から引き継がない(端寄せ)
						apply_an_alignment(cue, alignment, 0, 0, 0, play_res_x, play_res_y);
						if (alignment == 2 || alignment == 8) {
							//上下中央は既定の余白感に寄せる
							cue.line_percent = alignment == 2 ? null : 0.0;
							cue.line_align = alignment == 2 ? null : "start";
							cue.position_percent = null;
							cue.position_align = null;
						}
					} else if (tag.equals("pos") || tag.equals("move")) {
						Matcher pos_matcher = Pattern.compile("\\(\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)").matcher(arg);
						if (pos_matcher.find() && play_res_x > 0 && play_res_y > 0) {
							cue.position_percent = Double.parseDouble(pos_matcher.group(1)) * 100.0 / play_res_x;
							cue.line_percent = Double.parseDouble(pos_matcher.group(2)) * 100.0 / play_res_y;
							cue.line_number = null;
							//合わせ点は配置(align/line_align)のまま
							cue.position_align = position_align_of(cue);
							if (cue.line_align == null) {
								cue.line_align = "end";
							}
						}
					} else if (tag.equals("c") || tag.equals("1c")) {
						Integer color = parse_ass_color(arg);
						if (color != null && cue.color_argb != null) {
							//透明度はスタイル側を保つ
							color = (cue.color_argb & 0xFF000000) | (color & 0x00FFFFFF);
						}
						cue.color_argb = color;
					} else if (tag.equals("3c")) {
						cue.outline_argb = parse_ass_color(arg);
					} else if (tag.equals("4c")) {
						cue.background_argb = parse_ass_color(arg);
					} else if (tag.equals("alpha") || tag.equals("1a")) {
						Integer alpha_color = parse_ass_color(arg);
						if (alpha_color != null && cue.color_argb != null) {
							cue.color_argb = (alpha_color & 0xFF000000) | (cue.color_argb & 0x00FFFFFF);
						}
					} else if (tag.equals("b")) {
						cue.bold = arg.length() == 0 || (arg.matches("[0-9]+") && Integer.parseInt(arg) != 0);
					} else if (tag.equals("i")) {
						cue.italic = arg.length() == 0 || arg.equals("1");
					} else if (tag.equals("u")) {
						cue.underline = arg.length() == 0 || arg.equals("1");
					} else if (tag.equals("fs")) {
						double size = Double.parseDouble(arg);
						if (size > 0 && play_res_y > 0) {
							cue.font_scale = Math.max(0.3, Math.min(3.0, size * 1080.0 / play_res_y / 48.0));
						}
					}
				} catch (Exception ex) {
					continue;
				}
			}
		}
		String plain = text.replaceAll("\\{[^}]*\\}", "");
		plain = plain.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ");
		return plain;
	}

	private static String remove_ass_transform(String block) {
		int index = block.indexOf("\\t(");
		if (index < 0) {
			return block;
		}
		int depth = 0;
		for (int i = index + 2; i < block.length(); i++) {
			char ch = block.charAt(i);
			if (ch == '(') {
				depth++;
			} else if (ch == ')') {
				depth--;
				if (depth == 0) {
					return block.substring(0, index) + block.substring(i + 1);
				}
			}
		}
		return block.substring(0, index);
	}
}
