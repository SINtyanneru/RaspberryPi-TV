//コアの本体: サイドメニュー・トップメニュー・キー入力・アプリ起動終了の取り回し。
//旧Java版はメインループがキューをポーリングし続けるビジーループだったが、
//ここではイベント待ちで眠る形にする(アニメーション中だけ16ms間隔で起きる)

use std::io::{self, Write};
use std::os::unix::net::UnixStream;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::app::{AppContext, AppManager};
use crate::display::{Display, DisplayObject};
use crate::hdmi_cec::{self, HdmiCec};
use crate::http_server::HttpServer;
use crate::logger::{self};
use crate::setting;
use crate::system_info;
use crate::update_screen;

pub enum CoreEvent {
	Key(u8),
	AppEnded,
	//WebUIの電源ボタンが押された
	PowerButton,
}

const MENU_PHASE1_MS: i64 = 250;
const MENU_PHASE2_MS: i64 = 200;
const MENU_INNER_MARGIN: i64 = 100;
const MENU_Z: i64 = 20000;
const MENU_ITEM_TEXT_SIZE: i64 = 40;
const MENU_ITEM_PITCH: i64 = 76;
const MENU_ITEM_X: i64 = 40;

const TOPMENU_ANIM_MS: i64 = 200;
const TOPMENU_CATEGORY_TEXT_SIZE: i64 = 44;
const TOPMENU_ITEM_TEXT_SIZE: i64 = 40;
const TOPMENU_CATEGORY_PITCH: i64 = 280;
const TOPMENU_ITEM_PITCH: i64 = 76;
const TOPMENU_Z: i64 = 10000;

const INFO_Z: i64 = 30000;

fn now_ms() -> i64 {
	(crate::sync_slot::monotonic_ns() / 1000000) as i64
}

#[derive(Clone)]
enum TopAction {
	LaunchGui,
	ExitCore,
	Shutdown,
	Reboot,
	OpenInfo,
	OpenGpuSetting,
	Update,
	RunApp(String),
}

struct TopMenuItem {
	#[allow(dead_code)]
	id: String,
	name: String,
	action: Option<TopAction>,
}

struct TopMenuCategory {
	#[allow(dead_code)]
	id: String,
	name: String,
	item_list: Vec<TopMenuItem>,
}

//トップメニューのカテゴリ一覧。設定は一番左に置く
fn build_topmenu_category_list(app_list: &[crate::app::AppInfo]) -> Vec<TopMenuCategory> {
	let mut category_list = vec![
		TopMenuCategory {
			id: "SETTING".to_string(),
			name: "設定".to_string(),
			item_list: vec![
				TopMenuItem { id: "GPU".to_string(), name: "使用GPU".to_string(), action: Some(TopAction::OpenGpuSetting) },
				TopMenuItem { id: "WHAT".to_string(), name: "これについて".to_string(), action: Some(TopAction::OpenInfo) },
				TopMenuItem { id: "UPDATE".to_string(), name: "アップデート".to_string(), action: Some(TopAction::Update) },
			],
		},
		TopMenuCategory {
			id: "POWER".to_string(),
			name: "電源".to_string(),
			item_list: vec![
				TopMenuItem { id: "LAUNCH_GUI".to_string(), name: "GUIを起動".to_string(), action: Some(TopAction::LaunchGui) },
				TopMenuItem { id: "EXIT_CORE".to_string(), name: "ラズパイTVを終了".to_string(), action: Some(TopAction::ExitCore) },
				TopMenuItem { id: "SHUTDOWN".to_string(), name: "シャットダウン".to_string(), action: Some(TopAction::Shutdown) },
				TopMenuItem { id: "REBOOT".to_string(), name: "再起動".to_string(), action: Some(TopAction::Reboot) },
			],
		},
		TopMenuCategory { id: "APP".to_string(), name: "アプリ".to_string(), item_list: Vec::new() },
	];
	for app in app_list {
		category_list[2].item_list.push(TopMenuItem {
			id: format!("APP-{}", app.id),
			name: app.name.clone(),
			action: Some(TopAction::RunApp(app.id.clone())),
		});
	}
	category_list
}

pub struct Core {
	display: Arc<Mutex<Display>>,
	hdmi_cec: Option<Arc<HdmiCec>>,
	app_manager: Arc<AppManager>,
	http_server: Arc<HttpServer>,
	event_rx: Receiver<CoreEvent>,
	event_tx: Sender<CoreEvent>,
	base_dir: std::path::PathBuf,
	dev: bool,
	version: String,

	//メニュー関係
	menu_open: bool,
	menu_anim_start: i64,
	menu_anim_open: bool,
	menu_last_x: i64,
	menu_animing: bool,
	menu_base: Option<DisplayObject>,
	menu_width: i64,
	menu_inner: Option<DisplayObject>,
	menu_phase: i64,
	menu_inner_last_y: i64,
	menu_inner_last_height: i64,
	ending_app: bool,
	ending_text: Option<DisplayObject>,
	menu_item_name_list: Vec<String>,
	menu_item_text_list: Vec<DisplayObject>,
	menu_cursor: Option<DisplayObject>,
	menu_select: usize,

	//トップメニュー関係
	topmenu_now: bool,
	topmenu_category_list: Vec<TopMenuCategory>,
	topmenu_select_col: usize,
	topmenu_select_row: usize,
	topmenu_disp_col: f64,
	topmenu_disp_row: f64,
	topmenu_from_col: f64,
	topmenu_from_row: f64,
	topmenu_col_anim_start: i64,
	topmenu_row_anim_start: i64,
	topmenu_dirty: bool,
	topmenu_category_text_list: Vec<DisplayObject>,
	topmenu_item_text_list: Vec<Vec<DisplayObject>>,
	topmenu_cursor: Option<DisplayObject>,

	//トップメニュー左下の自機URL表示
	menu_url_text: Option<DisplayObject>,
	menu_url_qr: Option<DisplayObject>,
	menu_url: String,
	menu_url_qr_x: i64,
	menu_url_qr_y: i64,
	menu_url_qr_size: i64,

	//情報パネル
	info_open: bool,
	info_object_list: Vec<DisplayObject>,

	//GUI起動パネル(VNCのURLを出してから決定で起動する)
	gui_open: bool,
	gui_object_list: Vec<DisplayObject>,

	//GPU選択パネル
	gpu_open: bool,
	gpu_object_list: Vec<DisplayObject>,
	gpu_cursor: Option<DisplayObject>,
	gpu_choice_list: Vec<String>,
	gpu_select: usize,
	gpu_panel_x: i64,
	gpu_panel_y: i64,
	gpu_panel_width: i64,
	gpu_line_height: i64,
	gpu_text_size: i64,
	gpu_list_top_y: i64,

