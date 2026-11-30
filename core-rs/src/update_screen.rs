//アップデート画面(コンソールへ抜けて自己更新する)。
//旧Java版はJGitを使っていたが、ここではgitコマンドをそのまま呼ぶ。

use std::fs::{File, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

//アップデート処理（apt→依存→Git→ビルド）を実行し、成功したら再起動する。
//最後は成功・失敗にかかわらずプロセスを終了する(旧Java版と同じ)
pub fn run_update() -> ! {
	print_update_banner();

	//rootで実行する前提なので、そのままapt-getを呼ぶ
	println!("apt-get upgrade -U -y を実行します...");
	match update_process(&["apt-get", "upgrade", "-U", "-y"]) {
		Ok(exit_code) => println!("apt-get upgrade 終了: exit={}", exit_code),
		Err(e) => println!("apt-get upgrade に失敗しました: {}", e),
	}

	//依存パッケージを入れる（install_depend.shはリポジトリのルート、つまりbuild/の1つ上にある）
	let repo_dir = repo_dir();
	let install_depend_path = repo_dir.join("install_depend.sh");
	if install_depend_path.exists() {
		println!("install_depend.sh を実行します...");
		match update_process(&["bash", &install_depend_path.to_string_lossy()]) {
			Ok(exit_code) => println!("install_depend.sh 終了: exit={}", exit_code),
			Err(e) => println!("install_depend.sh の実行に失敗しました: {}", e),
		}
	} else {
		println!("install_depend.sh が見つかりません: {}", install_depend_path.display());
	}

	//Gitでmasterをチェックアウトしてfetch + pullし、ビルドする
	let mut build_ok = false;
	match git_update(&repo_dir) {
		Ok(()) => {
			//install_pi.shが依存の入れ直し・配置・ビルド・systemdユニットの書き直し・再起動まで一式を行う
			println!("install_pi.sh を実行します...");
			let install_pi_path = repo_dir.join("install_pi.sh");
			match update_process_in(&["bash", &install_pi_path.to_string_lossy()], &repo_dir) {
				Ok(0) => build_ok = true,
				Ok(exit_code) => println!("install_pi.sh 終了: exit={}", exit_code),
				Err(e) => println!("install_pi.sh の実行に失敗しました: {}", e),
			}
		}
		Err(e) => println!("Git更新に失敗しました: {}", e),
	}

	//画面のスクロール領域と色を元に戻す
	reset_update_screen();

	//install_pi.shまで成功したら再起動する(install_pi.sh自身も最後に再起動するので、こちらは保険)。
	//失敗したら再起動せず、素のコンソールに残る
	if build_ok {
		println!("再起動します...");
		let _ = Command::new("reboot").stdin(Stdio::inherit()).stdout(Stdio::inherit()).stderr(Stdio::inherit()).spawn();
	}

	std::process::exit(0);
}

fn repo_dir() -> PathBuf {
	let cwd = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
	cwd.join("..")
}

fn git_update(repo_dir: &PathBuf) -> Result<(), String> {
	println!("Git: masterをチェックアウトします...");
	let master_exists = run_git(repo_dir, &["rev-parse", "--verify", "refs/heads/master"]).is_ok();
	if master_exists {
		run_git(repo_dir, &["checkout", "master"])?;
	} else {
		run_git(repo_dir, &["checkout", "-b", "master", "origin/master"])?;
	}
	println!("Git: fetchします...");
	run_git(repo_dir, &["fetch"])?;
	println!("Git: pullします...");
	run_git(repo_dir, &["pull"])?;
	Ok(())
}

//gitを実行し、出力をコンソールへ流す。失敗(非0終了)はErr
fn run_git(repo_dir: &PathBuf, arg_list: &[&str]) -> Result<(), String> {
	let tty = OpenOptions::new().append(true).open("/dev/tty0").map_err(|e| e.to_string())?;
	let tty_err = tty.try_clone().map_err(|e| e.to_string())?;
	let mut child = Command::new("git")
		.arg("-C")
		.arg(repo_dir)
		.args(arg_list)
		.stdin(Stdio::null())
		.stdout(Stdio::from(tty))
		.stderr(Stdio::from(tty_err))
		.spawn()
		.map_err(|e| e.to_string())?;
	let status = child.wait().map_err(|e| e.to_string())?;
	if status.success() {
		Ok(())
	} else {
		Err(format!("git {:?} が失敗: {}", arg_list, status))
	}
}

//アップデート中の子プロセスは、出力(標準エラー含む)をコンソール(/dev/tty0)へそのまま流す
fn update_process(arg_list: &[&str]) -> Result<i32, String> {
	update_process_in(arg_list, &std::env::current_dir().map_err(|e| e.to_string())?)
}

fn update_process_in(arg_list: &[&str], dir: &PathBuf) -> Result<i32, String> {
	let tty = OpenOptions::new().append(true).open("/dev/tty0").map_err(|e| e.to_string())?;
	let tty_err = tty.try_clone().map_err(|e| e.to_string())?;
	let mut child = Command::new(arg_list[0])
		.args(&arg_list[1..])
		.current_dir(dir)
		.stdin(Stdio::null())
		.stdout(Stdio::from(tty))
		.stderr(Stdio::from(tty_err))
		.spawn()
		.map_err(|e| e.to_string())?;
	let status = child.wait().map_err(|e| e.to_string())?;
	Ok(status.code().unwrap_or(-1))
}

//--- バナー -----------------------------------------------------------------

struct BannerState {
	art_row_list: Vec<String>,
	art_width: usize,
	start_row: usize,
	out: Option<Mutex<File>>,
}

static BANNER: OnceLock<Mutex<Option<BannerState>>> = OnceLock::new();
static BLINK_RUN: AtomicBool = AtomicBool::new(false);

fn banner() -> &'static Mutex<Option<BannerState>> {
	BANNER.get_or_init(|| Mutex::new(None))
}

