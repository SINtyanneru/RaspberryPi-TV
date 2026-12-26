package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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
	//再生中の動画自体の情報(WebUIのFPSグループ表示用)
	private static AtomicReference<String> video_codec = new AtomicReference<>(null);
	private static AtomicReference<Double> video_fps = new AtomicReference<>(null);
	//再生時計。基本はシステム時計(System.nanoTime、ナノ秒)で進め、
	//再生位置・字幕・進捗通知のすべてをここから導く(ffmpegの-progressは使わない)。
	//ただし音はDACのレートで進むため、AudioSyncの推定位置へ少しずつ寄せて同期させる
	//clock_base_ms: 張り直し時点の再生位置、clock_start_ns: その時のnanoTime
	//(0=ffmpeg起動直後で音声が流れ始めるのを待っている間。位置は進まない)、
	//clock_pause_ns: 一時停止した時のnanoTime(0=停止していない)
	private static AtomicLong clock_base_ms = new AtomicLong(0);
	private static AtomicLong clock_start_ns = new AtomicLong(0);
	private static AtomicLong clock_pause_ns = new AtomicLong(0);
	//音声の開始を待つ期限。これを過ぎても音声位置が取れなければ時計を進め始める
	private static AtomicLong clock_wait_deadline_ns = new AtomicLong(0);
	//音声マスター時計と、その出力先ALSAカードの番号(-1は不明で補正しない)
	private static AudioSync audio_sync = new AudioSync();
	private static AtomicBoolean audio_hard_anchor = new AtomicBoolean(true);
	private static AtomicInteger audio_card_index = new AtomicInteger(-1);
	//メトリクスの同期表示用: 直近の計測(音声の位置-再生時計の差msと、計測したnanoTime)
	private static AtomicLong audio_offset_ms = new AtomicLong(0);
	private static AtomicLong audio_sample_ns = new AtomicLong(0);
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

	//動画が自然に終わって次の動画へ続く時に入れる間(ms)
	private final static long NEXT_WAIT_MS = 500;

	//音声の出力先を返す(テストトーン側からも使う)
	static String audio_device() {
		return AUDIO_DEVICE;
	}

	//音声の出力先。HDMIのALSAカード名はマシンによって違う(Piはvc4hdmi0、IntelはHDMI等)ので、/proc/asound/cardsから探す
	private static String detect_audio_device() {
		try {
			String hdmi_id = null;
			int hdmi_index = -1;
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
					audio_card_index.set(parse_card_index(line));
					return "hdmi:CARD=" + id + ",DEV=0";
				}
				if (hdmi_id == null && (id.contains("HDMI") || line.substring(close + 1).contains("HDMI"))) {
					hdmi_id = id;
					hdmi_index = parse_card_index(line);
				}
			}
			if (hdmi_id != null) {
				audio_card_index.set(hdmi_index);
				return "hdmi:CARD=" + hdmi_id + ",DEV=0";
			}
		} catch (Exception ex) {
			//読めなかったら従来のPi向けに倒す
		}
		return "hdmi:CARD=vc4hdmi0,DEV=0";
	}

	// /proc/asound/cardsの行頭にあるカード番号を取り出す。取れない時は-1
	private static int parse_card_index(String line) {
		try {
			String trimmed = line.trim();
			int space = trimmed.indexOf(' ');
			return Integer.parseInt(trimmed.substring(0, space));
		} catch (Exception ex) {
			return -1;
		}
	}
	//再生中アイテムの字幕ストリーム一覧と、選択中の字幕(-1は無し)
	private static AtomicReference<List<Map<String, Object>>> subtitle_list = new AtomicReference<>(new ArrayList<>());
	private static AtomicInteger subtitle_selected = new AtomicInteger(-1);

	public static boolean is_pause() {
		return paused.get();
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
		if (playing_id.get() == null) {
			return;
		}
		if (position_ms < 0) {
			position_ms = 0;
		}
		//再起動の合間(プロセスが居ない間)のシークも取りこぼさない。
		//再生ループが次の起動前に拾う
		seek_request_ms.set(position_ms);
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

	//一時停止する(ffmpegへSIGSTOPを送って画面を凍らせる)
	//再開はSIGCONTではなく停止位置からの再起動で行う(play参照)
	public static void pause() {
		scan_rate.set(0);
		if (paused.get()) return;
		Process process = playing_process.get();
		if (process == null) {
			//再起動の合間でも一時停止の意思だけ受け付ける(起動直後に止める)
			if (playing_id.get() != null) {
				clock_pause_ns.set(System.nanoTime());
				paused.set(true);
				notify_position();
			}
			return;
		}

		try {
			new ProcessBuilder("kill", "-STOP", String.valueOf(process.pid())).start().waitFor();
			//再生時計もここで止める
			clock_pause_ns.set(System.nanoTime());
			paused.set(true);
			notify_position();
		} catch (Exception ex) {
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		}
	}

	//再生を再開する。ライブ以外はSIGCONTではなく、停止位置からffmpegを
	//起動し直す。SIGCONTだと停止中にALSAバッファが吐き出されて音声だけ
	//先へ進んだり、再開時のアンダーラン復帰で音声が遅れたりして、
	//映像と音声のズレが再開のたびに変わってしまうため
	public static void play() {
		//スキャン中なら通常再生に戻る
		scan_rate.set(0);
		Process process = playing_process.get();
		if (process == null) {
			//何も再生していない時は、テストパターンのテストトーンを出す/止める
			if (playing_id.get() == null) {
				PatternTone.toggle_tone();
			} else if (paused.get()) {
				//再起動の合間の再開も取りこぼさない
				long position_ms = clock_position_ms();
				paused.set(false);
				seek_internal(position_ms);
				notify_position();
			}
			return;
		}
		if (paused.get() == false) return;

		if (is_playing_live() == false) {
			long position_ms = clock_position_ms();
			paused.set(false);
			seek_internal(position_ms);
			notify_position();
			return;
		}

		try {
			new ProcessBuilder("kill", "-CONT", String.valueOf(process.pid())).start().waitFor();
			//止まっていた時間のぶん再生時計の起点をずらして、位置が飛ばないようにする
			long pause_ns = clock_pause_ns.get();
			if (pause_ns != 0) {
				clock_start_ns.addAndGet(System.nanoTime() - pause_ns);
				clock_pause_ns.set(0);
			}
			paused.set(false);
			notify_position();
		} catch (Exception ex) {
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		}
	}

	//停止する(再生中を落とし、待ちキューも空にする)
	public static void stop() {
		scan_rate.set(0);
		PatternTone.stop_tone();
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

	//字幕を選ぶ(-1で無し)。位置や色を落とさないよう、元の形式のまま抽出して読む
	//(ffmpegでSRT/VTTへ変換するとcue設定や色クラスが全部消えるため)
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
			Map<String, Object> entry = subtitle_list.get().get(index);
			String codec = String.valueOf(entry.get("CODEC"));
			List<Subtitle.Cue> cue_list;
			if (entry.get("PATH") != null) {
				//動画と同じ場所に置かれた外部字幕ファイル(VTT/ASS/SRT)
				String content = Files.readString(Path.of(String.valueOf(entry.get("PATH"))));
				cue_list = parse_subtitle_content(codec, content);
			} else {
				int stream_index = ((Number) entry.get("STREAM_INDEX")).intValue();
				String extension = subtitle_extension(codec);
				Path subtitle_path = pi.get_file_path().getParent().resolve("subtitle-" + stream_index + extension);
				if (Files.exists(subtitle_path) == false) {
					//webvtt/ass/subripはコピー抽出で位置・色を保つ。それ以外はVTTへ変換する
					String convert_codec = is_copyable_subtitle(codec) ? "copy" : "webvtt";
					Process process = new ProcessBuilder("ffmpeg", "-y", "-v", "error", "-i", pi.get_file_path().toString(), "-map", "0:s:" + stream_index, "-c:s", convert_codec, subtitle_path.toString()).start();
					if (process.waitFor() != 0) {
						return;
					}
				}
				//抽出している間に別の動画へ移っていたら適用しない
				if (id.equals(playing_id.get()) == false) return;
				cue_list = parse_subtitle_content(codec, Files.readString(subtitle_path));
			}
			if (id.equals(playing_id.get()) == false) return;
			Subtitle.set_cue_list(cue_list);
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
					entry.put("STREAM_INDEX", list.size());
					entry.put("FORCED", stream.path("disposition").path("forced").asInt(0) == 1);
					list.add(entry);
				}
			}
			add_external_subtitles(pi, list);
			subtitle_list.set(list);
			//日本語字幕があれば最初から選んでおく(手動で切ればその動画の間は切れたまま)
			int japanese_index = pick_japanese_subtitle(list);
			if (japanese_index >= 0) {
				set_subtitle(japanese_index);
			}
		} catch (Exception ex) {
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		}
		notify_position();
	}

	//自動で選ぶ日本語字幕のINDEXを返す。無ければ-1
	//言語タグ(ja/jpn)を最優先し、題名の「日本語」「Japanese」や外部ファイル名の
	//.ja.等も拾う。強制字幕(forced)とSDHは通常の日本語より後回しにする
	//日本語が無くても外部字幕ファイルが1つだけ置かれていればそれを選ぶ
	static int pick_japanese_subtitle(List<Map<String, Object>> list) {
		int best_index = -1;
		int best_score = 0;
		int external_count = 0;
		int external_index = -1;
		for (Map<String, Object> entry : list) {
			String codec = String.valueOf(entry.get("CODEC")).toLowerCase();
			boolean external = entry.get("PATH") != null;
			if (external) {
				external_count++;
				external_index = ((Number) entry.get("INDEX")).intValue();
			}
			//画像字幕は文字として読めないので自動選択の対象にしない
			if (codec.equals("hdmv_pgs_subtitle") || codec.equals("dvd_subtitle") || codec.equals("dvb_subtitle") || codec.equals("xsub")) {
				continue;
			}
			String language = String.valueOf(entry.get("LANGUAGE")).toLowerCase();
			String title = String.valueOf(entry.get("TITLE")).toLowerCase();
			int score = 0;
			if (language.equals("ja") || language.equals("jpn") || language.equals("jp") || language.startsWith("ja-") || language.startsWith("ja_")) {
				score = 100;
			} else if (title.contains("日本語") || title.contains("japanese")) {
				score = 90;
			} else if (external && title.matches(".*(^|[._\\- ])(ja|jpn)([._\\- ].*)?$")) {
				score = 100;
			} else {
				continue;
			}
			if (Boolean.TRUE.equals(entry.get("FORCED")) || title.contains("forced") || title.contains("強制")) {
				score -= 40;
			}
			if (title.contains("sdh") || title.contains("聴覚")) {
				score -= 10;
			}
			if (external) {
				//置かれた外部ファイルは意図して用意したものとして少し優先する
				score += 5;
			}
			if (score > best_score) {
				best_score = score;
				best_index = ((Number) entry.get("INDEX")).intValue();
			}
		}
		if (best_index >= 0) {
			return best_index;
		}
		return external_count == 1 ? external_index : -1;
	}

	//コピー抽出で位置・色を保てる字幕コーデックか
	private static boolean is_copyable_subtitle(String codec) {
		return codec.equals("webvtt") || codec.equals("ass") || codec.equals("ssa") || codec.equals("subrip");
	}

	//抽出ファイルの拡張子。旧版のSRTキャッシュ(subtitle-N.srt)を
	//位置・色の落ちたまま使い回さないよう、形式ごとに分ける
	private static String subtitle_extension(String codec) {
		if (codec.equals("ass") || codec.equals("ssa")) {
			return ".ass";
		}
		if (codec.equals("subrip")) {
			return ".srt";
		}
		return ".vtt";
	}

	private static List<Subtitle.Cue> parse_subtitle_content(String codec, String content) {
		if (codec.equals("ass") || codec.equals("ssa")) {
			return Subtitle.parse_ass(content);
		}
		if (codec.equals("subrip")) {
			return Subtitle.parse_srt(content);
		}
		return Subtitle.parse_vtt(content);
	}

	//動画ファイルと同じディレクトリにある外部字幕(.vtt/.ass/.ssa/.srt)を候補へ足す
	//自分で抽出したキャッシュ(subtitle-N.*)は除く
	private static void add_external_subtitles(PlayItem pi, List<Map<String, Object>> list) {
		try {
			Path dir = pi.get_file_path().getParent();
			if (dir == null || Files.isDirectory(dir) == false) {
				return;
			}
			List<Path> path_list = new ArrayList<>();
			try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
				for (Path path : stream) {
					path_list.add(path);
				}
			}
			path_list.sort(null);
			for (Path path : path_list) {
				String name = path.getFileName().toString();
				String lower = name.toLowerCase();
				if (lower.matches("subtitle-[0-9]+\\.(srt|vtt|ass)")) {
					continue;
				}
				String codec = null;
				if (lower.endsWith(".vtt")) {
					codec = "webvtt";
				} else if (lower.endsWith(".ass")) {
					codec = "ass";
				} else if (lower.endsWith(".ssa")) {
					codec = "ssa";
				} else if (lower.endsWith(".srt")) {
					codec = "subrip";
				}
				if (codec == null || Files.isRegularFile(path) == false) {
					continue;
				}
				Map<String, Object> entry = new HashMap<>();
				entry.put("INDEX", list.size());
				entry.put("LANGUAGE", "");
				entry.put("TITLE", name);
				entry.put("CODEC", codec);
				entry.put("PATH", path.toString());
				list.add(entry);
			}
		} catch (Exception ex) {
			return;
		}
	}

	//再生時計を位置msに合わせて張り直す(再生開始・シーク・再開のたびに呼ぶ)
	//ffmpegの起動とシーク先のデコードにはばらつきがあるため、時計は
	//音声が実際に流れ始めた時点(AudioSyncの最初の計測)から進める。
	//起動前に時計を進めると、位置と字幕だけ先へ行ってシークのたびにズレる
	private static void clock_reset(long base_ms) {
		clock_base_ms.set(base_ms);
		clock_pause_ns.set(0);
		if (audio_card_index.get() >= 0) {
			clock_start_ns.set(0);
			clock_wait_deadline_ns.set(System.nanoTime() + 2500000000L);
		} else {
			clock_start_ns.set(System.nanoTime());
		}
	}

	//現在の再生位置をシステム時計から求める(一時停止中は止まった位置)
	private static long clock_position_ms() {
		long start_ns = clock_start_ns.get();
		if (start_ns == 0) {
			return clock_base_ms.get();
		}
		long pause_ns = clock_pause_ns.get();
		long now_ns = System.nanoTime();
		if (pause_ns != 0) {
			now_ns = pause_ns;
		}
		long position_ms = clock_base_ms.get() + (now_ns - start_ns) / 1000000L;
		long duration_ms = play_duration_ms.get();
		if (duration_ms > 0 && position_ms > duration_ms) {
			position_ms = duration_ms;
		}
		if (position_ms < 0) {
			position_ms = 0;
		}
		return position_ms;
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

	//音声マスター時計の直近の計測[差ms, 計測nanoTime]。まだ計測が無ければnull
	public static long[] get_audio_sync() {
		long sample_ns = audio_sample_ns.get();
		if (sample_ns == 0) {
			return null;
		}
		return new long[] { audio_offset_ms.get(), sample_ns };
	}

	public static String get_video_codec() {
		return video_codec.get();
	}

	public static Double get_video_fps() {
		return video_fps.get();
	}

	//フレームレート表記("30000/1001")を数値(fps)にする。読めなければ0
	static double parse_frame_rate(String text) {
		try {
			String[] part_list = text.trim().split("/");
			double numerator = Double.parseDouble(part_list[0]);
			if (part_list.length < 2) {
				return numerator;
			}
			double denominator = Double.parseDouble(part_list[1]);
			if (denominator == 0) {
				return 0;
			}
			return numerator / denominator;
		} catch (Exception ex) {
			return 0;
		}
	}

	//再生中の動画のコーデックとフレームレートをffprobeで取得して保持する(ローカルファイルのみ)
	private static void probe_video_info(PlayItem pi) {
		video_codec.set(null);
		video_fps.set(null);
		if (pi.get_live()) {
			return;
		}
		try {
			Process process = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=codec_name,avg_frame_rate", "-of", "json", pi.get_file_path().toString()).start();
			JsonNode root = OM.readTree(process.getInputStream());
			process.waitFor();
			JsonNode stream_list = root.get("streams");
			if (stream_list != null && stream_list.size() > 0) {
				JsonNode stream = stream_list.get(0);
				if (stream.hasNonNull("codec_name")) {
					video_codec.set(stream.get("codec_name").asText());
				}
				if (stream.hasNonNull("avg_frame_rate")) {
					double fps = parse_frame_rate(stream.get("avg_frame_rate").asText());
					if (fps > 0) {
						video_fps.set(Math.round(fps * 100) / 100.0);
					}
				}
			}
		} catch (Exception ignored) {
			//取れなければ表示だけ「-」になる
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
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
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
			if (decoder != null) {
				Process test = new ProcessBuilder("ffmpeg", "-v", "error", "-c:v", decoder, "-i", pi.get_file_path().toString(), "-map", "0:v:0", "-frames:v", "30", "-f", "null", "-").start();
				if (test.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) == false) {
					test.destroyForcibly();
				} else if (test.exitValue() == 0) {
					return decoder;
				}
			}
			//v4l2m2mが使えない環境(Intel等)ではVAAPIを試す。
			//対応コーデックはGPU世代で違うので、コーデックで絞らず試しデコードで判定する
			if (Files.exists(Path.of("/dev/dri/renderD128"))) {
				Process test = new ProcessBuilder("ffmpeg", "-v", "error", "-hwaccel", "vaapi", "-hwaccel_device", "/dev/dri/renderD128", "-i", pi.get_file_path().toString(), "-map", "0:v:0", "-frames:v", "30", "-f", "null", "-").start();
				if (test.waitFor(20, java.util.concurrent.TimeUnit.SECONDS) == false) {
					test.destroyForcibly();
				} else if (test.exitValue() == 0) {
					return "vaapi";
				}
			}
			return null;
		} catch (Exception ex) {
			return null;
		}
	}

	public static void main() {
		//起動直後はまだ何も再生していないので、テストパターンを流しておく
		PatternTone.start_pattern();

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
					//前回のシークの再起動が終わる前に次を重ねない
					//(起動が間に合わないまま位置だけ進んでいくのを防ぐ)
					if (clock_start_ns.get() == 0 && paused.get() == false) {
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

		//システム時計から再生位置を進めるスレッド(進捗通知は250ms以上動いた時だけ送る)
		new Thread(new Runnable() {
			@Override
			public void run() {
				long last_notify_ms = -1;
				while (true) {
					//同期モニタ用に、時刻を取得するたびに共有スロットへ書く
					SyncSlot.write("partymode", System.nanoTime() + " " + play_position_ms.get());
					if (playing_id.get() != null) {
						//音声マスター時計: DACの再生位置へ再生時計を寄せる
						if (paused.get() == false && playing_process.get() != null) {
							long audio_position_ms = audio_sync.read_position_ms(audio_card_index.get());
							if (audio_position_ms >= 0) {
								audio_sample_ns.set(System.nanoTime());
								if (clock_start_ns.get() == 0) {
									//音声が流れ始めた。ここを時計の起点にする
									clock_base_ms.set(audio_position_ms);
									clock_start_ns.set(System.nanoTime());
									audio_hard_anchor.set(false);
									audio_offset_ms.set(0);
								} else {
									long error_ms = audio_position_ms - clock_position_ms();
									audio_offset_ms.set(error_ms);
									boolean hard = audio_hard_anchor.getAndSet(false);
									clock_base_ms.addAndGet(AudioSync.correction(error_ms, hard));
								}
							} else if (clock_start_ns.get() == 0 && System.nanoTime() > clock_wait_deadline_ns.get()) {
								//音声位置が取れないまま期限を過ぎたら、諦めて時計を進める
								clock_start_ns.set(System.nanoTime());
							}
						}
						long position_ms = clock_position_ms();
						play_position_ms.set(position_ms);
						if (Math.abs(position_ms - last_notify_ms) >= 250) {
							last_notify_ms = position_ms;
							notify_position();
						}
					}
					try {
						Thread.sleep(50);
					} catch (InterruptedException e) {
						return;
					}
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
		boolean natural_pending = false;
		while (true) {
			try {
				//自然に終わって次の動画へ続く時だけ、少し間を空けてから始める
				//(待ちの間に停止やジャンプの操作が来たら、そちらを優先する)
				if (pending_id != null && natural_pending) {
					natural_pending = false;
					long wait_end = System.currentTimeMillis() + NEXT_WAIT_MS;
					while (System.currentTimeMillis() < wait_end) {
						if (player_request.get() == PlayerRequest.Stop) {
							player_request.set(PlayerRequest.None);
							pending_id = null;
							break;
						}
						UUID jump_id = jump_target_id.getAndSet(null);
						if (jump_id != null) {
							play_wait_queue.remove(jump_id);
							pending_id = jump_id;
							break;
						}
						try {
							Thread.sleep(50);
						} catch (InterruptedException e) {
							break;
						}
					}
				}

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
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", "ffmpeg起動: " + log_source));

				//再生が始まるのでテストパターンとテストトーンを止める
				PatternTone.stop_pattern();
				PatternTone.stop_tone();

				//再生状態を公開する(SSEで配信するため)
				scan_rate.set(0);
				playing_id.set(pi.get_id());
				play_position_ms.set(0);
				play_duration_ms.set(probe_duration_ms(pi));
				probe_video_info(pi);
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
					//再起動の合間に来たシークを、起動前に拾う
					if (seek_request_ms.get() >= 0) {
						start_offset_ms = seek_request_ms.get();
						seek_request_ms.set(-1);
					}
					List<String> command = FfmpegCommand.build(pi, stream_url_list, start_offset_ms, hw_decoder, AUDIO_DEVICE);
					if (paused.get()) {
						//一時停止中のシークは、音が漏れないよう起動前に止めた状態で始める
						//(再開時に停止位置から起動し直すので、このffmpeg自体は動かさない)
						List<String> stopped_command = new ArrayList<>();
						stopped_command.add("sh");
						stopped_command.add("-c");
						stopped_command.add("kill -STOP $$; exec \"$@\"");
						stopped_command.add("sh");
						stopped_command.addAll(command);
						command = stopped_command;
					}

					play_position_ms.set(start_offset_ms);
					//音声マスター時計をこのストリームに合わせて張り直してから、
					//再生時計を張る(古いストリームの計測で時計が始まらないように)
					audio_sync.reset_stream(start_offset_ms);
					clock_reset(start_offset_ms);
					audio_hard_anchor.set(true);
					notify_position();

					Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.to(Main.cache_dir.resolve("ffmpeg.log").toFile())).start();
					playing_process.set(process);
					//起動の合間に来たシーク/一時停止を取りこぼさない
					if (seek_request_ms.get() >= 0) {
						kill_playing();
					} else if (paused.get()) {
						try {
							new ProcessBuilder("kill", "-STOP", String.valueOf(process.pid())).start().waitFor();
						} catch (Exception ignored) {
						}
					}

					exit_code = process.waitFor();
					playing_process.set(null);
					boolean was_paused = paused.get();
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
					//一時停止中のシークは、再起動後も一時停止のままにする
					if (seek_request_ms.get() >= 0) {
						start_offset_ms = seek_request_ms.get();
						seek_request_ms.set(-1);
						paused.set(was_paused);
						continue;
					}
					//ハードウェアデコードで異常終了したら、ソフトウェアデコードへ切り替えて再生し直す
					if (hw_decoder != null && exit_code != 0) {
						hw_decoder = null;
						//失敗した位置から再開する(頭から再生し直すと、再生終了間際の
						//異常終了で動画全体がリピート再生されたように見えるため)
						start_offset_ms = play_position_ms.get();
						Main.send_message(Main.message_map(
							"TYPE", "LOG",
							"TEXT", "ハードウェアデコードに失敗したため、ソフトウェアデコードへ切り替えます"));
						continue;
					}
					//自然に終わった(キュー上で次があり、ダウンロード済みなら続けて再生する)
					Optional<PlayItem> next = Core.get_next_playitem(pi.get_id());
					if (next.isPresent() && next.get().get_downloaded()) {
						play_wait_queue.remove(next.get().get_id());
						pending_id = next.get().get_id();
						natural_pending = true;
					}
					break;
				}

				playing_id.set(null);
				video_codec.set(null);
				video_fps.set(null);
				subtitle_list.set(new ArrayList<>());
				subtitle_selected.set(-1);
				Subtitle.clear_cue();
				play_position_ms.set(0);
				play_duration_ms.set(0);
				notify_position();
				//再生が終わったらテストパターンに戻す(次の再生が始まれば、そのフレームで上書きされる)
				PatternTone.start_pattern();
				final int final_exit_code = exit_code;
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", "ffmpeg exit code: " + final_exit_code));
			} catch (Exception ex) {
				try {
					Main.send_message(Main.message_map(
						"TYPE", "LOG",
						"TEXT", Main.stack_trace_string(ex)));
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