	runing_app: bool,
}

impl Core {
	pub fn new(
		display: Arc<Mutex<Display>>,
		hdmi_cec: Option<Arc<HdmiCec>>,
		app_manager: Arc<AppManager>,
		http_server: Arc<HttpServer>,
		event_rx: Receiver<CoreEvent>,
		event_tx: Sender<CoreEvent>,
		base_dir: std::path::PathBuf,
		dev: bool,
		version: String,
	) -> Self {
		Core {
			display,
			hdmi_cec,
			app_manager,
			http_server,
			event_rx,
			event_tx,
			base_dir,
			dev,
			version,
			menu_open: false,
			menu_anim_start: 0,
			menu_anim_open: false,
			menu_last_x: i64::MIN,
			menu_animing: false,
			menu_base: None,
			menu_width: 0,
			menu_inner: None,
			menu_phase: 0,
			menu_inner_last_y: i64::MIN,
			menu_inner_last_height: i64::MIN,
			ending_app: false,
			ending_text: None,
			menu_item_name_list: Vec::new(),
			menu_item_text_list: Vec::new(),
			menu_cursor: None,
			menu_select: 0,
			topmenu_now: true,
			topmenu_category_list: Vec::new(),
			topmenu_select_col: 2,
			topmenu_select_row: 0,
			topmenu_disp_col: 2.0,
			topmenu_disp_row: 0.0,
			topmenu_from_col: 1.0,
			topmenu_from_row: 0.0,
			topmenu_col_anim_start: 0,
			topmenu_row_anim_start: 0,
			topmenu_dirty: true,
			topmenu_category_text_list: Vec::new(),
			topmenu_item_text_list: Vec::new(),
			topmenu_cursor: None,
			menu_url_text: None,
			menu_url_qr: None,
			menu_url: String::new(),
			menu_url_qr_x: 0,
			menu_url_qr_y: 0,
			menu_url_qr_size: 0,
			info_open: false,
			info_object_list: Vec::new(),
			gui_open: false,
			gui_object_list: Vec::new(),
			gpu_open: false,
			gpu_object_list: Vec::new(),
			gpu_cursor: None,
			gpu_choice_list: Vec::new(),
			gpu_select: 0,
			gpu_panel_x: 0,
			gpu_panel_y: 0,
			gpu_panel_width: 0,
			gpu_line_height: 0,
			gpu_text_size: 0,
			gpu_list_top_y: 0,
			runing_app: false,
		}
	}

	fn display_width(&self) -> io::Result<i64> {
		self.display.lock().unwrap().get_width()
	}

	fn display_height(&self) -> io::Result<i64> {
		self.display.lock().unwrap().get_height()
	}

	fn create(&self, object: DisplayObject) -> io::Result<DisplayObject> {
		Display::create_object(&self.display, object)
	}

	pub fn start(&mut self) -> io::Result<()> {
		//HDMI-CECのリモコン受信をキー入力へつなぐ(押した時だけ入れる)
		if let Some(cec) = &self.hdmi_cec {
			let tx = self.event_tx.clone();
			cec.rx_hook(Arc::new(move |event, key, _power| {
				if event == hdmi_cec::EVENT_KEY_PRESS {
					let _ = tx.send(CoreEvent::Key(key as u8));
				}
			}));
		}

		//メニュー初期化
		let width = self.display_width()?;
		let height = self.display_height()?;
		self.menu_width = value_clamp(500, width / 4);
		let base = DisplayObject::rect(-self.menu_width, 0, self.menu_width, height, 0xFF, 0xFF, 0xFF, 0xC0);
		base.set_z(MENU_Z);
		self.menu_base = Some(self.create(base)?);
		let inner = DisplayObject::rect(0, height / 2, self.menu_width, 0, 0x30, 0x90, 0xFF, 0xB0);
		inner.set_z(MENU_Z);
		self.menu_inner = Some(self.create(inner)?);
		let cursor = DisplayObject::rect(0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0x00);
		cursor.set_z(MENU_Z);
		self.menu_cursor = Some(self.create(cursor)?);

		//メニューの下部に自機のURLテキストとQRコードを出す
		self.init_url_display();

		//メニューの既定アイテム
		self.add_menu_item("終了")?;

		//トップメニュー初期化
		self.topmenu_category_list = build_topmenu_category_list(self.app_manager.get_list());
		self.init_topmenu_objects()?;

		//メインループ
		loop {
			let need_tick = self.menu_animing
				|| (self.topmenu_now && (self.topmenu_dirty || self.topmenu_col_anim_start != 0 || self.topmenu_row_anim_start != 0));
			let event = if need_tick {
				match self.event_rx.recv_timeout(Duration::from_millis(16)) {
					Ok(event) => Some(event),
					Err(RecvTimeoutError::Timeout) => None,
					Err(RecvTimeoutError::Disconnected) => return Ok(()),
				}
			} else {
				match self.event_rx.recv() {
					Ok(event) => Some(event),
					Err(_) => return Ok(()),
				}
			};
			if let Some(event) = event {
				match event {
					CoreEvent::Key(key) => self.key_receive(key)?,
					CoreEvent::AppEnded => self.end_app(),
					CoreEvent::PowerButton => self.power_button(),
				}
			}
			self.draw()?;
		}
	}

	//アプリが終了した時の処理(トップメニューへ戻る)
	pub fn end_app(&mut self) {
		self.runing_app = false;
		if self.ending_app {
			self.ending_app = false;
			if let Some(text) = self.ending_text.take() {
				let _ = text.delete();
			}
		}
		self.show_topmenu();
	}

	//ラズパイTV自体を終了する
	pub fn exit_core(&mut self) {
		if self.runing_app {
			let _ = self.exit_app();
		}
		self.display.lock().unwrap().close();
		if let Some(cec) = &self.hdmi_cec {
			cec.close();
		}
		std::process::exit(0);
	}

