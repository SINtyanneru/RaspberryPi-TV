package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

//Metricsの/proc解析と使用率計算の特性テスト
public class MetricsTest {
	@Test
	public void proc_statを分解できる() {
		String content = "cpu  100 0 100 800 200 0 0 0 0 0\n"
				+ "cpu0 50 0 50 400 100 0 0 0 0 0\n"
				+ "cpu1 50 0 50 400 100 0 0 0 0 0\n"
				+ "intr 12345\n";
		Map<String, long[]> map = Metrics.parse_proc_stat(content);
		assertEquals(3, map.size());
		//合計は全フィールドの和、アイドルはidle+iowait
		assertEquals(1200, map.get("cpu")[0]);
		assertEquals(1000, map.get("cpu")[1]);
		assertEquals(600, map.get("cpu0")[0]);
		assertEquals(500, map.get("cpu0")[1]);
	}

	@Test
	public void 使用率は差分から出す() {
		//合計が100増えてアイドルが75増えたら使用率は25%
		assertEquals(25.0, Metrics.cpu_percent(new long[] { 1000, 800 }, new long[] { 1100, 875 }), 0.001);
		//全部アイドルなら0%
		assertEquals(0.0, Metrics.cpu_percent(new long[] { 1000, 800 }, new long[] { 1100, 900 }), 0.001);
		//進んでいなければ0
		assertEquals(0.0, Metrics.cpu_percent(new long[] { 1000, 800 }, new long[] { 1000, 800 }), 0.001);
	}

	@Test
	public void meminfoを読める() {
		String content = "MemTotal:        8192000 kB\n"
				+ "MemFree:          100000 kB\n"
				+ "MemAvailable:    4096000 kB\n";
		long[] mem = Metrics.parse_meminfo(content);
		assertEquals(8192000, mem[0]);
		assertEquals(4096000, mem[1]);
	}

	@Test
	public void net_devはloを除いて合計する() {
		String content = "Inter-|   Receive                                                |  Transmit\n"
				+ " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n"
				+ "    lo: 1000 10 0 0 0 0 0 0 2000 20 0 0 0 0 0 0\n"
				+ "  eth0: 3000 30 0 0 0 0 0 0 4000 40 0 0 0 0 0 0\n"
				+ " wlan0: 5000 50 0 0 0 0 0 0 6000 60 0 0 0 0 0 0\n";
		long[] net = Metrics.parse_net_dev(content);
		assertEquals(8000, net[0]);
		assertEquals(10000, net[1]);
	}

	@Test
	public void 実機のprocからサンプルが取れる() {
		Metrics metrics = new Metrics();
		metrics.sample();
		Map<String, Object> result = metrics.sample();
		assertTrue(result.containsKey("memory"));
		assertTrue(result.containsKey("disk"));
	}
}
