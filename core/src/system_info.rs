//自機のシステム情報(IPアドレスやバージョン等)を取得する

use std::ffi::CStr;
use std::fs;
use std::process::{Command, Stdio};

struct InterfaceInfo {
	name: String,
	ipv4: String,
	site_local: bool,
}

fn is_site_local(ipv4: &[u8; 4]) -> bool {
	ipv4[0] == 10 || (ipv4[0] == 172 && (16..=31).contains(&ipv4[1])) || (ipv4[0] == 192 && ipv4[1] == 168)
}

fn preferred_name(name: &str) -> bool {
	name.starts_with("eth") || name.starts_with("en") || name.starts_with("wl")
}

//getifaddrsで上がっている非ループバックのインターフェースとIPv4を列挙する
fn interface_list() -> Vec<InterfaceInfo> {
	let mut result = Vec::new();
	unsafe {
		let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
		if libc::getifaddrs(&mut head) != 0 {
			return result;
		}
		let mut current = head;
		while current.is_null() == false {
			let ifa = &*current;
			current = ifa.ifa_next;
			if ifa.ifa_addr.is_null() {
				continue;
			}
			let flags = ifa.ifa_flags;
			if flags & (libc::IFF_LOOPBACK as u32) != 0 {
				continue;
			}
			if flags & (libc::IFF_UP as u32) == 0 {
				continue;
			}
			if (*ifa.ifa_addr).sa_family as i32 != libc::AF_INET {
				continue;
			}
			let name = CStr::from_ptr(ifa.ifa_name).to_string_lossy().into_owned();
			let sockaddr = &*(ifa.ifa_addr as *const libc::sockaddr_in);
			let byte_list = sockaddr.sin_addr.s_addr.to_ne_bytes();
			//ネットワークバイトオーダーの値をホスト順へ
			let ipv4 = [byte_list[0], byte_list[1], byte_list[2], byte_list[3]];
			result.push(InterfaceInfo {
				site_local: is_site_local(&ipv4),
				name,
				ipv4: format!("{}.{}.{}.{}", ipv4[0], ipv4[1], ipv4[2], ipv4[3]),
			});
		}
		libc::freeifaddrs(head);
	}
	result
}

//自機のローカルIP(サイトローカルのIPv4、有線・無線の実インターフェースを優先)
pub fn get_local_ip() -> String {
	let mut fallback: Option<String> = None;
	for interface in interface_list() {
		if interface.site_local == false {
			continue;
		}
		if preferred_name(&interface.name) {
			return interface.ipv4;
		}
		if fallback.is_none() {
			fallback = Some(interface.ipv4);
		}
	}
	fallback.unwrap_or_else(|| "127.0.0.1".to_string())
}

//自機のMACアドレス(get_local_ipと同じインターフェースの選び方)
pub fn get_local_mac() -> String {
	let mut fallback: Option<String> = None;
	for interface in interface_list() {
		if interface.site_local == false {
			continue;
		}
		let mac = match fs::read_to_string(format!("/sys/class/net/{}/address", interface.name)) {
			Ok(content) => content.trim().to_uppercase(),
			Err(_) => continue,
		};
		if mac.is_empty() || mac == "00:00:00:00:00:00" {
			continue;
		}
		if preferred_name(&interface.name) {
			return mac;
		}
		if fallback.is_none() {
			fallback = Some(mac);
		}
	}
	fallback.unwrap_or_else(|| "不明".to_string())
}

//プロセスに--versionを付けて実行し、バージョン文字列を得る(取れなければ「不明」)
pub fn get_process_version(path: &str) -> String {
	if let Ok(output) = Command::new(path).arg("--version").stdin(Stdio::null()).output() {
		let text = String::from_utf8_lossy(&output.stdout).trim().to_string();
		if text.is_empty() == false {
			return text;
		}
		let text_err = String::from_utf8_lossy(&output.stderr).trim().to_string();
		if text_err.is_empty() == false {
			return text_err;
		}
	}
	"不明".to_string()
}

//このビルドのGitコミットID(リポジトリはカレントの1つ上。アップデート処理と同じ前提)
pub fn get_git_commit() -> String {
	if let Ok(cwd) = std::env::current_dir() {
		let repo_dir = cwd.join("..");
		if let Ok(output) = Command::new("git").arg("-C").arg(&repo_dir).args(["rev-parse", "HEAD"]).stdin(Stdio::null()).output() {
			if output.status.success() {
				let text = String::from_utf8_lossy(&output.stdout).trim().to_string();
				if text.is_empty() == false {
					return text;
				}
			}
		}
	}
	"不明".to_string()
}

//OSの表示名(/etc/os-releaseのPRETTY_NAME)
pub fn get_os_version() -> String {
	if let Ok(content) = fs::read_to_string("/etc/os-release") {
		for line in content.lines() {
			if let Some(value) = line.strip_prefix("PRETTY_NAME=") {
				let mut value = value.trim().to_string();
				if value.len() >= 2 && value.starts_with('"') && value.ends_with('"') {
					value = value[1..value.len() - 1].to_string();
				}
				return value;
			}
		}
	}
	let os_type = fs::read_to_string("/proc/sys/kernel/ostype").map(|s| s.trim().to_string()).unwrap_or_else(|_| "Linux".to_string());
	let os_release = fs::read_to_string("/proc/sys/kernel/osrelease").map(|s| s.trim().to_string()).unwrap_or_default();
	format!("{} {}", os_type, os_release)
}

//ホスト名(/etc/hostname優先)
pub fn get_hostname() -> String {
	if let Ok(content) = fs::read_to_string("/etc/hostname") {
		let name = content.trim().to_string();
		if name.is_empty() == false {
			return name;
		}
	}
	"不明".to_string()
}
