package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

//SubtitleのSRT/VTT/ASS解析と配置の特性テスト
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

	@Test
	public void VTTの位置指定が読める() {
		String vtt = "WEBVTT\n\n"
				+ "00:00:01.000 --> 00:00:03.000 line:0 position:20% size:60% align:left\n上左\n\n"
				+ "00:00:04.000 --> 00:00:06.000 line:90%,end position:80%,end align:right\n右下\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals(2, cue_list.size());
		assertEquals(0, cue_list.get(0).line_number);
		assertEquals(20.0, cue_list.get(0).position_percent);
		assertEquals(60.0, cue_list.get(0).size_percent);
		assertEquals("left", cue_list.get(0).align);
		assertEquals(90.0, cue_list.get(1).line_percent);
		assertEquals("end", cue_list.get(1).line_align);
		assertEquals("end", cue_list.get(1).position_align);
	}

	@Test
	public void VTTの色クラスが読める() {
		//VTTエディタ形式(STYLE無しで色名クラス)
		String vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n<c.cyan>シアン</c>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals("シアン", cue_list.get(0).text);
		assertEquals(0xFF00FFFF, cue_list.get(0).color_argb);
	}

	@Test
	public void VTTのSTYLEが読める() {
		String vtt = "WEBVTT\n\n"
				+ "STYLE\n::cue(.warn) { color: #ff8800; background-color: rgba(0,0,0,0.5); font-weight: bold; }\n\n"
				+ "00:00:01.000 --> 00:00:03.000\n<c.warn>注意</c>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals(1, cue_list.size());
		assertEquals(0xFFFF8800, cue_list.get(0).color_argb);
		assertEquals(0x80000000, cue_list.get(0).background_argb);
		assertTrue(cue_list.get(0).bold);
	}

	@Test
	public void VTTの装飾タグとルビが処理される() {
		String vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n<b>太字</b><i>斜体</i><u>下線</u> <ruby>漢字<rt>かんじ</rt></ruby>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals("太字斜体下線 漢字", cue_list.get(0).text);
		assertTrue(cue_list.get(0).bold);
		assertTrue(cue_list.get(0).italic);
		assertTrue(cue_list.get(0).underline);
	}

	@Test
	public void VTTの縦書き指定が読める() {
		String vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000 vertical:rl line:90%\n縦書き\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals("rl", cue_list.get(0).vertical);
		assertEquals(90.0, cue_list.get(0).line_percent);
	}

	@Test
	public void 同時字幕は全部が表示対象になる() {
		String vtt = "WEBVTT\n\n"
				+ "00:00:01.000 --> 00:00:05.000\n下\n\n"
				+ "00:00:02.000 --> 00:00:04.000 line:0\n<c.yellow>上</c>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_vtt(vtt);
		assertEquals(2, Subtitle.active_cue_list(cue_list, 3000).size());
		assertEquals(1, Subtitle.active_cue_list(cue_list, 4500).size());
	}

	@Test
	public void 配置は指定通りの場所になる() {
		//line:0 position:0% align:left は左上
		Subtitle.Cue cue = new Subtitle.Cue(0, 1000, "x");
		cue.line_number = 0;
		cue.position_percent = 0.0;
		cue.align = "left";
		int[] box = Subtitle.box_position(cue, 1920, 1080, 400, 80, 60, 0);
		assertEquals(0, box[0]);
		assertEquals(0, box[1]);
		//position:100% align:right は右端に箱の右端が合う
		cue.position_percent = 100.0;
		cue.align = "right";
		box = Subtitle.box_position(cue, 1920, 1080, 400, 80, 60, 0);
		assertEquals(1520, box[0]);
		//line:50%,center は縦中央
		cue.line_number = null;
		cue.line_percent = 50.0;
		cue.line_align = "center";
		box = Subtitle.box_position(cue, 1920, 1080, 400, 80, 60, 0);
		assertEquals(500, box[1]);
		//未指定は下部中央(下余白40px)
		Subtitle.Cue plain = new Subtitle.Cue(0, 1000, "x");
		box = Subtitle.box_position(plain, 1920, 1080, 400, 80, 60, 0);
		assertEquals(760, box[0]);
		assertEquals(960, box[1]);
	}

	@Test
	public void SRTのfont色とan指定が読める() {
		String srt = "1\n00:00:01,000 --> 00:00:03,000\n{\\an8}<font color=\"#ff0000\">上赤</font>\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_srt(srt);
		assertEquals("上赤", cue_list.get(0).text);
		assertEquals(0xFFFF0000, cue_list.get(0).color_argb);
		assertEquals(0.0, cue_list.get(0).line_percent);
		assertEquals("center", cue_list.get(0).align);
	}

	@Test
	public void ASSのスタイルと上書きが読める() {
		String ass = "[Script Info]\nPlayResX: 640\nPlayResY: 360\n\n"
				+ "[V4+ Styles]\n"
				+ "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
				+ "Style: Default,Arial,24,&H00FFFF00,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1\n"
				+ "Style: Top,Arial,24,&H0000FF00,&H000000FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2,0,8,10,10,10,1\n\n"
				+ "[Events]\n"
				+ "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
				+ "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,下シアン\n"
				+ "Dialogue: 0,0:00:04.00,0:00:06.00,Top,,0,0,0,,{\\pos(100,50)\\c&H0000FF&}上赤,カンマ入り\n";
		List<Subtitle.Cue> cue_list = Subtitle.parse_ass(ass);
		assertEquals(2, cue_list.size());
		//&H00FFFF00 はBGRでシアン
		assertEquals(0xFF00FFFF, cue_list.get(0).color_argb);
		assertEquals("center", cue_list.get(0).align);
		//pos(100,50)は640x360基準で横15.625%・縦13.88...%
		assertEquals(15.625, cue_list.get(1).position_percent);
		assertEquals(0xFFFF0000, cue_list.get(1).color_argb);
		assertTrue(cue_list.get(1).bold);
		assertEquals("上赤,カンマ入り", cue_list.get(1).text);
	}
}
