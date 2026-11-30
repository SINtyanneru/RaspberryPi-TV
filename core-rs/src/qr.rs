//文字列をQRコードにして、BGRAフレーム(白地に黒)で返す。
//旧Java版はZXingでsize×sizeへ直接描いていた。ここではモジュール単位で
//作ってからsize×sizeへ拡大する(クワイエットゾーン4モジュール付き)

use qrcodegen::{QrCode, QrCodeEcc};

pub fn build_frame(text: &str, size: usize) -> Result<Vec<u8>, String> {
	let qr = QrCode::encode_text(text, QrCodeEcc::Low).map_err(|_| "qr encode failed".to_string())?;
	let module_count = qr.size() as usize;
	let quiet = 4usize;
	let total = module_count + quiet * 2;
	let mut frame = vec![0u8; size * size * 4];
	for y in 0..size {
		for x in 0..size {
			//出力ピクセル→モジュール座標(端数は切り捨て。ZXingの拡縮とほぼ同じ見え方になる)
			let module_x = x * total / size;
			let module_y = y * total / size;
			let dark = module_x >= quiet
				&& module_y >= quiet
				&& module_x < quiet + module_count
				&& module_y < quiet + module_count
				&& qr.get_module((module_x - quiet) as i32, (module_y - quiet) as i32);
			let value = if dark { 0x00u8 } else { 0xFFu8 };
			let offset = (y * size + x) * 4;
			frame[offset] = value; //B
			frame[offset + 1] = value; //G
			frame[offset + 2] = value; //R
			frame[offset + 3] = 0xFF; //A
		}
	}
	Ok(frame)
}
