//hdmi-cecコンポーネント(rtv-cec)の起動と制御を担当する。
//通信はプロセスの標準入出力で、専用のバイナリ形式を使う（Displayと同じ）。
//要求: [u8 コマンド][u8 引数の数]([u8 引数サイズ][引数データ])の繰り返し
//応答: [u8 ステータス]（0x20ならOK）
//イベント: 先頭バイトが0x80台ならイベントフレーム。受信スレッドが読み分け、
//rx_hookで登録した処理を呼ぶ。

//プロトコルの定数表・Java版と揃えたAPI一式を含むため、未使用の定義があっても残す
#![allow(dead_code)]


use std::io::{self, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};

use crate::logger::{self, Severity};
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Condvar, Mutex};

const COMMAND_INIT: u8 = 0x00;
const COMMAND_POWER_ON: u8 = 0x01;
const COMMAND_STANDBY: u8 = 0x02;
const COMMAND_ACTIVE_SOURCE: u8 = 0x03;
const COMMAND_VOLUME_UP: u8 = 0x04;
const COMMAND_VOLUME_DOWN: u8 = 0x05;
const COMMAND_MUTE: u8 = 0x06;
const COMMAND_SEND_RAW: u8 = 0x07;
const STATUS_OK: u8 = 0x20;
const STATUS_ERROR: u8 = 0xFF;

pub const EVENT_KEY_PRESS: i32 = 0x81;
pub const EVENT_KEY_RELEASE: i32 = 0x82;
pub const EVENT_POWER_STATUS: i32 = 0x83;

//リモコンのUIコマンドコード
pub const KEY_SELECT: u8 = 0x00;
pub const KEY_UP: u8 = 0x01;
pub const KEY_DOWN: u8 = 0x02;
pub const KEY_LEFT: u8 = 0x03;
pub const KEY_RIGHT: u8 = 0x04;
pub const KEY_EXIT: u8 = 0x0D;
pub const KEY_POWER: u8 = 0x40;
pub const KEY_VOLUME_UP: u8 = 0x41;
pub const KEY_VOLUME_DOWN: u8 = 0x42;
pub const KEY_MUTE: u8 = 0x43;
pub const KEY_PLAY: u8 = 0x44;
pub const KEY_STOP: u8 = 0x45;
pub const KEY_PAUSE: u8 = 0x46;
pub const KEY_REWIND: u8 = 0x48;
pub const KEY_FAST_FORWARD: u8 = 0x49;
pub const KEY_FORWARD: u8 = 0x4B;
pub const KEY_BACKWARD: u8 = 0x4C;
pub const KEY_BLUE: u8 = 0x71;
pub const KEY_RED: u8 = 0x72;

fn error(message: String) -> io::Error {
	io::Error::other(message)
}

type Hook = Arc<dyn Fn(i32, i32, i32) + Send + Sync>;

struct ResponseSlot {
	status: Option<u8>,
	closed: bool,
}

pub struct HdmiCec {
	command_line: Vec<String>,
	child: Mutex<Option<Child>>,
	out: Mutex<Option<ChildStdin>>,
	send_lock: Mutex<()>,
	response: Mutex<ResponseSlot>,
	response_condvar: Condvar,
	event: AtomicI32,
	event_key: AtomicI32,
	event_power_status: AtomicI32,
	hook: Mutex<Option<Hook>>,
	osd_name: Mutex<Option<String>>,
}

impl HdmiCec {
	pub fn new(command_line: &[&str]) -> Arc<Self> {
		Arc::new(HdmiCec {
			command_line: command_line.iter().map(|s| s.to_string()).collect(),
			child: Mutex::new(None),
			out: Mutex::new(None),
			send_lock: Mutex::new(()),
			response: Mutex::new(ResponseSlot { status: None, closed: false }),
			response_condvar: Condvar::new(),
			event: AtomicI32::new(0),
			event_key: AtomicI32::new(0),
			event_power_status: AtomicI32::new(0),
			hook: Mutex::new(None),
			osd_name: Mutex::new(None),
		})
	}

