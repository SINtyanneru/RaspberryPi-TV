//最小限のSHA-1実装(WebSocketのハンドシェイク計算用)

pub struct Sha1 {
	state: [u32; 5],
	length: u64,
	buffer: [u8; 64],
	buffer_len: usize,
}

impl Sha1 {
	pub fn new() -> Self {
		Sha1 {
			state: [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0],
			length: 0,
			buffer: [0u8; 64],
			buffer_len: 0,
		}
	}

	pub fn update(&mut self, mut data: &[u8]) {
		self.length = self.length.wrapping_add(data.len() as u64);
		if self.buffer_len > 0 {
			let take = std::cmp::min(64 - self.buffer_len, data.len());
			self.buffer[self.buffer_len..self.buffer_len + take].copy_from_slice(&data[..take]);
			self.buffer_len += take;
			data = &data[take..];
			if self.buffer_len == 64 {
				let block = self.buffer;
				self.process_block(&block);
				self.buffer_len = 0;
			}
		}
		while data.len() >= 64 {
			let mut block = [0u8; 64];
			block.copy_from_slice(&data[..64]);
			self.process_block(&block);
			data = &data[64..];
		}
		if data.is_empty() == false {
			self.buffer[..data.len()].copy_from_slice(data);
			self.buffer_len = data.len();
		}
	}

	pub fn finalize(mut self) -> [u8; 20] {
		let bit_length = self.length.wrapping_mul(8);
		self.update(&[0x80]);
		while self.buffer_len != 56 {
			self.update(&[0]);
		}
		//長さフィールドはupdateを通さず直接入れる(自己参照で長さが変わるため)
		self.buffer[56..64].copy_from_slice(&bit_length.to_be_bytes());
		let block = self.buffer;
		self.process_block(&block);
		let mut out = [0u8; 20];
		for (i, value) in self.state.iter().enumerate() {
			out[i * 4..i * 4 + 4].copy_from_slice(&value.to_be_bytes());
		}
		out
	}

	fn process_block(&mut self, block: &[u8; 64]) {
		let mut w = [0u32; 80];
		for i in 0..16 {
			w[i] = u32::from_be_bytes([block[i * 4], block[i * 4 + 1], block[i * 4 + 2], block[i * 4 + 3]]);
		}
		for i in 16..80 {
			w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
		}
		let (mut a, mut b, mut c, mut d, mut e) = (self.state[0], self.state[1], self.state[2], self.state[3], self.state[4]);
		for (i, w_item) in w.iter().enumerate() {
			let (f, k) = match i {
				0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
				20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
				40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
				_ => (b ^ c ^ d, 0xCA62C1D6),
			};
			let temp = a
				.rotate_left(5)
				.wrapping_add(f)
				.wrapping_add(e)
				.wrapping_add(k)
				.wrapping_add(*w_item);
			e = d;
			d = c;
			c = b.rotate_left(30);
			b = a;
			a = temp;
		}
		self.state[0] = self.state[0].wrapping_add(a);
		self.state[1] = self.state[1].wrapping_add(b);
		self.state[2] = self.state[2].wrapping_add(c);
		self.state[3] = self.state[3].wrapping_add(d);
		self.state[4] = self.state[4].wrapping_add(e);
	}
}

pub fn sha1(data: &[u8]) -> [u8; 20] {
	let mut hasher = Sha1::new();
	hasher.update(data);
	hasher.finalize()
}

#[cfg(test)]
mod test {
	use super::*;

	#[test]
	fn known_vectors() {
		let digest = sha1(b"abc");
		let hex: String = digest.iter().map(|b| format!("{:02x}", b)).collect();
		assert_eq!(hex, "a9993e364706816aba3e25717850c26c9cd0d89d");
		let digest = sha1(b"");
		let hex: String = digest.iter().map(|b| format!("{:02x}", b)).collect();
		assert_eq!(hex, "da39a3ee5e6b4b0d3255bfef95601890afd80709");
	}
}
