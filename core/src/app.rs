//子アプリの走査・起動・RSDF通信を担当する。
//子アプリとは長さプレフィクス(i32ビッグエンディアン)付きRSDFでやり取りする。
//子の標準エラーは標準出力へ合流させる(旧Java版のredirectErrorStream(true)と同じ)

use std::collections::HashMap;
use std::fs::File;
use std::io::{self, Read, Write};
use std::os::unix::io::FromRawFd;
use std::path::PathBuf;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};

use crate::core::CoreEvent;
use crate::display::{Display, DisplayObject};
use crate::logger::{self, Severity};
use crate::rsdf::{dict, RsdfValue};

const APP_DIR: &str = "app/";

//アプリからのフレーム長の上限
const MAX_FRAME_LENGTH: i32 = 1024 * 1024;

//アプリからのフレーム長が妥当かどうか。子アプリの標準エラー出力などが
//通信に混ざると、先頭のゴミをフレーム長として読んで永遠に待ち続けてしまうため、
//ありえない長さは通信の破損として扱う
fn is_valid_frame_length(length: i32) -> bool {
	length > 0 && length <= MAX_FRAME_LENGTH
}

#[derive(Clone)]
pub struct AppInfo {
	pub id: String,
	pub name: String,
	pub working_dir: String,
	pub start_cmd: Vec<String>,
}

pub struct AppManager {
	app_list: Vec<AppInfo>,
	app_out: Mutex<Option<ChildStdin>>,
	app_child: Mutex<Option<Child>>,
}

pub struct AppContext {
	pub display: Arc<Mutex<Display>>,
	pub event_tx: Sender<CoreEvent>,
	pub base_dir: PathBuf,
	pub set_webpage_port: Arc<dyn Fn(i32) + Send + Sync>,
}

fn random_uuid() -> String {
	let mut byte_list = [0u8; 16];
	if let Ok(mut file) = File::open("/dev/urandom") {
		let _ = file.read_exact(&mut byte_list);
	}
	byte_list[6] = (byte_list[6] & 0x0F) | 0x40;
	byte_list[8] = (byte_list[8] & 0x3F) | 0x80;
	format!(
		"{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
		byte_list[0], byte_list[1], byte_list[2], byte_list[3], byte_list[4], byte_list[5], byte_list[6], byte_list[7],
		byte_list[8], byte_list[9], byte_list[10], byte_list[11], byte_list[12], byte_list[13], byte_list[14], byte_list[15]
	)
}

impl AppManager {
	//app/配下のディレクトリを走査し、meta.txt(NAME= / START=)を読む
	pub fn init() -> io::Result<AppManager> {
		let mut app_list = Vec::new();
		if let Ok(read_dir) = std::fs::read_dir(APP_DIR) {
			let mut dir_list: Vec<PathBuf> = read_dir.filter_map(|e| e.ok().map(|e| e.path())).filter(|p| p.is_dir()).collect();
			dir_list.sort();
			for dir in dir_list {
				let meta_path = dir.join("meta.txt");
				let meta_txt = std::fs::read_to_string(&meta_path)?;
				let mut app_name = "無名".to_string();
				let mut app_start: Vec<String> = Vec::new();
				for line in meta_txt.split('\n') {
					if let Some((name, value)) = line.split_once('=') {
						if name == "NAME" {
							app_name = value.to_string();
						}
						if name == "START" {
							app_start = value.split(' ').map(|s| s.to_string()).collect();
						}
					}
				}
				let working_dir = dir.canonicalize().map(|p| p.to_string_lossy().into_owned()).unwrap_or_else(|_| dir.to_string_lossy().into_owned());
				app_list.push(AppInfo { id: random_uuid(), name: app_name, working_dir, start_cmd: app_start });
			}
		}
		Ok(AppManager { app_list, app_out: Mutex::new(None), app_child: Mutex::new(None) })
	}

	//初期化に失敗した時用の空のマネージャ
	pub fn empty() -> AppManager {
		AppManager { app_list: Vec::new(), app_out: Mutex::new(None), app_child: Mutex::new(None) }
	}

	pub fn get_list(&self) -> &[AppInfo] {
		&self.app_list
	}

