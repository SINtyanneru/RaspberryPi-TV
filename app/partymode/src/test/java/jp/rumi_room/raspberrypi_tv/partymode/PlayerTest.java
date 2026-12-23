package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

//Playerのフレームレート表記パースと日本語字幕の自動選択の特性テスト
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

	private static Map<String, Object> subtitle_entry(int index, String language, String title, String codec) {
		Map<String, Object> entry = new HashMap<>();
		entry.put("INDEX", index);
		entry.put("LANGUAGE", language);
		entry.put("TITLE", title);
		entry.put("CODEC", codec);
		return entry;
	}

	@Test
	public void 日本語字幕が自動で選ばれる() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "eng", "English", "subrip"));
		list.add(subtitle_entry(1, "jpn", "", "ass"));
		list.add(subtitle_entry(2, "kor", "", "subrip"));
		assertEquals(1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 言語タグが無くても題名で日本語を拾う() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "", "English", "subrip"));
		list.add(subtitle_entry(1, "und", "日本語", "webvtt"));
		assertEquals(1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 強制字幕より通常の日本語を優先する() {
		List<Map<String, Object>> list = new ArrayList<>();
		Map<String, Object> forced = subtitle_entry(0, "jpn", "Japanese (forced)", "subrip");
		forced.put("FORCED", true);
		list.add(forced);
		list.add(subtitle_entry(1, "ja", "", "subrip"));
		assertEquals(1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 画像字幕の日本語は自動選択しない() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "jpn", "", "hdmv_pgs_subtitle"));
		list.add(subtitle_entry(1, "eng", "", "subrip"));
		assertEquals(-1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 外部字幕ファイルの日本語を優先する() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "jpn", "", "subrip"));
		Map<String, Object> external = subtitle_entry(1, "", "movie.ja.vtt", "webvtt");
		external.put("PATH", "/tmp/movie.ja.vtt");
		list.add(external);
		assertEquals(1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 外部字幕が1つだけならそれを選ぶ() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "eng", "English", "subrip"));
		Map<String, Object> external = subtitle_entry(1, "", "subtitles.vtt", "webvtt");
		external.put("PATH", "/tmp/subtitles.vtt");
		list.add(external);
		assertEquals(1, Player.pick_japanese_subtitle(list));
	}

	@Test
	public void 日本語が無ければ選ばない() {
		List<Map<String, Object>> list = new ArrayList<>();
		list.add(subtitle_entry(0, "eng", "English", "subrip"));
		list.add(subtitle_entry(1, "kor", "", "subrip"));
		assertEquals(-1, Player.pick_japanese_subtitle(list));
		assertEquals(-1, Player.pick_japanese_subtitle(new ArrayList<>()));
	}
}
