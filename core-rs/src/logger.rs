//簡易ロガー。旧Java版のRumiJavaLoggerに近い見た目で、重要度タグ付きで出す。
//出力先は標準出力(実機ではMainが/dev/tty0へ振り替える)。

//プロトコルの定数表・Java版と揃えたAPI一式を含むため、未使用の定義があっても残す
#![allow(dead_code)]


#[derive(Clone, Copy, PartialEq)]
pub enum Severity {
	Ok,
	Error,
	Info,
	Debug,
}

pub fn print(severity: Severity, message: &str) {
	let tag = match severity {
		Severity::Ok => "\x1b[32m OK \x1b[0m",
		Severity::Error => "\x1b[31mFAILED\x1b[0m",
		Severity::Info => " INFO ",
		Severity::Debug => "DEBUG ",
	};
	println!("[{}] {}", tag, message);
}

pub fn print_error(context: &str, error: &dyn std::fmt::Display) {
	println!("[\x1b[31mFAILED\x1b[0m] {}: {}", context, error);
}
