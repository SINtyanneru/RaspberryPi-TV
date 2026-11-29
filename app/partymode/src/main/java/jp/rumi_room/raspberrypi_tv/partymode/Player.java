package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jp.rumi_room.raspberrypi_tv.partymode.Tool.TestPattern;
import jp.rumi_room.raspberrypi_tv.partymode.Tool.YtDlp;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayerRequest;

public class Player {
	private static LinkedBlockingDeque<UUID> play_wait_queue = new LinkedBlockingDeque<>(100);

	//再生位置の変化の通知先(SSE配信用)
	public interface PositionListener {
		void on_update();
	}

	private static List<PositionListener> position_listener_list = new CopyOnWriteArrayList<>();

	private static AtomicReference<UUID> playing_id = new AtomicReference<>(null);
	private static AtomicLong play_position_ms = new AtomicLong(0);
	private static AtomicLong play_duration_ms = new AtomicLong(0);
	private static AtomicReference<Process> playing_process = new AtomicReference<>(null);
	private static AtomicLong seek_request_ms = new AtomicLong(-1);
	//次に再生するアイテムの指定(次へ・前へ・再生中のアイテムが削除された時に使う)
	private static AtomicReference<UUID> jump_target_id = new AtomicReference<>(null);
	private static AtomicBoolean paused = new AtomicBoolean(false);
	//スキャン(早送り・巻き戻し)の倍率。0=通常再生、正=早送り、負=巻き戻し、絶対値が倍率(2/4/8)
	private static AtomicInteger scan_rate = new AtomicInteger(0);
	private static AtomicReference<PlayerRequest> player_request = new AtomicReference<>(PlayerRequest.None);

	private final static ObjectMapper OM = new ObjectMapper();

	//音声の出力先(ALSAのHDMIデバイス。動画再生とテストトーンで共用)
	//PipeWire経由ではvc4のHDMIから音が出なかったため、ffmpegから直接ALSAへ出す
	private final static String AUDIO_DEVICE = detect_audio_device();

	//音声を遅らせる量(ms)。映像はデコード・変換とフレームバッファー経由の分だけ
	//遅れて出るので、音声が先に出てしまう。その分だけ音声を遅らせて合わせる。
	//遅れ方はマシンやテレビで違うので固定値にはせず、WebUIから調整して保存する
	private static AtomicInteger audio_delay_ms = new AtomicInteger(load_audio_delay_ms());

	//保存済みの音声遅延を読む(無ければ既定値80ms)
	private static int load_audio_delay_ms() {
		try {
			int value = Integer.parseInt(Files.readString(Main.base_dir.resolve("audio_delay_ms.txt")).trim());
			if (value < 0) {
				return 0;
			}
			if (value > 2000) {
				return 2000;
			}
			return value;
		} catch (Exception e) {
			return 80;
		}
	}

	public static int get_audio_delay_ms() {
		return audio_delay_ms.get();
	}

	//音声の遅延を変更する(保存して、再生中なら現在位置から再生し直して即反映する)
	public static void set_audio_delay_ms(int value) {
		if (value < 0) {
			value = 0;
		}
		if (value > 2000) {
			value = 2000;
		}
		audio_delay_ms.set(value);
		try {
			Files.writeString(Main.base_dir.resolve("audio_delay_ms.txt"), String.valueOf(value));
		} catch (Exception e) {
			//保存できなくても今回の変更は反映する
		}
		if (playing_id.get() != null && playing_process.get() != null) {
			seek_internal(play_position_ms.get());
		}
	}

