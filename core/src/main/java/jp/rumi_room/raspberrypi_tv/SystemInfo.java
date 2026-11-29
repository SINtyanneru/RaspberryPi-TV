package jp.rumi_room.raspberrypi_tv;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;

//自機のシステム情報(IPアドレスやバージョン等)を取得する
public class SystemInfo {
	//自機のローカルIP(サイトローカルのIPv4、有線・無線の実インターフェースを優先)
	public static String get_local_ip() {
		String fallback = null;
		try {
			Enumeration<NetworkInterface> interface_list = NetworkInterface.getNetworkInterfaces();
			while (interface_list.hasMoreElements()) {
				NetworkInterface ni = interface_list.nextElement();
				if (ni.isLoopback() || ni.isUp() == false) {
					continue;
				}
				Enumeration<InetAddress> address_list = ni.getInetAddresses();
				while (address_list.hasMoreElements()) {
					InetAddress address = address_list.nextElement();
					if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
						String name = ni.getName();
						if (name.startsWith("eth") || name.startsWith("en") || name.startsWith("wl")) {
							return address.getHostAddress();
						}
						if (fallback == null) {
							fallback = address.getHostAddress();
						}
					}
				}
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		if (fallback != null) {
			return fallback;
		}
		return "127.0.0.1";
	}

	//プロセスに--versionを付けて実行し、バージョン文字列を得る(取れなければ「不明」)
	public static String get_process_version(String path) {
		try {
			Process process = new ProcessBuilder(path, "--version").redirectErrorStream(true).start();
			String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			process.waitFor();
			if (out.isEmpty() == false) {
				return out;
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		return "不明";
	}

	//このビルドのGitコミットID(リポジトリはuser.dirの1つ上。アップデート処理と同じ前提)
	public static String get_git_commit() {
		try {
			Path repo_dir = Path.of(System.getProperty("user.dir"), "..").normalize();
			Git git = Git.open(repo_dir.toFile());
			try {
				ObjectId head = git.getRepository().resolve("HEAD");
				if (head != null) {
					return head.getName();
				}
			} finally {
				git.close();
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		return "不明";
	}

	//OSの表示名(/etc/os-releaseのPRETTY_NAME)
	public static String get_os_version() {
		try {
			for (String line : Files.readAllLines(Path.of("/etc/os-release"))) {
				if (line.startsWith("PRETTY_NAME=")) {
					String value = line.substring("PRETTY_NAME=".length()).trim();
					if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
						value = value.substring(1, value.length() - 1);
					}
					return value;
				}
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		return System.getProperty("os.name") + " " + System.getProperty("os.version");
	}

	//自機のMACアドレス(get_local_ipと同じインターフェースの選び方で、ハードウェアアドレスを返す)
	public static String get_local_mac() {
		String fallback = null;
		try {
			Enumeration<NetworkInterface> interface_list = NetworkInterface.getNetworkInterfaces();
			while (interface_list.hasMoreElements()) {
				NetworkInterface ni = interface_list.nextElement();
				if (ni.isLoopback() || ni.isUp() == false) {
					continue;
				}
				byte[] mac = ni.getHardwareAddress();
				if (mac == null) {
					continue;
				}
				boolean has_local = false;
				Enumeration<InetAddress> address_list = ni.getInetAddresses();
				while (address_list.hasMoreElements()) {
					InetAddress address = address_list.nextElement();
					if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
						has_local = true;
						break;
					}
				}
				if (has_local == false) {
					continue;
				}
				StringBuilder sb = new StringBuilder();
				for (int i = 0; i < mac.length; i++) {
					if (i > 0) {
						sb.append(':');
					}
					sb.append(String.format("%02X", mac[i]));
				}
				String name = ni.getName();
				if (name.startsWith("eth") || name.startsWith("en") || name.startsWith("wl")) {
					return sb.toString();
				}
				if (fallback == null) {
					fallback = sb.toString();
				}
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		if (fallback != null) {
			return fallback;
		}
		return "不明";
	}

	//ホスト名(/etc/hostname優先)
	public static String get_hostname() {
		try {
			String name = Files.readString(Path.of("/etc/hostname")).trim();
			if (name.isEmpty() == false) {
				return name;
			}
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (Exception e) {
			Main.logger.print_exception(e);
		}
		return "不明";
	}
}
