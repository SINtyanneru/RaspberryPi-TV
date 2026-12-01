package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItemType;

//CacheDb(SQLiteのキャッシュ管理)のテスト
public class CacheDbTest {
	@TempDir
	Path temp_dir;

	private PlayItem make_item(String video_id, PlayItemType type, String url) throws Exception {
		return new PlayItem(
			UUID.randomUUID(),
			LocalDateTime.now(),
			InetAddress.getLoopbackAddress(),
			URI.create(url),
			temp_dir.resolve(video_id).resolve("video.mkv"),
			type,
			"タイトル",
			"作者",
			null,
			true,
			false,
			0
		);
	}

	@Test
	public void 初回は旧キャッシュを全クリアしてDBを作る() throws Exception {
		Path legacy = Files.createDirectories(temp_dir.resolve("oldvideo"));
		Files.writeString(legacy.resolve("video.mkv"), "dummy");
		CacheDb.init(temp_dir);
		assertTrue(Files.exists(temp_dir.resolve("cache.db")));
		assertTrue(Files.exists(legacy) == false);
	}

	@Test
	public void 二回目はクリアされない() throws Exception {
		CacheDb.init(temp_dir);
		Path marker = Files.writeString(temp_dir.resolve("marker.txt"), "x");
		CacheDb.init(temp_dir);
		assertTrue(Files.exists(marker));
	}

	@Test
	public void registとtouchで日時が記録される() throws Exception {
		CacheDb.init(temp_dir);
		PlayItem pi = make_item("abc123", PlayItemType.YoutubeVideo, "https://www.youtube.com/watch?v=abc123");
		CacheDb.regist(pi);
		CacheDb.Entry entry = CacheDb.get_entry("abc123");
		assertNotNull(entry);
		assertEquals("youtube", entry.type());
		assertEquals("https://www.youtube.com/watch?v=abc123", entry.url());
		assertTrue(entry.cached_at() > 0);
		assertEquals(entry.cached_at(), entry.last_used_at());

		//最終使用日だけを過去に戻してからtouchすると、最終使用日だけが今に戻る
		try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + temp_dir.resolve("cache.db").toAbsolutePath());
				Statement statement = connection.createStatement()) {
			statement.executeUpdate("UPDATE VIDEO_CACHE SET LAST_USED_AT = 1 WHERE ID = 'abc123'");
		}
		CacheDb.touch(pi);
		CacheDb.Entry touched = CacheDb.get_entry("abc123");
		assertNotNull(touched);
		assertEquals(entry.cached_at(), touched.cached_at());
		assertTrue(touched.last_used_at() > 1);
	}

	@Test
	public void 無いIDはnull() throws Exception {
		CacheDb.init(temp_dir);
		assertNull(CacheDb.get_entry("nothing"));
	}
}