	//GUI(KDE)を起動する。表示を閉じてCRTCを復元してから、別ユニットで
	//startxを遅らせて起動し、自分は終了する。startx側の~/.xinitrcが
	//x11vncも上げる前提。実行ユーザーはconfig.txtのGUI_USER(既定main)
	pub fn launch_gui(&mut self) {
		if self.dev {
			println!("GUI起動は--devでは実行できません。");
			return;
		}
		let user = setting::read_value(&self.base_dir, "GUI_USER").filter(|value| valid_user_name(value)).unwrap_or_else(|| "main".to_string());
		let home = format!("/home/{}", user);
		if self.runing_app {
			let _ = self.exit_app();
		}
		self.display.lock().unwrap().close();
		if let Some(cec) = &self.hdmi_cec {
			cec.close();
		}
		let result = std::process::Command::new("systemd-run")
			.args(gui_launch_arg_list(&user, &home))
			.stdin(std::process::Stdio::null())
			.stdout(std::process::Stdio::inherit())
			.stderr(std::process::Stdio::inherit())
			.status();
		match result {
			Ok(status) if status.success() => println!("GUIを起動しました(user={})", user),
			Ok(status) => eprintln!("GUI起動に失敗: systemd-run exit={}", status),
			Err(e) => eprintln!("GUI起動に失敗: {}", e),
		}
		std::process::exit(0);
	}

	pub fn shutdown_system(&mut self) {
		if self.dev {
			println!("シャットダウンは--devでは実行できません。");
			return;
		}
		self.display.lock().unwrap().close();
		if let Some(cec) = &self.hdmi_cec {
			cec.close();
		}
		let _ = std::process::Command::new("systemctl").arg("poweroff").stdin(std::process::Stdio::inherit()).stdout(std::process::Stdio::inherit()).stderr(std::process::Stdio::inherit()).spawn();
	}

	pub fn reboot_system(&mut self) {
		if self.dev {
			println!("再起動は--devでは実行できません。");
			return;
		}
		self.display.lock().unwrap().close();
		if let Some(cec) = &self.hdmi_cec {
			cec.close();
		}
		let _ = std::process::Command::new("systemctl").arg("reboot").stdin(std::process::Stdio::inherit()).stdout(std::process::Stdio::inherit()).stderr(std::process::Stdio::inherit()).spawn();
	}

	fn draw(&mut self) -> io::Result<()> {
		self.menu_draw()?;
		self.draw_topmenu()?;
		Ok(())
	}

	fn show_topmenu(&mut self) {
		self.topmenu_now = true;
		self.topmenu_dirty = true;
	}

	fn hide_topmenu(&mut self) -> io::Result<()> {
		self.topmenu_now = false;
		for text in &self.topmenu_category_text_list {
			text.set_color(0x00, 0x00, 0x00, 0x00);
			text.update()?;
		}
		for item_text_list in &self.topmenu_item_text_list {
			for text in item_text_list {
				text.set_color(0x00, 0x00, 0x00, 0x00);
				text.update()?;
			}
		}
		if let Some(cursor) = &self.topmenu_cursor {
			cursor.set_color(0x00, 0x00, 0x00, 0x00);
			cursor.update()?;
		}
		Ok(())
	}

	fn init_topmenu_objects(&mut self) -> io::Result<()> {
		let bar_y = self.display_height()? / 3;
		let cursor = DisplayObject::rect(0, 0, 0, 0, 0x30, 0x90, 0xFF, 0x80);
		cursor.set_z(TOPMENU_Z);
		self.topmenu_cursor = Some(self.create(cursor)?);

		let category_list = std::mem::take(&mut self.topmenu_category_list);
		for category in &category_list {
			let category_text = DisplayObject::text(0, bar_y, TOPMENU_CATEGORY_TEXT_SIZE, &category.name, 0x00, 0x00, 0x00, 0xFF);
			category_text.set_z(TOPMENU_Z);
			self.topmenu_category_text_list.push(self.create(category_text)?);
			let mut item_text_list = Vec::new();
			for item in &category.item_list {
				let item_text = DisplayObject::text(0, 0, TOPMENU_ITEM_TEXT_SIZE, &item.name, 0xFF, 0xFF, 0xFF, 0);
				item_text.set_z(TOPMENU_Z);
				item_text_list.push(self.create(item_text)?);
			}
			self.topmenu_item_text_list.push(item_text_list);
		}
		self.topmenu_category_list = category_list;
		Ok(())
	}

	//「これについて」の情報パネルを開く
	fn open_info(&mut self) -> io::Result<()> {
		if self.info_open {
			return Ok(());
		}
		let line_list: [(&str, String); 9] = [
			("ラズパイTVバージョン", self.version.clone()),
			("Coreバージョン", self.version.clone()),
			("Displayプロセスバージョン", system_info::get_process_version("./rtv-display")),
			("HDMI-CECプロセスバージョン", system_info::get_process_version("./rtv-cec")),
			("GitコミットID", system_info::get_git_commit()),
			("OSバージョン", system_info::get_os_version()),
			("IPアドレス", system_info::get_local_ip()),
			("MACアドレス", system_info::get_local_mac()),
			("ホスト名", system_info::get_hostname()),
		];

		let display_width = self.display_width()?;
		let display_height = self.display_height()?;
		let title_size = display_height * 54 / 1080;
		let text_size = display_height * 34 / 1080;
		let hint_size = display_height * 28 / 1080;
		let line_height = text_size + display_height * 26 / 1080;
		let padding = display_height * 44 / 1080;
		let panel_width = display_width * 3 / 5;
		let panel_height = padding * 2 + title_size + line_height + (line_list.len() as i64) * line_height + hint_size;
		let panel_x = (display_width - panel_width) / 2;
		let panel_y = (display_height - panel_height) / 2;

		let back = DisplayObject::rect(panel_x, panel_y, panel_width, panel_height, 0xFF, 0xFF, 0xFF, 0xE0);
		back.set_z(INFO_Z);
		self.info_object_list.push(self.create(back)?);

		let text_x = panel_x + padding;
		let mut y = panel_y + padding;
		let title = DisplayObject::text(text_x, y, title_size, "RaspberryPi TV について", 0x00, 0x00, 0x00, 0xFF);
		title.set_z(INFO_Z);
		self.info_object_list.push(self.create(title)?);
		y += title_size + (line_height - text_size);

		for (label, value) in &line_list {
			let text = DisplayObject::text(text_x, y, text_size, &format!("{}: {}", label, value), 0x00, 0x00, 0x00, 0xFF);
			text.set_z(INFO_Z);
			self.info_object_list.push(self.create(text)?);
			y += line_height;
		}

		let hint = DisplayObject::text(text_x, y, hint_size, "キーを押すと閉じます", 0x66, 0x66, 0x66, 0xFF);
		hint.set_z(INFO_Z);
		self.info_object_list.push(self.create(hint)?);

		self.info_open = true;
		Ok(())
	}

	fn close_info(&mut self) -> io::Result<()> {
		for object in &self.info_object_list {
			object.delete()?;
		}
		self.info_object_list.clear();
		self.info_open = false;
		Ok(())
	}

