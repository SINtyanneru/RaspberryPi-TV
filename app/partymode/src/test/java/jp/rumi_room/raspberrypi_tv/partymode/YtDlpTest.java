package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import jp.rumi_room.raspberrypi_tv.partymode.Tool.YtDlp;

//YtDlpのダウンロード用フォーマットのテスト
public class YtDlpTest {
	@Test
	public void ダウンロードは30fpsまでを優先する() {
		String format = YtDlp.download_format();
		//30fps以下を優先する候補が先頭にある
		assertTrue(format.startsWith("bv*[vcodec^=avc1][height<=1080][fps<=?30]+ba*/"));
		//30fps版が無い動画向けに、無制限の候補も最後に残っている
		assertTrue(format.endsWith("bv*+ba*"));
	}
}