//アップデート画面のバナーをコンソール上部に表示し、以降の出力をその下でスクロールさせる
//(「UPDATEING」の綴りは本人の指定どおり。UPDATINGではない)
fn print_update_banner() {
	let line_list = ["UPDATEING NOW.", "DO NOT POWER OFF!"];
	let mut art_line_list: Vec<Vec<String>> = Vec::new();
	let mut art_width = 0usize;
	for line in line_list {
		let art = render_art_text(line);
		art_width = art_width.max(art[0].len());
		art_line_list.push(art);
	}

	let mut sb = String::new();
	sb.push_str("\u{1B}[2J\u{1B}[H"); //画面クリア+左上へ
	sb.push_str("\u{1B}[41;1;37m"); //背景=赤、太字の白文字
	let mut row_list: Vec<String> = Vec::new();
	row_list.push(String::new());
	let mut do_not_start_row = 0usize;
	for (i, art) in art_line_list.iter().enumerate() {
		if i > 0 {
			row_list.push(String::new());
		}
		if i == 1 {
			do_not_start_row = row_list.len() + 1;
		}
		for art_row in art {
			row_list.push(art_row.clone());
		}
	}
	row_list.push(String::new());
	let banner_height = row_list.len();
	for row in &row_list {
		let mut line = row.clone();
		while line.chars().count() < art_width {
			line.push(' ');
		}
		sb.push_str(&line);
		sb.push_str("\r\n");
	}
	sb.push_str("\u{1B}[0m");
	//バナーの下だけをスクロール領域にして、カーソルをその先頭へ
	sb.push_str(&format!("\u{1B}[{};r", banner_height + 1));
	sb.push_str(&format!("\u{1B}[{};1H", banner_height + 1));
	print!("{}", sb);
	let _ = std::io::stdout().flush();

	//「DO NOT POWER OFF!」の点滅を始める
	let out = OpenOptions::new().write(true).open("/dev/tty0").ok().map(Mutex::new);
	*banner().lock().unwrap() = Some(BannerState {
		art_row_list: art_line_list[1].clone(),
		art_width,
		start_row: do_not_start_row,
		out,
	});
	BLINK_RUN.store(true, Ordering::Relaxed);
	std::thread::spawn(move || {
		//点滅の位相は開始時刻からの経過で決める(寝過ごしても位相がずれ続けないように)
		let start_time = Instant::now();
		while BLINK_RUN.load(Ordering::Relaxed) {
			let elapsed = start_time.elapsed().as_millis() as u64;
			//is_multiple_ofは実機(Debian trixie)のrustcでは未安定なので剰余で書く
			#[allow(clippy::manual_is_multiple_of)]
			let visible = (elapsed / 500) % 2 == 0;
			paint_update_banner_art(visible);
			std::thread::sleep(Duration::from_millis(500 - (elapsed % 500)));
		}
	});
}

