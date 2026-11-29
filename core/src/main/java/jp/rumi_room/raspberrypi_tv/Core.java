package jp.rumi_room.raspberrypi_tv;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.TextProgressMonitor;

import jp.rumi_room.raspberrypi_tv.Tool.QrCode;
import jp.rumi_room.raspberrypi_tv.Type.AppInfo;
import jp.rumi_room.raspberrypi_tv.Type.DisplayObject;
import jp.rumi_room.raspberrypi_tv.Type.MenuItem;
import jp.rumi_room.raspberrypi_tv.Type.DisplayFramebuffer;
import jp.rumi_room.raspberrypi_tv.Type.DisplayRect;
import jp.rumi_room.raspberrypi_tv.Type.DisplayText;
import jp.rumi_room.raspberrypi_tv.Type.TopMenu.TopMenuCategory;
import jp.rumi_room.raspberrypi_tv.Type.TopMenu.TopMenuItem;

public class Core {
	public static BlockingQueue<Byte> key_queue = new LinkedBlockingQueue<>();

	//メニュー関係
	private static boolean menu_open = false;
	private static long menu_anim_start = 0;
	private static boolean menu_anim_open;
	private static long menu_last_x = Long.MIN_VALUE;
	private static boolean menu_animing = false;
	private static DisplayRect menu_base;
	private static int menu_width;
	private static final long MENU_PHASE1_MS = 250;
	private static final long MENU_PHASE2_MS = 200;
	private static final long MENU_INNER_MARGIN = 100;
	private static final long MENU_Z = 20000;	//常に最前面に出すためのZ位置
	private static DisplayRect menu_inner;
	private static int menu_phase = 0;
	private static long menu_inner_last_y = Long.MIN_VALUE;
	private static long menu_inner_last_height = Long.MIN_VALUE;
	private static boolean ending_app = false;
	private static DisplayText ending_text;
	private static List<MenuItem> menu_item_list = new ArrayList<>();
	private static List<DisplayText> menu_item_text_list = new ArrayList<>();
	private static DisplayRect menu_cursor;
	private static int menu_select = 0;
	private final static long MENU_ITEM_TEXT_SIZE = 40;
	private final static long MENU_ITEM_PITCH = 76;		//アイテム同士の間隔
	private final static long MENU_ITEM_X = 40;

	//トップメニュー関係
	private static boolean topmenu_now = true;
	private static List<TopMenuCategory> topmenu_category = new ArrayList<>();
	private final static long TOPMENU_ANIM_MS = 200;
	private final static long TOPMENU_CATEGORY_TEXT_SIZE = 44;
	private final static long TOPMENU_ITEM_TEXT_SIZE = 40;
	private final static long TOPMENU_CATEGORY_PITCH = 280;	//カテゴリ同士の間隔
	private final static long TOPMENU_ITEM_PITCH = 76;		//アイテム同士の間隔
	private final static long TOPMENU_Z = 10000;	//常に最前面に出すためのZ位置（サイドメニューよりは下）
	private static int topmenu_select_col = 2;	//既定は「アプリ」
	private static int topmenu_select_row = 0;
	private static double topmenu_disp_col = 2;	//表示上の列位置（アニメーション用、小数、初期値はtopmenu_select_colと揃える）
	private static double topmenu_disp_row = 0;
	private static double topmenu_from_col = 1;
	private static double topmenu_from_row = 0;
	private static long topmenu_col_anim_start = 0;
	private static long topmenu_row_anim_start = 0;
	private static boolean topmenu_dirty = true;
	private static List<DisplayText> topmenu_category_text_list = new ArrayList<>();
	private static List<List<DisplayText>> topmenu_item_text_list = new ArrayList<>();
	private static DisplayRect topmenu_cursor;

	//トップメニュー左下の自機URL表示(URLテキストとQRコード)
	private static DisplayText menu_url_text;
	private static DisplayFramebuffer menu_url_qr;
	private static String menu_url = "";
	private static long menu_url_qr_x;
	private static long menu_url_qr_y;
	private static long menu_url_qr_size;

	//APP
	private static boolean runing_app = false;

