//設定ファイル(base_dir/config.txt)とVulkanデバイス列挙。
//設定ファイルはKEY=VALUE形式で、display・partymodeも同じファイルを読む。
//GPU_DEVICEにはVulkanのdeviceNameをそのまま書く。AUTO(または未設定)は
//自動選択(GPU優先、無ければソフトウェア実装)。

use std::ffi::{c_void, CString};
use std::io;
use std::path::{Path, PathBuf};

pub const GPU_AUTO: &str = "AUTO";

pub struct GpuDevice {
	pub name: String,
	pub device_type: i32,
}

impl GpuDevice {
	pub fn type_label(&self) -> &'static str {
		match self.device_type {
			1 => "内蔵GPU",
			2 => "独立GPU",
			3 => "仮想GPU",
			4 => "CPU",
			_ => "その他",
		}
	}
}

pub fn config_path(base_dir: &Path) -> PathBuf {
	base_dir.join("config.txt")
}

//設定ファイルから値を読む。無ければNone
pub fn read_value(base_dir: &Path, key: &str) -> Option<String> {
	let text = std::fs::read_to_string(config_path(base_dir)).ok()?;
	parse_value(&text, key)
}

fn parse_value(text: &str, key: &str) -> Option<String> {
	for line in text.lines() {
		if let Some((name, value)) = line.split_once('=') {
			if name.trim() == key {
				return Some(value.trim().to_string());
			}
		}
	}
	None
}

//設定ファイルへ値を書く。他のキーの行は残す
pub fn write_value(base_dir: &Path, key: &str, value: &str) -> io::Result<()> {
	let path = config_path(base_dir);
	let old_text = std::fs::read_to_string(&path).unwrap_or_default();
	let new_text = replace_value(&old_text, key, value);
	std::fs::create_dir_all(base_dir)?;
	std::fs::write(&path, new_text)
}

fn replace_value(text: &str, key: &str, value: &str) -> String {
	let mut line_list: Vec<String> = Vec::new();
	let mut replaced = false;
	for line in text.lines() {
		if line.trim().is_empty() {
			continue;
		}
		if let Some((name, _)) = line.split_once('=') {
			if name.trim() == key {
				line_list.push(format!("{}={}", key, value));
				replaced = true;
				continue;
			}
		}
		line_list.push(line.to_string());
	}
	if replaced == false {
		line_list.push(format!("{}={}", key, value));
	}
	let mut out = line_list.join("\n");
	out.push('\n');
	out
}

//選択中のGPU_DEVICE。未設定はAUTO
pub fn read_gpu_device(base_dir: &Path) -> String {
	match read_value(base_dir, "GPU_DEVICE") {
		Some(value) if value.is_empty() == false => value,
		_ => GPU_AUTO.to_string(),
	}
}

//Vulkan物理デバイスを列挙する。libvulkanが無い・初期化に失敗したら空
pub fn list_gpu_device() -> Vec<GpuDevice> {
	match list_gpu_device_inner() {
		Ok(device_list) => device_list,
		Err(e) => {
			eprintln!("GPU一覧の取得に失敗: {}", e);
			Vec::new()
		}
	}
}

type VkResult = i32;
type VkInstance = *mut c_void;
type VkPhysicalDevice = *mut c_void;

type FnCreateInstance = unsafe extern "C" fn(*const c_void, *const c_void, *mut VkInstance) -> VkResult;
type FnDestroyInstance = unsafe extern "C" fn(VkInstance, *const c_void);
type FnEnumeratePhysicalDevice = unsafe extern "C" fn(VkInstance, *mut u32, *mut VkPhysicalDevice) -> VkResult;
type FnGetPhysicalDeviceProperties = unsafe extern "C" fn(VkPhysicalDevice, *mut u8);

fn list_gpu_device_inner() -> io::Result<Vec<GpuDevice>> {
	unsafe {
		let lib_name = CString::new("libvulkan.so.1").unwrap();
		let lib = libc::dlopen(lib_name.as_ptr(), libc::RTLD_NOW);
		if lib.is_null() {
			return Err(io::Error::other("libvulkan.so.1を開けません"));
		}
		let result = list_gpu_device_with_lib(lib);
		libc::dlclose(lib);
		result
	}
}

unsafe fn symbol<T>(lib: *mut c_void, name: &str) -> io::Result<T> {
	let c_name = CString::new(name).unwrap();
	let ptr = libc::dlsym(lib, c_name.as_ptr());
	if ptr.is_null() {
		return Err(io::Error::other(format!("{}が見つかりません", name)));
	}
	Ok(std::mem::transmute_copy(&ptr))
}

