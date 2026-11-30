//同期モニタ用の共有スロット(tmpfs上のファイル群)。
//各プロセスが時刻を取得するたびに自分のファイルへ単調時刻(ns)を書き込み、
//partymodeのWebUIが読み比べて、各プロセスが生きて時刻を取り続けているかを見せる

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};

static DIR_READY: AtomicBool = AtomicBool::new(false);

fn dir() -> PathBuf {
	PathBuf::from("/dev/shm/rtv-sync")
}

//CLOCK_MONOTONICの現在値(ns)。JavaのSystem.nanoTime()と同じ時計
pub fn monotonic_ns() -> u64 {
	let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
	unsafe {
		libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts);
	}
	(ts.tv_sec as u64) * 1000000000 + (ts.tv_nsec as u64)
}

pub fn write(name: &str, content: &str) {
	if DIR_READY.load(Ordering::Relaxed) == false {
		if fs::create_dir_all(dir()).is_ok() {
			DIR_READY.store(true, Ordering::Relaxed);
		} else {
			return;
		}
	}
	let tmp = dir().join(format!("{}.tmp", name));
	if fs::write(&tmp, content).is_ok() {
		let _ = fs::rename(&tmp, dir().join(name));
	}
}