	public static void start() throws IOException {
		//HDMI-CECのリモコン受信をキー入力キューへつなぐ(押した時だけ入れる。離した時は入れない)
		if (Main.hdmi_cec != null) {
			Main.hdmi_cec.rx_hook(new Runnable() {
				@Override
				public void run() {
					if (Main.hdmi_cec.get_event() == HdmiCec.EVENT_KEY_PRESS) {
						key_queue.add((byte) Main.hdmi_cec.get_event_key());
					}
				}
			});
		}

		//メニュー初期化
		menu_width = value_clamp(500, Main.display.get_width() / 4);
		DisplayRect base = new DisplayRect(menu_width * -1, 0, menu_width, Main.display.get_height(), 0xFF, 0xFF, 0xFF, 0xC0);
		base.set_z(MENU_Z);
		menu_base = Main.display.create_object(base);
		DisplayRect inner = new DisplayRect(0, Main.display.get_height() / 2, menu_width, 0, 0x30, 0x90, 0xFF, 0xB0);
		inner.set_z(MENU_Z);
		menu_inner = Main.display.create_object(inner);

		//メニューのカーソル(アイテムのテキストより先に作って下に敷く)
		DisplayRect cursor = new DisplayRect(0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0x00);
		cursor.set_z(MENU_Z);
		menu_cursor = Main.display.create_object(cursor);

		//メニューの下部に自機のURLテキストと、その上にQRコードを出す(最初は隠しておき、メニューが開いたら出す)
		try {
			long display_height = Main.display.get_height();
			long text_size = display_height * 30 / 1080;
			menu_url_qr_size = display_height * 150 / 1080;
			menu_url = "http://" + get_local_ip() + "/";
			long text_y = display_height - MENU_INNER_MARGIN - text_size - 20;
			menu_url_qr_x = MENU_ITEM_X;
			menu_url_qr_y = text_y - 20 - menu_url_qr_size;

			DisplayText url_text = new DisplayText(MENU_ITEM_X, text_y, text_size, menu_url, 0xFF, 0xFF, 0xFF, 0x00);
			url_text.set_z(MENU_Z);
			menu_url_text = Main.display.create_object(url_text);

			DisplayFramebuffer qr = new DisplayFramebuffer(menu_url_qr_x, display_height + menu_url_qr_size, menu_url_qr_size, menu_url_qr_size, 300, 300);
			qr.set_z(MENU_Z);
			menu_url_qr = Main.display.create_object(qr);
			write_qr_frame();
		} catch (Exception e) {
			System.err.println("URL表示の初期化に失敗: " + e);
		}

		//メニューの既定アイテム
		add_menu_item(new MenuItem("終了", new Runnable() {
			@Override
			public void run() {
				try {
					exit_app();
				} catch (Exception e) {
				}
			}
		}));

		//トップメニュー初期化
		topmenu_category.add(new TopMenuCategory("POWER", "電源", new ArrayList<>(){{
			add(new TopMenuItem("EXIT_CORE", "ラズパイTVを終了", Optional.of(new Runnable() {
				@Override
				public void run() {
					exit_core();
				}
			})));
			add(new TopMenuItem("SHUTDOWN", "シャットダウン", Optional.of(new Runnable() {
				@Override
				public void run() {
					shutdown_system();
				}
			})));
			add(new TopMenuItem("REBOOT", "再起動", Optional.of(new Runnable() {
				@Override
				public void run() {
					reboot_system();
				}
			})));
		}}));
		topmenu_category.add(new TopMenuCategory("SETTING", "設定", new ArrayList<>(){{
			add(new TopMenuItem("WHAT", "これについて", Optional.of(new Runnable() {
				@Override
				public void run() {
					try {
						open_info();
					} catch (Exception e) {
					}
				}
			})));
			add(new TopMenuItem("UPDATE", "アップデート", Optional.of(new Runnable() {
				@Override
				public void run() {
					exit_to_console();
				}
			})));
		}}));
		topmenu_category.add(new TopMenuCategory("APP", "アプリ", new ArrayList<>()));

		for (AppInfo app : App.get_list()) {
			topmenu_category.get(2).item_list().add(new TopMenuItem("APP-" + app.id(), app.name(), Optional.of(new Runnable() {
					@Override
					public void run() {
						try {
							hide_topmenu();
						} catch (IOException ex) {
						}

						runing_app = true;

						try {
							App.run(app.id());
						} catch (IOException ex) {
						}
					}
				})
			));
		}

		init_topmenu_objects();

		//メインループ
		while (true) {
			key_receive();

			draw();
		}
	}

	public static void end_app() {
		runing_app = false;
		if (ending_app) {
			ending_app = false;
			if (ending_text != null) {
				try {
					ending_text.delete();
				} catch (IOException e) {
				}
				ending_text = null;
			}
		}
		show_topmenu();
	}

	//ラズパイTV自体を終了する:アプリが動いていれば終了を伝え、Display等を全部閉じてプロセスを終わる
	public static void exit_core() {
		if (runing_app) {
			try {
				exit_app();
			} catch (Exception e) {
			}
		}
		try {
			Main.display.close();
		} catch (Exception e) {
		}
		try {
			Main.hdmi_cec.close();
		} catch (Exception e) {
		}
		System.exit(0);
	}

	//本体をシャットダウンする
	public static void shutdown_system() {
		//--devでは実行しない
		if (Main.DEV) {
			System.out.println("シャットダウンは--devでは実行できません。");
			return;
		}
		try {
			Main.display.close();
		} catch (Exception e) {
		}
		try {
			Main.hdmi_cec.close();
		} catch (Exception e) {
		}
		try {
			new ProcessBuilder("systemctl", "poweroff").inheritIO().start();
		} catch (Exception e) {
			System.out.println("シャットダウンに失敗しました: " + e);
		}
	}

	//本体を再起動する
	public static void reboot_system() {
		//--devでは実行しない
		if (Main.DEV) {
			System.out.println("再起動は--devでは実行できません。");
			return;
		}
		try {
			Main.display.close();
		} catch (Exception e) {
		}
		try {
			Main.hdmi_cec.close();
		} catch (Exception e) {
		}
		try {
			new ProcessBuilder("systemctl", "reboot").inheritIO().start();
		} catch (Exception e) {
			System.out.println("再起動に失敗しました: " + e);
		}
	}