	//「GUIを起動」のパネルを開く。いきなり切り替えず、まずMoonlightの接続先を出す
	fn open_gui_panel(&mut self) -> io::Result<()> {
		if self.gui_open {
			return Ok(());
		}
		let ip = system_info::get_local_ip();
		let url = sunshine_url(&ip);
		let display_width = self.display_width()?;
		let display_height = self.display_height()?;
		let title_size = display_height * 54 / 1080;
		let text_size = display_height * 34 / 1080;
		let url_size = display_height * 48 / 1080;
		let hint_size = display_height * 28 / 1080;
		let line_height = text_size + display_height * 26 / 1080;
		let padding = display_height * 44 / 1080;
		let qr_size = display_height * 240 / 1080;
		let panel_width = display_width * 3 / 5;
		let panel_height = padding * 2 + title_size + line_height * 2 + url_size + hint_size + qr_size + hint_size + display_height * 60 / 1080;
		let panel_x = (display_width - panel_width) / 2;
		let panel_y = (display_height - panel_height) / 2;

		let back = DisplayObject::rect(panel_x, panel_y, panel_width, panel_height, 0xFF, 0xFF, 0xFF, 0xE0);
		back.set_z(INFO_Z);
		self.gui_object_list.push(self.create(back)?);

		let text_x = panel_x + padding;
		let mut y = panel_y + padding;
		let title = DisplayObject::text(text_x, y, title_size, "GUIを起動", 0x00, 0x00, 0x00, 0xFF);
		title.set_z(INFO_Z);
		self.gui_object_list.push(self.create(title)?);
		y += title_size + (line_height - text_size);

		let text = DisplayObject::text(text_x, y, text_size, "ラズパイTVを終了してGUIを起動します。Moonlightの接続先:", 0x00, 0x00, 0x00, 0xFF);
		text.set_z(INFO_Z);
		self.gui_object_list.push(self.create(text)?);
		y += line_height;

		let url_text = DisplayObject::text(text_x, y, url_size, &ip, 0x00, 0x00, 0x00, 0xFF);
		url_text.set_z(INFO_Z);
		self.gui_object_list.push(self.create(url_text)?);
		y += url_size + display_height * 20 / 1080;

		let web_text = DisplayObject::text(text_x, y, hint_size, &format!("PIN入力・設定: {}", url), 0x00, 0x00, 0x00, 0xFF);
		web_text.set_z(INFO_Z);
		self.gui_object_list.push(self.create(web_text)?);
		y += hint_size + display_height * 20 / 1080;

		let qr = DisplayObject::framebuffer(panel_x + (panel_width - qr_size) / 2, y, qr_size, qr_size, 300, 300);
		qr.set_z(INFO_Z);
		let qr = self.create(qr)?;
		if let Err(e) = write_qr_frame_to(&url, &qr) {
			eprintln!("Sunshine用QRコードの描画に失敗: {}", e);
		}
		self.gui_object_list.push(qr);
		y += qr_size + display_height * 20 / 1080;

		let hint = DisplayObject::text(text_x, y, hint_size, "決定キーで起動、戻るキーでキャンセル", 0x66, 0x66, 0x66, 0xFF);
		hint.set_z(INFO_Z);
		self.gui_object_list.push(self.create(hint)?);

		self.gui_open = true;
		Ok(())
	}

	fn close_gui_panel(&mut self) -> io::Result<()> {
		for object in &self.gui_object_list {
			object.delete()?;
		}
		self.gui_object_list.clear();
		self.gui_open = false;
		Ok(())
	}

	//「使用GPU」の選択パネルを開く。先頭は自動、続いてVulkanデバイス一覧
	fn open_gpu_setting(&mut self) -> io::Result<()> {
		if self.gpu_open {
			return Ok(());
		}
		let saved = setting::read_gpu_device(&self.base_dir);
		let device_list = setting::list_gpu_device();
		self.gpu_choice_list = vec![setting::GPU_AUTO.to_string()];
		let mut label_list = vec!["自動(GPU優先)".to_string()];
		for device in &device_list {
			self.gpu_choice_list.push(device.name.clone());
			label_list.push(format!("{} ({})", device.name, device.type_label()));
		}
		self.gpu_select = self.gpu_choice_list.iter().position(|choice| *choice == saved).unwrap_or(0);

		let display_width = self.display_width()?;
		let display_height = self.display_height()?;
		let title_size = display_height * 54 / 1080;
		let text_size = display_height * 34 / 1080;
		let hint_size = display_height * 28 / 1080;
		let line_height = text_size + display_height * 26 / 1080;
		let padding = display_height * 44 / 1080;
		let panel_width = display_width * 4 / 5;
		let panel_height = padding * 2 + title_size + line_height + (label_list.len() as i64) * line_height + hint_size;
		let panel_x = (display_width - panel_width) / 2;
		let panel_y = (display_height - panel_height) / 2;
		self.gpu_panel_x = panel_x;
		self.gpu_panel_y = panel_y;
		self.gpu_panel_width = panel_width;
		self.gpu_line_height = line_height;
		self.gpu_text_size = text_size;

		let back = DisplayObject::rect(panel_x, panel_y, panel_width, panel_height, 0xFF, 0xFF, 0xFF, 0xE0);
		back.set_z(INFO_Z);
		self.gpu_object_list.push(self.create(back)?);

		let cursor = DisplayObject::rect(0, 0, 0, 0, 0x30, 0x90, 0xFF, 0x80);
		cursor.set_z(INFO_Z);
		self.gpu_cursor = Some(self.create(cursor)?);

		let text_x = panel_x + padding;
		let mut y = panel_y + padding;
		let title = DisplayObject::text(text_x, y, title_size, "使用GPU", 0x00, 0x00, 0x00, 0xFF);
		title.set_z(INFO_Z);
		self.gpu_object_list.push(self.create(title)?);
		y += title_size + (line_height - text_size);
		self.gpu_list_top_y = y;

		for (i, label) in label_list.iter().enumerate() {
			let mark = if self.gpu_choice_list[i] == saved { "● " } else { "○ " };
			let text = DisplayObject::text(text_x, y, text_size, &format!("{}{}", mark, label), 0x00, 0x00, 0x00, 0xFF);
			text.set_z(INFO_Z);
			self.gpu_object_list.push(self.create(text)?);
			y += line_height;
		}

		let hint = DisplayObject::text(text_x, y, hint_size, "上下で選び、決定で保存(反映は再起動後)。戻るキーで閉じます", 0x66, 0x66, 0x66, 0xFF);
		hint.set_z(INFO_Z);
		self.gpu_object_list.push(self.create(hint)?);

		self.gpu_open = true;
		self.layout_gpu_cursor()
	}

