package jp.rumi_room.raspberrypi_tv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import jp.rumi_room.raspberrypi_tv.Type.AppInfo;
import jp.rumi_room.raspberrypi_tv.Type.DisplayFramebuffer;
import jp.rumi_room.raspberrypi_tv.Type.DisplayText;
import su.rumishistem.rsdf_java.RSDFDecoder;
import su.rumishistem.rsdf_java.RSDFEncoder;
import su.rumishistem.rumi_java_logger.SeverityLevel;

public class App {
	private final static String APP_DIR = "app/";

	private static Map<String, AppInfo> app_table = new HashMap<>();
	private static OutputStream app_out;

	private static List<DisplayFramebuffer> fb_list = new ArrayList<>();
	private static Map<Long, DisplayText> text_map = new LinkedHashMap<>();

	public static void init() throws IOException, InterruptedException {
		File dir = new File(APP_DIR);
		File[] file_list = dir.listFiles();
		if (file_list != null) {
			for (File file : file_list) {
				if (file.isDirectory() == false) continue;

				String app_id = UUID.randomUUID().toString();
				String app_name = "無名";
				String[] app_start = new String[0];

				Path meta_path = Path.of(file.getAbsolutePath(), "meta.txt");
				String meta_txt = Files.readString(meta_path);
				for (String line : meta_txt.split("\n")) {
					String[] parts = line.split("=");
					String name = parts[0];
					String value = parts[1];
					if (name.equals("NAME")) {
						app_name = value;
					}
					if (name.equals("START")) {
						app_start = value.split(" ");
					}
				}

				app_table.put(app_id, new AppInfo(app_id, app_name, file.getAbsolutePath(), app_start));
			}
		}
	}

	public static AppInfo[] get_list() {
		Set<String> id_list = app_table.keySet();
		AppInfo[] list = new AppInfo[id_list.size()];

		int i = 0;
		for (String id : id_list) {
			list[i] = app_table.get(id);
			i = i + 1;
		}

		return list;
	}