	//アップデート用:Display等を全部閉じて、更新処理（apt→依存→Git→ビルド）を実行し、成功したら再起動する
	public static void exit_to_console() {
		//--devではアップデートは実行できない
		if (Main.DEV) {
			System.out.println("アップデートは--devでは実行できません。");
			return;
		}

		try {
			Main.display.close();
		} catch (Exception e) {
		}
		try {
			Main.hdmi_cec.close();
		} catch (Exception e) {
		}

		//コンソールの一番上にバナーを固定表示し、以降のログはその下に流す
		print_update_banner();

		//rootで実行する前提なので、そのままapt-getを呼ぶ
		try {
			System.out.println("apt-get upgrade -U -y を実行します...");
			Process process = update_process("apt-get", "upgrade", "-U", "-y").start();
			int exit_code = process.waitFor();
			System.out.println("apt-get upgrade 終了: exit=" + exit_code);
		} catch (Exception e) {
			System.out.println("apt-get upgrade に失敗しました: " + e);
		}

		//依存パッケージを入れる（install_depend.shはリポジトリのルート、つまりbuild/の1つ上にある）
		Path repo_dir = Path.of(System.getProperty("user.dir"), "..").normalize();
		try {
			Path install_depend_path = repo_dir.resolve("install_depend.sh");
			if (Files.exists(install_depend_path)) {
				System.out.println("install_depend.sh を実行します...");
				Process process = update_process("bash", install_depend_path.toString()).start();
				int exit_code = process.waitFor();
				System.out.println("install_depend.sh 終了: exit=" + exit_code);
			} else {
				System.out.println("install_depend.sh が見つかりません: " + install_depend_path);
			}
		} catch (Exception e) {
			System.out.println("install_depend.sh の実行に失敗しました: " + e);
		}

		//JGitでmasterをチェックアウトしてfetch + pullし、ビルドする
		boolean build_ok = false;
		try {
			System.out.println("Git: masterをチェックアウトします...");
			Git git = Git.open(repo_dir.toFile());
			try {
				boolean master_exists = git.getRepository().findRef("refs/heads/master") != null;
				CheckoutCommand checkout = git.checkout().setName("master");
				if (master_exists == false) {
					checkout.setCreateBranch(true);
					checkout.setStartPoint("origin/master");
				}
				checkout.call();

				System.out.println("Git: fetchします...");
				git.fetch().setProgressMonitor(new TextProgressMonitor(new PrintWriter(System.out))).call();

				System.out.println("Git: pullします...");
				PullResult pull_result = git.pull().setProgressMonitor(new TextProgressMonitor(new PrintWriter(System.out))).call();
				if (pull_result.isSuccessful() == false) {
					throw new IOException("pullに失敗しました");
				}
			} finally {
				git.close();
			}

			//install_pi.shが依存の入れ直し・配置・ビルド・systemdユニットの書き直し・再起動まで一式を行う
			//(pull直後なので、新しいinstall_depend.shとユニット定義がそのまま反映される)
			System.out.println("install_pi.sh を実行します...");
			Process process = update_process("bash", repo_dir.resolve("install_pi.sh").toString()).directory(repo_dir.toFile()).start();
			int exit_code = process.waitFor();
			System.out.println("install_pi.sh 終了: exit=" + exit_code);
			if (exit_code == 0) {
				build_ok = true;
			}
		} catch (Exception e) {
			System.out.println("Git更新またはinstall_pi.shに失敗しました: " + e);
		}

		//画面のスクロール領域と色を元に戻す
		reset_update_screen();

		//install_pi.shまで成功したら再起動する(install_pi.sh自身も最後に再起動するので、こちらは保険)。
		//失敗したら再起動せず、素のコンソールに残る
		if (build_ok) {
			try {
				System.out.println("再起動します...");
				new ProcessBuilder("reboot").inheritIO().start();
			} catch (Exception e) {
				System.out.println("再起動に失敗しました: " + e);
			}
		}

		System.exit(0);
	}

	//アップデート中の子プロセスは、出力(標準エラー含む)をコンソール(/dev/tty0)へそのまま流す
	//(inheritIOだとsystemdのジャーナルへ行ってしまい、テレビ画面にログが出ないため)
	private static ProcessBuilder update_process(String... command) {
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.redirectErrorStream(true);
		builder.redirectOutput(ProcessBuilder.Redirect.appendTo(new File("/dev/tty0")));
		return builder;
	}

	//バナーの「DO NOT POWER OFF!」を点滅させるための保持領域(点滅スレッドが描き直す)
	private static String[] update_banner_art_row_list = null;
	private static int update_banner_art_width = 0;
	private static int update_banner_art_start_row = 0;
	private static volatile boolean update_banner_blink_run = false;
	//点滅専用の出力先(/dev/tty0へ直接、1回のwriteでまとめて書き込む)
	private static OutputStream update_banner_out = null;

	//アップデート画面のバナーをコンソール上部に表示し、以降の出力をその下でスクロールさせる
	//(「UPDATEING」の綴りは本人の指定どおり。UPDATINGではない)
	//中央寄せや画面幅への拡張はせず、左寄せで単純に出す(幅に合わせて引き伸ばすと実機で崩れたため)。
	//各行はアートの最大幅まで空白で埋めて、赤い帯の右端だけ揃える
	private static void print_update_banner() {
		String[] line_list = {"UPDATEING NOW.", "DO NOT POWER OFF!"};
		List<String[]> art_line_list = new ArrayList<>();
		int art_width = 0;
		for (String line : line_list) {
			String[] art = render_art_text(line);
			art_line_list.add(art);
			art_width = Math.max(art_width, art[0].length());
		}

		StringBuilder sb = new StringBuilder();
		sb.append("\u001B[2J\u001B[H");	//画面クリア+左上へ
		sb.append("\u001B[41;1;37m");	//背景=赤、太字の白文字
		int banner_height = 0;
		//上下に1行ずつ赤い余白を挟み、各行の間にも1行空ける
		List<String> row_list = new ArrayList<>();
		row_list.add("");
		int do_not_start_row = 0;
		for (int i = 0; i < art_line_list.size(); i++) {
			if (i > 0) {
				row_list.add("");
			}
			if (i == 1) {
				//「DO NOT POWER OFF!」のアートが始まる端末行(1始まり)
				do_not_start_row = row_list.size() + 1;
			}
			for (String art_row : art_line_list.get(i)) {
				row_list.add(art_row);
			}
		}
		row_list.add("");
		for (String row : row_list) {
			StringBuilder line = new StringBuilder(row);
			while (line.length() < art_width) {
				line.append(' ');
			}
			sb.append(line).append("\r\n");
			banner_height++;
		}
		sb.append("\u001B[0m");	//色を戻す(以降のログは通常表示)
		//バナーの下だけをスクロール領域にして、カーソルをその先頭へ(下端は画面の最後)
		sb.append("\u001B[").append(banner_height + 1).append(";r");
		sb.append("\u001B[").append(banner_height + 1).append(";1H");
		System.out.print(sb.toString());
		System.out.flush();

		//「DO NOT POWER OFF!」の点滅を始める
		update_banner_art_row_list = art_line_list.get(1);
		update_banner_art_width = art_width;
		update_banner_art_start_row = do_not_start_row;
		//点滅専用の出力先を開く(開けなければ標準出力で代用する)
		try {
			update_banner_out = new FileOutputStream("/dev/tty0");
		} catch (IOException e) {
			update_banner_out = null;
		}
		update_banner_blink_run = true;
		Thread blink_thread = new Thread(new Runnable() {
			@Override
			public void run() {
				//点滅の位相は開始時刻からの経過で決める。sleep(500)の繰り返しだと、ビルド等の
				//高負荷で寝過ごした分だけ位相がずれ続け、消えたままの時間が伸びてしまう。
				//位相が同じ周期でも毎回強制的に描き直す。子プロセスの出力と混ざって描画が
				//崩れても、次の周期(最大で500ms後)には直る
				long start_time = System.currentTimeMillis();
				while (update_banner_blink_run) {
					long elapsed = System.currentTimeMillis() - start_time;
					boolean visible = ((elapsed / 500) % 2 == 0);
					paint_update_banner_art(visible);
					try {
						Thread.sleep(500 - (elapsed % 500));
					} catch (InterruptedException e) {
						break;
					}
				}
			}
		});
		blink_thread.setDaemon(true);
		blink_thread.start();
	}

