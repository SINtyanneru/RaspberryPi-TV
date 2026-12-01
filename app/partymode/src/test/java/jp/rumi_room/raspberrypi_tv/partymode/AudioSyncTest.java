package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

//AudioSyncのパーサーと推定・補正の特性テスト
public class AudioSyncTest {
	private static final String STATUS_TEXT = """
			state : RUNNING
			owner_pid   : 1234
			trigger_time: 12345.678901234
			tstamp      : 0.000000000
			delay       : 4096
			avail       : 20480
			avail_max   : 20480
			-----
			hw_ptr      : 96000
			appl_ptr    : 100096
			""";

	private static final String HW_PARAMS_TEXT = """
			access: RW_INTERLEAVED
			format: S16_LE
			subformat: STD
			channels: 2
			rate: 48000 (48000/1)
			exact rate: 48000 (48000/1)
			msbits: 16
			buffer_size: 24576
			period_size: 4096
			""";

	@Test
	public void statusからstateとhw_ptrが取れる() {
		assertEquals("RUNNING", AudioSync.parse_state(STATUS_TEXT));
		assertEquals(96000, AudioSync.parse_hw_ptr(STATUS_TEXT));
	}

	@Test
	public void statusに項目が無ければ取れない() {
		assertNull(AudioSync.parse_state("delay : 0\n"));
		assertEquals(-1, AudioSync.parse_hw_ptr("delay : 0\n"));
	}

	@Test
	public void hw_paramsからレートが取れる() {
		assertEquals(48000, AudioSync.parse_rate(HW_PARAMS_TEXT));
		assertEquals(-1, AudioSync.parse_rate("closed\n"));
	}

	@Test
	public void 推定位置はhw_ptrの進みで進む() {
		AudioSync sync = new AudioSync();
		sync.reset_stream(1000);
		assertEquals(1000, sync.estimate(0, 48000));
		assertEquals(2000, sync.estimate(48000, 48000));
		assertEquals(2500, sync.estimate(72000, 48000));
	}

	@Test
	public void hw_ptrが作り直されたら最後の推定位置から続く() {
		AudioSync sync = new AudioSync();
		sync.reset_stream(0);
		assertEquals(1000, sync.estimate(48000, 48000));
		//XRUN復帰などでhw_ptrが0近くへ戻ったら、1000msの続きから数え直す
		assertEquals(1000, sync.estimate(0, 48000));
		assertEquals(1500, sync.estimate(24000, 48000));
	}

	@Test
	public void 補正量はハードなら全量で小さいズレは少しずつ() {
		assertEquals(500, AudioSync.correction(500, true));
		assertEquals(-500, AudioSync.correction(-500, false));
		assertEquals(10, AudioSync.correction(100, false));
		assertEquals(-10, AudioSync.correction(-100, false));
		assertEquals(5, AudioSync.correction(20, false));
		assertEquals(1, AudioSync.correction(3, false));
		assertEquals(-1, AudioSync.correction(-3, false));
		assertEquals(0, AudioSync.correction(0, false));
	}
}
