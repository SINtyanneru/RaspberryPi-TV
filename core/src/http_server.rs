//コアのWebUI用HTTPサーバー(ポート80)。HTTPとWebSocketを自前で捌く。
//WebSocket: 接続時にバージョンパケット(0x20)と現在のWEBPAGE表示先(0x31)を送り、
//以降はset_webpage_portの変更を全セッションへ配信する。
//ブラウザからのバイナリ: 0x00→0x20を返す、0x01+キーコード→キーキューへ入れる

use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::core::CoreEvent;
use crate::sha1::sha1;
use crate::sync_slot;

const INDEX_HTML: &str = include_str!("../resources/html/index.html");
const WS_GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

pub struct HttpServer {
	webpage_port: AtomicI32,
	session_tx_list: Mutex<Vec<Sender<Vec<u8>>>>,
	version: String,
	key_tx: Sender<CoreEvent>,
}

fn webpage_packet(port: i32) -> Vec<u8> {
	let mut packet = vec![0x31u8];
	packet.extend_from_slice(&port.to_be_bytes());
	packet
}

impl HttpServer {
	pub fn new(version: String, key_tx: Sender<CoreEvent>) -> Arc<Self> {
		Arc::new(HttpServer {
			webpage_port: AtomicI32::new(0),
			session_tx_list: Mutex::new(Vec::new()),
			version,
			key_tx,
		})
	}

	//WEBPAGE表示先の変更を記録し、接続中のブラウザへも知らせる
	pub fn set_webpage_port(&self, port: i32) {
		self.webpage_port.store(port, Ordering::Relaxed);
		let packet = webpage_packet(port);
		let mut list = self.session_tx_list.lock().unwrap();
		list.retain(|tx| tx.send(packet.clone()).is_ok());
	}

	pub fn start(self: &Arc<Self>) -> io::Result<()> {
		//同期モニタ用に、自分の時刻を共有スロットへ書き続ける
		std::thread::spawn(move || loop {
			sync_slot::write("core", &sync_slot::monotonic_ns().to_string());
			std::thread::sleep(Duration::from_millis(100));
		});

		let listener = TcpListener::bind("0.0.0.0:80")?;
		for stream in listener.incoming() {
			match stream {
				Ok(stream) => {
					let self_ref = self.clone();
					std::thread::spawn(move || {
						let _ = self_ref.handle_connection(stream);
					});
				}
				Err(_) => continue,
			}
		}
		Ok(())
	}

	fn handle_connection(&self, mut stream: TcpStream) -> io::Result<()> {
		let (request_line, header_map) = read_request_head(&mut stream)?;
		let path = request_line.split_whitespace().nth(1).unwrap_or("").to_string();

		if path == "/ws" && header_map.get("upgrade").map(|v| v.to_lowercase()) == Some("websocket".to_string()) {
			return self.handle_websocket(stream, &header_map);
		}

		if path == "/" {
			write_response(&mut stream, "302 Found", &[("Location", "/index.html")], &[])?;
		} else if path == "/index.html" {
			write_response(
				&mut stream,
				"200 OK",
				&[("Content-Type", "text/html; charset=UTF-8"), ("Cache-Control", "no-cache")],
				INDEX_HTML.as_bytes(),
			)?;
		} else {
			write_response(&mut stream, "404 Not Found", &[], &[])?;
		}
		Ok(())
	}