	fn layout_gpu_cursor(&mut self) -> io::Result<()> {
		if let Some(cursor) = &self.gpu_cursor {
			let cursor = cursor.clone();
			let y = self.gpu_list_top_y + (self.gpu_select as i64) * self.gpu_line_height - 8;
			cursor.set_geometry(self.gpu_panel_x + 16, y, self.gpu_panel_width - 32, Some(self.gpu_text_size + 16));
			cursor.set_color(0x30, 0x90, 0xFF, 0x80);
			cursor.update()?;
		}
		Ok(())
	}

	//選択を保存してパネルを閉じる。display・partymodeは次回起動時に読む
	fn save_gpu_setting(&mut self) -> io::Result<()> {
		let choice = self.gpu_choice_list[self.gpu_select].clone();
		if let Err(e) = setting::write_value(&self.base_dir, "GPU_DEVICE", &choice) {
			logger::print_error("GPU設定の保存", &e);
		} else {
			println!("使用GPUを保存: {}(反映は再起動後)", choice);
		}
		self.close_gpu_setting()
	}

	fn close_gpu_setting(&mut self) -> io::Result<()> {
		for object in &self.gpu_object_list {
			object.delete()?;
		}
		self.gpu_object_list.clear();
		if let Some(cursor) = self.gpu_cursor.take() {
			cursor.delete()?;
		}
		self.gpu_open = false;
		Ok(())
	}

	//メニュー下部のURLテキストとQRコードを用意する
	fn init_url_display(&mut self) {
		let result = (|| -> io::Result<()> {
			let display_height = self.display_height()?;
			let text_size = display_height * 30 / 1080;
			self.menu_url_qr_size = display_height * 150 / 1080;
			self.menu_url = format!("http://{}/", system_info::get_local_ip());
			let text_y = display_height - MENU_INNER_MARGIN - text_size - 20;
			self.menu_url_qr_x = MENU_ITEM_X;
			self.menu_url_qr_y = text_y - 20 - self.menu_url_qr_size;

			let url_text = DisplayObject::text(MENU_ITEM_X, text_y, text_size, &self.menu_url.clone(), 0xFF, 0xFF, 0xFF, 0x00);
			url_text.set_z(MENU_Z);
			self.menu_url_text = Some(self.create(url_text)?);

			let qr = DisplayObject::framebuffer(self.menu_url_qr_x, display_height + self.menu_url_qr_size, self.menu_url_qr_size, self.menu_url_qr_size, 300, 300);
			qr.set_z(MENU_Z);
			let qr = self.create(qr)?;
			self.menu_url_qr = Some(qr);
			self.write_qr_frame()?;
			Ok(())
		})();
		if let Err(e) = result {
			eprintln!("URL表示の初期化に失敗: {}", e);
		}
	}

	//QRコードのフレームをフレームバッファーへ流し込む
	fn write_qr_frame(&self) -> io::Result<()> {
		let qr = self.menu_url_qr.as_ref().ok_or_else(|| io::Error::other("no qr fb"))?;
		write_qr_frame_to(&self.menu_url, qr)
	}

	fn draw_topmenu(&mut self) -> io::Result<()> {
		if self.topmenu_now == false {
			return Ok(());
		}
		let now = now_ms();
		let mut animating = false;
		if self.topmenu_col_anim_start != 0 {
			let mut t = (now - self.topmenu_col_anim_start) as f64 / TOPMENU_ANIM_MS as f64;
			if t >= 1.0 {
				t = 1.0;
				self.topmenu_col_anim_start = 0;
			} else {
				animating = true;
			}
			let eased = 1.0 - (1.0 - t).powi(3);
			self.topmenu_disp_col = self.topmenu_from_col + (self.topmenu_select_col as f64 - self.topmenu_from_col) * eased;
		}
		if self.topmenu_row_anim_start != 0 {
			let mut t = (now - self.topmenu_row_anim_start) as f64 / TOPMENU_ANIM_MS as f64;
			if t >= 1.0 {
				t = 1.0;
				self.topmenu_row_anim_start = 0;
			} else {
				animating = true;
			}
			let eased = 1.0 - (1.0 - t).powi(3);
			self.topmenu_disp_row = self.topmenu_from_row + (self.topmenu_select_row as f64 - self.topmenu_from_row) * eased;
		}
		if animating == false && self.topmenu_dirty == false {
			return Ok(());
		}

		let center_x = self.display_width()? / 2;
		let bar_y = self.display_height()? / 3;
		let item_anchor_y = bar_y + 150;

		for i in 0..self.topmenu_category_text_list.len() {
			let text = self.topmenu_category_text_list[i].clone();
			let slot_x = center_x + ((i as f64 - self.topmenu_disp_col) * TOPMENU_CATEGORY_PITCH as f64) as i64;
			let x = slot_x - text_width(&self.topmenu_category_list[i].name, TOPMENU_CATEGORY_TEXT_SIZE) / 2;
			text.set_geometry(x, bar_y, TOPMENU_CATEGORY_TEXT_SIZE, None);
			if i == self.topmenu_select_col {
				text.set_color(0x00, 0x00, 0x00, 0xFF);
			} else {
				text.set_color(0x00, 0x00, 0x00, 0x70);
			}
			text.update()?;
		}

		let item_count = self.topmenu_category_list[self.topmenu_select_col].item_list.len();
		for j in 0..item_count {
			let text = self.topmenu_item_text_list[self.topmenu_select_col][j].clone();
			let y = item_anchor_y + ((j as f64 - self.topmenu_disp_row) * TOPMENU_ITEM_PITCH as f64) as i64;
			let x = center_x - text_width(&self.topmenu_category_list[self.topmenu_select_col].item_list[j].name, TOPMENU_ITEM_TEXT_SIZE) / 2;
			text.set_geometry(x, y, TOPMENU_ITEM_TEXT_SIZE, None);
			let mut alpha: i64 = if j == self.topmenu_select_row { 0xFF } else { 0xA0 };
			let fade_top = bar_y + TOPMENU_CATEGORY_TEXT_SIZE;
			let fade_bottom = fade_top + 32;
			if y < fade_bottom {
				if y <= fade_top {
					alpha = 0;
				} else {
					alpha = alpha * (y - fade_top) / (fade_bottom - fade_top);
				}
			}
			text.set_color(0x00, 0x00, 0x00, alpha as u8);
			text.update()?;
		}

		if let Some(cursor) = &self.topmenu_cursor {
			let cursor = cursor.clone();
			if item_count > 0 {
				let cursor_width = text_width(&self.topmenu_category_list[self.topmenu_select_col].item_list[self.topmenu_select_row].name, TOPMENU_ITEM_TEXT_SIZE) + 32;
				cursor.set_geometry(center_x - cursor_width / 2, item_anchor_y - 8, cursor_width, Some(TOPMENU_ITEM_TEXT_SIZE + 16));
				cursor.set_color(0x30, 0x90, 0xFF, 0x80);
			} else {
				cursor.set_color(0x30, 0x90, 0xFF, 0);
			}
			cursor.update()?;
		}

		self.topmenu_dirty = animating;
		Ok(())
	}

