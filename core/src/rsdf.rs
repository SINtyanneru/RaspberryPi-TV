//RSDF(Rumi Simple Data Format)の符号化・復号。rsdf-java 2.1と相互運用できる
//実装にする。形式: マジック"RSDF\0" + ルート(辞書0x00/配列0x01)。
//数値は符号化時は常にi64(0x07)で出す(rsdf-javaの復号はi64→Longで返し、
//利用側はNumberとして読むため問題ない)。復号時はi8/i16/i32/i64を全てi64へ広げる
//(i8/i16はrsdf-javaの復号に合わせて符号なしとして読む)。

use std::io;

#[derive(Clone, Debug, PartialEq)]
pub enum RsdfValue {
	Dict(Vec<(String, RsdfValue)>),
	Array(Vec<RsdfValue>),
	Str(String),
	Bool(bool),
	Int(i64),
	Binary(Vec<u8>),
	Null,
}

impl RsdfValue {
	//辞書からキーを引く
	pub fn get(&self, key: &str) -> Option<&RsdfValue> {
		match self {
			RsdfValue::Dict(entry_list) => entry_list.iter().find(|(k, _)| k == key).map(|(_, v)| v),
			_ => None,
		}
	}

	pub fn as_str(&self) -> Option<&str> {
		match self {
			RsdfValue::Str(s) => Some(s),
			_ => None,
		}
	}

	pub fn as_int(&self) -> Option<i64> {
		match self {
			RsdfValue::Int(n) => Some(*n),
			_ => None,
		}
	}

	pub fn as_bool(&self) -> Option<bool> {
		match self {
			RsdfValue::Bool(b) => Some(*b),
			_ => None,
		}
	}
}

//辞書をキーと値の組から作る(書いた順序を保つ)
pub fn dict(entry_list: Vec<(&str, RsdfValue)>) -> RsdfValue {
	RsdfValue::Dict(entry_list.into_iter().map(|(k, v)| (k.to_string(), v)).collect())
}

pub fn encode(value: &RsdfValue) -> Vec<u8> {
	let mut out = Vec::new();
	out.extend_from_slice(b"RSDF\x00");
	encode_node(value, &mut out);
	out
}

fn encode_node(value: &RsdfValue, out: &mut Vec<u8>) {
	match value {
		RsdfValue::Dict(entry_list) => {
			out.push(0x00);
			out.extend_from_slice(&(entry_list.len() as i32).to_be_bytes());
			for (key, v) in entry_list {
				let key_byte_list = key.as_bytes();
				out.extend_from_slice(&(key_byte_list.len() as i32).to_be_bytes());
				out.extend_from_slice(key_byte_list);
				encode_node(v, out);
			}
		}
		RsdfValue::Array(item_list) => {
			out.push(0x01);
			out.extend_from_slice(&(item_list.len() as i32).to_be_bytes());
			for item in item_list {
				encode_node(item, out);
			}
		}
		RsdfValue::Str(s) => {
			let byte_list = s.as_bytes();
			out.push(0x02);
			out.extend_from_slice(&(byte_list.len() as i32).to_be_bytes());
			out.extend_from_slice(byte_list);
		}
		RsdfValue::Bool(b) => {
			out.push(0x03);
			out.push(if *b { 0x01 } else { 0x00 });
		}
		RsdfValue::Int(n) => {
			//rsdf-javaのエンコーダはIntegerを0x06(i32)、Longを0x07(i64)で出す。
			//受信側(子アプリ)は(int)キャストで読む箇所があり、i32に収まる値を
			//i64で送るとLongにデコードされてClassCastExceptionになるため、
			//i32に収まる値はJava版と同じく0x06で送る
			if *n >= i32::MIN as i64 && *n <= i32::MAX as i64 {
				out.push(0x06);
				out.extend_from_slice(&(*n as i32).to_be_bytes());
			} else {
				out.push(0x07);
				out.extend_from_slice(&n.to_be_bytes());
			}
		}
		RsdfValue::Binary(byte_list) => {
			out.push(0x10);
			out.extend_from_slice(&(byte_list.len() as i32).to_be_bytes());
			out.extend_from_slice(byte_list);
		}
		RsdfValue::Null => {
			out.push(0xFF);
		}
	}
}

struct Reader<'a> {
	data: &'a [u8],
	pos: usize,
}

impl<'a> Reader<'a> {
	fn read_u8(&mut self) -> io::Result<u8> {
		if self.pos >= self.data.len() {
			return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "rsdf eof"));
		}
		let v = self.data[self.pos];
		self.pos += 1;
		Ok(v)
	}

	fn read_bytes(&mut self, len: usize) -> io::Result<&'a [u8]> {
		if self.pos + len > self.data.len() {
			return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "rsdf eof"));
		}
		let s = &self.data[self.pos..self.pos + len];
		self.pos += len;
		Ok(s)
	}

	fn read_i32(&mut self) -> io::Result<i32> {
		let b = self.read_bytes(4)?;
		Ok(i32::from_be_bytes([b[0], b[1], b[2], b[3]]))
	}
}

