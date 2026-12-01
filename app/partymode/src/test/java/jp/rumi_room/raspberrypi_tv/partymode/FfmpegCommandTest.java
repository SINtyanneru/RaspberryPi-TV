package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItemType;

//FfmpegCommandのコマンドライン組み立ての特性テスト
public class FfmpegCommandTest {
	@Test
	public void reは付かない() {
		//ペーシングは音声(ALSA)の消費に任せるので、-reでシステム時計に縛らない
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, null, "hdmi:CARD=vc4hdmi0,DEV=0");
		assertFalse(command_list.contains("-re"));
	}

	@Test
	public void 音声フィルタは付かない() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, null, "hdmi:CARD=vc4hdmi0,DEV=0");
		assertFalse(command_list.contains("-af"));
	}

	@Test
	public void vaapiならhwaccelが入る() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, "vaapi", "hdmi:CARD=vc4hdmi0,DEV=0");
		int index = command_list.indexOf("-hwaccel");
		assertTrue(index >= 0);
		assertEquals("vaapi", command_list.get(index + 1));
		assertEquals("-hwaccel_device", command_list.get(index + 2));
		assertEquals("/dev/dri/renderD128", command_list.get(index + 3));
		assertFalse(command_list.contains("-c:v"));
	}

	@Test
	public void v4l2m2mならc_vが入る() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, "h264_v4l2m2m", "hdmi:CARD=vc4hdmi0,DEV=0");
		int index = command_list.indexOf("-c:v");
		assertTrue(index >= 0);
		assertEquals("h264_v4l2m2m", command_list.get(index + 1));
		assertFalse(command_list.contains("-hwaccel"));
	}

	private static PlayItem make_item() {
		return new PlayItem(
				UUID.randomUUID(),
				LocalDateTime.now(),
				null,
				URI.create("https://example.com/watch?v=test"),
				Path.of("/tmp/test.mkv"),
				PlayItemType.YoutubeVideo,
				"title",
				"author",
				null,
				true,
				false,
				0);
	}
}