	public static void run(String id) throws IOException {
		AppInfo app = app_table.get(id);
		if (app == null) throw new RuntimeException("APP Start Error");

		DisplayText starting_text = Main.display.create_object(new DisplayText(120, Main.display.get_height() / 2, 96, "起動中...", 0x00, 0x00, 0x00, 0xFF));

		ProcessBuilder pb = new ProcessBuilder(app.start_cmd());
		pb.environment().put("RTV_BASE_DIR", Main.base_dir.toString());
		pb.directory(new File(app.working_dir()));
		pb.redirectErrorStream(true);

		Process p = pb.start();
		InputStream in = p.getInputStream();
		app_out = p.getOutputStream();

		new Thread(new Runnable() {
			@Override
			public void run() {
				try {
					while (true) {
						byte[] header = in.readNBytes(4);
						if (header.length < 4) {
							break;
						}
						int length = ByteBuffer.wrap(header).getInt();

						byte[] body = in.readNBytes(length);
						if (body.length < length) {
							break;
						}

						Map<String, Object> message = RSDFDecoder.decode(body).get_dict();
						String mode = (String)message.get("TYPE");

						//メッセージに応じた処理
						if (mode.equals("READY")) {
							starting_text.delete();

							send_message(message_map(
								"TYPE", "READY",
								"WIDTH", Main.display.get_width(),
								"HEIGHT", Main.display.get_height()));
							continue;
						}

						switch (mode) {
							case "NEW_FB": {
								long x = ((Number)message.get("X")).longValue();
								long y = ((Number)message.get("Y")).longValue();
								long width = ((Number)message.get("W")).longValue();
								long height = ((Number)message.get("H")).longValue();
								boolean is_alpha = (boolean)message.get("ALPHA");

								//表示サイズ＝ソースサイズで作る（スケーリングなし）
								//アルファは作成コマンドの引数に入るので、create_objectの前に設定する
								DisplayFramebuffer fb_object = new DisplayFramebuffer(x, y, width, height, width, height);
								fb_object.set_alpha(is_alpha);
								DisplayFramebuffer fb = Main.display.create_object(fb_object);
								fb_list.add(fb);

								send_message(message_map(
									"TYPE", "NEW_FB",
									"PATH", fb.get_socket_path()));
								break;
							}

							case "NEW_TEXT": {
							//アプリからテキストオブジェクトを作る（フォント描画はdisplay側）。
							//IDはアプリ側で決める番号で、UPDATE_TEXT/DEL_TEXTで指すのに使う
							long id = ((Number)message.get("ID")).longValue();
							long x = ((Number)message.get("X")).longValue();
							long y = ((Number)message.get("Y")).longValue();
							long size = ((Number)message.get("SIZE")).longValue();
							String text = (String)message.get("TEXT");
							int r = ((Number)message.get("R")).intValue();
							int g = ((Number)message.get("G")).intValue();
							int b = ((Number)message.get("B")).intValue();
							int a = ((Number)message.get("A")).intValue();

							DisplayText text_object = Main.display.create_object(new DisplayText(x, y, size, text, r, g, b, a));
							text_map.put(id, text_object);
							break;
						}

						case "UPDATE_TEXT": {
							//アプリのテキストオブジェクトを書き換える（位置・大きさ・文字列・色）
							long id = ((Number)message.get("ID")).longValue();
							DisplayText text_object = text_map.get(id);
							if (text_object == null) {
								break;
							}
							long x = ((Number)message.get("X")).longValue();
							long y = ((Number)message.get("Y")).longValue();
							long size = ((Number)message.get("SIZE")).longValue();
							String text = (String)message.get("TEXT");
							int r = ((Number)message.get("R")).intValue();
							int g = ((Number)message.get("G")).intValue();
							int b = ((Number)message.get("B")).intValue();
							int a = ((Number)message.get("A")).intValue();

							text_object.set_geometry(x, y, size);
							text_object.set_text(text);
							text_object.set_color(r, g, b, a);
							text_object.update();
							break;
						}

						case "DEL_TEXT": {
							//アプリのテキストオブジェクトを消す
							long id = ((Number)message.get("ID")).longValue();
							DisplayText text_object = text_map.remove(id);
							if (text_object != null) {
								text_object.delete();
							}
							break;
						}

						case "LOG": {
								Main.logger.print(SeverityLevel.Informational, ((String)message.get("TEXT")));
								break;
							}

							case "WEBPAGE": {
								int port = (int)message.get("PORT");

								HTTPServer.set_webpage_port(port);
								break;
							}
						}
					}

					//アプリが終了した(1個の削除に失敗しても残りと終了処理は続ける)
					for (DisplayFramebuffer fb : fb_list) {
						try {
							fb.delete();
						} catch (IOException e) {
							Main.logger.print_exception(e);
						}
					}
					fb_list.clear();
					for (DisplayText text : text_map.values()) {
						try {
							text.delete();
						} catch (IOException e) {
							Main.logger.print_exception(e);
						}
					}
					text_map.clear();

					//WebUIのWEBPAGEは無(ポート0)を指すようにする
					HTTPServer.set_webpage_port(0);

					Core.end_app();
				} catch (Exception ex) {
					Main.logger.print_exception(ex);
				}
			}
		}).start();
	}

	public static void send_exit() throws IOException {
		send_message(message_map(
			"TYPE", "EXIT"));
	}

	public static void send_key(byte keycode) throws IOException {
		send_message(message_map(
			"TYPE", "EVENT_KEY",
			"KEYCODE", (int)keycode));
	}

	//キーと値を交互に並べてメッセージのMapを作る(書いた順序を保つLinkedHashMapを使う)
	private static Map<String, Object> message_map(Object... key_value_list) {
		Map<String, Object> map = new LinkedHashMap<>();
		for (int i = 0; i + 1 < key_value_list.length; i += 2) {
			map.put((String) key_value_list[i], key_value_list[i + 1]);
		}
		return map;
	}

	private static void send_message(Map<String, Object> message) throws IOException{
		byte[] rsdf = RSDFEncoder.encode(message);
		app_out.write(ByteBuffer.allocate(4).putInt(rsdf.length).array());
		app_out.write(rsdf);
		app_out.flush();
	}
}