	//プロセスが存在することを確認し、無ければ起動する。受信スレッドもここで始める
	pub fn init(self: &Arc<Self>) -> io::Result<()> {
		{
			let mut child_slot = self.child.lock().unwrap();
			if let Some(child) = child_slot.as_mut() {
				if child.try_wait()?.is_none() {
					return Ok(());
				}
			}
			let mut child = Command::new(&self.command_line[0])
				.args(&self.command_line[1..])
				.stdin(Stdio::piped())
				.stdout(Stdio::piped())
				.stderr(Stdio::inherit())
				.spawn()?;
			//CECはキー応答の即時性が要るので、子プロセスだけ最優先(nice -20)で動かす。
			//失敗しても起動は続ける(開発環境では一般ユーザーなので権限が無い)
			if unsafe { libc::setpriority(libc::PRIO_PROCESS, child.id(), -20) } != 0 {
				logger::print(Severity::Info, &format!("HDMI-CEC nice failed: {}", io::Error::last_os_error()));
			}
			*self.out.lock().unwrap() = child.stdin.take();
			let stdout = child.stdout.take();
			*child_slot = Some(child);
			self.response.lock().unwrap().closed = false;

			let self_ref = self.clone();
			std::thread::spawn(move || {
				if let Some(mut reader) = stdout {
					self_ref.read_loop(&mut reader);
				}
			});
		}
		Ok(())
	}

	//OSD名を設定する。start()より前に呼ぶこと（印刷可能なASCIIで14文字まで）
	pub fn set_osd_name(&self, name: &str) -> Result<(), String> {
		if name.is_empty() || name.chars().count() > 14 {
			return Err("OSD name must be 1-14 characters".to_string());
		}
		for c in name.chars() {
			if (c as u32) < 0x20 || (c as u32) > 0x7E {
				return Err("OSD name must be printable ASCII".to_string());
			}
		}
		*self.osd_name.lock().unwrap() = Some(name.to_string());
		Ok(())
	}

	//初期化コマンドを送る。OSD名が設定されていれば引数1として一緒に送る
	pub fn start(&self) -> io::Result<()> {
		let osd_name = self.osd_name.lock().unwrap().clone();
		let status = match &osd_name {
			Some(name) => self.send_command(COMMAND_INIT, &[name.as_bytes().to_vec()])?,
			None => self.send_command(COMMAND_INIT, &[])?,
		};
		if status != STATUS_OK {
			return Err(error(format!("hdmi-cec init failed: status=0x{:x}", status)));
		}
		Ok(())
	}

	//プロセスを終了する。標準入力を閉じるとCEC側が片付けて自分で終了するので、
	//それを待ってから戻る(display側と同じ理由でいきなりkillしない)
	pub fn close(&self) {
		self.out.lock().unwrap().take();
		if let Some(mut child) = self.child.lock().unwrap().take() {
			for _ in 0..200 {
				match child.try_wait() {
					Ok(Some(_)) => break,
					Ok(None) => std::thread::sleep(std::time::Duration::from_millis(10)),
					Err(_) => break,
				}
			}
			if matches!(child.try_wait(), Ok(None)) {
				let _ = child.kill();
				let _ = child.wait();
			}
		}
	}

	//イベント受信時のフックを登録する（イベント種別・キー・電源状態が渡る）
	pub fn rx_hook(&self, hook: Hook) {
		*self.hook.lock().unwrap() = Some(hook);
	}

	pub fn get_event(&self) -> i32 {
		self.event.load(Ordering::Relaxed)
	}

	pub fn get_event_key(&self) -> i32 {
		self.event_key.load(Ordering::Relaxed)
	}

	pub fn get_event_power_status(&self) -> i32 {
		self.event_power_status.load(Ordering::Relaxed)
	}

	fn command_ok(&self, command: u8, name: &str) -> io::Result<()> {
		let status = self.send_command(command, &[])?;
		if status != STATUS_OK {
			return Err(error(format!("hdmi-cec {} failed: status=0x{:x}", name, status)));
		}
		Ok(())
	}

	pub fn power_on(&self) -> io::Result<()> {
		self.command_ok(COMMAND_POWER_ON, "power on")
	}

	pub fn standby(&self) -> io::Result<()> {
		self.command_ok(COMMAND_STANDBY, "standby")
	}

	pub fn active_source(&self) -> io::Result<()> {
		self.command_ok(COMMAND_ACTIVE_SOURCE, "active source")
	}