	pub fn run(self: &Arc<Self>, id: &str, ctx: Arc<AppContext>) -> io::Result<()> {
		let app = self.app_list.iter().find(|a| a.id == id).ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "APP Start Error"))?.clone();

		let starting_text = {
			let height = ctx.display.lock().unwrap().get_height()?;
			Display::create_object(&ctx.display, DisplayObject::text(120, height / 2, 96, "起動中...", 0x00, 0x00, 0x00, 0xFF))?
		};

		//標準出力と標準エラーを1本のパイプへ合流させる
		let mut fds = [0i32; 2];
		if unsafe { libc::pipe(fds.as_mut_ptr()) } != 0 {
			return Err(io::Error::last_os_error());
		}
		let read_end = unsafe { File::from_raw_fd(fds[0]) };
		let write_end = unsafe { File::from_raw_fd(fds[1]) };
		let stderr_end = write_end.try_clone()?;

		let mut child = Command::new(&app.start_cmd[0])
			.args(&app.start_cmd[1..])
			.current_dir(&app.working_dir)
			.env("RTV_BASE_DIR", ctx.base_dir.to_string_lossy().as_ref())
			.stdin(Stdio::piped())
			.stdout(Stdio::from(write_end))
			.stderr(Stdio::from(stderr_end))
			.spawn()?;
		let child_in = child.stdin.take();
		*self.app_out.lock().unwrap() = child_in;
		*self.app_child.lock().unwrap() = Some(child);

		let self_ref = self.clone();
		std::thread::spawn(move || {
			self_ref.read_loop(read_end, starting_text, ctx);
		});
		Ok(())
	}

	//子アプリからのメッセージを読み続ける。EOFが終了の合図
	fn read_loop(&self, mut reader: File, starting_text: DisplayObject, ctx: Arc<AppContext>) {
		let mut fb_list: Vec<DisplayObject> = Vec::new();
		let mut text_map: HashMap<i64, DisplayObject> = HashMap::new();
		let mut starting_text = Some(starting_text);

		loop {
			let mut header = [0u8; 4];
			if reader.read_exact(&mut header).is_err() {
				break;
			}
			let length = i32::from_be_bytes(header);
			if is_valid_frame_length(length) == false {
				logger::print_error("App stream", &io::Error::new(io::ErrorKind::InvalidData, format!("invalid frame length: {}", length)));
				//壊れた通信のまま子プロセスを残しても復旧しないので終了させる
				//(このあと通常の終了処理(AppEnded)へ進む)
				if let Some(mut child) = self.app_child.lock().unwrap().take() {
					let _ = child.kill();
				}
				break;
			}
			let mut body = vec![0u8; length as usize];
			if reader.read_exact(&mut body).is_err() {
				break;
			}
			let message = match crate::rsdf::decode(&body) {
				Ok(value) => value,
				Err(_) => continue,
			};
			let mode = message.get("TYPE").and_then(|v| v.as_str()).unwrap_or("").to_string();

			if mode == "READY" {
				if let Some(text) = starting_text.take() {
					let _ = text.delete();
				}
				let (width, height) = {
					let mut display = ctx.display.lock().unwrap();
					(display.get_width().unwrap_or(0), display.get_height().unwrap_or(0))
				};
				let _ = self.send_message(&dict(vec![
					("TYPE", RsdfValue::Str("READY".to_string())),
					("WIDTH", RsdfValue::Int(width)),
					("HEIGHT", RsdfValue::Int(height)),
				]));
				continue;
			}

			match mode.as_str() {
				"NEW_FB" => {
					let x = message.get("X").and_then(|v| v.as_int()).unwrap_or(0);
					let y = message.get("Y").and_then(|v| v.as_int()).unwrap_or(0);
					let width = message.get("W").and_then(|v| v.as_int()).unwrap_or(0);
					let height = message.get("H").and_then(|v| v.as_int()).unwrap_or(0);
					let is_alpha = message.get("ALPHA").and_then(|v| v.as_bool()).unwrap_or(false);

					let fb_object = DisplayObject::framebuffer(x, y, width, height, width, height);
					fb_object.set_alpha(is_alpha);
					if let Ok(fb) = Display::create_object(&ctx.display, fb_object) {
						let socket_path = fb.get_socket_path().unwrap_or_default();
						fb_list.push(fb);
						let _ = self.send_message(&dict(vec![
							("TYPE", RsdfValue::Str("NEW_FB".to_string())),
							("PATH", RsdfValue::Str(socket_path)),
						]));
					}
				}
				"NEW_TEXT" => {
					let id = message.get("ID").and_then(|v| v.as_int()).unwrap_or(0);
					let text_object = DisplayObject::text(
						message.get("X").and_then(|v| v.as_int()).unwrap_or(0),
						message.get("Y").and_then(|v| v.as_int()).unwrap_or(0),
						message.get("SIZE").and_then(|v| v.as_int()).unwrap_or(0),
						message.get("TEXT").and_then(|v| v.as_str()).unwrap_or(""),
						message.get("R").and_then(|v| v.as_int()).unwrap_or(0) as u8,
						message.get("G").and_then(|v| v.as_int()).unwrap_or(0) as u8,
						message.get("B").and_then(|v| v.as_int()).unwrap_or(0) as u8,
						message.get("A").and_then(|v| v.as_int()).unwrap_or(0) as u8,
					);
					if let Ok(created) = Display::create_object(&ctx.display, text_object) {
						text_map.insert(id, created);
					}
				}
				"UPDATE_TEXT" => {
					let id = message.get("ID").and_then(|v| v.as_int()).unwrap_or(0);
					if let Some(text_object) = text_map.get(&id) {
						text_object.set_geometry(
							message.get("X").and_then(|v| v.as_int()).unwrap_or(0),
							message.get("Y").and_then(|v| v.as_int()).unwrap_or(0),
							message.get("SIZE").and_then(|v| v.as_int()).unwrap_or(0),
							None,
						);
						text_object.set_text(message.get("TEXT").and_then(|v| v.as_str()).unwrap_or(""));
						text_object.set_color(
							message.get("R").and_then(|v| v.as_int()).unwrap_or(0) as u8,
							message.get("G").and_then(|v| v.as_int()).unwrap_or(0) as u8,
							message.get("B").and_then(|v| v.as_int()).unwrap_or(0) as u8,
							message.get("A").and_then(|v| v.as_int()).unwrap_or(0) as u8,
						);
						let _ = text_object.update();
					}
				}
				"DEL_TEXT" => {
					let id = message.get("ID").and_then(|v| v.as_int()).unwrap_or(0);
					if let Some(text_object) = text_map.remove(&id) {
						let _ = text_object.delete();
					}
				}
				"LOG" => {
					logger::print(Severity::Info, message.get("TEXT").and_then(|v| v.as_str()).unwrap_or(""));
				}
				"WEBPAGE" => {
					let port = message.get("PORT").and_then(|v| v.as_int()).unwrap_or(0) as i32;
					(ctx.set_webpage_port)(port);
				}
				_ => {}
			}
		}

		//アプリが終了した(1個の削除に失敗しても残りと終了処理は続ける)
		for fb in &fb_list {
			let _ = fb.delete();
		}
		for text in text_map.values() {
			let _ = text.delete();
		}
		(ctx.set_webpage_port)(0);
		let _ = ctx.event_tx.send(CoreEvent::AppEnded);
	}

	pub fn send_exit(&self) -> io::Result<()> {
		self.send_message(&dict(vec![("TYPE", RsdfValue::Str("EXIT".to_string()))]))
	}

	pub fn send_key(&self, keycode: u8) -> io::Result<()> {
		self.send_message(&dict(vec![
			("TYPE", RsdfValue::Str("EVENT_KEY".to_string())),
			("KEYCODE", RsdfValue::Int(keycode as i64)),
		]))
	}

	fn send_message(&self, message: &RsdfValue) -> io::Result<()> {
		let rsdf = crate::rsdf::encode(message);
		let mut out_slot = self.app_out.lock().unwrap();
		let out = out_slot.as_mut().ok_or_else(|| io::Error::new(io::ErrorKind::NotConnected, "app is not running"))?;
		out.write_all(&(rsdf.len() as i32).to_be_bytes())?;
		out.write_all(&rsdf)?;
		out.flush()?;
		Ok(())
	}
}

#[cfg(test)]
mod test {
	use super::*;

	#[test]
	fn フレーム長の妥当性() {
		assert!(is_valid_frame_length(1));
		assert!(is_valid_frame_length(MAX_FRAME_LENGTH));
		assert!(is_valid_frame_length(0) == false);
		assert!(is_valid_frame_length(-1) == false);
		assert!(is_valid_frame_length(MAX_FRAME_LENGTH + 1) == false);
		//JDKの警告文の先頭4バイト("WARN")は巨大な値になる
		assert!(is_valid_frame_length(i32::from_be_bytes(*b"WARN")) == false);
	}
}
