package jp.rumi_room.raspberrypi_tv.fontviewer;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.util.LinkedHashMap;
import java.util.Map;

import su.rumishistem.rsdf_java.RSDFDecoder;
import su.rumishistem.rsdf_java.RSDFEncoder;

//フォントビュワー。各言語の見本テキストを表示して、UDEV Gothicと
//フォールバックフォントが動いているか目で確認するためのアプリ。
//表示方式は2つあり、決定キーで切り替える:
//・NEW_TEXT方式: コア経由でdisplayのテキストオブジェクトとして描く
//　（フォント描画はdisplay側。アラビア語の整形や右→左の並び替えはされない）
//・フレームバッファー方式: このアプリがJavaの描画で画像にして送る
//　（フォントはJVM側。整形や並び替えはこちらでは効く）
//十字キー上下でスクロールする。
public class Main {
	//キーコード(HDMI-CECのUIコマンドと同じ番号がコアから届く)
	private static final int KEY_SELECT = 0x00;
	private static final int KEY_UP = 0x01;
	private static final int KEY_DOWN = 0x02;

	//見本の行(ラベル+その言語の見本文)
	private static final String[] SAMPLE_LIST = {
		"日本語: 日本語の見本テキスト",
		"韓国語: 한국어 견본 텍스트",
		"簡体字: 简体中文样本文本",
		"繁体字: 繁體中文樣本文本",
		"アラビア語: نص عربي للعرض",
		"ヘブライ語: טקסט עברי לדוגמה",
		"エスペラント語: ĈĜĤĴŜŬ ĉĝĥĵŝŭ",
		"フランス語: œ æ ç é è ê ë",
	};
	private static final String TITLE = "フォントビュワー";
	private static final String NOTE = "※NEW_TEXT方式ではアラビア語・ヘブライ語の整形と右→左の並び替えをしていません";

	private static int screen_width = 0;
	private static int screen_height = 0;

	//表示方式(true=NEW_TEXT方式、false=フレームバッファー方式)
	private static boolean text_mode = true;
	//スクロール量(px)
	private static long scroll_px = 0;

	//フレームバッファー方式用の描画先
	private static SocketChannel fb = null;
	private static BufferedImage fb_image = null;
	private static Graphics2D fb_g = null;

	public static void main(String[] args) throws IOException {
		send_message(message_map(
			"TYPE", "READY"));

		receive_loop();
	}

	private static void receive_loop() throws IOException {
		while (true) {
			byte[] header = System.in.readNBytes(4);
			if (header.length < 4) {
				break;
			}
			int length = ByteBuffer.wrap(header).getInt();

			byte[] body = System.in.readNBytes(length);
			if (body.length < length) {
				break;
			}

			Map<String, Object> message = RSDFDecoder.decode(body).get_dict();
			String mode = (String)message.get("TYPE");
			switch (mode) {
				case "READY": {
					screen_width = ((Number)message.get("WIDTH")).intValue();
					screen_height = ((Number)message.get("HEIGHT")).intValue();

					//土台のフレームバッファー(全面・アルファ)を先に作る。
					//テキストオブジェクトより先に作ることで、テキストが上に描かれる
					send_message(message_map(
						"TYPE", "NEW_FB",
						"X", 0L,
						"Y", 0L,
						"W", (long)screen_width,
						"H", (long)screen_height,
						"ALPHA", true));
					break;
				}

				case "NEW_FB": {
					String path = (String)message.get("PATH");
					fb = SocketChannel.open(UnixDomainSocketAddress.of(path));
					fb_image = new BufferedImage(screen_width, screen_height, BufferedImage.TYPE_INT_ARGB);
					fb_g = fb_image.createGraphics();

					//初期表示はNEW_TEXT方式(フレームバッファーは透明にしておく)
					write_transparent_frame();
					create_texts();
					break;
				}

				case "EVENT_KEY": {
					int keycode = ((Number)message.get("KEYCODE")).intValue();
					if (keycode == KEY_UP) {
						scroll_by(-line_step());
					} else if (keycode == KEY_DOWN) {
						scroll_by(line_step());
					} else if (keycode == KEY_SELECT) {
						toggle_mode();
					}
					break;
				}

				case "EXIT": {
					System.exit(0);
					break;
				}
			}
		}
	}

	//レイアウト(画面の高さから決める)
	private static long margin_x() {
		return screen_width / 32;
	}

	private static long title_size() {
		return screen_height / 14;
	}

	private static long line_size() {
		return screen_height / 18;
	}

	private static long small_size() {
		return line_size() * 3 / 4;
	}

	//1行分のスクロール量
	private static long line_step() {
		return line_size() * 2;
	}

	//本文の先頭Y
	private static long content_top() {
		return screen_height / 27;
	}

	//フッターのY(画面下に固定)
	private static long footer_y() {
		return screen_height - small_size() * 2;
	}

	//行の総数(タイトル+見本+注記)
	private static int row_count() {
		return 1 + SAMPLE_LIST.length + 1;
	}

	//行iのフォントサイズ
	private static long row_size(int i) {
		if (i == 0) {
			return title_size();
		}
		if (i == row_count() - 1) {
			return small_size();
		}
		return line_size();
	}

	//行iの文字列
	private static String row_text(int i) {
		if (i == 0) {
			return TITLE;
		}
		if (i == row_count() - 1) {
			return NOTE;
		}
		return SAMPLE_LIST[i - 1];
	}

