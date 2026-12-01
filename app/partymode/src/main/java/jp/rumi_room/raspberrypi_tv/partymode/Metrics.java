package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

//WebUIの「パフォーマンス」表示用に、システム指標を集める。
//CPU使用率は/proc/stat、メモリは/proc/meminfo、通信量は/proc/net/dev、
//ディスク容量はルートファイルシステム、読み書き量は/proc/diskstats、
//FPSはdisplayの同期スロットのフレーム累計から出す。使用率と通信量と
//読み書き量とFPSは前回サンプルとの差分で計算するため、このクラスは
//前回の値を保持する(1秒ごとにsampleを呼ぶ前提)
public class Metrics {
	private Map<String, long[]> prev_cpu_map = null;
	private long[] prev_net = null;
	private long[] prev_disk_io = null;
	private long prev_sample_ns = 0;
	private long prev_frame_count = -1;
	private long prev_frame_ns = 0;

	///proc/statの内容を、名前(cpu・cpu0・…)→[合計, アイドル]へ分解する
	static Map<String, long[]> parse_proc_stat(String content) {
		Map<String, long[]> result = new LinkedHashMap<>();
		for (String line : content.split("\n")) {
			String[] part_list = line.trim().split("\\s+");
			if (part_list.length < 5 || part_list[0].startsWith("cpu") == false) {
				continue;
			}
			long total = 0;
			for (int i = 1; i < part_list.length; i++) {
				total += Long.parseLong(part_list[i]);
			}
			//idle(4番目)とiowait(5番目)をアイドルとして数える
			long idle = Long.parseLong(part_list[4]);
			if (part_list.length > 5) {
				idle += Long.parseLong(part_list[5]);
			}
			result.put(part_list[0], new long[] { total, idle });
		}
		return result;
	}

	//前回と今回の[合計, アイドル]から使用率(%)を出す
	static double cpu_percent(long[] prev, long[] now) {
		long total_delta = now[0] - prev[0];
		long idle_delta = now[1] - prev[1];
		if (total_delta <= 0) {
			return 0;
		}
		return (total_delta - idle_delta) * 100.0 / total_delta;
	}

	///proc/meminfoの内容から[総量KB, 空き相当KB(MemAvailable)]を返す
	static long[] parse_meminfo(String content) {
		long total_kb = 0;
		long available_kb = 0;
		for (String line : content.split("\n")) {
			String[] part_list = line.trim().split("\\s+");
			if (part_list.length < 2) {
				continue;
			}
			if (part_list[0].equals("MemTotal:")) {
				total_kb = Long.parseLong(part_list[1]);
			}
			if (part_list[0].equals("MemAvailable:")) {
				available_kb = Long.parseLong(part_list[1]);
			}
		}
		return new long[] { total_kb, available_kb };
	}

	///proc/net/devの内容から、ループバックを除く全IF合計の[受信バイト, 送信バイト]を返す
	static long[] parse_net_dev(String content) {
		long rx = 0;
		long tx = 0;
		for (String line : content.split("\n")) {
			int colon = line.indexOf(':');
			if (colon < 0) {
				continue;
			}
			String iface = line.substring(0, colon).trim();
			if (iface.equals("lo") || iface.length() == 0) {
				continue;
			}
			String[] part_list = line.substring(colon + 1).trim().split("\\s+");
			if (part_list.length < 9) {
				continue;
			}
			rx += Long.parseLong(part_list[0]);
			tx += Long.parseLong(part_list[8]);
		}
		return new long[] { rx, tx };
	}

	///proc/diskstatsの内容から、ディスク全体(パーティションを除く)の
	//[読みバイト, 書きバイト]を返す。セクタ数は512バイト単位で数えられている
	static long[] parse_diskstats(String content) {
		long read_sector = 0;
		long write_sector = 0;
		for (String line : content.split("\n")) {
			String[] part_list = line.trim().split("\\s+");
			if (part_list.length < 10 || is_whole_disk(part_list[2]) == false) {
				continue;
			}
			read_sector += Long.parseLong(part_list[5]);
			write_sector += Long.parseLong(part_list[9]);
		}
		return new long[] { read_sector * 512, write_sector * 512 };
	}