//バナーの「DO NOT POWER OFF!」を描き直す。visible=falseなら赤い空白にする
fn paint_update_banner_art(visible: bool) {
	let state_slot = banner().lock().unwrap();
	let state = match state_slot.as_ref() {
		Some(state) => state,
		None => return,
	};
	let mut sb = String::new();
	sb.push_str("\u{1B}[s"); //カーソル位置を保存
	sb.push_str("\u{1B}[41;1;37m");
	for (i, art_row) in state.art_row_list.iter().enumerate() {
		sb.push_str(&format!("\u{1B}[{};1H", state.start_row + i));
		if visible {
			let mut line = art_row.clone();
			while line.chars().count() < state.art_width {
				line.push(' ');
			}
			sb.push_str(&line);
		} else {
			for _ in 0..state.art_width {
				sb.push(' ');
			}
		}
	}
	sb.push_str("\u{1B}[0m");
	sb.push_str("\u{1B}[u"); //カーソル位置を復元
	match &state.out {
		Some(out) => {
			if let Ok(mut file) = out.lock() {
				let _ = file.write_all(sb.as_bytes());
				let _ = file.flush();
			}
		}
		None => {
			print!("{}", sb);
			let _ = std::io::stdout().flush();
		}
	}
}

//バナー表示で変えたスクロール領域を全画面に戻す
fn reset_update_screen() {
	BLINK_RUN.store(false, Ordering::Relaxed);
	paint_update_banner_art(true);
	print!("\u{1B}[r\u{1B}[0m");
	let _ = std::io::stdout().flush();
}

//5x5のブロック文字で文字列を描く(返り値は5行)
fn render_art_text(text: &str) -> Vec<String> {
	let mut row_list: Vec<String> = vec![String::new(); 5];
	for (i, c) in text.chars().enumerate() {
		let glyph = art_glyph(c);
		for r in 0..5 {
			if i > 0 {
				row_list[r].push(' ');
			}
			row_list[r].push_str(glyph[r]);
		}
	}
	row_list
}

fn art_glyph(c: char) -> [&'static str; 5] {
	match c {
		'A' => [" ███ ", "█   █", "█████", "█   █", "█   █"],
		'D' => ["████ ", "█   █", "█   █", "█   █", "████ "],
		'E' => ["█████", "█    ", "████ ", "█    ", "█████"],
		'F' => ["█████", "█    ", "████ ", "█    ", "█    "],
		'G' => [" ████", "█    ", "█  ██", "█   █", " ███ "],
		'I' => ["█████", "  █  ", "  █  ", "  █  ", "█████"],
		'N' => ["█   █", "██  █", "█ █ █", "█  ██", "█   █"],
		'O' => [" ███ ", "█   █", "█   █", "█   █", " ███ "],
		'P' => ["████ ", "█   █", "████ ", "█    ", "█    "],
		'R' => ["████ ", "█   █", "████ ", "█ █  ", "█  █ "],
		'T' => ["█████", "  █  ", "  █  ", "  █  ", "  █  "],
		'U' => ["█   █", "█   █", "█   █", "█   █", " ███ "],
		'W' => ["█   █", "█   █", "█ █ █", "██ ██", "█   █"],
		'.' => ["     ", "     ", "     ", "     ", "  █  "],
		'!' => ["  █  ", "  █  ", "  █  ", "     ", "  █  "],
		' ' => ["   ", "   ", "   ", "   ", "   "],
		_ => ["     ", "     ", "     ", "     ", "     "],
	}
}
