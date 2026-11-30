package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

//SubtitleのSRT解析の特性テスト
public class SubtitleTest {
	@Test
	public void 基本的なキューが読める() {
		String srt = "1\n"
				+ "00:00:01,000 --> 00:00:02,500\n"
				+ "Hello\n"
				+ "\n"
				+ "2\n"
				+ "00:00:03,000 --> 00:00:04,000\n"
				+ "World\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(2, cue_list.size());
		assertEquals(1000, cue_list.get(0).start_ms);
		assertEquals(2500, cue_list.get(0).end_ms);
		assertEquals("Hello", cue_list.get(0).text);
		assertEquals(3000, cue_list.get(1).start_ms);
		assertEquals(4000, cue_list.get(1).end_ms);
		assertEquals("World", cue_list.get(1).text);
	}

	@Test
	public void 時分秒ミリ秒が変換される() {
		String srt = "1\n01:02:03,004 --> 02:03:04,005\nX\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(3723004, cue_list.get(0).start_ms);
		assertEquals(7384005, cue_list.get(0).end_ms);
	}

	@Test
	public void 複数行のテキストは改行でつながる() {
		String srt = "1\n00:00:01,000 --> 00:00:02,000\nLine1\nLine2\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals("Line1\nLine2", cue_list.get(0).text);
	}

	@Test
	public void タグは取り除かれる() {
		String srt = "1\n00:00:01,000 --> 00:00:02,000\n<i>Hello</i> <b>World</b>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals("Hello World", cue_list.get(0).text);
	}

	@Test
	public void crlfでも読める() {
		String srt = "1\r\n00:00:01,000 --> 00:00:02,000\r\nHello\r\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(1000, cue_list.get(0).start_ms);
		assertEquals("Hello", cue_list.get(0).text);
	}

	@Test
	public void 終了時刻の後ろの属性は無視される() {
		String srt = "1\n00:00:01,000 --> 00:00:02,500 X1:100 X2:200\nHello\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(2500, cue_list.get(0).end_ms);
	}

	@Test
	public void 壊れたブロックは読み飛ばされる() {
		String srt = "1\nxx:yy:zz,000 --> 00:00:02,000\nBroken\n\n"
				+ "2\n00:00:05,000 --> 00:00:06,000\nGood\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals("Good", cue_list.get(0).text);
	}

	@Test
	public void 空文字列は空リスト() {
		assertEquals(0, Subtitle.parse_srt("").size());
	}

	@Test
	public void 矢印のハイフンが長くても読める() {
		String srt = "1\n00:00:00 ------> 00:00:10\nこれは字幕\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(0, cue_list.get(0).start_ms);
		assertEquals(10000, cue_list.get(0).end_ms);
		assertEquals("これは字幕", cue_list.get(0).text);
	}

	@Test
	public void ミリ秒がなくても読める() {
		String srt = "1\n00:01:02 --> 00:01:05\nX\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(62000, cue_list.get(0).start_ms);
		assertEquals(65000, cue_list.get(0).end_ms);
	}

	@Test
	public void ミリ秒がドット区切りでも読める() {
		String srt = "1\n00:00:01.250 --> 00:00:02.5\nX\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals(1, cue_list.size());
		assertEquals(1250, cue_list.get(0).start_ms);
		assertEquals(2500, cue_list.get(0).end_ms);
	}
}