	//パーティションやループデバイスを除いた、ディスク全体のデバイス名かどうか
	static boolean is_whole_disk(String name) {
		return name.matches("sd[a-z]+|hd[a-z]+|vd[a-z]+|xvd[a-z]+|nvme[0-9]+n[0-9]+|mmcblk[0-9]+");
	}

	//1回分の指標を集めて返す
	public Map<String, Object> sample() {
		Map<String, Object> result = new HashMap<>();
		long now_ns = System.nanoTime();

		//CPU
		try {
			Map<String, long[]> cpu_map = parse_proc_stat(Files.readString(Path.of("/proc/stat")));
			if (prev_cpu_map != null) {
				List<Double> core_list = new ArrayList<>();
				double total_percent = 0;
				for (Map.Entry<String, long[]> entry : cpu_map.entrySet()) {
					long[] prev = prev_cpu_map.get(entry.getKey());
					if (prev == null) {
						continue;
					}
					double percent = cpu_percent(prev, entry.getValue());
					if (entry.getKey().equals("cpu")) {
						total_percent = percent;
					} else {
						core_list.add(Math.round(percent * 10) / 10.0);
					}
				}
				result.put("cpu_total", Math.round(total_percent * 10) / 10.0);
				result.put("cpu_core_list", core_list);
			}
			prev_cpu_map = cpu_map;
		} catch (Exception ignored) {
		}

		//メモリ
		try {
			long[] mem = parse_meminfo(Files.readString(Path.of("/proc/meminfo")));
			if (mem[0] > 0) {
				long total_byte = mem[0] * 1024;
				long used_byte = (mem[0] - mem[1]) * 1024;
				Map<String, Object> memory = new HashMap<>();
				memory.put("percent", Math.round(used_byte * 1000.0 / total_byte) / 10.0);
				memory.put("total", total_byte);
				memory.put("used", used_byte);
				result.put("memory", memory);
			}
		} catch (Exception ignored) {
		}

		//ディスク(容量はルートファイルシステム、読み書き量は/proc/diskstats)
		try {
			File root = new File("/");
			long total_byte = root.getTotalSpace();
			long used_byte = total_byte - root.getUsableSpace();
			if (total_byte > 0) {
				Map<String, Object> disk = new HashMap<>();
				disk.put("percent", Math.round(used_byte * 1000.0 / total_byte) / 10.0);
				disk.put("total", total_byte);
				disk.put("used", used_byte);
				long[] disk_io = parse_diskstats(Files.readString(Path.of("/proc/diskstats")));
				if (prev_disk_io != null && prev_sample_ns > 0) {
					double sec = (now_ns - prev_sample_ns) / 1000000000.0;
					if (sec > 0) {
						disk.put("read_per_sec", Math.round((disk_io[0] - prev_disk_io[0]) / sec));
						disk.put("write_per_sec", Math.round((disk_io[1] - prev_disk_io[1]) / sec));
					}
				}
				prev_disk_io = disk_io;
				result.put("disk", disk);
			}
		} catch (Exception ignored) {
		}

		//ネットワーク通信量(バイト/秒)
		try {
			long[] net = parse_net_dev(Files.readString(Path.of("/proc/net/dev")));
			if (prev_net != null && prev_sample_ns > 0) {
				double sec = (now_ns - prev_sample_ns) / 1000000000.0;
				if (sec > 0) {
					Map<String, Object> network = new HashMap<>();
					network.put("rx_per_sec", Math.round((net[0] - prev_net[0]) / sec));
					network.put("tx_per_sec", Math.round((net[1] - prev_net[1]) / sec));
					result.put("network", network);
				}
			}
			prev_net = net;
		} catch (Exception ignored) {
		}

		//FPS(displayが表へ入れ替えたフレームの累計の差分)
		try {
			long[] display = SyncSlot.read("display");
			if (display != null && display.length > 2) {
				if (prev_frame_count >= 0 && prev_frame_ns > 0) {
					double sec = (now_ns - prev_frame_ns) / 1000000000.0;
					if (sec > 0) {
						result.put("fps", Math.round((display[2] - prev_frame_count) / sec * 10) / 10.0);
					}
				}
				prev_frame_count = display[2];
				prev_frame_ns = now_ns;
			}
		} catch (Exception ignored) {
		}

		prev_sample_ns = now_ns;
		return result;
	}
}
