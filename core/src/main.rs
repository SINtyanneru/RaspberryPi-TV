//RaspberryPi TV コア(Rust版)。旧Java版(core/)と同じ役割・同じプロトコルで、
//display(rtv-display)・hdmi-cec(rtv-cec)・子アプリを束ねる。

//真偽値の否定は!を使わず==falseと書く流儀(るみのコードスタイル)なので、
//clippyのbool_comparisonは無効化する。引数の多いコンストラクタは
//Java版のDisplayObjectと形を揃えるための意図的なもの
#![allow(clippy::bool_comparison)]
#![allow(clippy::too_many_arguments)]

mod app;
mod core;
mod display;
mod hdmi_cec;
mod http_server;
mod logger;
mod qr;
mod setting;
mod rsdf;
mod sha1;
mod sync_slot;
mod system_info;
mod update_screen;

use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::mpsc::channel;
use std::sync::{Arc, Mutex};

use app::AppManager;
use core::{Core, CoreEvent};
use display::Display;
use hdmi_cec::HdmiCec;
use http_server::HttpServer;
use logger::Severity;

const ANSI: &str = "\u{1B}";
const ETC_DIR_PATH: &str = "/etc/raspberrypi_tv";
const DISPLAY_PATH: &str = "./rtv-display";
const HDMI_CEC_PATH: &str = "./rtv-cec";
const VERSION: &str = env!("CARGO_PKG_VERSION");

fn main() {
	let dev = std::env::args().any(|arg| arg == "--dev");

	let base_dir: PathBuf;
	if dev == false {
		//tty0を出力側に
		redirect_to_tty0();
		//rootで実行する前提（apt-get upgrade等をそのまま呼ぶため）
		if unsafe { libc::getuid() } != 0 {
			println!("rootで実行してください。");
			std::process::exit(1);
		}
		base_dir = PathBuf::from("/var/raspberrypi-tv");
		let _ = std::fs::create_dir_all(&base_dir);
	} else {
		base_dir = PathBuf::from(std::env::var("HOME").unwrap_or_else(|_| ".".to_string()));
	}

	start(dev, base_dir);
}

fn redirect_to_tty0() {
	if let Ok(file) = std::fs::OpenOptions::new().write(true).open("/dev/tty0") {
		use std::os::unix::io::AsRawFd;
		unsafe {
			libc::dup2(file.as_raw_fd(), 1);
			libc::dup2(file.as_raw_fd(), 2);
		}
		std::mem::forget(file);
	}
}