	pub fn volume_up(&self) -> io::Result<()> {
		self.command_ok(COMMAND_VOLUME_UP, "volume up")
	}

	pub fn volume_down(&self) -> io::Result<()> {
		self.command_ok(COMMAND_VOLUME_DOWN, "volume down")
	}

	pub fn mute(&self) -> io::Result<()> {
		self.command_ok(COMMAND_MUTE, "mute")
	}

	//生のCECフレームを送る
	pub fn send_raw(&self, destination: u8, opcode: u8, operands: Option<&[u8]>) -> io::Result<()> {
		let mut arg_list: Vec<Vec<u8>> = vec![vec![destination], vec![opcode]];
		if let Some(operands) = operands {
			if operands.len() > 14 {
				return Err(error(format!("operands too long: {}", operands.len())));
			}
			arg_list.push(operands.to_vec());
		}
		let status = self.send_command(COMMAND_SEND_RAW, &arg_list)?;
		if status != STATUS_OK {
			return Err(error(format!("hdmi-cec send raw failed: status=0x{:x}", status)));
		}
		Ok(())
	}

	//受信スレッドの本体。応答バイトとイベントフレームを読み分ける
	fn read_loop(&self, reader: &mut impl Read) {
		let mut one = [0u8; 1];
		'outer: loop {
			if reader.read_exact(&mut one).is_err() {
				break;
			}
			let first = one[0];
			if first == STATUS_OK || first == STATUS_ERROR {
				let mut slot = self.response.lock().unwrap();
				slot.status = Some(first);
				self.response_condvar.notify_all();
				continue;
			}
			//イベントフレーム: [u8 種類][u8 引数の数]([u8 サイズ][データ])の繰り返し
			if reader.read_exact(&mut one).is_err() {
				break;
			}
			let argc = one[0] as usize;
			let mut arg_list: Vec<Vec<u8>> = Vec::new();
			for _ in 0..argc {
				if reader.read_exact(&mut one).is_err() {
					break 'outer;
				}
				let size = one[0] as usize;
				let mut data = vec![0u8; size];
				if reader.read_exact(&mut data).is_err() {
					break 'outer;
				}
				arg_list.push(data);
			}
			self.event.store(first as i32, Ordering::Relaxed);
			if arg_list.is_empty() == false && arg_list[0].is_empty() == false {
				if first as i32 == EVENT_KEY_PRESS {
					self.event_key.store(arg_list[0][0] as i32, Ordering::Relaxed);
				} else if first as i32 == EVENT_POWER_STATUS {
					self.event_power_status.store(arg_list[0][0] as i32, Ordering::Relaxed);
				}
			}
			let hook = self.hook.lock().unwrap().clone();
			if let Some(hook) = hook {
				hook(self.get_event(), self.get_event_key(), self.get_event_power_status());
			}
		}
		let mut slot = self.response.lock().unwrap();
		slot.closed = true;
		self.response_condvar.notify_all();
	}

	//コマンドを1つ送り、応答のステータスを返す
	fn send_command(&self, command: u8, arg_list: &[Vec<u8>]) -> io::Result<u8> {
		{
			let mut child_slot = self.child.lock().unwrap();
			match child_slot.as_mut() {
				Some(child) => {
					if child.try_wait()?.is_some() {
						return Err(error("hdmi-cec process is not running".to_string()));
					}
				}
				None => return Err(error("hdmi-cec process is not running".to_string())),
			}
		}
		let _send_guard = self.send_lock.lock().unwrap();
		{
			let mut slot = self.response.lock().unwrap();
			slot.status = None;
		}
		{
			let mut out_slot = self.out.lock().unwrap();
			let out = out_slot.as_mut().ok_or_else(|| error("hdmi-cec process is not running".to_string()))?;
			out.write_all(&[command, arg_list.len() as u8])?;
			for arg in arg_list {
				out.write_all(&[arg.len() as u8])?;
				out.write_all(arg)?;
			}
			out.flush()?;
		}
		let mut slot = self.response.lock().unwrap();
		loop {
			if let Some(status) = slot.status {
				return Ok(status);
			}
			if slot.closed {
				return Err(error("hdmi-cec process closed the connection".to_string()));
			}
			slot = self.response_condvar.wait(slot).unwrap();
		}
	}
}