unsafe fn list_gpu_device_with_lib(lib: *mut c_void) -> io::Result<Vec<GpuDevice>> {
	let vk_create_instance: FnCreateInstance = symbol(lib, "vkCreateInstance")?;
	let vk_destroy_instance: FnDestroyInstance = symbol(lib, "vkDestroyInstance")?;
	let vk_enumerate: FnEnumeratePhysicalDevice = symbol(lib, "vkEnumeratePhysicalDevices")?;
	let vk_get_properties: FnGetPhysicalDeviceProperties = symbol(lib, "vkGetPhysicalDeviceProperties")?;

	//VkApplicationInfo(48バイト): sType=0、apiVersion=VK_API_VERSION_1_1はオフセット44
	let app_name = CString::new("raspberrypi-tv-core").unwrap();
	let mut app_info = [0u8; 48];
	app_info[16..24].copy_from_slice(&(app_name.as_ptr() as usize).to_ne_bytes());
	app_info[44..48].copy_from_slice(&4198400u32.to_ne_bytes());
	//VkInstanceCreateInfo(64バイト): sType=1、pApplicationInfoはオフセット24
	let mut instance_info = [0u8; 64];
	instance_info[0..4].copy_from_slice(&1i32.to_ne_bytes());
	instance_info[24..32].copy_from_slice(&(app_info.as_ptr() as usize).to_ne_bytes());

	let mut instance: VkInstance = std::ptr::null_mut();
	if vk_create_instance(instance_info.as_ptr() as *const c_void, std::ptr::null(), &mut instance) != 0 {
		return Err(io::Error::other("vkCreateInstanceに失敗"));
	}
	let result = (|| -> io::Result<Vec<GpuDevice>> {
		let mut count: u32 = 0;
		if vk_enumerate(instance, &mut count, std::ptr::null_mut()) != 0 {
			return Err(io::Error::other("vkEnumeratePhysicalDevicesに失敗"));
		}
		let mut device_list: Vec<VkPhysicalDevice> = vec![std::ptr::null_mut(); count as usize];
		if count > 0 && vk_enumerate(instance, &mut count, device_list.as_mut_ptr()) != 0 {
			return Err(io::Error::other("vkEnumeratePhysicalDevicesに失敗"));
		}
		let mut gpu_list = Vec::new();
		for device in device_list {
			//VkPhysicalDeviceProperties(824バイト): deviceTypeはオフセット16、deviceNameは20から256バイト
			let mut prop = [0u8; 824];
			vk_get_properties(device, prop.as_mut_ptr());
			let device_type = i32::from_ne_bytes(prop[16..20].try_into().unwrap());
			let name_byte_list = &prop[20..276];
			let name_len = name_byte_list.iter().position(|b| *b == 0).unwrap_or(name_byte_list.len());
			let name = String::from_utf8_lossy(&name_byte_list[..name_len]).into_owned();
			gpu_list.push(GpuDevice { name, device_type });
		}
		Ok(gpu_list)
	})();
	vk_destroy_instance(instance, std::ptr::null());
	result
}

#[cfg(test)]
mod test {
	use super::*;

	#[test]
	fn 設定の読み書き() {
		let dir = std::env::temp_dir().join(format!("rtv-setting-test-{}", std::process::id()));
		let _ = std::fs::remove_dir_all(&dir);
		assert_eq!(read_gpu_device(&dir), GPU_AUTO);
		write_value(&dir, "GPU_DEVICE", "Intel(R) HD Graphics 4400 (HSW GT2)").unwrap();
		assert_eq!(read_gpu_device(&dir), "Intel(R) HD Graphics 4400 (HSW GT2)");
		//他のキーを残して上書きできる
		write_value(&dir, "OTHER", "1").unwrap();
		write_value(&dir, "GPU_DEVICE", GPU_AUTO).unwrap();
		assert_eq!(read_gpu_device(&dir), GPU_AUTO);
		assert_eq!(read_value(&dir, "OTHER").as_deref(), Some("1"));
		let _ = std::fs::remove_dir_all(&dir);
	}

	#[test]
	fn GPU一覧の列挙() {
		//Vulkanが無い環境では空でよい。列挙で落ちないことと、
		//取れた場合は名前が空でないことを確認する
		for device in list_gpu_device() {
			println!("GPU: {} ({})", device.name, device.type_label());
			assert!(device.name.is_empty() == false);
		}
	}

	#[test]
	fn 設定の解析() {
		assert_eq!(parse_value("GPU_DEVICE=llvmpipe (LLVM 19.1.7, 256 bits)\n", "GPU_DEVICE").as_deref(), Some("llvmpipe (LLVM 19.1.7, 256 bits)"));
		assert_eq!(parse_value("OTHER=1\n", "GPU_DEVICE"), None);
	}
}