	fn handle_websocket(&self, mut stream: TcpStream, header_map: &std::collections::HashMap<String, String>) -> io::Result<()> {
		//切断の切り分け用に、接続元と切断理由をログへ残す
		let peer = stream.peer_addr().map(|addr| addr.to_string()).unwrap_or_else(|_| "unknown".to_string());
		let key = header_map.get("sec-websocket-key").cloned().unwrap_or_default();
		let accept = base64_encode(&sha1(format!("{}{}", key, WS_GUID).as_bytes()));
		let response = format!(
			"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {}\r\n\r\n",
			accept
		);
		stream.write_all(response.as_bytes())?;
		stream.flush()?;
		crate::logger::print(crate::logger::Severity::Info, &format!("WS: 接続 {}", peer));
		stream.set_read_timeout(Some(Duration::from_millis(200)))?;

		let (tx, rx): (Sender<Vec<u8>>, Receiver<Vec<u8>>) = channel();
		self.session_tx_list.lock().unwrap().push(tx);

		//接続直後: バージョンパケットと現在の表示先を送る
		let mut version_packet = vec![0x20u8];
		version_packet.extend_from_slice(&(self.version.len() as i32).to_be_bytes());
		version_packet.extend_from_slice(self.version.as_bytes());
		if send_frame(&mut stream, &version_packet).is_err() {
			crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (初期送信エラー)", peer));
			return Ok(());
		}
		if send_frame(&mut stream, &webpage_packet(self.webpage_port.load(Ordering::Relaxed))).is_err() {
			crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (初期送信エラー)", peer));
			return Ok(());
		}

		let mut frame_reader = FrameReader::new();
		let mut read_buffer = [0u8; 4096];
		loop {
			//送信用キューを先に捌く
			while let Ok(data) = rx.try_recv() {
				if send_frame(&mut stream, &data).is_err() {
					crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (送信エラー)", peer));
					return Ok(());
				}
			}
			match stream.read(&mut read_buffer) {
				Ok(0) => {
					crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (相手が切断)", peer));
					return Ok(());
				}
				Ok(n) => {
					frame_reader.push(&read_buffer[..n]);
					while let Some((opcode, payload)) = frame_reader.next_frame() {
						match opcode {
							0x2 => {
								if payload.is_empty() {
									continue;
								}
								if payload[0] == 0x00 {
									let _ = send_frame(&mut stream, &[0x20]);
								} else if payload[0] == 0x01 && payload.len() >= 2 {
									let _ = self.key_tx.send(CoreEvent::Key(payload[1]));
								} else if payload[0] == 0x02 {
									//WebUIの電源ボタン
									let _ = self.key_tx.send(CoreEvent::PowerButton);
								}
							}
							0x9 => {
								let _ = send_frame_with_opcode(&mut stream, 0xA, &payload);
							}
							0x8 => {
								crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (Closeフレーム)", peer));
								return Ok(());
							}
							_ => {}
						}
					}
				}
				Err(e) if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::TimedOut => {
					continue;
				}
				Err(e) => {
					crate::logger::print(crate::logger::Severity::Info, &format!("WS: 切断 {} (受信エラー: {})", peer, e));
					return Ok(());
				}
			}
		}
	}
}

//HTTPリクエストのヘッダ部分を読む
fn read_request_head(stream: &mut TcpStream) -> io::Result<(String, std::collections::HashMap<String, String>)> {
	let mut data = Vec::new();
	let mut byte = [0u8; 1];
	while data.len() < 65536 {
		stream.read_exact(&mut byte)?;
		data.push(byte[0]);
		if data.len() >= 4 && &data[data.len() - 4..] == b"\r\n\r\n" {
			break;
		}
	}
	let text = String::from_utf8_lossy(&data).into_owned();
	let mut line_list = text.split("\r\n");
	let request_line = line_list.next().unwrap_or("").to_string();
	let mut header_map = std::collections::HashMap::new();
	for line in line_list {
		if let Some((name, value)) = line.split_once(':') {
			header_map.insert(name.trim().to_lowercase(), value.trim().to_string());
		}
	}
	Ok((request_line, header_map))
}

fn write_response(stream: &mut TcpStream, status: &str, header_list: &[(&str, &str)], body: &[u8]) -> io::Result<()> {
	let mut response = format!("HTTP/1.1 {}\r\n", status);
	for (name, value) in header_list {
		response += &format!("{}: {}\r\n", name, value);
	}
	response += &format!("Content-Length: {}\r\nConnection: close\r\n\r\n", body.len());
	stream.write_all(response.as_bytes())?;
	stream.write_all(body)?;
	stream.flush()
}

