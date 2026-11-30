package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

//Playerのフレームレート表記パースの特性テスト
public class PlayerTest {
	@Test
	public void 分数のフレームレートを読める() {
		assertEquals(29.97, Player.parse_frame_rate("30000/1001"), 0.001);
		assertEquals(59.94, Player.parse_frame_rate("60000/1001"), 0.001);
	}

	@Test
	public void 整数のフレームレートを読める() {
		assertEquals(30.0, Player.parse_frame_rate("30/1"), 0.001);
		assertEquals(24.0, Player.parse_frame_rate("24"), 0.001);
	}

	@Test
	public void 読めなければ0() {
		assertEquals(0.0, Player.parse_frame_rate("0/0"), 0.001);
		assertEquals(0.0, Player.parse_frame_rate(""), 0.001);
	}
}
