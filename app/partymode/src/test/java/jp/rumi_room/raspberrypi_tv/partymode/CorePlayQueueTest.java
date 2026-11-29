package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItemType;

//Coreのプレイキューの前後取得の特性テスト
public class CorePlayQueueTest {
	private PlayItem item1;
	private PlayItem item2;
	private PlayItem item3;

	private static PlayItem make_item(String title) {
		return new PlayItem(
				UUID.randomUUID(),
				LocalDateTime.now(),
				InetAddress.getLoopbackAddress(),
				URI.create("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
				Path.of("/tmp/video.mkv"),
				PlayItemType.YoutubeVideo,
				title,
				"author",
				null,
				false,
				false,
				0);
	}

	@BeforeEach
	public void setUp() {
		item1 = make_item("1");
		item2 = make_item("2");
		item3 = make_item("3");
		Core.get_play_queue().add(item1);
		Core.get_play_queue().add(item2);
		Core.get_play_queue().add(item3);
	}

	@AfterEach
	public void tearDown() {
		//追加した分を後ろから取り除いてキューを元に戻す
		for (int i = Core.get_play_queue().size() - 1; i >= 0; i--) {
			PlayItem item = Core.get_play_queue().get(i);
			if (item == item1 || item == item2 || item == item3) {
				Core.get_play_queue().remove(i);
			}
		}
	}

	@Test
	public void 次のアイテムが取れる() {
		Optional<PlayItem> next = Core.get_next_playitem(item1.get_id());
		assertTrue(next.isPresent());
		assertEquals(item2.get_id(), next.get().get_id());
	}

	@Test
	public void 末尾の次は空() {
		assertTrue(Core.get_next_playitem(item3.get_id()).isEmpty());
	}

	@Test
	public void 前のアイテムが取れる() {
		Optional<PlayItem> prev = Core.get_prev_playitem(item3.get_id());
		assertTrue(prev.isPresent());
		assertEquals(item2.get_id(), prev.get().get_id());
	}

	@Test
	public void 先頭の前は空() {
		assertTrue(Core.get_prev_playitem(item1.get_id()).isEmpty());
	}

	@Test
	public void 無いidの前後は空() {
		UUID unknown = UUID.randomUUID();
		assertTrue(Core.get_next_playitem(unknown).isEmpty());
		assertTrue(Core.get_prev_playitem(unknown).isEmpty());
	}

	@Test
	public void idからアイテムが取れる() {
		Optional<PlayItem> found = Core.get_playitem_from_id(item2.get_id());
		assertTrue(found.isPresent());
		assertEquals("2", found.get().get_title());
		assertTrue(Core.get_playitem_from_id(UUID.randomUUID()).isEmpty());
	}
}
