package jp.rumi_room.raspberrypi_tv.partymode.Tool;

import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.rumi_room.raspberrypi_tv.partymode.Main;

//yt-dlpのラッパー
public class YtDlp {
	final static ObjectMapper JSON_MAPPER = new ObjectMapper();
	final static Pattern PROGRESS_PATTERN = Pattern.compile("\\[download\\]\\s+(\\d+(?:\\.\\d+)?)%");
	final static Pattern TIME_PATTERN = Pattern.compile("time=(\\d+):(\\d+):([0-9.]+)");
	final static Pattern DURATION_PATTERN = Pattern.compile("Duration: (\\d+):(\\d+):([0-9.]+)");

	//ダウンロード進捗の通知先(stepは現在のステップ、step_countは全体のステップ数、percentはステップ内の進捗)
	public interface ProgressListener {
		void on_progress(int step, int step_count, int percent);
	}

	//ステップは2つ(1=ダウンロード、2=音量均一化の変換)
	private final static int STEP_COUNT = 2;

	//yt-dlpを実行して標準出力を文字列で返す
	private static String run_capture(List<String> command_list) throws Exception {
		Process process = new ProcessBuilder(command_list).start();
		StringBuilder result = new StringBuilder();
		BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
		String line;
		while ((line = reader.readLine()) != null) {
			result.append(line);
			result.append("\n");
		}
		int exit_code = process.waitFor();
		if (exit_code != 0) {
			StringBuilder error = new StringBuilder();
			BufferedReader error_reader = new BufferedReader(new InputStreamReader(process.getErrorStream()));
			while ((line = error_reader.readLine()) != null) {
				error.append(line);
				error.append("\n");
			}
			throw new RuntimeException("yt-dlp failed (exit " + exit_code + "): " + error);
		}
		return result.toString();
	}

	private static List<String> make_command(String... args) {
		List<String> command_list = new ArrayList<String>();
		command_list.add("yt-dlp");
		for (String arg : args) {
			command_list.add(arg);
		}
		return command_list;
	}

	//動画の情報をJSONで取得する
	public static JsonNode get_info(URI url) throws Exception {
		String json = run_capture(make_command("-J", "--no-playlist", "--no-warnings", url.toString()));
		return JSON_MAPPER.readTree(json);
	}

	//ライブ配信中かどうか(get_infoの結果を見る。配信前・配信終了後はfalse)
	public static boolean is_live(JsonNode info) {
		JsonNode live_status = info.get("live_status");
		if (live_status != null) {
			return live_status.asText().equals("is_live");
		}
		JsonNode is_live = info.get("is_live");
		if (is_live != null) {
			return is_live.asBoolean(false);
		}
		return false;
	}

	//ライブ配信用のストリームURLを取得する(映像と音声が別URLなら2行返る)
	public static List<String> get_stream_url_list(URI url) throws Exception {
		String output = run_capture(make_command(
			"-g",
			//ダウンロードと同じく、H.264・1080pまでを優先する
			"-f", "bv*[vcodec^=avc1][height<=1080]+ba*/bv*[height<=1080]+ba*/bv*+ba*",
			"--no-playlist",
			url.toString()
		));
		List<String> url_list = new ArrayList<String>();
		for (String line : output.split("\n")) {
			String trimmed = line.trim();
			if (trimmed.isEmpty() == false) {
				url_list.add(trimmed);
			}
		}
		if (url_list.isEmpty()) {
			throw new IOException("ストリームURLが取得できなかった");
		}
		return url_list;
	}