	fn menu_draw(&mut self) -> io::Result<()> {
		if self.menu_animing == false {
			return Ok(());
		}
		let now = now_ms();
		let duration = if self.menu_phase == 1 { MENU_PHASE1_MS } else { MENU_PHASE2_MS };
		let mut t = (now - self.menu_anim_start) as f64 / duration as f64;
		let mut phase_finished = false;
		if t >= 1.0 {
			t = 1.0;
			phase_finished = true;
		}
		let eased = 1.0 - (1.0 - t).powi(3);

		let display_height = self.display_height()?;
		let full_inner_height = display_height - MENU_INNER_MARGIN * 2;
		let (base_x, inner_height);
		if self.menu_anim_open {
			if self.menu_phase == 1 {
				base_x = -self.menu_width + (self.menu_width as f64 * eased) as i64;
				inner_height = 0;
			} else {
				base_x = 0;
				inner_height = (full_inner_height as f64 * eased) as i64;
			}
		} else {
			if self.menu_phase == 2 {
				base_x = 0;
				inner_height = (full_inner_height as f64 * (1.0 - eased)) as i64;
			} else {
				base_x = -((self.menu_width as f64 * eased) as i64);
				inner_height = 0;
			}
		}
		let inner_y = display_height / 2 - inner_height / 2;

		if base_x != self.menu_last_x {
			self.menu_last_x = base_x;
			if let Some(base) = &self.menu_base {
				base.set_geometry(base_x, 0, self.menu_width, Some(display_height));
				base.update()?;
			}
		}
		if inner_y != self.menu_inner_last_y || inner_height != self.menu_inner_last_height {
			self.menu_inner_last_y = inner_y;
			self.menu_inner_last_height = inner_height;
			if let Some(inner) = &self.menu_inner {
				inner.set_geometry(base_x, inner_y, self.menu_width, Some(inner_height));
				inner.update()?;
			}
		}

		if phase_finished {
			if self.menu_anim_open {
				if self.menu_phase == 1 {
					self.menu_phase = 2;
					self.menu_anim_start = now;
				} else {
					self.menu_animing = false;
					self.layout_menu_items()?;
				}
			} else {
				if self.menu_phase == 2 {
					self.menu_phase = 1;
					self.menu_anim_start = now;
				} else {
					self.menu_animing = false;
				}
			}
		}
		Ok(())
	}

	//メニューにアイテムを追加する(現在は「終了」だけ)
	fn add_menu_item(&mut self, name: &str) -> io::Result<()> {
		self.menu_item_name_list.push(name.to_string());
		let text = DisplayObject::text(0, 0, MENU_ITEM_TEXT_SIZE, name, 0xFF, 0xFF, 0xFF, 0x00);
		text.set_z(MENU_Z);
		self.menu_item_text_list.push(self.create(text)?);
		if self.menu_open && self.menu_animing == false {
			self.layout_menu_items()?;
		}
		Ok(())
	}

	fn layout_menu_items(&mut self) -> io::Result<()> {
		for i in 0..self.menu_item_text_list.len() {
			let text = self.menu_item_text_list[i].clone();
			let y = MENU_INNER_MARGIN + 36 + (i as i64) * MENU_ITEM_PITCH;
			text.set_geometry(MENU_ITEM_X, y, MENU_ITEM_TEXT_SIZE, None);
			text.set_color(0xFF, 0xFF, 0xFF, 0xFF);
			text.update()?;
		}
		if let Some(cursor) = &self.menu_cursor {
			let cursor = cursor.clone();
			if self.menu_item_text_list.is_empty() == false {
				let cursor_width = text_width(&self.menu_item_name_list[self.menu_select], MENU_ITEM_TEXT_SIZE) + 32;
				let cursor_y = MENU_INNER_MARGIN + 36 + (self.menu_select as i64) * MENU_ITEM_PITCH - 8;
				cursor.set_geometry(MENU_ITEM_X - 16, cursor_y, cursor_width, Some(MENU_ITEM_TEXT_SIZE + 16));
				cursor.set_color(0xFF, 0xFF, 0xFF, 0x40);
			} else {
				cursor.set_color(0xFF, 0xFF, 0xFF, 0x00);
			}
			cursor.update()?;
		}

		//URLとQRコードも出す(IPが変わっていたら作り直す)
		if self.menu_url_text.is_some() && self.menu_url_qr.is_some() {
			let result = (|| -> io::Result<()> {
				let url = format!("http://{}/", system_info::get_local_ip());
				if url != self.menu_url {
					self.menu_url = url.clone();
					if let Some(text) = &self.menu_url_text {
						text.set_text(&url);
					}
					self.write_qr_frame()?;
				}
				if let Some(text) = &self.menu_url_text {
					text.set_color(0xFF, 0xFF, 0xFF, 0xFF);
					text.update()?;
				}
				if let Some(qr) = &self.menu_url_qr {
					qr.set_geometry(self.menu_url_qr_x, self.menu_url_qr_y, self.menu_url_qr_size, Some(self.menu_url_qr_size));
					qr.update()?;
				}
				Ok(())
			})();
			if let Err(e) = result {
				eprintln!("URL表示の復帰に失敗: {}", e);
			}
		}
		Ok(())
	}

	fn hide_menu_items(&mut self) -> io::Result<()> {
		for text in &self.menu_item_text_list {
			text.set_color(0xFF, 0xFF, 0xFF, 0x00);
			text.update()?;
		}
		if let Some(cursor) = &self.menu_cursor {
			cursor.set_color(0xFF, 0xFF, 0xFF, 0x00);
			cursor.update()?;
		}
		if let Some(text) = &self.menu_url_text {
			text.set_color(0xFF, 0xFF, 0xFF, 0x00);
			text.update()?;
		}
		if let Some(qr) = &self.menu_url_qr {
			let height = self.display_height()?;
			qr.set_geometry(self.menu_url_qr_x, height + self.menu_url_qr_size, self.menu_url_qr_size, Some(self.menu_url_qr_size));
			qr.update()?;
		}
		Ok(())
	}