fn start(dev: bool, base_dir: PathBuf) {
	print!("{}[1;1H", ANSI);
	print!("{}[46m", ANSI);
	print!("{}[37m", ANSI);
	print!("{}[2K", ANSI);
	println!(" RaspberryPi TV");
	print!("{}[2K", ANSI);
	print!("    Se rumi-room.jp");
	let _ = std::io::stdout().flush();

	self_check();

	println!();
	println!("    ____                   __                         ____  _    _______    __");
	println!("   / __ \\____ __________  / /_  ___  ____________  __/ __ \\(_)  /_  __/ |  / /");
	println!("  / /_/ / __ `/ ___/ __ \\/ __ \\/ _ \\/ ___/ ___/ / / / /_/ / /    / /  | | / / ");
	println!(" / _, _/ /_/ (__  ) /_/ / /_/ /  __/ /  / /  / /_/ / ____/ /    / /   | |/ /  ");
	println!("/_/ |_|\\__,_/____/ .___/_.___/\\___/_/  /_/   \\__, /_/   /_/    /_/    |___/   ");
	println!("                /_/                         /____/      V{}", VERSION);
	println!("                                                        Se rumi-room.jp");
	println!("Source code: https://github.com/SINtyanneru/RaspberryPi-TV");

	if dev == false {
		std::thread::sleep(std::time::Duration::from_secs(5));
	}

	logger::print(Severity::Ok, "Initialized Logger");

	//アプリ
	let app_manager = match AppManager::init() {
		Ok(manager) => {
			logger::print(Severity::Ok, "Initialized APP");
			Arc::new(manager)
		}
		Err(e) => {
			logger::print_error("APP Initialize Error", &e);
			Arc::new(AppManager::empty())
		}
	};

	//HDMI-CEC
	let cec = HdmiCec::new(&[HDMI_CEC_PATH]);
	match cec.init().and_then(|_| {
		cec.set_osd_name("RaspberryPi TV").map_err(std::io::Error::other)?;
		cec.start()
	}) {
		Ok(()) => logger::print(Severity::Ok, "Initialized HDMI-CEC"),
		Err(e) => logger::print_error("HDMI-CEC Initialize Error", &e),
	}
	let hdmi_cec: Option<Arc<HdmiCec>> = Some(cec);

	//イベントチャンネル(キー入力とアプリ終了通知)
	let (event_tx, event_rx) = channel::<CoreEvent>();

	//HTTP Server
	let http_server = HttpServer::new(VERSION.to_string(), event_tx.clone());
	{
		let http_server_ref = http_server.clone();
		std::thread::spawn(move || match http_server_ref.start() {
			Ok(()) => logger::print(Severity::Ok, "Started HTTP Server."),
			Err(e) => logger::print_error("HTTP Server Start Error", &e),
		});
	}

	//display子プロセスが設定ファイルを読めるよう基準ディレクトリを環境変数で渡す
	std::env::set_var("RTV_BASE_DIR", &base_dir);

	//Display
	let display = Arc::new(Mutex::new(Display::new(&[DISPLAY_PATH, "--backend", if dev { "window" } else { "drm" }])));
	{
		let mut display_guard = display.lock().unwrap();
		match display_guard.init().and_then(|_| display_guard.start()) {
			Ok(()) => logger::print(Severity::Ok, "Initialized Display"),
			Err(e) => logger::print_error("Display Initialize Error", &e),
		}
	}

	let mut core = Core::new(display, hdmi_cec, app_manager, http_server, event_rx, event_tx, base_dir, dev, VERSION.to_string());
	if let Err(e) = core.start() {
		logger::print_error("Core", &e);
		std::process::exit(1);
	}
}

fn self_check() {
	print!("{}[0m", ANSI);
	print!("{}[5;0H", ANSI);
	println!("SELF CHECK IN PROGRESS");
	let _ = std::io::stdout().flush();

	//HDMI-CEC
	if Path::new(HDMI_CEC_PATH).exists() == false {
		error_println("HDMI-CEC Process not found, reinstall required.");
		std::process::exit(1);
	}
	ok_println("HDMI-CEC Process OK.");

	//Display
	if Path::new(DISPLAY_PATH).exists() == false {
		error_println("Display Process not found, reinstall required.");
		std::process::exit(1);
	}
	ok_println("Display Process OK.");

	//DRM/KMS
	if Path::new("/dev/fb0").exists() == false {
		error_println("Require DRM/KMS.");
		std::process::exit(1);
	}
	ok_println("DRM/KMS OK.");

	//etcのディレクトリ
	if Path::new(ETC_DIR_PATH).exists() == false {
		error_println(&format!("Pls \"mkdir {}\".", ETC_DIR_PATH));
		std::process::exit(1);
	}
	ok_println("etc dir OK.");

	//インターネット(ネットワークの立ち上がり待ち等で失敗することがあるので、
	//成功するまで無限に試す。他のチェック項目は従来どおりエラーで終わる)
	let mut try_count = 0;
	loop {
		try_count += 1;
		let internet_ok = std::process::Command::new("curl")
			.args(["-fsSL", "-m", "15", "https://rumi-room.net/", "-o", "/dev/null"])
			.stdin(std::process::Stdio::null())
			.stdout(std::process::Stdio::null())
			.stderr(std::process::Stdio::null())
			.status()
			.map(|status| status.success())
			.unwrap_or(false);
		if internet_ok {
			ok_println("Internet connection OK.");
			break;
		}
		error_println(&format!("Internet connection Error (try {}), retrying in 5 seconds...", try_count));
		std::thread::sleep(std::time::Duration::from_secs(5));
	}
}

fn ok_println(message: &str) {
	print!("{}[42m", ANSI);
	print!("{}[37m", ANSI);
	print!("{}", message);
	print!("{}[0m", ANSI);
	print!("\n\n");
	let _ = std::io::stdout().flush();
}

fn error_println(message: &str) {
	print!("{}[41m", ANSI);
	print!("{}[37m", ANSI);
	print!("{}", message);
	print!("{}[0m", ANSI);
	print!("\n\n");
	let _ = std::io::stdout().flush();
}