	//サムネイル画像を取得する(無ければnull)
	//info.thumbnailはWebPのことがありImageIOで読めないため、thumbnails一覧から最大のJPEGを選ぶ
	public static BufferedImage get_thumbnail(URI url) throws Exception {
		JsonNode info = get_info(url);
		String thumbnail_url = null;
		JsonNode thumbnail_list = info.get("thumbnails");
		if (thumbnail_list != null) {
			int best_width = -1;
			for (JsonNode entry : thumbnail_list) {
				String entry_url = entry.get("url").asText();
				if (!entry_url.endsWith(".jpg")) {
					continue;
				}
				JsonNode width = entry.get("width");
				int entry_width = 0;
				if (width != null) {
					entry_width = width.asInt();
				}
				if (entry_width > best_width) {
					best_width = entry_width;
					thumbnail_url = entry_url;
				}
			}
		}
		if (thumbnail_url == null) {
			JsonNode thumbnail = info.get("thumbnail");
			if (thumbnail == null) {
				return null;
			}
			thumbnail_url = thumbnail.asText();
		}
		HttpClient client = HttpClient.newHttpClient();
		HttpRequest request = HttpRequest.newBuilder(URI.create(thumbnail_url)).GET().build();
		HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
		return ImageIO.read(new ByteArrayInputStream(response.body()));
	}

	//字幕の言語コード一覧を取得する(手動字幕→自動字幕の順、重複なし)
	public static List<String> get_subtitle_list(URI url) throws Exception {
		JsonNode info = get_info(url);
		List<String> language_list = new ArrayList<String>();
		JsonNode subtitles = info.get("subtitles");
		if (subtitles != null) {
			java.util.Iterator<String> field_itr = subtitles.fieldNames();
			while (field_itr.hasNext()) {
				String language = field_itr.next();
				if (!language_list.contains(language)) {
					language_list.add(language);
				}
			}
		}
		JsonNode automatic = info.get("automatic_captions");
		if (automatic != null) {
			java.util.Iterator<String> field_itr = automatic.fieldNames();
			while (field_itr.hasNext()) {
				String language = field_itr.next();
				if (!language_list.contains(language)) {
					language_list.add(language);
				}
			}
		}
		return language_list;
	}

	//動画をダウンロードする(字幕の埋め込み、複数音声トラックの結合あり)
	//subtitle_language_listが空なら全言語の字幕を取得する
	//ファイル名は「タイトル [動画ID]」になる
	public static boolean download(URI url, File out_dir, List<String> subtitle_language_list) throws Exception {
		return download_impl(url, out_dir, "%(title)s [%(id)s]", subtitle_language_list, null);
	}

	//ファイル名を指定してダウンロードする(拡張子は自動で付く)
	public static boolean download(URI url, File out_dir, String file_name, List<String> subtitle_language_list) throws Exception {
		return download_impl(url, out_dir, file_name, subtitle_language_list, null);
	}

	//進捗通知つきでダウンロードする(percentはステップ内で0〜100)
	public static boolean download(URI url, File out_dir, String file_name, List<String> subtitle_language_list, ProgressListener listener) throws Exception {
		return download_impl(url, out_dir, file_name, subtitle_language_list, listener);
	}

	//ダウンロード用フォーマット。再生時のデコードを軽くするためH.264・1080pまでを
	//優先する。フレームレートは30fpsまでで、60fpsの動画は30fps版を選んで落とす
	//(30fps以下の動画はそのまま。fpsが不明なフォーマットも候補に残す。
	//30fps版が無い動画は、最後の候補で元のフレームレートのまま落とす)
	public static String download_format() {
		return "bv*[vcodec^=avc1][height<=1080][fps<=?30]+ba*/bv*[height<=1080][fps<=?30]+ba*/bv*[vcodec^=avc1][height<=1080]+ba*/bv*[height<=1080]+ba*/bv*+ba*";
	}