	//音声の出力先。HDMIのALSAカード名はマシンによって違う(Piはvc4hdmi0、IntelはHDMI等)ので、/proc/asound/cardsから探す
	private static String detect_audio_device() {
		try {
			String hdmi_id = null;
			for (String line : Files.readAllLines(Path.of("/proc/asound/cards"))) {
				//行の形: " 1 [HDMI           ]: HDA-Intel - HDA Intel HDMI"
				int open = line.indexOf('[');
				int close = line.indexOf(']');
				if (open < 0 || close < 0) {
					continue;
				}
				String id = line.substring(open + 1, close).trim();
				if (id.startsWith("vc4hdmi")) {
					//PiのHDMIが最優先
					return "hdmi:CARD=" + id + ",DEV=0";
				}
				if (hdmi_id == null && (id.contains("HDMI") || line.substring(close + 1).contains("HDMI"))) {
					hdmi_id = id;
				}
			}
			if (hdmi_id != null) {
				return "hdmi:CARD=" + hdmi_id + ",DEV=0";
			}
		} catch (Exception ex) {
			//読めなかったら従来のPi向けに倒す
		}
		return "hdmi:CARD=vc4hdmi0,DEV=0";
	}
	//テストパターンのテストトーン用ffmpegプロセス
	private static AtomicReference<Process> tone_process = new AtomicReference<>(null);
	//再生中アイテムの字幕ストリーム一覧と、選択中の字幕(-1は無し)
	private static AtomicReference<List<Map<String, Object>>> subtitle_list = new AtomicReference<>(new ArrayList<>());
	private static AtomicInteger subtitle_selected = new AtomicInteger(-1);

	public static boolean is_pause() {
		return paused.get();
	}

	//待機中のテストパターン表示
	private static AtomicBoolean pattern_running = new AtomicBoolean(false);
	private static Thread pattern_thread = null;

	//何も再生していない間、RCK-2テストパターンを映像フレームバッファへ流し続ける
	private static void start_pattern() {
		if (Main.vide_fb == null) {
			return;
		}
		if (pattern_thread != null && pattern_thread.isAlive()) {
			return;
		}
		pattern_running.set(true);
		pattern_thread = new Thread(new Runnable() {
			@Override
			public void run() {
				run_pattern();
			}
		});
		pattern_thread.start();
	}

	private static void stop_pattern() {
		pattern_running.set(false);
		Thread thread = pattern_thread;
		if (thread != null) {
			try {
				thread.join(1000);
			} catch (InterruptedException e) {
			}
			pattern_thread = null;
		}
	}

