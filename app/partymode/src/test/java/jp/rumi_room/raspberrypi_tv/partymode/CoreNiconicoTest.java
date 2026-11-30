package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;

import org.junit.jupiter.api.Test;

//Coreのニコニコ動画ID抽出とURL正規化の特性テスト
public class CoreNiconicoTest {
	@Test
	public void watch_urlから動画idが取れる() {
		assertEquals("sm9", Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/watch/sm9")));
	}

	@Test
	public void nm番号の動画idが取れる() {
		assertEquals("nm12345678", Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/watch/nm12345678")));
	}

	@Test
	public void so番号の動画idが取れる() {
		assertEquals("so12345678", Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/watch/so12345678")));
	}

	@Test
	public void 数字のみの動画idが取れる() {
		assertEquals("12345678", Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/watch/12345678")));
	}

	@Test
	public void nico_msから動画idが取れる() {
		assertEquals("sm9", Core.get_niconico_video_id(URI.create("https://nico.ms/sm9")));
	}

	@Test
	public void watch以外のurlは動画idがnull() {
		assertNull(Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/")));
		assertNull(Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/mylist/12345")));
	}

	@Test
	public void idの形が違うものはnull() {
		assertNull(Core.get_niconico_video_id(URI.create("https://www.nicovideo.jp/watch/abc123")));
		assertNull(Core.get_niconico_video_id(URI.create("https://nico.ms/abc123")));
	}

	@Test
	public void watch_urlはそのままwatch形式() {
		assertEquals("https://www.nicovideo.jp/watch/sm9",
				Core.normalize_niconico_url(URI.create("https://www.nicovideo.jp/watch/sm9")).toString());
	}

	@Test
	public void nico_ms_urlはwatch形式にそろう() {
		assertEquals("https://www.nicovideo.jp/watch/sm9",
				Core.normalize_niconico_url(URI.create("https://nico.ms/sm9")).toString());
	}

	@Test
	public void sp_urlはwatch形式にそろう() {
		assertEquals("https://www.nicovideo.jp/watch/sm9",
				Core.normalize_niconico_url(URI.create("https://sp.nicovideo.jp/watch/sm9")).toString());
	}

	@Test
	public void www無しurlはwatch形式にそろう() {
		assertEquals("https://www.nicovideo.jp/watch/sm9",
				Core.normalize_niconico_url(URI.create("https://nicovideo.jp/watch/sm9")).toString());
	}

	@Test
	public void 動画idが取れないニコニコurlはそのまま返る() {
		URI url = URI.create("https://www.nicovideo.jp/");
		assertEquals(url, Core.normalize_niconico_url(url));
	}

	@Test
	public void ニコニコ以外のurlはnull() {
		assertNull(Core.normalize_niconico_url(URI.create("https://www.youtube.com/watch?v=dQw4w9WgXcQ")));
		assertNull(Core.normalize_niconico_url(URI.create("https://example.com/watch/sm9")));
	}
}