	private static boolean download_impl(URI url, File out_dir, String file_name, List<String> subtitle_language_list, ProgressListener listener) throws Exception {
		String sub_langs;
		if (subtitle_language_list == null || subtitle_language_list.size() == 0) {
			sub_langs = "all";
		} else {
			StringBuilder builder = new StringBuilder();
			for (String language : subtitle_language_list) {
				if (builder.length() > 0) {
					builder.append(",");
				}
				builder.append(language);
			}
			sub_langs = builder.toString();
		}

		List<String> command_list = make_command(
			"-f", download_format(),
			"--audio-multistreams",
			"--merge-output-format", "mkv",
			"--write-subs",
			"--sub-langs", sub_langs,
			"--embed-subs",
			"--no-playlist",
			"-o", new File(out_dir, file_name + ".%(ext)s").getPath(),
			url.toString()
		);

		//ビリビリのCDNはRange無しの丸ごとGETを弾く(HTTP 567やブロック用HTMLが返る)ため、
		//チャンク分割を有効にして常にRangeリクエストで取るようにする
		String host = url.getHost();
		if (host != null && (host.equals("bilibili.com") || host.endsWith(".bilibili.com") || host.equals("b23.tv"))) {
			command_list.add("--http-chunk-size");
			command_list.add("10M");
		}

		//進捗はステップごとに報告する(ステップ1=ダウンロード、ステップ2=変換。前半0〜50が計測、後半50〜100が適用)
		int[] last_progress = new int[]{-1, -1};
		boolean success;
		if (listener == null) {
			//標準入出力はRSDF通信用なので、yt-dlpの出力はログファイルへ逃がす
			ProcessBuilder builder = new ProcessBuilder(command_list);
			builder.redirectErrorStream(true);
			builder.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(out_dir, "yt-dlp.log")));
			Process process = builder.start();
			success = process.waitFor() == 0;
		} else {
			//進捗行を1行ずつ受け取るため --newline を足し、[download] NN% の行を拾う
			command_list.add(1, "--newline");
			ProcessBuilder builder = new ProcessBuilder(command_list);
			builder.redirectErrorStream(true);
			Process process = builder.start();
			BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
			//yt-dlpの出力は診断用にログファイルへ残す。
			//標準出力・標準エラーはどちらもRSDF通信へ合流しているため、1行でも書くと通信が壊れる
			BufferedWriter log_writer = null;
			try {
				log_writer = Files.newBufferedWriter(new File(out_dir, "yt-dlp.log").toPath(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			} catch (IOException ignored) {
			}
			String line;
			while ((line = reader.readLine()) != null) {
				if (log_writer != null) {
					try {
						log_writer.write(line);
						log_writer.newLine();
						log_writer.flush();
					} catch (IOException ignored) {
					}
				}
				Matcher matcher = PROGRESS_PATTERN.matcher(line);
				if (matcher.find()) {
					int percent = (int) Double.parseDouble(matcher.group(1));
					fire_progress(listener, last_progress, 1, percent);
				}
			}
			if (log_writer != null) {
				try {
					log_writer.close();
				} catch (IOException ignored) {
				}
			}
			success = process.waitFor() == 0;
		}
		if (!success) {
			return false;
		}

		//音量均一化はダウンロード時に済ませる(再生時にloudnormを掛けないため)。
		//失敗してもダウンロード自体は成功扱いにして、元のファイルを残す
		File out_file = new File(out_dir, file_name + ".mkv");
		if (out_file.exists()) {
			try {
				normalize_loudness(out_file, listener, last_progress);
			} catch (Exception ex) {
				log("音量均一化に失敗(元のファイルをそのまま使う): " + ex);
			}
		}
		if (listener != null) {
			fire_progress(listener, last_progress, STEP_COUNT, 100);
		}
		return true;
	}

	//コア側へログを送る(標準出力・標準エラーはRSDF通信用なので直接は書けない)
	private static void log(String text) {
		try {
			Main.send_message(Main.message_map(
				"TYPE", "LOG",
				"TEXT", text));
		} catch (Exception ignored) {
		}
	}

	//進捗を通知する(ステップと進捗の組が同じなら連続通知はしない)
	private static void fire_progress(ProgressListener listener, int[] last_progress, int step, int percent) {
		if (percent < 0) {
			percent = 0;
		}
		if (percent > 100) {
			percent = 100;
		}
		if (step != last_progress[0] || percent != last_progress[1]) {
			last_progress[0] = step;
			last_progress[1] = percent;
			listener.on_progress(step, STEP_COUNT, percent);
		}
	}

	//音量を-14 LUFSへ均一化する。
	//まずebur128で高速に計測し、固定ゲインだけで済む場合はvolumeで適用する
	//(loudnormの線形モードと等価で、192kHzへのアップサンプルが無いぶん速い。
	//音声の正規化にはハードウェア支援が無いため、この経路で肩代わりする)。
	//ピークが上限を超える場合だけ、従来のloudnorm 2パスへ落とす。
	//映像と字幕はそのままコピーし、音声だけ再エンコードする
	private static void normalize_loudness(File file, ProgressListener listener, int[] last_progress) throws Exception {
		double[] measure = measure_ebur128(file, listener, last_progress);
		if (measure != null) {
			double gain = -14.0 - measure[0];
			if (measure[1] + gain <= -1.0) {
				if (Math.abs(gain) < 0.5) {
					//既にほぼ目標どおりなので、再エンコード自体を省く
					return;
				}
				try {
					apply_gain(file, gain, listener, last_progress);
					return;
				} catch (Exception ex) {
					//固定ゲイン適用に失敗したら、loudnormの経路でやり直す
					log("固定ゲインでの均一化に失敗(loudnormへ切り替える): " + ex);
				}
			}
		}
		normalize_loudness_loudnorm(file, listener, last_progress);
	}

	//ebur128で統合ラウドネスとトゥルーピークを計測する。取れなければnull。
	//戻り値は{統合ラウドネス(LUFS), トゥルーピーク(dBFS)}
	private static double[] measure_ebur128(File file, ProgressListener listener, int[] last_progress) {
		try {
			List<String> command = new ArrayList<>();
			command.add("ffmpeg");
			command.add("-hide_banner");
			command.add("-i");
			command.add(file.getPath());
			command.add("-map");
			command.add("0:a:0");
			command.add("-af");
			command.add("ebur128=peak=true");
			command.add("-f");
			command.add("null");
			command.add("-");
			String output = run_ffmpeg(command, listener, last_progress, 2, 0, 50);
			//末尾の集計から読む(途中経過にも似た文字列があるため、最後の出現位置から探す)
			int summary = output.lastIndexOf("Integrated loudness:");
			if (summary < 0) {
				return null;
			}
			String tail = output.substring(summary);
			Matcher i_matcher = Pattern.compile("I:\\s+(-?[0-9.]+) LUFS").matcher(tail);
			Matcher peak_matcher = Pattern.compile("Peak:\\s+(-?[0-9.]+) dBFS").matcher(tail);
			if (i_matcher.find() == false || peak_matcher.find() == false) {
				return null;
			}
			return new double[]{Double.parseDouble(i_matcher.group(1)), Double.parseDouble(peak_matcher.group(1))};
		} catch (Exception ex) {
			return null;
		}
	}

	//固定ゲインだけで均一化する(ピークが上限を超えないことが分かっている場合)
	private static void apply_gain(File file, double gain, ProgressListener listener, int[] last_progress) throws Exception {
		File tmp_file = new File(file.getParentFile(), file.getName().replace(".mkv", ".loud.mkv"));
		List<String> command = new ArrayList<>();
		command.add("ffmpeg");
		command.add("-hide_banner");
		command.add("-y");
		command.add("-i");
		command.add(file.getPath());
		command.add("-map");
		command.add("0");
		command.add("-c");
		command.add("copy");
		command.add("-c:a");
		command.add("libopus");
		command.add("-b:a");
		command.add("192k");
		command.add("-af");
		command.add("volume=" + String.format(java.util.Locale.ROOT, "%.2f", gain) + "dB");
		command.add(tmp_file.getPath());
		try {
			run_ffmpeg(command, listener, last_progress, 2, 50, 50);
		} catch (Exception ex) {
			tmp_file.delete();
			throw ex;
		}
		Files.move(tmp_file.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	//音量を-14 LUFSへ均一化する。loudnormで計測→計測値を使って適用の2パス。
	private static void normalize_loudness_loudnorm(File file, ProgressListener listener, int[] last_progress) throws Exception {
		List<String> measure_command = new ArrayList<>();
		measure_command.add("ffmpeg");
		measure_command.add("-hide_banner");
		measure_command.add("-i");
		measure_command.add(file.getPath());
		measure_command.add("-map");
		measure_command.add("0:a:0");
		measure_command.add("-af");
		measure_command.add("loudnorm=I=-14:TP=-1.0:LRA=11:print_format=json");
		measure_command.add("-f");
		measure_command.add("null");
		measure_command.add("-");
		String measure_output = run_ffmpeg(measure_command, listener, last_progress, 2, 0, 50);

		int json_start = measure_output.lastIndexOf("{");
		int json_end = measure_output.lastIndexOf("}");
		if (json_start < 0 || json_end <= json_start) {
			throw new IOException("loudnormの計測結果が取れなかった");
		}
		JsonNode measured = JSON_MAPPER.readTree(measure_output.substring(json_start, json_end + 1));

		String filter = "loudnorm=I=-14:TP=-1.0:LRA=11"
			+ ":measured_I=" + measured.get("input_i").asText()
			+ ":measured_LRA=" + measured.get("input_lra").asText()
			+ ":measured_TP=" + measured.get("input_tp").asText()
			+ ":measured_thresh=" + measured.get("input_thresh").asText()
			+ ":offset=" + measured.get("target_offset").asText()
			+ ":linear=true";

		File tmp_file = new File(file.getParentFile(), file.getName().replace(".mkv", ".loud.mkv"));
		List<String> apply_command = new ArrayList<>();
		apply_command.add("ffmpeg");
		apply_command.add("-hide_banner");
		apply_command.add("-y");
		apply_command.add("-i");
		apply_command.add(file.getPath());
		apply_command.add("-map");
		apply_command.add("0");
		apply_command.add("-c");
		apply_command.add("copy");
		apply_command.add("-c:a");
		apply_command.add("libopus");
		apply_command.add("-b:a");
		apply_command.add("192k");
		apply_command.add("-af");
		apply_command.add(filter);
		apply_command.add(tmp_file.getPath());
		try {
			run_ffmpeg(apply_command, listener, last_progress, 2, 50, 50);
		} catch (Exception ex) {
			tmp_file.delete();
			throw ex;
		}
		Files.move(tmp_file.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	//ffmpegを実行し、出力を全部返す。進捗はtime=の行から計算し、ステップ内のbase_percent〜base_percent+span_percentへ割り当てて通知する
	private static String run_ffmpeg(List<String> command_list, ProgressListener listener, int[] last_progress, int step, int base_percent, int span_percent) throws Exception {
		ProcessBuilder builder = new ProcessBuilder(command_list);
		builder.redirectErrorStream(true);
		Process process = builder.start();
		StringBuilder output = new StringBuilder();
		InputStreamReader input = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8);
		char[] chunk = new char[4096];
		double duration_sec = -1;
		int read;
		while ((read = input.read(chunk)) >= 0) {
			output.append(chunk, 0, read);
			if (listener != null) {
				if (duration_sec < 0) {
					Matcher duration_matcher = DURATION_PATTERN.matcher(output);
					if (duration_matcher.find()) {
						duration_sec = Integer.parseInt(duration_matcher.group(1)) * 3600 + Integer.parseInt(duration_matcher.group(2)) * 60 + Double.parseDouble(duration_matcher.group(3));
					}
				}
				if (duration_sec > 0) {
					int from = Math.max(0, output.length() - 2048);
					Matcher time_matcher = TIME_PATTERN.matcher(output.substring(from));
					double current_sec = -1;
					while (time_matcher.find()) {
						current_sec = Integer.parseInt(time_matcher.group(1)) * 3600 + Integer.parseInt(time_matcher.group(2)) * 60 + Double.parseDouble(time_matcher.group(3));
					}
					if (current_sec >= 0) {
						fire_progress(listener, last_progress, step, base_percent + (int)(span_percent * current_sec / duration_sec));
					}
				}
			}
		}
		int exit_code = process.waitFor();
		if (exit_code != 0) {
			throw new IOException("ffmpeg exit code: " + exit_code);
		}
		return output.toString();
	}
}