	//バナーの「DO NOT POWER OFF!」(の5行)を描き直す。visible=falseなら赤い空白にする
	//カーソル位置は保存して戻すので、下のスクロール領域のログ出力とは干渉しない。
	//書き込みは点滅専用の出力先へ1回でまとめて行う(PrintStream経由だと分割されて、
	//子プロセスの出力と混ざりやすいため)
	private static void paint_update_banner_art(boolean visible) {
		if (update_banner_art_row_list == null) {
			return;
		}
		StringBuilder sb = new StringBuilder();
		sb.append("\u001B[s");	//カーソル位置を保存
		sb.append("\u001B[41;1;37m");	//背景=赤、太字の白文字
		for (int i = 0; i < update_banner_art_row_list.length; i++) {
			sb.append("\u001B[").append(update_banner_art_start_row + i).append(";1H");
			if (visible) {
				StringBuilder line = new StringBuilder(update_banner_art_row_list[i]);
				while (line.length() < update_banner_art_width) {
					line.append(' ');
				}
				sb.append(line);
			} else {
				for (int x = 0; x < update_banner_art_width; x++) {
					sb.append(' ');
				}
			}
		}
		sb.append("\u001B[0m");	//色を戻す
		sb.append("\u001B[u");	//カーソル位置を復元
		byte[] data = sb.toString().getBytes(Charset.defaultCharset());
		if (update_banner_out != null) {
			synchronized (update_banner_out) {
				try {
					update_banner_out.write(data);
					update_banner_out.flush();
				} catch (IOException e) {
					//書けなくても点滅スレッドは止めない
				}
			}
		} else {
			synchronized (System.out) {
				System.out.print(sb.toString());
				System.out.flush();
			}
		}
	}

	//バナー表示で変えたスクロール領域を全画面に戻す
	private static void reset_update_screen() {
		//点滅を止めて、バナーは表示状態で残す
		update_banner_blink_run = false;
		paint_update_banner_art(true);
		System.out.print("\u001B[r\u001B[0m");
		System.out.flush();
	}

	//5x5のブロック文字で文字列を描く(返り値は5行)
	private static String[] render_art_text(String text) {
		StringBuilder[] row_list = new StringBuilder[5];
		for (int i = 0; i < 5; i++) {
			row_list[i] = new StringBuilder();
		}
		for (int i = 0; i < text.length(); i++) {
			String[] glyph = art_glyph(text.charAt(i));
			for (int r = 0; r < 5; r++) {
				if (i > 0) {
					row_list[r].append(' ');
				}
				row_list[r].append(glyph[r]);
			}
		}
		String[] result = new String[5];
		for (int i = 0; i < 5; i++) {
			result[i] = row_list[i].toString();
		}
		return result;
	}

	private static String[] art_glyph(char c) {
		switch (c) {
			case 'A': return new String[]{" ███ ", "█   █", "█████", "█   █", "█   █"};
			case 'D': return new String[]{"████ ", "█   █", "█   █", "█   █", "████ "};
			case 'E': return new String[]{"█████", "█    ", "████ ", "█    ", "█████"};
			case 'F': return new String[]{"█████", "█    ", "████ ", "█    ", "█    "};
			case 'G': return new String[]{" ████", "█    ", "█  ██", "█   █", " ███ "};
			case 'I': return new String[]{"█████", "  █  ", "  █  ", "  █  ", "█████"};
			case 'N': return new String[]{"█   █", "██  █", "█ █ █", "█  ██", "█   █"};
			case 'O': return new String[]{" ███ ", "█   █", "█   █", "█   █", " ███ "};
			case 'P': return new String[]{"████ ", "█   █", "████ ", "█    ", "█    "};
			case 'R': return new String[]{"████ ", "█   █", "████ ", "█ █  ", "█  █ "};
			case 'T': return new String[]{"█████", "  █  ", "  █  ", "  █  ", "  █  "};
			case 'U': return new String[]{"█   █", "█   █", "█   █", "█   █", " ███ "};
			case 'W': return new String[]{"█   █", "█   █", "█ █ █", "██ ██", "█   █"};
			case '.': return new String[]{"     ", "     ", "     ", "     ", "  █  "};
			case '!': return new String[]{"  █  ", "  █  ", "  █  ", "     ", "  █  "};
			case ' ': return new String[]{"   ", "   ", "   ", "   ", "   "};
			default: return new String[]{"     ", "     ", "     ", "     ", "     "};
		}
	}

	private static int value_clamp(int min, int value) {
		if (value < min) {
			return min;
		}
		return value;
	}

	private static void draw() throws IOException {
		menu_draw();
		draw_topmenu();
	}

	private static void show_topmenu() {
		topmenu_now = true;
		topmenu_dirty = true;
	}

	private static void hide_topmenu() throws IOException {
		topmenu_now = false;
		
		for (DisplayText text : topmenu_category_text_list) {
			text.set_color(0x00, 0x00, 0x00, 0x00);
			text.update();
		}
		for (List<DisplayText> item_text_list : topmenu_item_text_list) {
			for (DisplayText text : item_text_list) {
				text.set_color(0x00, 0x00, 0x00, 0x00);
				text.update();
			}
		}
		topmenu_cursor.set_color(0x00, 0x00, 0x00, 0x00);
		topmenu_cursor.update();
	}

