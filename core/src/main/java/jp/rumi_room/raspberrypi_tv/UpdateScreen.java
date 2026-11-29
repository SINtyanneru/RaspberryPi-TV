package jp.rumi_room.raspberrypi_tv;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.TextProgressMonitor;

//アップデート画面(コンソールへ抜けて自己更新する)
public class UpdateScreen {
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
			Main.logger.print_exception(e);
		}
		try {
			Main.hdmi_cec.close();
		} catch (Exception e) {
			Main.logger.print_exception(e);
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
}
