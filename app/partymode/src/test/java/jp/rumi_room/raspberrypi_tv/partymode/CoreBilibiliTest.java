package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;

import org.junit.jupiter.api.Test;

//Coreのビリビリ動画ID抽出とURL正規化の特性テスト
public class CoreBilibiliTest {
	@Test
	public void BV番号の動画idが取れる() {
		assertEquals("BV1xx411c7mD", Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/video/BV1xx411c7mD")));
	}

	@Test
	public void av番号の動画idが取れる() {
		assertEquals("av170001", Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/video/av170001")));
	}

	@Test
	public void video以外のurlは動画idがnull() {
		assertNull(Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/")));
		assertNull(Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/v/popular/")));
	}

	@Test
	public void idの形が違うものはnull() {
		assertNull(Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/video/xyz123")));
	}

	@Test
	public void b23_tvからは動画idが取れない() {
		assertNull(Core.get_bilibili_video_id(URI.create("https://b23.tv/abcDEF1")));
	}

	@Test
	public void www_urlはそのままwww形式() {
		assertEquals("https://www.bilibili.com/video/BV1xx411c7mD",
				Core.normalize_bilibili_url(URI.create("https://www.bilibili.com/video/BV1xx411c7mD")).toString());
	}

	@Test
	public void m_bilibili_urlはwww形式にそろう() {
		assertEquals("https://www.bilibili.com/video/BV1xx411c7mD",
				Core.normalize_bilibili_url(URI.create("https://m.bilibili.com/video/BV1xx411c7mD")).toString());
	}

	@Test
	public void www無しurlはwww形式にそろう() {
		assertEquals("https://www.bilibili.com/video/BV1xx411c7mD",
				Core.normalize_bilibili_url(URI.create("https://bilibili.com/video/BV1xx411c7mD")).toString());
	}

	@Test
	public void 分p指定は保持される() {
		assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2",
				Core.normalize_bilibili_url(URI.create("https://www.bilibili.com/video/BV1xx411c7mD?p=2")).toString());
	}

	@Test
	public void 分p以外のクエリは落ちるがpは保持される() {
		assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=3",
				Core.normalize_bilibili_url(URI.create("https://www.bilibili.com/video/BV1xx411c7mD?spm_id_from=333.1007&p=3")).toString());
	}

	@Test
	public void b23_tvはそのまま返る() {
		URI url = URI.create("https://b23.tv/abcDEF1");
		assertEquals(url, Core.normalize_bilibili_url(url));
	}

	@Test
	public void 動画idが取れないビリビリurlはそのまま返る() {
		URI url = URI.create("https://www.bilibili.com/");
		assertEquals(url, Core.normalize_bilibili_url(url));
	}

	@Test
	public void 言語コード付きurlから動画idが取れる() {
		assertEquals("BV1NK4y1v7v7", Core.get_bilibili_video_id(URI.create("https://www.bilibili.com/ja/video/BV1NK4y1v7v7/")));
	}

	@Test
	public void 言語コード付きurlは言語コード無しの形式にそろう() {
		assertEquals("https://www.bilibili.com/video/BV1NK4y1v7v7",
				Core.normalize_bilibili_url(URI.create("https://www.bilibili.com/ja/video/BV1NK4y1v7v7/?spm_id_from=333.788.recommend_more_video.8")).toString());
	}

	@Test
	public void ビリビリ以外のurlはnull() {
		assertNull(Core.normalize_bilibili_url(URI.create("https://www.youtube.com/watch?v=dQw4w9WgXcQ")));
		assertNull(Core.normalize_bilibili_url(URI.create("https://example.com/video/BV1xx411c7mD")));
	}
}