	//アプリを終了する。EXITを送り、終了がAppEndedで届いたらトップメニューへ戻る
	fn exit_app(&mut self) -> io::Result<()> {
		if self.runing_app == false {
			self.close_menu()?;
			return Ok(());
		}
		if self.ending_app {
			return Ok(());
		}
		self.ending_app = true;
		self.close_menu()?;

		let height = self.display_height()?;
		let text = DisplayObject::text(120, height / 2, 96, "終了中...", 0x00, 0x00, 0x00, 0xFF);
		text.set_z(30000);
		self.ending_text = Some(self.create(text)?);

		let _ = self.app_manager.send_exit();
		Ok(())
	}

	fn open_menu(&mut self) {
		if self.menu_open {
			return;
		}
		self.menu_open = true;
		self.menu_animing = true;
		self.menu_anim_open = true;
		self.menu_phase = 1;
		self.menu_anim_start = now_ms();
	}

	fn close_menu(&mut self) -> io::Result<()> {
		if self.menu_open == false {
			return Ok(());
		}
		self.menu_open = false;
		self.hide_menu_items()?;
		self.menu_animing = true;
		self.menu_anim_open = false;
		self.menu_phase = 2;
		self.menu_anim_start = now_ms();
		Ok(())
	}

	fn change_col(&mut self, col: usize) -> io::Result<()> {
		for text in &self.topmenu_item_text_list[self.topmenu_select_col] {
			text.set_color(0xFF, 0xFF, 0xFF, 0);
			text.update()?;
		}
		self.topmenu_from_col = self.topmenu_disp_col;
		self.topmenu_select_col = col;
		self.topmenu_col_anim_start = now_ms();
		self.topmenu_select_row = 0;
		self.topmenu_disp_row = 0.0;
		self.topmenu_from_row = 0.0;
		self.topmenu_row_anim_start = 0;
		self.topmenu_dirty = true;
		Ok(())
	}

	fn change_row(&mut self, row: usize) {
		self.topmenu_from_row = self.topmenu_disp_row;
		self.topmenu_select_row = row;
		self.topmenu_row_anim_start = now_ms();
		self.topmenu_dirty = true;
	}

	fn run_top_action(&mut self, action: TopAction) -> io::Result<()> {
		match action {
			TopAction::LaunchGui => {
				if let Err(e) = self.open_gui_panel() {
					logger::print_error("open_gui_panel", &e);
				}
			}
			TopAction::ExitCore => self.exit_core(),
			TopAction::Shutdown => self.shutdown_system(),
			TopAction::Reboot => self.reboot_system(),
			TopAction::OpenInfo => {
				if let Err(e) = self.open_info() {
					logger::print_error("open_info", &e);
				}
			}
			TopAction::OpenGpuSetting => {
				if let Err(e) = self.open_gpu_setting() {
					logger::print_error("open_gpu_setting", &e);
				}
			}
			TopAction::Update => self.exit_to_console(),
			TopAction::RunApp(app_id) => {
				let _ = self.hide_topmenu();
				self.runing_app = true;
				let http_server = self.http_server.clone();
				let ctx = Arc::new(AppContext {
					display: self.display.clone(),
					event_tx: self.event_tx.clone(),
					base_dir: self.base_dir.clone(),
					set_webpage_port: Arc::new(move |port| http_server.set_webpage_port(port)),
				});
				if let Err(e) = self.app_manager.run(&app_id, ctx) {
					logger::print_error("app run", &e);
				}
			}
		}
		Ok(())
	}

	//アップデート: Display等を全部閉じて更新処理へ
	fn exit_to_console(&mut self) {
		if self.dev {
			println!("アップデートは--devでは実行できません。");
			return;
		}
		self.display.lock().unwrap().close();
		if let Some(cec) = &self.hdmi_cec {
			cec.close();
		}
		update_screen::run_update();
	}