	private static void run_pattern() {
		try {
			int width = Main.screen_width;
			int height = Main.screen_height;
			int[] pixel_list = new int[width * height];
			ByteBuffer frame = ByteBuffer.allocateDirect(width * height * 4);
			frame.order(ByteOrder.nativeOrder());
			IntBuffer frame_int = frame.asIntBuffer();
			SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(Main.vide_fb));
			try {
				long start_ms = System.currentTimeMillis();
				while (pattern_running.get()) {
					long frame_start_ms = System.currentTimeMillis();
					double t = (frame_start_ms - start_ms) / 1000.0;
					TestPattern.draw(pixel_list, width, height, t);
					frame_int.position(0);
					frame_int.put(pixel_list);
					frame.position(0);
					while (frame.hasRemaining()) {
						channel.write(frame);
					}
					//30fps目安(描画にかかった時間は差し引く)
					long sleep_ms = 33 - (System.currentTimeMillis() - frame_start_ms);
					if (sleep_ms > 0) {
						try {
							Thread.sleep(sleep_ms);
						} catch (InterruptedException e) {
							return;
						}
					}
				}
			} finally {
				channel.close();
			}
		} catch (Exception ex) {
		}
	}

	//再生中のffmpegを終了させる(SIGKILLなので、止まっているプロセスでも即座に落ちる)
	//出力先はソケットとPulseAudioで、終了処理で書くべきトレーラ等が無いためKILLで問題ない
	private static void kill_playing() {
		Process process = playing_process.get();
		if (process == null) {
			return;
		}
		process.destroyForcibly();
	}

	//再生中がライブかどうか
	private static boolean is_playing_live() {
		UUID id = playing_id.get();
		if (id == null) {
			return false;
		}
		Optional<PlayItem> item = Core.get_playitem_from_id(id);
		if (item.isEmpty()) {
			return false;
		}
		return item.get().get_live();
	}

	//指定位置へシークする(スキャンは解除される)
	public static void seek(long position_ms) {
		//ライブはシークできない
		if (is_playing_live()) {
			return;
		}
		scan_rate.set(0);
		seek_internal(position_ms);
	}

	//指定位置へシークする(再生中のffmpegを落として、次ループで-ss付きで起動し直す)
	private static void seek_internal(long position_ms) {
		if (playing_id.get() == null || playing_process.get() == null) {
			return;
		}
		if (position_ms < 0) {
			position_ms = 0;
		}
		seek_request_ms.set(position_ms);;
		kill_playing();
	}

	//早送りスキャン(押すたびにx2→x4→x8→x2と切り替わる。再生ボタンで通常再生に戻る)
	public static void fast_forward() {
		if (playing_id.get() == null) {
			return;
		}
		//ライブはスキャンできない
		if (is_playing_live()) {
			return;
		}
		int rate = scan_rate.get();
		if (rate == 2) {
			scan_rate.set(4);
		} else if (rate == 4) {
			scan_rate.set(8);
		} else {
			scan_rate.set(2);
		}
	}

	//巻き戻しスキャン(押すたびにx2→x4→x8→x2と切り替わる。再生ボタンで通常再生に戻る)
	public static void rewind() {
		if (playing_id.get() == null) {
			return;
		}
		//ライブはスキャンできない
		if (is_playing_live()) {
			return;
		}
		int rate = scan_rate.get();
		if (rate == -2) {
			scan_rate.set(-4);
		} else if (rate == -4) {
			scan_rate.set(-8);
		} else {
			scan_rate.set(-2);
		}
	}

	//一時停止する(ffmpegへSIGSTOPを送る。映像も音声も同じプロセスなので同期は崩れない)
	public static void pause() {
		scan_rate.set(0);
		Process process = playing_process.get();
		if (process == null || paused.get()) return;

		try {
			new ProcessBuilder("kill", "-STOP", String.valueOf(process.pid())).start().waitFor();
			paused.set(true);;
			notify_position();
		} catch (Exception ex) {
		}
	}

	//再生を再開する(SIGCONT)
	public static void play() {
		//スキャン中なら通常再生に戻る
		scan_rate.set(0);
		Process process = playing_process.get();
		if (process == null) {
			//何も再生していない時は、テストパターンのテストトーンを出す/止める
			if (playing_id.get() == null) {
				toggle_tone();
			}
			return;
		}
		if (paused.get() == false) return;

		try {
			new ProcessBuilder("kill", "-CONT", String.valueOf(process.pid())).start().waitFor();
			paused.set(false);
			notify_position();
		} catch (Exception ex) {
		}
	}

	//テストトーン(左500Hz・右600Hzのサイン波、振幅0.5)を出す/止める
	private static void toggle_tone() {
		Process process = tone_process.get();
		if (process != null && process.isAlive()) {
			stop_tone();
			return;
		}
		try {
			List<String> command = new ArrayList<>();
			command.add("ffmpeg");
			command.add("-f");
			command.add("lavfi");
			command.add("-i");
			command.add("sine=frequency=500");
			command.add("-f");
			command.add("lavfi");
			command.add("-i");
			command.add("sine=frequency=600");
			command.add("-filter_complex");
			command.add("[0:a][1:a]amerge=inputs=2,volume=0.5[a]");
			command.add("-map");
			command.add("[a]");
			command.add("-f");
			command.add("alsa");
			command.add(AUDIO_DEVICE);
			Process tone = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.appendTo(Main.cache_dir.resolve("ffmpeg.log").toFile())).start();
			tone_process.set(tone);
		} catch (Exception ex) {
		}
	}

	private static void stop_tone() {
		Process process = tone_process.getAndSet(null);
		if (process != null) {
			process.destroyForcibly();
		}
	}

	//停止する(再生中を落とし、待ちキューも空にする)
	public static void stop() {
		scan_rate.set(0);
		stop_tone();
		player_request.set(PlayerRequest.Stop);
		jump_target_id.set(null);
		play_wait_queue.clear();
		kill_playing();
	}

	//次の動画へ進む(再生中のIDからキュー上の次を探し、無ければ何もしない)
	public static void next() {
		scan_rate.set(0);
		UUID id = playing_id.get();
		if (id == null) return;

		Optional<PlayItem> next = Core.get_next_playitem(id);
		if (next.isEmpty()) return;

		jump_target_id.set(next.get().get_id());
		kill_playing();
	}

	//前の動画へ戻る(再生中のIDからキュー上の前を探し、無ければ先頭から再生し直す)
	public static void prev() {
		scan_rate.set(0);
		UUID id = playing_id.get();
		if (id == null) return;

		Optional<PlayItem> prev = Core.get_prev_playitem(id);
		if (prev.isEmpty()) {
			seek(0);
			return;
		}
		jump_target_id.set(prev.get().get_id());
		kill_playing();
	}

	//指定したアイテムへ再生を移す(再生中のアイテムが削除された時など)
	public static void jump_to(UUID id) {
		scan_rate.set(0);
		jump_target_id.set(id);
		kill_playing();
	}

	public static void add_position_listener(PositionListener listener) {
		position_listener_list.add(listener);
	}

	public static void remove_position_listener(PositionListener listener) {
		position_listener_list.remove(listener);
	}

	//再生中の動画のIDを返す(再生していなければnull)
	public static UUID get_playing_id() {
		return playing_id.get();
	}

	//再生中アイテムの字幕ストリーム一覧を返す
	public static List<Map<String, Object>> get_subtitle_list() {
		return subtitle_list.get();
	}

	//選択中の字幕の番号を返す(無しは-1)
	public static int get_subtitle_selected() {
		return subtitle_selected.get();
	}

	//字幕を選ぶ(-1で無し)。選んだ字幕はSRTへ変換して読み込む
	public static void set_subtitle(int index) {
		UUID id = playing_id.get();
		if (id == null) return;

		if (index < 0) {
			subtitle_selected.set(-1);
			Subtitle.clear_cue();
			notify_position();
			return;
		}
		if (index >= subtitle_list.get().size()) return;

		Optional<PlayItem> item = Core.get_playitem_from_id(id);
		if (item.isEmpty()) return;
		PlayItem pi = item.get();

		//ライブは字幕を扱わない
		if (pi.get_live()) return;

		try {
			Path srt_path = pi.get_file_path().getParent().resolve("subtitle-" + index + ".srt");
			if (Files.exists(srt_path) == false) {
				Process process = new ProcessBuilder("ffmpeg", "-y", "-v", "error", "-i", pi.get_file_path().toString(), "-map", "0:s:" + index, "-c:s", "srt", srt_path.toString()).start();
				if (process.waitFor() != 0) {
					return;
				}
			}
			//変換している間に別の動画へ移っていたら適用しない
			if (id.equals(playing_id.get()) == false) return;
			Subtitle.set_cue_list(Subtitle.parse_srt(Files.readString(srt_path)));
			subtitle_selected.set(index);
		} catch (Exception ex) {
			return;
		}
		notify_position();
	}

	//再生を始めるアイテムの字幕ストリームを調べる
	private static void load_subtitles(PlayItem pi) {
		subtitle_list.set(new ArrayList<>());
		subtitle_selected.set(-1);
		Subtitle.clear_cue();
		//ライブは字幕を扱わない
		if (pi.get_live()) {
			notify_position();
			return;
		}
		try {
			Process process = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "s", "-show_streams", "-of", "json", pi.get_file_path().toString()).start();
			String json = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			process.waitFor();
			JsonNode streams = OM.readTree(json).get("streams");
			List<Map<String, Object>> list = new ArrayList<>();
			if (streams != null) {
				for (JsonNode stream : streams) {
					Map<String, Object> entry = new HashMap<>();
					entry.put("INDEX", list.size());
					entry.put("LANGUAGE", stream.path("tags").path("language").asText(""));
					entry.put("TITLE", stream.path("tags").path("title").asText(""));
					entry.put("CODEC", stream.path("codec_name").asText(""));
					list.add(entry);
				}
			}
			subtitle_list.set(list);
		} catch (Exception ex) {
		}
		notify_position();
	}

	public static long get_position_ms() {
		return play_position_ms.get();
	}

	public static long get_duration_ms() {
		return play_duration_ms.get();
	}

	private static void notify_position() {
		for (PositionListener listener : position_listener_list) {
			try {
				listener.on_update();
			} catch (Exception ignored) {
			}
		}
	}

	//ファイルの長さを取得する(取得できなければ0)
	private static long probe_duration_ms(PlayItem pi) {
		//ライブは長さが無い
		if (pi.get_live()) {
			return 0;
		}
		try {
			Process process = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", pi.get_file_path().toString()).start();
			BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
			String line = reader.readLine();
			process.waitFor();
			if (line != null) {
				return (long)(Double.parseDouble(line.trim()) * 1000);
			}
		} catch (Exception ex) {
		}
		return 0;
	}

	//ハードウェアデコード(v4l2m2m)が使えるか判定し、使うデコーダ名を返す。
	//コーデックに対応するv4l2m2mデコーダがあり、かつ先頭30フレームを実際に
	//デコードできたら使う。ラッパーだけあって実ハードが無いコーデックは、
	//試しデコードで弾かれてソフトウェアデコードのままになる。
	//ライブは対象外(呼び出し側で判定済み)。
	private static String check_hw_decode(PlayItem pi) {
		try {
			Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=codec_name", "-of", "csv=p=0", pi.get_file_path().toString()).start();
			BufferedReader probe_reader = new BufferedReader(new InputStreamReader(probe.getInputStream()));
			String codec = probe_reader.readLine();
			probe.waitFor();
			if (codec == null) {
				return null;
			}
			codec = codec.trim();
			String decoder = null;
			if (codec.equals("h264")) {
				decoder = "h264_v4l2m2m";
			} else if (codec.equals("hevc")) {
				decoder = "hevc_v4l2m2m";
			} else if (codec.equals("vp9")) {
				decoder = "vp9_v4l2m2m";
			} else if (codec.equals("vp8")) {
				decoder = "vp8_v4l2m2m";
			} else if (codec.equals("mpeg4")) {
				decoder = "mpeg4_v4l2m2m";
			} else if (codec.equals("mpeg2video")) {
				decoder = "mpeg2_v4l2m2m";
			} else if (codec.equals("vc1")) {
				decoder = "vc1_v4l2m2m";
			}
			if (decoder == null) {
				return null;
			}
			Process test = new ProcessBuilder("ffmpeg", "-v", "error", "-c:v", decoder, "-i", pi.get_file_path().toString(), "-map", "0:v:0", "-frames:v", "30", "-f", "null", "-").start();
			if (test.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) == false) {
				test.destroyForcibly();
				return null;
			}
			if (test.exitValue() != 0) {
				return null;
			}
			return decoder;
		} catch (Exception ex) {
			return null;
		}
	}

	public static void main() {
		//起動直後はまだ何も再生していないので、テストパターンを流しておく
		start_pattern();

		//スキャン(早送り・巻き戻し)の駆動スレッド。1秒ごとにシークを繰り返して高速に移動する
		//間隔の間も通常再生で進むぶんを差し引いて、実効が倍率どおりになるようにする
		new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					try {
						Thread.sleep(1000);
					} catch (InterruptedException e) {
						return;
					}
					int rate = scan_rate.get();
					if (rate == 0 || playing_id.get() == null) {
						continue;
					}
					long position = get_position_ms();
					long target;
					if (rate > 0) {
						target = position + (rate - 1) * 1000L;
						long duration = play_duration_ms.get();
						if (duration > 0 && target > duration) {
							target = duration;
						}
					} else {
						target = position + (rate - 1) * 1000L;
						if (target <= 0) {
							//先頭まで戻ったらスキャンを終えて通常再生にする
							scan_rate.set(0);
							seek_internal(0);
							continue;
						}
					}
					seek_internal(target);
				}
			}
		}).start();

		//字幕の表示を再生位置に合わせるスレッド
		new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					Subtitle.update(get_position_ms());
					try {
						Thread.sleep(50);
					} catch (InterruptedException e) {
						return;
					}
				}
			}
		}).start();

		UUID pending_id = null;
		while (true) {
			try {
				UUID id;
				if (pending_id != null) {
					id = pending_id;
					pending_id = null;
				} else {
					id = play_wait_queue.take();
				}

				//キューから削除されていたら再生しない
				Optional<PlayItem> item = Core.get_playitem_from_id(id);
				if (item.isEmpty()) {
					continue;
				}
				PlayItem pi = item.get();

				//ライブの順番が来た時に、まだ配信中か確認する(終わっていたら通常の動画としてダウンロードし直す)
				if (pi.get_live()) {
					boolean still_live = true;
					try {
						still_live = YtDlp.is_live(YtDlp.get_info(pi.get_url()));
					} catch (Exception ex) {
						//確認できなければライブとして再生を試みる
					}
					if (still_live == false) {
						Core.requeue_download(pi);
						continue;
					}
				}

				//まだダウンロードが終わっていなければ、完了時に待ちキューへ入り直すので待つ
				if (pi.get_downloaded() == false) {
					continue;
				}

				//ライブは再生開始時にストリームURLを引く(引けなければ例外で次のアイテムへ)
				List<String> stream_url_list = new ArrayList<>();
				if (pi.get_live()) {
					stream_url_list = YtDlp.get_stream_url_list(pi.get_url());
				}

				String play_source = pi.get_file_path().toString();
				if (pi.get_live()) {
					play_source = pi.get_url().toString();
				}
				final String log_source = play_source;
				Main.send_message(new HashMap<>(){{
					put("TYPE", "LOG");
					put("TEXT", "ffmpeg起動: " + log_source);
				}});

				//再生が始まるのでテストパターンとテストトーンを止める
				stop_pattern();
				stop_tone();

				//再生状態を公開する(SSEで配信するため)
				scan_rate.set(0);
				playing_id.set(pi.get_id());;
				play_position_ms.set(0);;
				play_duration_ms.set(probe_duration_ms(pi));;
				notify_position();
				load_subtitles(pi);

				//ハードウェアデコードを使うか決める(ローカルファイルのみ。先に試しデコードで確認する)
				String hw_decoder = null;
				if (pi.get_live() == false) {
					hw_decoder = check_hw_decode(pi);
				}

				int exit_code = 0;
				long start_offset_ms = 0;
				while (true) {
					List<String> command = new ArrayList<>();
					command.add("ffmpeg");
					command.add("-progress");
					command.add("pipe:1");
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
							//映像デコードをハードウェア(v4l2m2m)へ逃がす
							command.add("-c:v");
							command.add(hw_decoder);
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
					//映像側の遅れに合わせて音声を遅らせる
					command.add("-af");
					command.add("adelay=" + audio_delay_ms.get());
					command.add("-f");
					command.add("alsa");
					command.add(AUDIO_DEVICE);

					play_position_ms.set(start_offset_ms);
					notify_position();

					Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.to(Main.cache_dir.resolve("ffmpeg.log").toFile())).start();
					playing_process.set(process);

					//ffmpegの-progress出力を読みながら再生位置を更新する
					BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
					String line;
					long last_notify_ms = start_offset_ms;
					while ((line = reader.readLine()) != null) {
						if (line.startsWith("out_time_ms=")) {
							try {
								//out_time_msは名前に反してマイクロ秒。シーク時は開始位置からの相対値になる
								play_position_ms.set(start_offset_ms + Long.parseLong(line.substring("out_time_ms=".length()).trim()) / 1000);;
							} catch (Exception ex) {
							}
							if (Math.abs(play_position_ms.get() - last_notify_ms) >= 250) {
								last_notify_ms = play_position_ms.get();
								notify_position();
							}
						}
					}

					exit_code = process.waitFor();
					playing_process.set(null);
					paused.set(false);

					//停止要求が来ていたら終わる(待ちキューはstop側でクリア済み)
					if (player_request.get() == PlayerRequest.Stop) {
						player_request.set(PlayerRequest.None);
						seek_request_ms.set(-1);
						jump_target_id.set(null);
						break;
					}
					//次に再生する指定が来ていたら、それを再生する(次へ・前へ・再生中の削除)
					UUID jump_id = jump_target_id.getAndSet(null);
					if (jump_id != null) {
						seek_request_ms.set(-1);
						play_wait_queue.remove(jump_id);
						pending_id = jump_id;
						break;
					}
					//シーク要求が来ていたら、同じ動画を指定位置から再生し直す
					if (seek_request_ms.get() >= 0) {
						start_offset_ms = seek_request_ms.get();
						seek_request_ms.set(-1);
						continue;
					}
					//ハードウェアデコードで異常終了したら、ソフトウェアデコードへ切り替えて再生し直す
					if (hw_decoder != null && exit_code != 0) {
						hw_decoder = null;
						//失敗した位置から再開する(頭から再生し直すと、再生終了間際の
						//異常終了で動画全体がリピート再生されたように見えるため)
						start_offset_ms = play_position_ms.get();
						Main.send_message(new HashMap<>(){{
							put("TYPE", "LOG");
							put("TEXT", "ハードウェアデコードに失敗したため、ソフトウェアデコードへ切り替えます");
						}});
						continue;
					}
					//自然に終わった(キュー上で次があり、ダウンロード済みなら続けて再生する)
					Optional<PlayItem> next = Core.get_next_playitem(pi.get_id());
					if (next.isPresent() && next.get().get_downloaded()) {
						play_wait_queue.remove(next.get().get_id());
						pending_id = next.get().get_id();
					}
					break;
				}

				playing_id.set(null);
				subtitle_list.set(new ArrayList<>());
				subtitle_selected.set(-1);
				Subtitle.clear_cue();
				play_position_ms.set(0);
				play_duration_ms.set(0);
				notify_position();
				//再生が終わったらテストパターンに戻す(次の再生が始まれば、そのフレームで上書きされる)
				start_pattern();
				final int final_exit_code = exit_code;
				Main.send_message(new HashMap<>(){{
					put("TYPE", "LOG");
					put("TEXT", "ffmpeg exit code: " + final_exit_code);
				}});
			} catch (Exception ex) {
				StringWriter string_writer = new StringWriter();
				ex.printStackTrace(new PrintWriter(string_writer));
				try {
					Main.send_message(new HashMap<>(){{
						put("TYPE", "LOG");
						put("TEXT", string_writer.toString());
					}});
				} catch (Exception ignored) {
				}
				continue;
			}
		}
	}

	public static void add_wait_queue(UUID id) throws InterruptedException {
		play_wait_queue.putLast(id);
	}

	//待ちキューから取り除く(キューから削除された時など)
	public static void remove_wait_queue(UUID id) {
		play_wait_queue.remove(id);
	}

	//待ちキューを全部消す(キュー全消去用)
	public static void clear_wait_queue() {
		play_wait_queue.clear();
	}
}
