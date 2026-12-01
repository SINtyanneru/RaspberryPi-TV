package jp.rumi_room.raspberrypi_tv.partymode;

import java.util.ArrayList;
import java.util.List;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;

//再生用ffmpegのコマンドラインを組み立てる
public class FfmpegCommand {
	public static List<String> build(PlayItem pi, List<String> stream_url_list, long start_offset_ms, String hw_decoder, String audio_device) {
		List<String> command = new ArrayList<>();
		command.add("ffmpeg");
		if (start_offset_ms > 0) {
			//シーク時は入力側に-ssを付けて指定位置から読む
			command.add("-ss");
			command.add(String.valueOf(start_offset_ms / 1000.0));
		}
		if (pi.get_live()) {
			//ライブはストリームURLを直接読む(入力自体がリアルタイムなので-reは付けない)
			for (String input_url : stream_url_list) {
				command.add("-i");
				command.add(input_url);
			}
		} else {
			//入力を実時間で読む。-reを外してALSAの消費にペーシングを任せる案は
			//実機で映像だけが先へ進んでしまったため不採用(1.17.0で試して1.17.1で撤回)。
			//音声マスター時計は再生時計の補正(AudioSync)だけに留める
			command.add("-re");
			if (hw_decoder != null) {
				if (hw_decoder.equals("vaapi")) {
					//映像デコードをGPU(VAAPI)へ逃がす。フレームは通常メモリへ
					//降ろされてから既存のscale/padフィルタへ渡る
					command.add("-hwaccel");
					command.add("vaapi");
					command.add("-hwaccel_device");
					command.add("/dev/dri/renderD128");
				} else {
					//映像デコードをハードウェア(v4l2m2m)へ逃がす
					command.add("-c:v");
					command.add(hw_decoder);
				}
			}
			command.add("-i");
			command.add(pi.get_file_path().toString());
		}
		//映像
		command.add("-map");
		command.add("0:v:0");
		//処理が間に合わない時はフレームを落として音声の時計に追いつく(遅延が溜まらないように)
		command.add("-fps_mode");
		command.add("drop");
		command.add("-vf");
		//画面と縦横比が違う動画は引き伸ばさず、縮小して中央に配置する(余白は黒)
		command.add("scale=" + Main.screen_width + ":" + Main.screen_height + ":force_original_aspect_ratio=decrease,pad=" + Main.screen_width + ":" + Main.screen_height + ":(ow-iw)/2:(oh-ih)/2");
		command.add("-f");
		command.add("rawvideo");
		command.add("-pix_fmt");
		command.add("bgra");
		command.add("unix://" + Main.vide_fb);
		//音声(ALSAで直接HDMIへ。音量均一化はダウンロード時に済ませてある)
		//ライブで映像と音声が別URLの時は、音声は2番目の入力から取る
		command.add("-map");
		if (pi.get_live() && stream_url_list.size() >= 2) {
			command.add("1:a:0");
		} else {
			command.add("0:a:0");
		}
		command.add("-f");
		command.add("alsa");
		command.add(audio_device);
		return command;
	}
}