//WebSocketのバイナリフレームを送る
fn send_frame(stream: &mut TcpStream, payload: &[u8]) -> io::Result<()> {
	send_frame_with_opcode(stream, 0x2, payload)
}

fn send_frame_with_opcode(stream: &mut TcpStream, opcode: u8, payload: &[u8]) -> io::Result<()> {
	let mut frame = Vec::new();
	frame.push(0x80 | opcode);
	if payload.len() < 126 {
		frame.push(payload.len() as u8);
	} else if payload.len() <= 0xFFFF {
		frame.push(126);
		frame.extend_from_slice(&(payload.len() as u16).to_be_bytes());
	} else {
		frame.push(127);
		frame.extend_from_slice(&(payload.len() as u64).to_be_bytes());
	}
	frame.extend_from_slice(payload);
	stream.write_all(&frame)?;
	stream.flush()
}

//受信フレームの組み立て(分割して届いても1フレームずつ取り出せるようにする)
struct FrameReader {
	buffer: Vec<u8>,
}

impl FrameReader {
	fn new() -> Self {
		FrameReader { buffer: Vec::new() }
	}

	fn push(&mut self, data: &[u8]) {
		self.buffer.extend_from_slice(data);
	}

	//完成したフレームがあれば(opcode, payload)を返す。FINでない分割フレームは連結する
	fn next_frame(&mut self) -> Option<(u8, Vec<u8>)> {
		let mut payload_all: Vec<u8> = Vec::new();
		let mut first_opcode: Option<u8> = None;
		let mut pos = 0usize;
		loop {
			if self.buffer.len() - pos < 2 {
				return None;
			}
			let b0 = self.buffer[pos];
			let b1 = self.buffer[pos + 1];
			let fin = b0 & 0x80 != 0;
			let opcode = b0 & 0x0F;
			let masked = b1 & 0x80 != 0;
			let mut len = (b1 & 0x7F) as u64;
			let mut header_len = 2usize;
			if len == 126 {
				if self.buffer.len() - pos < 4 {
					return None;
				}
				len = u16::from_be_bytes([self.buffer[pos + 2], self.buffer[pos + 3]]) as u64;
				header_len = 4;
			} else if len == 127 {
				if self.buffer.len() - pos < 10 {
					return None;
				}
				let mut byte_list = [0u8; 8];
				byte_list.copy_from_slice(&self.buffer[pos + 2..pos + 10]);
				len = u64::from_be_bytes(byte_list);
				header_len = 10;
			}
			let mask_len = if masked { 4 } else { 0 };
			let total = header_len + mask_len + len as usize;
			if self.buffer.len() - pos < total {
				return None;
			}
			let mut payload = self.buffer[pos + header_len + mask_len..pos + total].to_vec();
			if masked {
				let mask = &self.buffer[pos + header_len..pos + header_len + 4];
				for i in 0..payload.len() {
					payload[i] ^= mask[i % 4];
				}
			}
			if first_opcode.is_none() {
				first_opcode = Some(opcode);
			}
			payload_all.extend_from_slice(&payload);
			pos += total;
			if fin {
				self.buffer.drain(..pos);
				return Some((first_opcode.unwrap_or(0), payload_all));
			}
		}
	}
}

fn base64_encode(data: &[u8]) -> String {
	const TABLE: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
	let mut out = String::new();
	for chunk in data.chunks(3) {
		let b0 = chunk[0] as u32;
		let b1 = *chunk.get(1).unwrap_or(&0) as u32;
		let b2 = *chunk.get(2).unwrap_or(&0) as u32;
		let n = (b0 << 16) | (b1 << 8) | b2;
		out.push(TABLE[(n >> 18) as usize & 63] as char);
		out.push(TABLE[(n >> 12) as usize & 63] as char);
		out.push(if chunk.len() > 1 { TABLE[(n >> 6) as usize & 63] as char } else { '=' });
		out.push(if chunk.len() > 2 { TABLE[n as usize & 63] as char } else { '=' });
	}
	out
}
