//displayコンポーネント(rtv-display)の起動と制御を担当する。
//通信はプロセスの標準入出力で、専用のバイナリ形式を使う。
//要求: [u8 コマンド][u8 引数の数]([u8 引数サイズ][引数データ])の繰り返し
//応答: [u8 ステータス]（0x20ならOK）

//プロトコルの定数表・Java版と揃えたAPI一式を含むため、未使用の定義があっても残す
#![allow(dead_code)]


use std::io::{self, Read, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::{Arc, Mutex};

use crate::logger::{self, Severity};

const COMMAND_INIT: u8 = 0x00;
const COMMAND_CREATE_OBJECT: u8 = 0x01;
const COMMAND_UPDATE_OBJECT: u8 = 0x02;
const COMMAND_DELETE_OBJECT: u8 = 0x03;
const COMMAND_DELETE_ALL_OBJECTS: u8 = 0x04;
const COMMAND_GET_SIZE: u8 = 0x05;
const STATUS_OK: u8 = 0x20;

fn error(message: String) -> io::Error {
	io::Error::other(message)
}

//オブジェクトの種類ごとの内容
#[derive(Clone)]
pub enum ObjectKind {
	Rect { x: i64, y: i64, width: i64, height: i64, r: u8, g: u8, b: u8, a: u8 },
	Triangle { x1: i64, y1: i64, x2: i64, y2: i64, x3: i64, y3: i64, r: u8, g: u8, b: u8, a: u8 },
	Line { x1: i64, y1: i64, x2: i64, y2: i64, r: u8, g: u8, b: u8, a: u8 },
	Circle { cx: i64, cy: i64, radius: i64, r: u8, g: u8, b: u8, a: u8 },
	Text { x: i64, y: i64, size: i64, text: String, r: u8, g: u8, b: u8, a: u8 },
	Framebuffer { x: i64, y: i64, width: i64, height: i64, source_width: i64, source_height: i64, alpha: bool },
}

impl ObjectKind {
	pub fn type_code(&self) -> u8 {
		match self {
			ObjectKind::Rect { .. } => 0x01,
			ObjectKind::Triangle { .. } => 0x02,
			ObjectKind::Line { .. } => 0x03,
			ObjectKind::Circle { .. } => 0x04,
			ObjectKind::Text { .. } => 0x05,
			ObjectKind::Framebuffer { .. } => 0x06,
		}
	}

	//作成・書き換えコマンドの引数のうち、ID・種類・Z位置に続く分を作る
	pub fn build_args(&self) -> Vec<Vec<u8>> {
		match self {
			ObjectKind::Rect { x, y, width, height, r, g, b, a } => {
				vec![longs(&[*x, *y, *width, *height]), vec![*r, *g, *b, *a]]
			}
			ObjectKind::Triangle { x1, y1, x2, y2, x3, y3, r, g, b, a } => {
				vec![longs(&[*x1, *y1, *x2, *y2, *x3, *y3]), vec![*r, *g, *b, *a]]
			}
			ObjectKind::Line { x1, y1, x2, y2, r, g, b, a } => {
				vec![longs(&[*x1, *y1, *x2, *y2]), vec![*r, *g, *b, *a]]
			}
			ObjectKind::Circle { cx, cy, radius, r, g, b, a } => {
				vec![longs(&[*cx, *cy, *radius]), vec![*r, *g, *b, *a]]
			}
			ObjectKind::Text { x, y, size, text, r, g, b, a } => {
				let text_byte_list = text.as_bytes();
				assert!(text_byte_list.len() <= 255, "text is too long: {} bytes (max 255)", text_byte_list.len());
				vec![longs(&[*x, *y, *size]), vec![*r, *g, *b, *a], text_byte_list.to_vec()]
			}
			ObjectKind::Framebuffer { x, y, width, height, source_width, source_height, alpha } => {
				vec![
					longs(&[*x, *y, *width, *height]),
					longs(&[*source_width, *source_height]),
					vec![if *alpha { 0x01 } else { 0x00 }],
				]
			}
		}
	}
}

fn longs(value_list: &[i64]) -> Vec<u8> {
	let mut out = Vec::with_capacity(value_list.len() * 8);
	for value in value_list {
		out.extend_from_slice(&value.to_be_bytes());
	}
	out
}

pub struct ObjectState {
	pub id: u64,
	pub z: i64,
	pub kind: ObjectKind,
	pub display: Option<Arc<Mutex<Display>>>,
}

//display上のオブジェクト。IDはDisplayが作成時に割り当てる（0は未割り当て）。
//変更と削除はこのオブジェクトのupdate()とdelete()から行う。
#[derive(Clone)]
pub struct DisplayObject {
	state: Arc<Mutex<ObjectState>>,
}

impl DisplayObject {
	fn new(kind: ObjectKind) -> Self {
		DisplayObject {
			state: Arc::new(Mutex::new(ObjectState { id: 0, z: 0, kind, display: None })),
		}
	}

	pub fn rect(x: i64, y: i64, width: i64, height: i64, r: u8, g: u8, b: u8, a: u8) -> Self {
		Self::new(ObjectKind::Rect { x, y, width, height, r, g, b, a })
	}

	pub fn triangle(x1: i64, y1: i64, x2: i64, y2: i64, x3: i64, y3: i64, r: u8, g: u8, b: u8, a: u8) -> Self {
		Self::new(ObjectKind::Triangle { x1, y1, x2, y2, x3, y3, r, g, b, a })
	}

	pub fn line(x1: i64, y1: i64, x2: i64, y2: i64, r: u8, g: u8, b: u8, a: u8) -> Self {
		Self::new(ObjectKind::Line { x1, y1, x2, y2, r, g, b, a })
	}

	pub fn circle(cx: i64, cy: i64, radius: i64, r: u8, g: u8, b: u8, a: u8) -> Self {
		Self::new(ObjectKind::Circle { cx, cy, radius, r, g, b, a })
	}

	pub fn text(x: i64, y: i64, size: i64, text: &str, r: u8, g: u8, b: u8, a: u8) -> Self {
		Self::new(ObjectKind::Text { x, y, size, text: text.to_string(), r, g, b, a })
	}

	pub fn framebuffer(x: i64, y: i64, width: i64, height: i64, source_width: i64, source_height: i64) -> Self {
		Self::new(ObjectKind::Framebuffer { x, y, width, height, source_width, source_height, alpha: false })
	}

	pub fn get_id(&self) -> u64 {
		self.state.lock().unwrap().id
	}

	pub fn get_z(&self) -> i64 {
		self.state.lock().unwrap().z
	}

	pub fn set_z(&self, z: i64) {
		self.state.lock().unwrap().z = z;
	}

	//位置とサイズをまとめて変える（書き換えコマンド用）。テキストは(x, y, size)
	pub fn set_geometry(&self, v1: i64, v2: i64, v3: i64, v4: Option<i64>) {
		let mut state = self.state.lock().unwrap();
		match &mut state.kind {
			ObjectKind::Rect { x, y, width, height, .. } | ObjectKind::Framebuffer { x, y, width, height, .. } => {
				*x = v1;
				*y = v2;
				*width = v3;
				*height = v4.unwrap_or(*height);
			}
			ObjectKind::Text { x, y, size, .. } => {
				*x = v1;
				*y = v2;
				*size = v3;
			}
			_ => {}
		}
	}

	pub fn set_color(&self, r: u8, g: u8, b: u8, a: u8) {
		let mut state = self.state.lock().unwrap();
		match &mut state.kind {
			ObjectKind::Rect { r: cr, g: cg, b: cb, a: ca, .. }
			| ObjectKind::Triangle { r: cr, g: cg, b: cb, a: ca, .. }
			| ObjectKind::Line { r: cr, g: cg, b: cb, a: ca, .. }
			| ObjectKind::Circle { r: cr, g: cg, b: cb, a: ca, .. }
			| ObjectKind::Text { r: cr, g: cg, b: cb, a: ca, .. } => {
				*cr = r;
				*cg = g;
				*cb = b;
				*ca = a;
			}
			_ => {}
		}
	}

	pub fn set_text(&self, text: &str) {
		let mut state = self.state.lock().unwrap();
		if let ObjectKind::Text { text: current, .. } = &mut state.kind {
			*current = text.to_string();
		}
	}

	pub fn set_alpha(&self, alpha: bool) {
		let mut state = self.state.lock().unwrap();
		if let ObjectKind::Framebuffer { alpha: current, .. } = &mut state.kind {
			*current = alpha;
		}
	}

	//映像を流し込むUNIXソケットのパス。未作成ならNone
	pub fn get_socket_path(&self) -> Option<String> {
		let id = self.get_id();
		if id == 0 {
			return None;
		}
		Some(format!("/tmp/rpitv-buffer-{}.sock", id))
	}

	//変更（位置・サイズ・色）をdisplayへ送る
	pub fn update(&self) -> io::Result<()> {
		let display = {
			let state = self.state.lock().unwrap();
			state.display.clone().ok_or_else(|| error("object is not created yet".to_string()))?
		};
		let mut display = display.lock().unwrap();
		display.update_object(&self.state)
	}

	//このオブジェクトを削除する
	pub fn delete(&self) -> io::Result<()> {
		let display = {
			let state = self.state.lock().unwrap();
			state.display.clone().ok_or_else(|| error("object is not created yet".to_string()))?
		};
		let mut display = display.lock().unwrap();
		display.delete_object(&self.state)
	}
}

pub struct Display {
	command_line: Vec<String>,
	child: Option<Child>,
	out: Option<ChildStdin>,
	in_: Option<ChildStdout>,
	next_object_id: u64,
	object_state_list: Vec<Arc<Mutex<ObjectState>>>,
}

impl Display {
	pub fn new(command_line: &[&str]) -> Self {
		Display {
			command_line: command_line.iter().map(|s| s.to_string()).collect(),
			child: None,
			out: None,
			in_: None,
			next_object_id: 1,
			object_state_list: Vec::new(),
		}
	}

	//プロセスが存在することを確認し、無ければ起動する。まだコマンドは送らない
	pub fn init(&mut self) -> io::Result<()> {
		if let Some(child) = &mut self.child {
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
		//描画は遅延が目に付くので、子プロセスだけ最優先(nice -20)で動かす。
		//失敗しても起動は続ける(開発環境では一般ユーザーなので権限が無い)
		if unsafe { libc::setpriority(libc::PRIO_PROCESS, child.id(), -20) } != 0 {
			logger::print(Severity::Info, &format!("Display nice failed: {}", io::Error::last_os_error()));
		}
		self.out = child.stdin.take();
		self.in_ = child.stdout.take();
		self.child = Some(child);
		Ok(())
	}

	//初期化コマンドを送る。ここで画面が切り替わる
	pub fn start(&mut self) -> io::Result<()> {
		let status = self.send_command(COMMAND_INIT, &[])?;
		if status != STATUS_OK {
			return Err(error(format!("display init failed: status=0x{:x}", status)));
		}
		Ok(())
	}

	//プロセスを終了する。標準入力を閉じるとdisplay側が保存したCRTCを復元して
	//自分で終了するので、それを待ってから戻る。いきなりkillすると復元処理が
	//走らず、画面がコンソールへ戻らない
	pub fn close(&mut self) {
		self.out.take();
		if let Some(mut child) = self.child.take() {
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
		self.in_.take();
	}

	//オブジェクトを作成し、そのオブジェクトを返す。IDはここで生成して割り当てる
	pub fn create_object(self_ref: &Arc<Mutex<Display>>, object: DisplayObject) -> io::Result<DisplayObject> {
		let mut display = self_ref.lock().unwrap();
		{
			let mut state = object.state.lock().unwrap();
			if state.id == 0 {
				state.id = display.next_object_id;
				display.next_object_id += 1;
			}
			state.display = Some(self_ref.clone());
		}
		let (id, z, type_code, object_arg_list) = {
			let state = object.state.lock().unwrap();
			(state.id, state.z, state.kind.type_code(), state.kind.build_args())
		};
		let mut arg_list: Vec<Vec<u8>> = vec![id.to_be_bytes().to_vec(), vec![type_code], z.to_be_bytes().to_vec()];
		arg_list.extend(object_arg_list);
		let status = display.send_command(COMMAND_CREATE_OBJECT, &arg_list)?;
		if status != STATUS_OK {
			return Err(error(format!("display create object failed: status=0x{:x}", status)));
		}
		if display.object_state_list.iter().any(|s| Arc::ptr_eq(s, &object.state)) == false {
			display.object_state_list.push(object.state.clone());
		}
		Ok(object)
	}

	//オブジェクトを書き換える。DisplayObject.update()からだけ呼ぶこと
	fn update_object(&mut self, state: &Arc<Mutex<ObjectState>>) -> io::Result<()> {
		let (id, z, object_arg_list) = {
			let state = state.lock().unwrap();
			if state.id == 0 {
				return Err(error("object is not created yet".to_string()));
			}
			(state.id, state.z, state.kind.build_args())
		};
		let mut arg_list: Vec<Vec<u8>> = vec![id.to_be_bytes().to_vec(), z.to_be_bytes().to_vec()];
		arg_list.extend(object_arg_list);
		let status = self.send_command(COMMAND_UPDATE_OBJECT, &arg_list)?;
		if status != STATUS_OK {
			return Err(error(format!("display update object failed: status=0x{:x}", status)));
		}
		Ok(())
	}

	//オブジェクトを削除する。DisplayObject.delete()からだけ呼ぶこと
	fn delete_object(&mut self, state: &Arc<Mutex<ObjectState>>) -> io::Result<()> {
		let id = {
			let state = state.lock().unwrap();
			if state.id == 0 {
				return Err(error("object is not created yet".to_string()));
			}
			state.id
		};
		let status = self.send_command(COMMAND_DELETE_OBJECT, &[id.to_be_bytes().to_vec()])?;
		if status != STATUS_OK {
			return Err(error(format!("display delete object failed: status=0x{:x}", status)));
		}
		{
			let mut state = state.lock().unwrap();
			state.id = 0;
			state.display = None;
		}
		self.object_state_list.retain(|s| Arc::ptr_eq(s, state) == false);
		Ok(())
	}

	//全オブジェクトを削除する。作成済みオブジェクトのIDも未割り当てに戻す
	pub fn delete_all_objects(&mut self) -> io::Result<()> {
		let status = self.send_command(COMMAND_DELETE_ALL_OBJECTS, &[])?;
		if status != STATUS_OK {
			return Err(error(format!("display delete all objects failed: status=0x{:x}", status)));
		}
		for state in &self.object_state_list {
			let mut state = state.lock().unwrap();
			state.id = 0;
			state.display = None;
		}
		self.object_state_list.clear();
		Ok(())
	}

	pub fn get_width(&mut self) -> io::Result<i64> {
		Ok(self.query_size()?[0])
	}

	pub fn get_height(&mut self) -> io::Result<i64> {
		Ok(self.query_size()?[1])
	}

	fn query_size(&mut self) -> io::Result<[i64; 2]> {
		let status = self.send_command(COMMAND_GET_SIZE, &[])?;
		if status != STATUS_OK {
			return Err(error(format!("display get size failed: status=0x{:x}", status)));
		}
		let mut data = [0u8; 8];
		self.in_.as_mut().ok_or_else(|| error("display process is not running".to_string()))?.read_exact(&mut data)?;
		Ok([
			i32::from_be_bytes([data[0], data[1], data[2], data[3]]) as i64,
			i32::from_be_bytes([data[4], data[5], data[6], data[7]]) as i64,
		])
	}

	//コマンドを1つ送り、応答のステータスを返す
	fn send_command(&mut self, command: u8, arg_list: &[Vec<u8>]) -> io::Result<u8> {
		if let Some(child) = &mut self.child {
			if child.try_wait()?.is_some() {
				return Err(error("display process is not running".to_string()));
			}
		} else {
			return Err(error("display process is not running".to_string()));
		}
		{
			let out = self.out.as_mut().ok_or_else(|| error("display process is not running".to_string()))?;
			out.write_all(&[command, arg_list.len() as u8])?;
			for arg in arg_list {
				out.write_all(&[arg.len() as u8])?;
				out.write_all(arg)?;
			}
			out.flush()?;
		}
		let mut status = [0u8; 1];
		self.in_.as_mut().ok_or_else(|| error("display process is not running".to_string()))?.read_exact(&mut status)?;
		Ok(status[0])
	}
}


//DisplayObjectのbuild_args(プロトコルの引数バイト列)の特性テスト。
//旧Java版のDisplayObjectTestから移植した
#[cfg(test)]
mod test {
	use super::*;

	fn hex(data: &[u8]) -> String {
		data.iter().map(|b| format!("{:02x}", b)).collect()
	}

	fn kind_of(object: &DisplayObject) -> ObjectKind {
		object.state.lock().unwrap().kind.clone()
	}

	fn args_of(object: &DisplayObject) -> Vec<Vec<u8>> {
		kind_of(object).build_args()
	}

	#[test]
	fn type_code() {
		assert_eq!(0x01, kind_of(&DisplayObject::rect(0, 0, 0, 0, 0, 0, 0, 0)).type_code());
		assert_eq!(0x02, kind_of(&DisplayObject::triangle(0, 0, 0, 0, 0, 0, 0, 0, 0, 0)).type_code());
		assert_eq!(0x03, kind_of(&DisplayObject::line(0, 0, 0, 0, 0, 0, 0, 0)).type_code());
		assert_eq!(0x04, kind_of(&DisplayObject::circle(0, 0, 0, 0, 0, 0, 0)).type_code());
		assert_eq!(0x05, kind_of(&DisplayObject::text(0, 0, 0, "", 0, 0, 0, 0)).type_code());
		assert_eq!(0x06, kind_of(&DisplayObject::framebuffer(0, 0, 0, 0, 0, 0)).type_code());
	}

	#[test]
	fn initial_state_id_z_zero() {
		let object = DisplayObject::rect(0, 0, 0, 0, 0, 0, 0, 0);
		assert_eq!(0, object.get_id());
		assert_eq!(0, object.get_z());
	}

	#[test]
	fn rect_args() {
		let arg_list = args_of(&DisplayObject::rect(1, 2, 3, 4, 0x10, 0x20, 0x30, 0x40));
		assert_eq!(2, arg_list.len());
		assert_eq!("0000000000000001000000000000000200000000000000030000000000000004", hex(&arg_list[0]));
		assert_eq!("10203040", hex(&arg_list[1]));
	}

	#[test]
	fn rect_negative_signed() {
		let arg_list = args_of(&DisplayObject::rect(-1, -2, 3, 4, 0, 0, 0, 255));
		assert_eq!("fffffffffffffffffffffffffffffffe00000000000000030000000000000004", hex(&arg_list[0]));
		assert_eq!("000000ff", hex(&arg_list[1]));
	}

	#[test]
	fn triangle_args() {
		let arg_list = args_of(&DisplayObject::triangle(1, 2, 3, 4, 5, 6, 255, 128, 0, 64));
		assert_eq!(2, arg_list.len());
		assert_eq!(48, arg_list[0].len());
		assert_eq!("000000000000000100000000000000020000000000000003000000000000000400000000000000050000000000000006", hex(&arg_list[0]));
		assert_eq!("ff800040", hex(&arg_list[1]));
	}

	#[test]
	fn line_args() {
		let arg_list = args_of(&DisplayObject::line(10, 20, 30, 40, 1, 2, 3, 4));
		assert_eq!(2, arg_list.len());
		assert_eq!("000000000000000a0000000000000014000000000000001e0000000000000028", hex(&arg_list[0]));
		assert_eq!("01020304", hex(&arg_list[1]));
	}

	#[test]
	fn circle_args() {
		let arg_list = args_of(&DisplayObject::circle(100, 200, 50, 9, 8, 7, 6));
		assert_eq!(2, arg_list.len());
		assert_eq!("000000000000006400000000000000c80000000000000032", hex(&arg_list[0]));
		assert_eq!("09080706", hex(&arg_list[1]));
	}

	#[test]
	fn text_args() {
		let arg_list = args_of(&DisplayObject::text(1, 2, 48, "ABあ", 1, 2, 3, 4));
		assert_eq!(3, arg_list.len());
		assert_eq!("000000000000000100000000000000020000000000000030", hex(&arg_list[0]));
		assert_eq!("01020304", hex(&arg_list[1]));
		assert_eq!("ABあ", String::from_utf8(arg_list[2].clone()).unwrap());
	}

	#[test]
	#[should_panic]
	fn text_over_255_bytes() {
		let long_text = "a".repeat(256);
		let _ = args_of(&DisplayObject::text(0, 0, 48, &long_text, 0, 0, 0, 0));
	}

	#[test]
	fn framebuffer_args() {
		let arg_list = args_of(&DisplayObject::framebuffer(0, 0, 1920, 1080, 1280, 720));
		assert_eq!(3, arg_list.len());
		assert_eq!("0000000000000000000000000000000000000000000007800000000000000438", hex(&arg_list[0]));
		assert_eq!("000000000000050000000000000002d0", hex(&arg_list[1]));
		assert_eq!("00", hex(&arg_list[2]));
	}

	#[test]
	fn framebuffer_alpha_flag() {
		let fb = DisplayObject::framebuffer(0, 0, 100, 100, 100, 100);
		fb.set_alpha(true);
		assert_eq!("01", hex(&args_of(&fb)[2]));
	}
}