pub fn decode(data: &[u8]) -> io::Result<RsdfValue> {
	let mut reader = Reader { data, pos: 0 };
	let magic = reader.read_bytes(5)?;
	if magic != b"RSDF\x00" {
		return Err(io::Error::new(io::ErrorKind::InvalidData, "not rsdf"));
	}
	decode_node(&mut reader)
}

fn decode_node(reader: &mut Reader) -> io::Result<RsdfValue> {
	let type_byte = reader.read_u8()?;
	decode_typed(type_byte, reader)
}

fn decode_typed(type_byte: u8, reader: &mut Reader) -> io::Result<RsdfValue> {
	match type_byte {
		0x00 => {
			let count = reader.read_i32()?;
			let mut entry_list = Vec::new();
			for _ in 0..count {
				let key_len = reader.read_i32()? as usize;
				let key_byte_list = reader.read_bytes(key_len)?;
				let key = String::from_utf8_lossy(key_byte_list).into_owned();
				let value = decode_node(reader)?;
				entry_list.push((key, value));
			}
			Ok(RsdfValue::Dict(entry_list))
		}
		0x01 => {
			let count = reader.read_i32()?;
			let mut item_list = Vec::new();
			for _ in 0..count {
				item_list.push(decode_node(reader)?);
			}
			Ok(RsdfValue::Array(item_list))
		}
		0x02 => {
			let len = reader.read_i32()? as usize;
			let byte_list = reader.read_bytes(len)?;
			Ok(RsdfValue::Str(String::from_utf8_lossy(byte_list).into_owned()))
		}
		0x03 => Ok(RsdfValue::Bool(reader.read_u8()? == 1)),
		//i8(rsdf-javaの復号は符号なしで返す)
		0x04 => Ok(RsdfValue::Int(reader.read_u8()? as i64)),
		//i16(同上)
		0x05 => {
			let b = reader.read_bytes(2)?;
			Ok(RsdfValue::Int((((b[0] as u16) << 8) | (b[1] as u16)) as i64))
		}
		0x06 => Ok(RsdfValue::Int(reader.read_i32()? as i64)),
		0x07 => {
			let b = reader.read_bytes(8)?;
			Ok(RsdfValue::Int(i64::from_be_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]])))
		}
		0x10 => {
			let len = reader.read_i32()? as usize;
			Ok(RsdfValue::Binary(reader.read_bytes(len)?.to_vec()))
		}
		0xFF => Ok(RsdfValue::Null),
		_ => Err(io::Error::new(io::ErrorKind::InvalidData, "unknown rsdf type")),
	}
}

#[cfg(test)]
mod test {
	use super::*;

	#[test]
	fn round_trip() {
		let value = dict(vec![
			("TYPE", RsdfValue::Str("READY".to_string())),
			("WIDTH", RsdfValue::Int(1920)),
			("ALPHA", RsdfValue::Bool(true)),
		]);
		let byte_list = encode(&value);
		assert_eq!(&byte_list[0..5], b"RSDF\x00");
		let decoded = decode(&byte_list).unwrap();
		assert_eq!(decoded, value);
	}

	//rsdf-javaがInteger(0x06)で出したデータを正しく読めること
	#[test]
	fn decode_java_int() {
		//"RSDF\0" + dict(1) + key"PORT"(len4) + 0x06 + i32 81
		let mut data = Vec::new();
		data.extend_from_slice(b"RSDF\x00");
		data.push(0x00);
		data.extend_from_slice(&1i32.to_be_bytes());
		data.extend_from_slice(&4i32.to_be_bytes());
		data.extend_from_slice(b"PORT");
		data.push(0x06);
		data.extend_from_slice(&81i32.to_be_bytes());
		let decoded = decode(&data).unwrap();
		assert_eq!(decoded.get("PORT").unwrap().as_int(), Some(81));
	}
}

#[cfg(test)]
mod int_width_test {
	use super::*;

	//i32に収まる整数はタグ0x06、収まらないものは0x07で出ること。
	//子アプリが(int)キャストで読むため、Java版エンコーダとの一致が要る
	#[test]
	fn int_tag_width() {
		//単独の値には先頭にRSDFマジックが付くので、タグはその直後
		let small = encode(&RsdfValue::Int(1920));
		assert_eq!(0x06, small[5]);
		assert_eq!(5 + 5, small.len());

		let big = encode(&RsdfValue::Int(5000000000));
		assert_eq!(0x07, big[5]);
		assert_eq!(5 + 9, big.len());
	}
}