	private static void init_topmenu_objects() throws IOException {
		long bar_y = Main.display.get_height() / 3;

		//カーソルはアイテムのテキストより先に作って下に敷く
		DisplayRect cursor = new DisplayRect(0, 0, 0, 0, 0x30, 0x90, 0xFF, 0x80);
		cursor.set_z(TOPMENU_Z);
		topmenu_cursor = Main.display.create_object(cursor);

		for (TopMenuCategory category : topmenu_category) {
			DisplayText category_text = new DisplayText(0, bar_y, TOPMENU_CATEGORY_TEXT_SIZE, category.name(), 0x00, 0x00, 0x00, 0xFF);
			category_text.set_z(TOPMENU_Z);
			topmenu_category_text_list.add(Main.display.create_object(category_text));
			List<DisplayText> items = new ArrayList<>();
			for (TopMenuItem item : category.item_list()) {
				//アイテムは最初は透明（alpha 0 = display側で描画自体スキップされる）
				DisplayText item_text = new DisplayText(0, 0, TOPMENU_ITEM_TEXT_SIZE, item.name(), 0xFF, 0xFF, 0xFF, 0);
				item_text.set_z(TOPMENU_Z);
				items.add(Main.display.create_object(item_text));
			}
			topmenu_item_text_list.add(items);
		}

	}

