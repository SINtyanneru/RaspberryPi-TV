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

//FfmpegCommandの音声遅延フィルタの特性テスト
public class FfmpegCommandTest {
	@Test
	public void 遅延フィルタは全チャンネルに同じ値を並べる() {
		assertEquals("adelay=80|80", FfmpegCommand.audio_delay_filter(80, 2));
	}

	@Test
	public void 遅延フィルタは1チャンネルなら値1つ() {
		assertEquals("adelay=80", FfmpegCommand.audio_delay_filter(80, 1));
	}

	@Test
	public void 遅延フィルタは6チャンネルにも並ぶ() {
		assertEquals("adelay=150|150|150|150|150|150", FfmpegCommand.audio_delay_filter(150, 6));
	}

	@Test
	public void 遅延ありなら音声出力の前にafが入る() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, null, "hdmi:CARD=vc4hdmi0,DEV=0", 80);
		int af_index = command_list.indexOf("-af");
		assertTrue(af_index >= 0);
		assertEquals("adelay=80|80", command_list.get(af_index + 1));
		assertEquals("-f", command_list.get(af_index + 2));
		assertEquals("alsa", command_list.get(af_index + 3));
	}

	@Test
	public void 負の遅延は先頭を切り取るフィルタになる() {
		assertEquals("atrim=start=0.04,asetpts=PTS-STARTPTS", FfmpegCommand.audio_delay_filter(-40, 2));
	}

	@Test
	public void 負の遅延でも音声出力の前にafが入る() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, null, "hdmi:CARD=vc4hdmi0,DEV=0", -40);
		int af_index = command_list.indexOf("-af");
		assertTrue(af_index >= 0);
		assertEquals("atrim=start=0.04,asetpts=PTS-STARTPTS", command_list.get(af_index + 1));
	}

	@Test
	public void 遅延ゼロならafは付かない() {
		List<String> command_list = FfmpegCommand.build(make_item(), new ArrayList<>(), 0, null, "hdmi:CARD=vc4hdmi0,DEV=0", 0);
		assertFalse(command_list.contains("-af"));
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