	fn key_receive(&mut self, keycode: u8) -> io::Result<()> {
		if self.ending_app {
			return Ok(());
		}

		//情報パネル表示中は、どのキーでも閉じる(キーは消費する)
		if self.info_open {
			let _ = self.close_info();
			return Ok(());
		}

		//GUI起動パネル表示中は決定・戻るだけを受ける
		if self.gui_open {
			match keycode {
				hdmi_cec::KEY_SELECT => self.launch_gui(),
				hdmi_cec::KEY_BLUE | hdmi_cec::KEY_EXIT | hdmi_cec::KEY_BACKWARD => self.close_gui_panel()?,
				_ => {}
			}
			return Ok(());
		}

		//GPU選択パネル表示中は上下・決定・戻るだけを受ける
		if self.gpu_open {
			match keycode {
				hdmi_cec::KEY_UP => {
					if self.gpu_select > 0 {
						self.gpu_select -= 1;
						self.layout_gpu_cursor()?;
					}
				}
				hdmi_cec::KEY_DOWN => {
					if self.gpu_select + 1 < self.gpu_choice_list.len() {
						self.gpu_select += 1;
						self.layout_gpu_cursor()?;
					}
				}
				hdmi_cec::KEY_SELECT => self.save_gpu_setting()?,
				hdmi_cec::KEY_BLUE | hdmi_cec::KEY_EXIT | hdmi_cec::KEY_BACKWARD => self.close_gpu_setting()?,
				_ => {}
			}
			return Ok(());
		}

		match keycode {
			hdmi_cec::KEY_POWER => {
				println!("電源ON");
			}
			hdmi_cec::KEY_LEFT => {
				if self.topmenu_now && self.menu_open == false && self.topmenu_select_col > 0 {
					self.change_col(self.topmenu_select_col - 1)?;
					return Ok(());
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_RIGHT => {
				if self.topmenu_now && self.menu_open == false && self.topmenu_select_col + 1 < self.topmenu_category_list.len() {
					self.change_col(self.topmenu_select_col + 1)?;
					return Ok(());
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_UP => {
				if self.menu_open && self.menu_animing == false {
					if self.menu_select > 0 {
						self.menu_select -= 1;
						self.layout_menu_items()?;
					}
					return Ok(());
				}
				if self.topmenu_now && self.menu_open == false && self.topmenu_select_row > 0 {
					self.change_row(self.topmenu_select_row - 1);
					return Ok(());
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_DOWN => {
				if self.menu_open && self.menu_animing == false {
					if self.menu_select + 1 < self.menu_item_name_list.len() {
						self.menu_select += 1;
						self.layout_menu_items()?;
					}
					return Ok(());
				}
				if self.topmenu_now
					&& self.menu_open == false
					&& self.topmenu_select_row + 1 < self.topmenu_category_list[self.topmenu_select_col].item_list.len()
				{
					self.change_row(self.topmenu_select_row + 1);
					return Ok(());
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_SELECT => {
				if self.menu_open && self.menu_animing == false {
					if self.menu_select < self.menu_item_name_list.len() {
						//現在は「終了」だけ
						self.exit_app()?;
					}
					return Ok(());
				}
				if self.topmenu_now && self.menu_open == false {
					let item_list = &self.topmenu_category_list[self.topmenu_select_col].item_list;
					if self.topmenu_select_row < item_list.len() {
						if let Some(action) = item_list[self.topmenu_select_row].action.clone() {
							self.run_top_action(action)?;
						}
						return Ok(());
					}
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_VOLUME_UP => self.volume_up(),
			hdmi_cec::KEY_VOLUME_DOWN => self.volume_down(),
			hdmi_cec::KEY_MUTE => self.toggle_mute(),
			hdmi_cec::KEY_BLUE => {
				if self.menu_open {
					self.close_menu()?;
					return Ok(());
				}
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
			hdmi_cec::KEY_RED => {
				self.open_menu();
			}
			_ => {
				if self.runing_app {
					let _ = self.app_manager.send_key(keycode);
				}
			}
		}
		Ok(())
	}

	//WebUIの電源ボタン: テレビの電源を入れて、自機をアクティブソースにする
	fn power_button(&self) {
		if let Some(cec) = &self.hdmi_cec {
			if let Err(e) = cec.power_on() {
				logger::print_error("power_on", &e);
			}
		}
	}

	//音量はテレビ側で制御する(CECでテレビへ送る)
	fn volume_up(&self) {
		if let Some(cec) = &self.hdmi_cec {
			if let Err(e) = cec.volume_up() {
				logger::print_error("volume_up", &e);
			}
		}
	}

	fn volume_down(&self) {
		if let Some(cec) = &self.hdmi_cec {
			if let Err(e) = cec.volume_down() {
				logger::print_error("volume_down", &e);
			}
		}
	}

	fn toggle_mute(&self) {
		if let Some(cec) = &self.hdmi_cec {
			if let Err(e) = cec.mute() {
				logger::print_error("mute", &e);
			}
		}
	}
}

fn value_clamp(min: i64, value: i64) -> i64 {
	if value < min {
		return min;
	}
	value
}

//UDEV Gothicは全角=サイズ、半角=サイズ/2として幅を概算する
//SunshineのWeb UI(PIN入力・設定用。Moonlightの接続先はIPそのもの)
fn sunshine_url(ip: &str) -> String {
	format!("https://{}:47990", ip)
}

//GUI実行ユーザー名として安全な形か(引数へそのまま渡すため)
fn valid_user_name(user: &str) -> bool {
	user.is_empty() == false && user.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

//systemd-runでstartxを別ユニットとして起動する引数。表示の復元が
//終わるまで少し待ってからXを上げる。PAMName=loginで通常ログインと
//同じセッション環境(XDG_RUNTIME_DIR等)にする
fn gui_launch_arg_list(user: &str, home: &str) -> Vec<String> {
	vec![
		"--unit=raspberrypi-tv-gui.service".to_string(),
		"--collect".to_string(),
		format!("--uid={}", user),
		format!("--gid={}", user),
		format!("--working-directory={}", home),
		format!("--setenv=HOME={}", home),
		format!("--setenv=USER={}", user),
		format!("--setenv=LOGNAME={}", user),
		"--property=PAMName=login".to_string(),
		//KDEログアウト(startx正常終了)でも起動失敗でもラズパイTVへ戻す
		"--property=OnSuccess=raspberrypi-tv.service".to_string(),
		"--property=OnFailure=raspberrypi-tv.service".to_string(),
		"/bin/sh".to_string(),
		"-c".to_string(),
		"sleep 1; exec /usr/bin/startx -- :0 vt7".to_string(),
	]
}

//QRコードのフレームを指定のフレームバッファーオブジェクトへ流し込む
fn write_qr_frame_to(url: &str, qr: &DisplayObject) -> io::Result<()> {
	let frame = crate::qr::build_frame(url, 300).map_err(io::Error::other)?;
	let socket_path = qr.get_socket_path().ok_or_else(|| io::Error::other("no qr fb"))?;
	let mut channel: Option<UnixStream> = None;
	for _ in 0..50 {
		if let Ok(stream) = UnixStream::connect(&socket_path) {
			channel = Some(stream);
			break;
		}
		std::thread::sleep(Duration::from_millis(100));
	}
	let mut channel = channel.ok_or_else(|| io::Error::other("QR用フレームバッファーに接続できません"))?;
	channel.write_all(&frame)?;
	Ok(())
}

fn text_width(text: &str, size: i64) -> i64 {
	let mut width = 0i64;
	for c in text.chars() {
		if (c as u32) > 0xFF {
			width += size;
		} else {
			width += size / 2;
		}
	}
	width
}

#[cfg(test)]
mod test {
	use super::*;

	#[test]
	fn トップメニューの一番左は設定で使用gpuがある() {
		let category_list = build_topmenu_category_list(&[]);
		assert_eq!(category_list[0].name, "設定");
		assert_eq!(category_list[0].item_list[0].name, "使用GPU");
		assert_eq!(category_list[1].name, "電源");
		assert_eq!(category_list[2].name, "アプリ");
	}

	#[test]
	fn 電源メニューにguiを起動がある() {
		let category_list = build_topmenu_category_list(&[]);
		assert_eq!(category_list[1].item_list[0].name, "GUIを起動");
	}

	#[test]
	fn sunshineのurlと起動引数() {
		assert_eq!(sunshine_url("192.168.100.160"), "https://192.168.100.160:47990");
		assert!(valid_user_name("main"));
		assert_eq!(valid_user_name("main; rm -rf /"), false);
		assert_eq!(valid_user_name(""), false);
		let arg_list = gui_launch_arg_list("main", "/home/main");
		assert!(arg_list.contains(&"--uid=main".to_string()));
		assert!(arg_list.last().unwrap().contains("startx -- :0 vt7"));
		assert!(arg_list.contains(&"--property=OnSuccess=raspberrypi-tv.service".to_string()));
		assert!(arg_list.contains(&"--property=OnFailure=raspberrypi-tv.service".to_string()));
	}
}