	//自機のローカルIP(サイトローカルのIPv4、有線・無線の実インターフェースを優先)
	private static String get_local_ip() {
		String fallback = null;
		try {
			Enumeration<NetworkInterface> interface_list = NetworkInterface.getNetworkInterfaces();
			while (interface_list.hasMoreElements()) {
				NetworkInterface ni = interface_list.nextElement();
				if (ni.isLoopback() || ni.isUp() == false) {
					continue;
				}
				Enumeration<InetAddress> address_list = ni.getInetAddresses();
				while (address_list.hasMoreElements()) {
					InetAddress address = address_list.nextElement();
					if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
						String name = ni.getName();
						if (name.startsWith("eth") || name.startsWith("en") || name.startsWith("wl")) {
							return address.getHostAddress();
						}
						if (fallback == null) {
							fallback = address.getHostAddress();
						}
					}
				}
			}
		} catch (Exception e) {
		}
		if (fallback != null) {
			return fallback;
		}
		return "127.0.0.1";
	}

	//「これについて」の情報パネル
	private final static long INFO_Z = 30000;
	private static boolean info_open = false;
	private static List<DisplayObject> info_object_list = new ArrayList<>();

	//情報パネルを開く(バージョンとシステム情報を並べる。閉じるのはキー入力側で受ける)
	private static void open_info() throws IOException {
		if (info_open) {
			return;
		}
		String[][] line_list = {
			{"ラズパイTVバージョン", Main.VERSION},
			{"Coreバージョン", Main.VERSION},
			{"Displayプロセスバージョン", get_process_version(Main.DISPLAY_PATH)},
			{"HDMI-CECプロセスバージョン", get_process_version(Main.HDMI_CEC_PATH)},
			{"GitコミットID", get_git_commit()},
			{"OSバージョン", get_os_version()},
			{"IPアドレス", get_local_ip()},
			{"MACアドレス", get_local_mac()},
			{"ホスト名", get_hostname()},
		};

		long display_width = Main.display.get_width();
		long display_height = Main.display.get_height();
		long title_size = display_height * 54 / 1080;
		long text_size = display_height * 34 / 1080;
		long hint_size = display_height * 28 / 1080;
		long line_height = text_size + display_height * 26 / 1080;
		long padding = display_height * 44 / 1080;
		long panel_width = display_width * 3 / 5;
		long panel_height = padding * 2 + title_size + line_height + line_list.length * line_height + hint_size;
		long panel_x = (display_width - panel_width) / 2;
		long panel_y = (display_height - panel_height) / 2;

		DisplayRect back = new DisplayRect(panel_x, panel_y, panel_width, panel_height, 0xFF, 0xFF, 0xFF, 0xE0);
		back.set_z(INFO_Z);
		info_object_list.add(Main.display.create_object(back));

		long text_x = panel_x + padding;
		long y = panel_y + padding;
		DisplayText title = new DisplayText(text_x, y, title_size, "RaspberryPi TV について", 0x00, 0x00, 0x00, 0xFF);
		title.set_z(INFO_Z);
		info_object_list.add(Main.display.create_object(title));
		y += title_size + (line_height - text_size);

		for (String[] line : line_list) {
			DisplayText text = new DisplayText(text_x, y, text_size, line[0] + ": " + line[1], 0x00, 0x00, 0x00, 0xFF);
			text.set_z(INFO_Z);
			info_object_list.add(Main.display.create_object(text));
			y += line_height;
		}

		DisplayText hint = new DisplayText(text_x, y, hint_size, "キーを押すと閉じます", 0x66, 0x66, 0x66, 0xFF);
		hint.set_z(INFO_Z);
		info_object_list.add(Main.display.create_object(hint));

		info_open = true;
	}

	private static void close_info() throws IOException {
		for (DisplayObject object : info_object_list) {
			object.delete();
		}
		info_object_list.clear();
		info_open = false;
	}

	//プロセスに--versionを付けて実行し、バージョン文字列を得る(取れなければ「不明」)
	private static String get_process_version(String path) {
		try {
			Process process = new ProcessBuilder(path, "--version").redirectErrorStream(true).start();
			String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			process.waitFor();
			if (out.isEmpty() == false) {
				return out;
			}
		} catch (Exception e) {
		}
		return "不明";
	}

	//このビルドのGitコミットID(リポジトリはuser.dirの1つ上。アップデート処理と同じ前提)
	private static String get_git_commit() {
		try {
			Path repo_dir = Path.of(System.getProperty("user.dir"), "..").normalize();
			Git git = Git.open(repo_dir.toFile());
			try {
				ObjectId head = git.getRepository().resolve("HEAD");
				if (head != null) {
					return head.getName();
				}
			} finally {
				git.close();
			}
		} catch (Exception e) {
		}
		return "不明";
	}

	//OSの表示名(/etc/os-releaseのPRETTY_NAME)
	private static String get_os_version() {
		try {
			for (String line : Files.readAllLines(Path.of("/etc/os-release"))) {
				if (line.startsWith("PRETTY_NAME=")) {
					String value = line.substring("PRETTY_NAME=".length()).trim();
					if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
						value = value.substring(1, value.length() - 1);
					}
					return value;
				}
			}
		} catch (Exception e) {
		}
		return System.getProperty("os.name") + " " + System.getProperty("os.version");
	}

	//自機のMACアドレス(get_local_ipと同じインターフェースの選び方で、ハードウェアアドレスを返す)
	private static String get_local_mac() {
		String fallback = null;
		try {
			Enumeration<NetworkInterface> interface_list = NetworkInterface.getNetworkInterfaces();
			while (interface_list.hasMoreElements()) {
				NetworkInterface ni = interface_list.nextElement();
				if (ni.isLoopback() || ni.isUp() == false) {
					continue;
				}
				byte[] mac = ni.getHardwareAddress();
				if (mac == null) {
					continue;
				}
				boolean has_local = false;
				Enumeration<InetAddress> address_list = ni.getInetAddresses();
				while (address_list.hasMoreElements()) {
					InetAddress address = address_list.nextElement();
					if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
						has_local = true;
						break;
					}
				}
				if (has_local == false) {
					continue;
				}
				StringBuilder sb = new StringBuilder();
				for (int i = 0; i < mac.length; i++) {
					if (i > 0) {
						sb.append(':');
					}
					sb.append(String.format("%02X", mac[i]));
				}
				String name = ni.getName();
				if (name.startsWith("eth") || name.startsWith("en") || name.startsWith("wl")) {
					return sb.toString();
				}
				if (fallback == null) {
					fallback = sb.toString();
				}
			}
		} catch (Exception e) {
		}
		if (fallback != null) {
			return fallback;
		}
		return "不明";
	}

	//ホスト名(/etc/hostname優先)
	private static String get_hostname() {
		try {
			String name = Files.readString(Path.of("/etc/hostname")).trim();
			if (name.isEmpty() == false) {
				return name;
			}
		} catch (Exception e) {
		}
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (Exception e) {
		}
		return "不明";
	}

	//QRコードのフレームをフレームバッファーへ流し込む
	private static void write_qr_frame() throws Exception {
		byte[] frame = QrCode.build_frame(menu_url, 300);
		SocketChannel channel = null;
		for (int i = 0; i < 50 && channel == null; i++) {
			try {
				channel = SocketChannel.open(UnixDomainSocketAddress.of(menu_url_qr.get_socket_path()));
			} catch (IOException e) {
				Thread.sleep(100);
			}
		}
		if (channel == null) {
			throw new IOException("QR用フレームバッファーに接続できません");
		}
		try {
			ByteBuffer buffer = ByteBuffer.wrap(frame);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
		} finally {
			channel.close();
		}
	}

	//UDEV Gothicは全角=サイズ、半角=サイズ/2として幅を概算する
	private static long text_width(String text, long size) {
		long width = 0;
		for (int i = 0; i < text.length();) {
			int cp = text.codePointAt(i);
			if (cp > 0xFF) {
				width += size;
			} else {
				width += size / 2;
			}
			i += Character.charCount(cp);
		}
		return width;
	}

	private static void draw_topmenu() throws IOException {
		if (topmenu_now == false) return;

		long now = System.currentTimeMillis();
		boolean animating = false;
		if (topmenu_col_anim_start != 0) {
			double t = (now - topmenu_col_anim_start) / (double) TOPMENU_ANIM_MS;
			if (t >= 1) {
				t = 1;
				topmenu_col_anim_start = 0;
			} else {
				animating = true;
			}
			double eased = 1 - Math.pow(1 - t, 3);
			topmenu_disp_col = topmenu_from_col + (topmenu_select_col - topmenu_from_col) * eased;
		}
		if (topmenu_row_anim_start != 0) {
			double t = (now - topmenu_row_anim_start) / (double) TOPMENU_ANIM_MS;
			if (t >= 1) {
				t = 1;
				topmenu_row_anim_start = 0;
			} else {
				animating = true;
			}
			double eased = 1 - Math.pow(1 - t, 3);
			topmenu_disp_row = topmenu_from_row + (topmenu_select_row - topmenu_from_row) * eased;
		}
		if (!animating && !topmenu_dirty) return;

		long center_x = Main.display.get_width() / 2;
		long bar_y = Main.display.get_height() / 3;
		long item_anchor_y = bar_y + 150;	//選択中アイテムの固定位置

		//カテゴリを横に並べる（選択中が中央に来る）
		for (int i = 0; i < topmenu_category_text_list.size(); i++) {
			DisplayText text = topmenu_category_text_list.get(i);
			long slot_x = center_x + (long) ((i - topmenu_disp_col) * TOPMENU_CATEGORY_PITCH);
			long x = slot_x - text_width(topmenu_category.get(i).name(), TOPMENU_CATEGORY_TEXT_SIZE) / 2;
			text.set_geometry(x, bar_y, TOPMENU_CATEGORY_TEXT_SIZE);
			if (i == topmenu_select_col) {
				text.set_color(0x00, 0x00, 0x00, 0xFF);
			} else {
				text.set_color(0x00, 0x00, 0x00, 0x70);
			}
			text.update();
		}

		//選択中カテゴリのアイテムだけを縦に並べる
		List<TopMenuItem> items = topmenu_category.get(topmenu_select_col).item_list();
		List<DisplayText> item_texts = topmenu_item_text_list.get(topmenu_select_col);
		for (int j = 0; j < item_texts.size(); j++) {
			DisplayText text = item_texts.get(j);
			long y = item_anchor_y + (long) ((j - topmenu_disp_row) * TOPMENU_ITEM_PITCH);
			long x = center_x - text_width(items.get(j).name(), TOPMENU_ITEM_TEXT_SIZE) / 2;
			text.set_geometry(x, y, TOPMENU_ITEM_TEXT_SIZE);
			int alpha;
			if (j == topmenu_select_row) {
				alpha = 0xFF;
			} else {
				alpha = 0xA0;
			}
			//カテゴリ行に近づいたらフェードアウト（かぶり防止）
			long fade_top = bar_y + TOPMENU_CATEGORY_TEXT_SIZE;
			long fade_bottom = fade_top + 32;
			if (y < fade_bottom) {
				if (y <= fade_top) {
					alpha = 0;
				} else {
					alpha = alpha * (int) (y - fade_top) / (int) (fade_bottom - fade_top);
				}
			}
			text.set_color(0x00, 0x00, 0x00, alpha);
			text.update();
		}

		//カーソルはアンカー位置に固定（リストの方が動く）
		if (items.size() > 0) {
			long cursor_width = text_width(items.get(topmenu_select_row).name(), TOPMENU_ITEM_TEXT_SIZE) + 32;
			topmenu_cursor.set_geometry(center_x - cursor_width / 2, item_anchor_y - 8, cursor_width, TOPMENU_ITEM_TEXT_SIZE + 16);
			topmenu_cursor.set_color(0x30, 0x90, 0xFF, 0x80);
		} else {
			topmenu_cursor.set_color(0x30, 0x90, 0xFF, 0);
		}
		topmenu_cursor.update();

		topmenu_dirty = animating;
	}

	private static void menu_draw() throws IOException {
		if (!menu_animing) return;

		long now = System.currentTimeMillis();
		long duration = menu_phase == 1 ? MENU_PHASE1_MS : MENU_PHASE2_MS;
		double t = (now - menu_anim_start) / (double) duration;
		boolean phase_finished = false;
		if (t >= 1) {
			t = 1;
			phase_finished = true;
		}
		double eased = 1 - Math.pow(1 - t, 3);	//ease-out cubic

		long display_height = Main.display.get_height();
		long full_inner_height = display_height - MENU_INNER_MARGIN * 2;
		long base_x;
		long inner_height;
		if (menu_anim_open) {
			if (menu_phase == 1) {
				base_x = -menu_width + (long) (menu_width * eased);
				inner_height = 0;
			} else {
				base_x = 0;
				inner_height = (long) (full_inner_height * eased);
			}
		} else {
			if (menu_phase == 2) {
				base_x = 0;
				inner_height = (long) (full_inner_height * (1 - eased));
			} else {
				base_x = -(long) (menu_width * eased);
				inner_height = 0;
			}
		}
		long inner_y = display_height / 2 - inner_height / 2;	//真ん中から上下へ

		if (base_x != menu_last_x) {
			menu_last_x = base_x;
			menu_base.set_geometry(base_x, 0, menu_width, display_height);
			menu_base.update();
		}
		if (inner_y != menu_inner_last_y || inner_height != menu_inner_last_height) {
			menu_inner_last_y = inner_y;
			menu_inner_last_height = inner_height;
			menu_inner.set_geometry(base_x, inner_y, menu_width, inner_height);
			menu_inner.update();
		}

		if (phase_finished) {
			if (menu_anim_open) {
				if (menu_phase == 1) {
					menu_phase = 2;
					menu_anim_start = now;
				} else {
					menu_animing = false;
					layout_menu_items();
				}
			} else {
				if (menu_phase == 2) {
					menu_phase = 1;
					menu_anim_start = now;
				} else {
					menu_animing = false;
				}
			}
		}
	}

	//メニューにアイテムを追加する
	public static void add_menu_item(MenuItem item) throws IOException {
		menu_item_list.add(item);
		DisplayText text = new DisplayText(0, 0, MENU_ITEM_TEXT_SIZE, item.name(), 0xFF, 0xFF, 0xFF, 0x00);
		text.set_z(MENU_Z);
		menu_item_text_list.add(Main.display.create_object(text));
		if (menu_open && menu_animing == false) {
			layout_menu_items();
		}
	}

	//メニューアイテムの配置と表示を今の選択位置に合わせる
	private static void layout_menu_items() throws IOException {
		for (int i = 0; i < menu_item_text_list.size(); i++) {
			DisplayText text = menu_item_text_list.get(i);
			long y = MENU_INNER_MARGIN + 36 + i * MENU_ITEM_PITCH;
			text.set_geometry(MENU_ITEM_X, y, MENU_ITEM_TEXT_SIZE);
			text.set_color(0xFF, 0xFF, 0xFF, 0xFF);
			text.update();
		}
		if (menu_item_text_list.size() > 0) {
			long cursor_width = text_width(menu_item_list.get(menu_select).name(), MENU_ITEM_TEXT_SIZE) + 32;
			long cursor_y = MENU_INNER_MARGIN + 36 + menu_select * MENU_ITEM_PITCH - 8;
			menu_cursor.set_geometry(MENU_ITEM_X - 16, cursor_y, cursor_width, MENU_ITEM_TEXT_SIZE + 16);
			menu_cursor.set_color(0xFF, 0xFF, 0xFF, 0x40);
		} else {
			menu_cursor.set_color(0xFF, 0xFF, 0xFF, 0x00);
		}
		menu_cursor.update();

		//URLとQRコードも出す(IPが変わっていたらテキストとQRを作り直す)
		if (menu_url_text != null && menu_url_qr != null) {
			try {
				String url = "http://" + get_local_ip() + "/";
				if (url.equals(menu_url) == false) {
					menu_url = url;
					menu_url_text.set_text(url);
					write_qr_frame();
				}
				menu_url_text.set_color(0xFF, 0xFF, 0xFF, 0xFF);
				menu_url_text.update();
				menu_url_qr.set_geometry(menu_url_qr_x, menu_url_qr_y, menu_url_qr_size, menu_url_qr_size);
				menu_url_qr.update();
			} catch (Exception e) {
				System.err.println("URL表示の復帰に失敗: " + e);
			}
		}
	}

	//メニューアイテムを隠す
	private static void hide_menu_items() throws IOException {
		for (DisplayText text : menu_item_text_list) {
			text.set_color(0xFF, 0xFF, 0xFF, 0x00);
			text.update();
		}
		menu_cursor.set_color(0xFF, 0xFF, 0xFF, 0x00);
		menu_cursor.update();

		if (menu_url_text != null) {
			menu_url_text.set_color(0xFF, 0xFF, 0xFF, 0x00);
			menu_url_text.update();
		}
		if (menu_url_qr != null) {
			//フレームバッファーは画面外へ逃がして隠す
			menu_url_qr.set_geometry(menu_url_qr_x, Main.display.get_height() + menu_url_qr_size, menu_url_qr_size, menu_url_qr_size);
			menu_url_qr.update();
		}
	}

	//アプリを終了する。EXITを送り、アプリの終了がend_appに届いたらトップメニューへ戻る(コアは終了しない)
	private static void exit_app() throws IOException {
		if (runing_app == false) {
			close_menu();
			return;
		}
		if (ending_app) return;
		ending_app = true;

		close_menu();

		DisplayText text = new DisplayText(120, Main.display.get_height() / 2, 96, "終了中...", 0x00, 0x00, 0x00, 0xFF);
		text.set_z(30000);
		ending_text = Main.display.create_object(text);

		App.send_exit();
	}

	private static void open_menu() {
		if (menu_open) return;
		menu_open = true;
		menu_animing = true;
		menu_anim_open = true;
		menu_phase = 1;
		menu_anim_start = System.currentTimeMillis();
	}

	private static void close_menu() throws IOException {
		if (menu_open == false) return;
		menu_open = false;
		hide_menu_items();
		menu_animing = true;
		menu_anim_open = false;
		menu_phase = 2;	//閉じるときは逆順に再生
		menu_anim_start = System.currentTimeMillis();
	}

	private static void change_col(int col) throws IOException {
		//今のカテゴリのアイテムを隠す
		for (DisplayText text : topmenu_item_text_list.get(topmenu_select_col)) {
			text.set_color(0xFF, 0xFF, 0xFF, 0);
			text.update();
		}
		topmenu_from_col = topmenu_disp_col;
		topmenu_select_col = col;
		topmenu_col_anim_start = System.currentTimeMillis();
		topmenu_select_row = 0;
		topmenu_disp_row = 0;
		topmenu_from_row = 0;
		topmenu_row_anim_start = 0;
		topmenu_dirty = true;
	}

	private static void change_row(int row) {
		topmenu_from_row = topmenu_disp_row;
		topmenu_select_row = row;
		topmenu_row_anim_start = System.currentTimeMillis();
		topmenu_dirty = true;
	}

	private static void key_receive() throws IOException {
		Byte keycode = key_queue.poll();
		if (keycode == null) return;
		if (ending_app) return;

		//情報パネル表示中は、どのキーでも閉じる(キーは消費する)
		if (info_open) {
			try {
				close_info();
			} catch (Exception e) {
			}
			return;
		}

		switch (keycode) {
			case HdmiCec.KEY_POWER: {
				System.out.println("電源ON");
				return;
			}

			case HdmiCec.KEY_LEFT: {
				if ((topmenu_now && menu_open == false) && topmenu_select_col > 0) {
					change_col(topmenu_select_col - 1);
					return;
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_RIGHT: {
				if ((topmenu_now && menu_open == false) && topmenu_select_col + 1 < topmenu_category.size()) {
					change_col(topmenu_select_col + 1);
					return;
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_UP: {
				if (menu_open && menu_animing == false) {
					if (menu_select > 0) {
						menu_select--;
						layout_menu_items();
					}
					return;
				}

				if ((topmenu_now && menu_open == false) && topmenu_select_row > 0) {
					change_row(topmenu_select_row - 1);
					return;
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_DOWN: {
				if (menu_open && menu_animing == false) {
					if (menu_select + 1 < menu_item_list.size()) {
						menu_select++;
						layout_menu_items();
					}
					return;
				}

				if ((topmenu_now && menu_open == false) && topmenu_select_row + 1 < topmenu_category.get(topmenu_select_col).item_list().size()) {
					change_row(topmenu_select_row + 1);
					return;
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_SELECT: {
				if (menu_open && menu_animing == false) {
					if (menu_select < menu_item_list.size()) {
						menu_item_list.get(menu_select).action().run();
					}
					return;
				}

				if ((topmenu_now && menu_open == false)) {
					List<TopMenuItem> items = topmenu_category.get(topmenu_select_col).item_list();
					if (topmenu_select_row < items.size()) {
						Optional<Runnable> action = items.get(topmenu_select_row).action();
						if (action.isPresent()) {
							action.get().run();
						}
						return;
					}
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_VOLUME_UP: {
				volume_up();
				return;
			}

			case HdmiCec.KEY_VOLUME_DOWN: {
				volume_down();
				return;
			}

			case HdmiCec.KEY_MUTE: {
				toggle_mute();
				return;
			}

			case HdmiCec.KEY_BLUE: {
				if (menu_open) {
					close_menu();
					return;
				}

				if (runing_app) App.send_key(keycode);
				return;
			}

			case HdmiCec.KEY_RED: {
				open_menu();
				return;
			}

			default: {
				if (runing_app) App.send_key(keycode);
			}
		}
	}

	//音量を上げる(音声はALSAへ直接出しているので、音量はテレビ側で制御する。CECでテレビへ送る)
	private static void volume_up() {
		if (Main.hdmi_cec == null) {
			return;
		}
		try {
			Main.hdmi_cec.volume_up();
		} catch (Exception e) {
		}
	}

	//音量を下げる
	private static void volume_down() {
		if (Main.hdmi_cec == null) {
			return;
		}
		try {
			Main.hdmi_cec.volume_down();
		} catch (Exception e) {
		}
	}

	//ミュートを切り替える
	private static void toggle_mute() {
		if (Main.hdmi_cec == null) {
			return;
		}
		try {
			Main.hdmi_cec.mute();
		} catch (Exception e) {
		}
	}
}
