package jp.rumi_room.raspberrypi_tv.partymode;

import java.util.ArrayList;
import java.util.List;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;

//再生用ffmpegのコマンドラインを組み立てる
public class FfmpegCommand {
	//音声遅延のフィルタ文字列を作る。
	//正の値: adelayで遅らせる。adelayは遅延量がチャンネル別指定で、
	//単一値だけだと第1チャンネルしか遅れず残りのチャンネルがずれてしまうため、
	//全チャンネルに同じ値を並べる
	//負の値: 音声を先に出す。adelayでは前に出せないので、先頭を切り取って
	//タイムスタンプを詰め直す(atrim+asetpts)
	static String audio_delay_filter(int delay_ms, int channel_count) {
		if (delay_ms < 0) {
			return "atrim=start=" + (-delay_ms / 1000.0) + ",asetpts=PTS-STARTPTS";
		}
		StringBuilder builder = new StringBuilder("adelay=");
		for (int i = 0; i < channel_count; i++) {
			if (i > 0) {
				builder.append("|");
			}
			builder.append(delay_ms);
		}
		return builder.toString();
	}

	public static List<String> build(PlayItem pi, List<String> stream_url_list, long start_offset_ms, String hw_decoder, String audio_device, int audio_delay_ms) {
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
		if (audio_delay_ms != 0) {
			//映像側の遅れに合わせて音声をずらす(正で遅らせる・負で先に出す)。
			//チャンネル数はステレオ前提で2(モノラルでは先頭の値だけが使われるので無害)
			command.add("-af");
			command.add(audio_delay_filter(audio_delay_ms, 2));
		}
		command.add("-f");
		command.add("alsa");
		command.add(audio_device);
		return command;
	}
}
