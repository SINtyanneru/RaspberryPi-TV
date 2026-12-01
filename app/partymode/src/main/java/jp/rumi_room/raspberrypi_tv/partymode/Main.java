package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import jp.rumi_room.raspberrypi_tv.partymode.Tool.Installer;
import su.rumishistem.rsdf_java.*;

public class Main {
	private static CountDownLatch fb_cdl = new CountDownLatch(3);
	private static int fb_count = 0;

	public static String vide_fb = null;
	public static int screen_width = 0;
	public static int screen_height = 1;

	public static int indicate_width = 0;
	public static int indicate_height = 0;

	public static Path base_dir;
	public  static Path cache_dir;

	public static String VERSION = "";

	public static void main(String[] args) throws IOException, InterruptedException{
		//基準ディレクトリはコアから環境変数RTV_BASE_DIRで渡される。単体起動時はホームを使う。
		String base_dir_env = System.getenv("RTV_BASE_DIR");
		if (base_dir_env != null) {
			base_dir = Path.of(base_dir_env);
		} else {
			base_dir = Path.of(System.getProperty("user.home"));
		}
		cache_dir = base_dir.resolve("rtv-cache");
		Files.createDirectories(cache_dir);

		//バージョンを取得
		InputStream is = Main.class.getResourceAsStream("/app.properties");
		if (is != null) {
			try {
				Properties p = new Properties();
				p.load(is);
				VERSION = p.getProperty("VERSION", VERSION);
			} finally {
				is.close();
			}
		}

		try {
			Installer.install();
		} catch (Exception ex) {
			System.exit(1);
		}

		//キャッシュ管理DB(SQLite)。初回は今までのキャッシュを全クリアしてから作る
		try {
			CacheDb.init(cache_dir);
		} catch (Exception ex) {
			System.exit(1);
		}

		send_message(message_map(
			"TYPE", "READY"));

		new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					receive_loop();
				} catch (IOException e) {
					System.exit(1);
				}
			}
		}).start();

		new Thread(new Runnable() {
			@Override
			public void run() {
				HTTPServer.start();
			}
		}).start();

		fb_cdl.await();

		send_message(message_map(
			"TYPE", "LOG",
			"TEXT", "フレームバッファ準備完了"));

		HTTPServer.await();

		send_message(message_map(
			"TYPE", "LOG",
			"TEXT", "初期化完了しました"));

		send_message(message_map(
			"TYPE", "WEBPAGE",
			"PORT", 81));

		Core.main();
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
					screen_width = (int)message.get("WIDTH");
					screen_height = (int)message.get("HEIGHT");

					send_message(message_map(
						"TYPE", "NEW_FB",
						"X", 0L,
						"Y", 0L,
						"W", (long)screen_width,
						"H", (long)screen_height,
						"ALPHA", false));

					indicate_width = screen_width / 2;
					indicate_height = screen_height / 5;

					send_message(message_map(
						"TYPE", "NEW_FB",
						"X", 0L,
						"Y", 0L,
						"W", (long)indicate_width,
						"H", (long)indicate_height,
						"ALPHA", true));

					//字幕用(全画面・映像の上に重ねる)
					send_message(message_map(
						"TYPE", "NEW_FB",
						"X", 0L,
						"Y", 0L,
						"W", (long)screen_width,
						"H", (long)screen_height,
						"ALPHA", true));
					break;
				}

				case "EXIT": {
					System.exit(0);
					break;
				}

				case "EVENT_KEY": {
					//WebUIのリモコンとHDMI-CECで共通のキーコード
					int keycode = ((Number)message.get("KEYCODE")).intValue();
					switch (keycode) {
						case 0x44:	//▶ 再生
							Player.play();
							break;
						case 0x46:	//⏸ 一時停止
							Player.pause();
							break;
						case 0x45:	//⏹ 停止
							Player.stop();
							break;
						case 0x4B:	//⏭ 次へ
							Player.next();
							break;
						case 0x4C:	//⏮ 前へ
							Player.prev();
							break;
						case 0x48:	//⏪ 巻き戻しスキャン
							Player.rewind();
							break;
						case 0x49:	//⏩ 早送りスキャン
							Player.fast_forward();
							break;
					}
					break;
				}

				case "NEW_FB": {
					String path = (String)message.get("PATH");

					if (fb_count == 0) {
						vide_fb = path;
					} else if (fb_count == 1) {
						Indicate.open_fb(path);
					} else {
						Subtitle.open_fb(path);
					}
					fb_count++;
					fb_cdl.countDown();
					break;
				}
			}
		}
	}

	//例外のスタックトレースを文字列にする(ログ送信用)
	public static String stack_trace_string(Exception ex) {
		StringWriter string_writer = new StringWriter();
		ex.printStackTrace(new PrintWriter(string_writer));
		return string_writer.toString();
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