	//行iのY(スクロール適用後)
	private static long row_y(int i) {
		long y = content_top();
		for (int j = 0; j < i; j++) {
			y += row_size(j) * 2;
		}
		return y - scroll_px;
	}

	//本文の総高さ
	private static long content_height() {
		long height = 0;
		for (int i = 0; i < row_count(); i++) {
			height += row_size(i) * 2;
		}
		return height;
	}

	//スクロールできる最大量
	private static long max_scroll() {
		long view_height = footer_y() - content_top();
		long max = content_height() - view_height;
		if (max < 0) {
			return 0;
		}
		return max;
	}

	private static String footer_text() {
		String mode_name;
		if (text_mode) {
			mode_name = "NEW_TEXT方式";
		} else {
			mode_name = "フレームバッファー方式";
		}
		return "↑↓ スクロール / 決定 方式きりかえ(現在: " + mode_name + ")";
	}

	//スクロールして再表示する
	private static void scroll_by(long delta) throws IOException {
		long next = scroll_px + delta;
		if (next < 0) {
			next = 0;
		}
		if (next > max_scroll()) {
			next = max_scroll();
		}
		if (next == scroll_px) {
			return;
		}
		scroll_px = next;
		refresh();
	}

	//表示方式を切り替える
	private static void toggle_mode() throws IOException {
		if (text_mode) {
			//テキストオブジェクトを消して、フレームバッファーに描く
			delete_texts();
			text_mode = false;
			draw_fb();
		} else {
			//フレームバッファーを透明に戻して、テキストオブジェクトで描く
			text_mode = true;
			write_transparent_frame();
			create_texts();
		}
	}

	//現在の方式で再表示する
	private static void refresh() throws IOException {
		if (text_mode) {
			for (int i = 0; i < row_count(); i++) {
				send_text("UPDATE_TEXT", i + 1, row_y(i), row_size(i), row_text(i));
			}
			send_text("UPDATE_TEXT", 100, footer_y(), small_size(), footer_text());
		} else {
			draw_fb();
		}
	}

	//NEW_TEXT方式: 全オブジェクトを作る
	private static void create_texts() throws IOException {
		for (int i = 0; i < row_count(); i++) {
			send_text("NEW_TEXT", i + 1, row_y(i), row_size(i), row_text(i));
		}
		send_text("NEW_TEXT", 100, footer_y(), small_size(), footer_text());
	}

	//NEW_TEXT方式: 全オブジェクトを消す
	private static void delete_texts() throws IOException {
		for (int i = 0; i < row_count(); i++) {
			send_message(message_map(
				"TYPE", "DEL_TEXT",
				"ID", (long)(i + 1)));
		}
		send_message(message_map(
			"TYPE", "DEL_TEXT",
			"ID", 100L));
	}

	private static void send_text(String type, long id, long y, long size, String text) throws IOException {
		send_message(message_map(
			"TYPE", type,
			"ID", id,
			"X", margin_x(),
			"Y", y,
			"SIZE", size,
			"TEXT", text,
			"R", 0xFF,
			"G", 0xFF,
			"B", 0xFF,
			"A", 0xFF));
	}

	//フレームバッファー方式: 画面全体を描いて送る
	private static void draw_fb() {
		fb_g.setColor(Color.BLACK);
		fb_g.fillRect(0, 0, screen_width, screen_height);
		fb_g.setColor(Color.WHITE);
		for (int i = 0; i < row_count(); i++) {
			long size = row_size(i);
			fb_g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, (int)size));
			//drawStringはベースライン指定なので、行の上端+フォントサイズ分を渡す
			fb_g.drawString(row_text(i), margin_x(), row_y(i) + size);
		}
		fb_g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, (int)small_size()));
		fb_g.drawString(footer_text(), margin_x(), footer_y() + small_size());
		write_fb_frame();
	}

	//フレームバッファー方式: 透明なフレームを送る(テキスト方式の土台用)。
	//透明色で塗るだけでは前の絵が残るので、AlphaComposite.Clearで消す
	private static void write_transparent_frame() {
		fb_g.setComposite(AlphaComposite.Clear);
		fb_g.fillRect(0, 0, screen_width, screen_height);
		fb_g.setComposite(AlphaComposite.SrcOver);
		write_fb_frame();
	}

	private static void write_fb_frame() {
		int[] pixel_list = ((DataBufferInt) fb_image.getRaster().getDataBuffer()).getData();
		ByteBuffer buffer = ByteBuffer.allocateDirect(screen_width * screen_height * 4);
		buffer.order(ByteOrder.nativeOrder());
		try {
			buffer.asIntBuffer().put(pixel_list);
			buffer.position(0);
			while (buffer.hasRemaining()) {
				fb.write(buffer);
			}
		} catch (Exception ex) {
		}
	}

	//キーと値を交互に並べてメッセージのMapを作る(書いた順序を保つLinkedHashMapを使う)
	public static Map<String, Object> message_map(Object... key_value_list) {
		Map<String, Object> map = new LinkedHashMap<>();
		for (int i = 0; i + 1 < key_value_list.length; i += 2) {
			map.put((String) key_value_list[i], key_value_list[i + 1]);
		}
		return map;
	}

	public static void send_message(Map<String, Object> message) throws IOException {
		byte[] rsdf = RSDFEncoder.encode(message);
		System.out.write(ByteBuffer.allocate(4).putInt(rsdf.length).array());
		System.out.write(rsdf);
		System.out.flush();
	}
}
