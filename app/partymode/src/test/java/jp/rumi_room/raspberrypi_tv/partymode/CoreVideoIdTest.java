package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;

import org.junit.jupiter.api.Test;

//CoreのYouTube動画ID抽出とURL正規化の特性テスト
public class CoreVideoIdTest {
	@Test
	public void watch_urlから動画idが取れる() {
		assertEquals("dQw4w9WgXcQ", Core.get_video_id(URI.create("https://www.youtube.com/watch?v=dQw4w9WgXcQ")));
	}

	@Test
	public void watch_urlの追加パラメータがあっても動画idが取れる() {
		assertEquals("abc123_-X", Core.get_video_id(URI.create("https://www.youtube.com/watch?t=42&v=abc123_-X&list=PL1")));
	}

	@Test
	public void shorts_urlから動画idが取れる() {
		assertEquals("shortsId001", Core.get_video_id(URI.create("https://www.youtube.com/shorts/shortsId001")));
	}

	@Test
	public void live_urlから動画idが取れる() {
		assertEquals("liveId00001", Core.get_video_id(URI.create("https://www.youtube.com/live/liveId00001")));
	}

	@Test
	public void embed_urlから動画idが取れる() {
		assertEquals("embedId0001", Core.get_video_id(URI.create("https://www.youtube.com/embed/embedId0001")));
	}

	@Test
	public void 動画idが無いurlはnull() {
		assertNull(Core.get_video_id(URI.create("https://www.youtube.com/")));
		assertNull(Core.get_video_id(URI.create("https://www.youtube.com/feed/subscriptions")));
	}

	@Test
	public void shorts_urlはwatch形式にそろう() {
		assertEquals("https://www.youtube.com/watch?v=shortsId001",
				Core.normalize_youtube_url(URI.create("https://www.youtube.com/shorts/shortsId001")).toString());
	}

	@Test
	public void youtu_be_urlはwatch形式にそろう() {
		assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ",
				Core.normalize_youtube_url(URI.create("https://youtu.be/dQw4w9WgXcQ")).toString());
	}

	@Test
	public void youtu_be_urlのクエリ付きでもwatch形式にそろう() {
		assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ",
				Core.normalize_youtube_url(URI.create("https://youtu.be/dQw4w9WgXcQ?t=42")).toString());
	}

	@Test
	public void mobile_urlはwatch形式にそろう() {
		assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ",
				Core.normalize_youtube_url(URI.create("https://m.youtube.com/watch?v=dQw4w9WgXcQ")).toString());
	}

	@Test
	public void music_urlはwatch形式にそろう() {
		assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ",
				Core.normalize_youtube_url(URI.create("https://music.youtube.com/watch?v=dQw4w9WgXcQ")).toString());
	}

	@Test
	public void 動画idが取れないyoutube_urlはそのまま返る() {
		URI url = URI.create("https://www.youtube.com/");
		assertEquals(url, Core.normalize_youtube_url(url));
	}

	@Test
	public void youtube以外のurlはnull() {
		assertNull(Core.normalize_youtube_url(URI.create("https://example.com/watch?v=dQw4w9WgXcQ")));
		assertNull(Core.normalize_youtube_url(URI.create("https://vimeo.com/12345")));
	}
}
