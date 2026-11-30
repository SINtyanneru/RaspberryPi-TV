package jp.rumi_room.raspberrypi_tv.fontviewer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

import su.rumishistem.rsdf_java.RSDFDecoder;
import su.rumishistem.rsdf_java.RSDFEncoder;

//フォントビュワー。各言語の見本テキストをコア経由でdisplayに描かせて、
//UDEV Gothicとフォールバックフォントが動いているか目で確認するためのアプリ。
//描画はdisplay側のテキストオブジェクト(NEW_TEXT)で行うので、
//このアプリ自身はフォントを持たない。
public class Main {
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
					int screen_width = ((Number)message.get("WIDTH")).intValue();
					int screen_height = ((Number)message.get("HEIGHT")).intValue();
					show_samples(screen_width, screen_height);
					break;
				}

				case "EXIT": {
					System.exit(0);
					break;
				}
			}
		}
	}

	//見本テキストを並べる。画面の高さから大きさを決める。
	private static void show_samples(int screen_width, int screen_height) throws IOException {
		long margin_x = screen_width / 32;
		long title_size = screen_height / 18;
		long line_size = screen_height / 26;
		long y = screen_height / 27;

		send_text(margin_x, y, title_size, "フォントビュワー");
		y += title_size * 2;

		for (String sample : SAMPLE_LIST) {
			send_text(margin_x, y, line_size, sample);
			y += line_size * 2;
		}

		y += line_size / 2;
		send_text(margin_x, y, line_size * 3 / 4, "※アラビア語・ヘブライ語は整形と右→左の並び替えをしていません");
	}

	private static void send_text(long x, long y, long size, String text) throws IOException {
		send_message(message_map(
			"TYPE", "NEW_TEXT",
			"X", x,
			"Y", y,
			"SIZE", size,
			"TEXT", text,
			"R", 0xFF,
			"G", 0xFF,
			"B", 0xFF,
			"A", 0xFF));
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
