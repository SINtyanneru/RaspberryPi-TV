package jp.rumi_room.raspberrypi_tv.partymode;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.rumi_room.raspberrypi_tv.partymode.Tool.Identicon;
import jp.rumi_room.raspberrypi_tv.partymode.Tool.YtDlp;
import jp.rumi_room.raspberrypi_tv.partymode.Type.*;

public class Core {
	private final static ObjectMapper JSON_MAPPER = new ObjectMapper();

	private static Font font;
	private static UUID download_current_id = null;
	private static int download_current_percent = 0;
	private static int download_current_step = 1;
	private static int download_current_step_count = 2;
	private static int download_title_scroll = 0;
	private static String indicate_error_text = null;
	private static long indicate_error_until = 0;
	//ダウンロード完了後、この時刻までIndicateを消し続ける(完了直後の消去フレームが捨てられた時の保険)
	private static long indicate_clear_until = 0;

	private static ObservableList<PlayItem> play_queue = new ObservableList<>();
	private static BlockingQueue<UUID> download_queue = new ArrayBlockingQueue<>(100);

	public static void main() throws InterruptedException {
		try {
			font = Font.createFont(Font.TRUETYPE_FONT, new File(Main.base_dir.toFile(), ".local/share/fonts/UDEVGothic-Regular.ttf"));
		} catch (Exception e) {
			System.exit(1);
		}

		//タイトルスクロール用スレッド
		new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					//エラー表示の期限が来たら消す
					synchronized (Core.class) {
						if (indicate_error_text != null && System.currentTimeMillis() >= indicate_error_until) {
							indicate_error_text = null;
							clear_indicate();
						}
					}
					if (download_current_id != null) {
						download_title_scroll += 2;
						draw_indicate();
					} else if (indicate_error_text == null && System.currentTimeMillis() < indicate_clear_until) {
						//完了直後の消去フレームは直前の進捗フレームとの間隔が短く、
						//display側のフレームバッファ読み取りで「古いフレーム」として
						//捨てられることがある。間隔を空けて送り直せば確実に消える
						clear_indicate();
					}
					try {
						Thread.sleep(33);
					} catch (InterruptedException e) {
						return;
					}
				}
			}
		}).start();

		//再生用スレッド
		new Thread(new Runnable() {
			@Override
			public void run() {
				Player.main();
			}
		}).start();

		while (true) {
			UUID download_id = download_queue.take();

			//キューから削除されていたらダウンロードしない
			Optional<PlayItem> download_item = get_playitem_from_id(download_id);
			if (download_item.isEmpty()) continue;
			PlayItem pi = download_item.get();
			if (pi.get_type() != PlayItemType.YoutubeVideo && pi.get_type() != PlayItemType.NiconicoVideo && pi.get_type() != PlayItemType.BilibiliVideo) continue;

			//ライブはダウンロードできないので、そのまま再生待ちへ回す
			if (pi.get_live()) {
				pi.set_downloaded(true);
				HTTPServer.broadcast_playqueue();
				send_log("再生キューに追加(ライブ): " + pi.get_title());
				Player.add_wait_queue(pi.get_id());
				continue;
			}

			try {
				//キャッシュの場所は追加時に決めたファイルパスから取る（shorts等のURLはURLからIDを引けないため）
				Path cache_dir = pi.get_file_path().getParent();
				if (Files.exists(cache_dir.resolve("video.mkv"))) {
					pi.set_downloaded(true);
					CacheDb.touch(pi);
					HTTPServer.broadcast_playqueue();
					send_log("再生キューに追加(キャッシュ済み): " + pi.get_title());
					Player.add_wait_queue(pi.get_id());
					continue;
				}

				download_current_id = pi.get_id();
				download_current_percent = 0;
				download_current_step = 1;
				download_current_step_count = 2;
				download_title_scroll = 0;
				boolean ok = YtDlp.download(pi.get_url(), cache_dir.toFile(), "video", new ArrayList<>(), new YtDlp.ProgressListener() {
					@Override
					public void on_progress(int step, int step_count, int percent) {
						download_current_step = step;
						download_current_step_count = step_count;
						download_current_percent = percent;
						pi.set_download_step(step);
						pi.set_download_step_count(step_count);
						pi.set_download_progress(percent);
						draw_indicate();
						HTTPServer.broadcast_playqueue();
					}
				});

				download_current_id = null;
				clear_indicate();

				if (ok == false) {
					//失敗したアイテムはキューに残さず削除する(エラー表示のまま残しても再生できないため)
					send_log("ダウンロード失敗(yt-dlpがエラー終了)のためキューから削除: " + pi.get_title());
					show_indicate_error("ダウンロード失敗: " + pi.get_title());
					delete_playitem(pi.get_id());
					HTTPServer.broadcast_playqueue();
					continue;
				}

				pi.set_downloaded(true);
				CacheDb.regist(pi);
				HTTPServer.broadcast_playqueue();

				send_log("再生キューに追加: " + pi.get_title());
				Player.add_wait_queue(pi.get_id());
				//完了直後の消去フレームがdisplay側で捨てられても消えるよう、
				//しばらくスクロール用スレッドから消し続ける
				indicate_clear_until = System.currentTimeMillis() + 500;
			} catch (Exception ex) {
				download_current_id = null;
				send_log(Main.stack_trace_string(ex));
				show_indicate_error("エラー: " + pi.get_title());
				delete_playitem(pi.get_id());
				HTTPServer.broadcast_playqueue();
				continue;
			}
		}
	}

	//Indicateを全透明にして消す
	private static synchronized void clear_indicate() {
		Indicate.get_g().setComposite(AlphaComposite.getInstance(AlphaComposite.SRC));
		Indicate.get_g().setColor(new Color(0, 0, 0, 0));
		Indicate.get_g().fillRect(0, 0, Main.indicate_width, Main.indicate_height);
		Indicate.redraw();
	}

	//Indicateにエラーを5秒間出す(期限が来たらスクロール用スレッドが消す)
	private static synchronized void show_indicate_error(String text) {
		indicate_error_text = text;
		indicate_error_until = System.currentTimeMillis() + 5000;

		Graphics2D g = Indicate.get_g();
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC));
		g.setColor(new Color(0, 0, 0, 0));
		g.fillRect(0, 0, Main.indicate_width, Main.indicate_height);
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER));
		g.setColor(new Color(60, 0, 0, 160));
		g.fillRect(0, 0, Main.indicate_width, Main.indicate_height);
		g.setFont(font.deriveFont(32.0f));
		g.setColor(new Color(255, 150, 150));
		FontMetrics metrics = g.getFontMetrics();
		g.drawString(text, 20, (Main.indicate_height - metrics.getHeight()) / 2 + metrics.getAscent());
		Indicate.redraw();
	}

	//親へLOGを送る(失敗しても本処理は止めない)
	private static void send_log(String text) {
		try {
			Main.send_message(Main.message_map(
				"TYPE", "LOG",
				"TEXT", text));
		} catch (Exception ignored) {
		}
	}

	private static synchronized void draw_indicate() {
		if (download_current_id == null) {
			return;
		}
		//キューから削除されていたら描かない
		Optional<PlayItem> item = get_playitem_from_id(download_current_id);
		if (item.isEmpty()) {
			return;
		}
		PlayItem pi = item.get();
		int percent = download_current_percent;

		Indicate.get_g().setComposite(AlphaComposite.getInstance(AlphaComposite.SRC));
		Indicate.get_g().setColor(new Color(0, 0, 0, 0));
		Indicate.get_g().fillRect(0, 0, Main.indicate_width, Main.indicate_height);

		Indicate.get_g().setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER));
		Indicate.get_g().setColor(new Color(0, 0, 0, 128));
		Indicate.get_g().fillRect(0, 0, Main.indicate_width, Main.indicate_height);

		//サムネ
		BufferedImage thumbnail = pi.get_thumbnail();
		int thumb_height = Main.indicate_height;
		int thumb_width = pi.get_thumbnail().getWidth() * thumb_height / pi.get_thumbnail().getHeight();
		Indicate.get_g().setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		Indicate.get_g().drawImage(thumbnail, 0, 0, thumb_width, thumb_height, null);

		//進捗(二段:上がステップの区切り、下がそのステップ内の進捗)
		int step = download_current_step;
		int step_count = download_current_step_count;
		Indicate.get_g().setFont(font.deriveFont(32.0f));
		FontMetrics metrics = Indicate.get_g().getFontMetrics();
		int text_slot = metrics.stringWidth("100%") + 10;

		int bar_height = 20;
		int step_bar_height = 28;
		int bar_x = thumb_width + 50;
		int bar_width = Main.indicate_width - bar_x - 50 - text_slot;
		int bar_y = Main.indicate_height - bar_height - 10;
		int overall_bar_y = bar_y - step_bar_height - 8;
		int text_x = bar_x + bar_width + 10;

		//ステップ表示(ステップごとの区切り。今のステップまで色が付く。少しづつは増えない)
		//セル内に文字は入れず、バーの右に母数\子数の分数表記を出す
		String fraction_text = step_count + "\\" + step;
		int fraction_slot = metrics.stringWidth(fraction_text) + 10;
		int cell_area_width = bar_width + text_slot - fraction_slot;
		int cell_gap = 4;
		int cell_width = (cell_area_width - cell_gap * (step_count - 1)) / step_count;
		for (int s = 1; s <= step_count; s++) {
			int cell_x = bar_x + (s - 1) * (cell_width + cell_gap);
			if (s <= step) {
				Indicate.get_g().setColor(Color.GREEN);
			} else {
				Indicate.get_g().setColor(Color.WHITE);
			}
			Indicate.get_g().fillRect(cell_x, overall_bar_y, cell_width, step_bar_height);
		}
		Indicate.get_g().setColor(Color.WHITE);
		int fraction_y = overall_bar_y + (step_bar_height - metrics.getHeight()) / 2 + metrics.getAscent();
		Indicate.get_g().drawString(fraction_text, bar_x + cell_area_width + 10, fraction_y);
		Indicate.get_g().setFont(font.deriveFont(32.0f));

		//ステップ内バー
		Indicate.get_g().setColor(Color.WHITE);
		Indicate.get_g().fillRect(bar_x, bar_y, bar_width, bar_height);
		Indicate.get_g().setColor(Color.GREEN);
		Indicate.get_g().fillRect(bar_x, bar_y, bar_width * percent / 100, bar_height);
		int text_y = bar_y + (bar_height - metrics.getHeight()) / 2 + metrics.getAscent();
		Indicate.get_g().setColor(Color.WHITE);
		Indicate.get_g().drawString(percent + "%", text_x, text_y);

		//タイトル
		String title_text = "Youtube - " + pi.get_title();
		int title_x = thumb_width + 10;
		int title_limit = Main.indicate_width - title_x - 10;
		Indicate.get_g().setColor(Color.WHITE);
		Indicate.get_g().setFont(font.deriveFont(48.0f));
		FontMetrics title_metrics = Indicate.get_g().getFontMetrics();
		int title_y = title_metrics.getAscent();
		int title_width = title_metrics.stringWidth(title_text);
		if (title_width > title_limit) {
			int cycle = title_width + 50;
			int offset = download_title_scroll % cycle;
			Shape original_clip = Indicate.get_g().getClip();
			Indicate.get_g().setClip(title_x, 0, title_limit, Main.indicate_height);
			Indicate.get_g().drawString(title_text, title_x - offset, title_y);
			Indicate.get_g().drawString(title_text, title_x - offset + cycle, title_y);
			Indicate.get_g().setClip(original_clip);
		} else {
			Indicate.get_g().drawString(title_text, title_x, title_y);
		}

		//追加した人のIP(左にIPから生成したアイコンを付け、テキストはその分右へずらす)
		Indicate.get_g().setColor(new Color(200, 200, 200));
		Indicate.get_g().setFont(font.deriveFont(32.0f));
		FontMetrics adder_metrics = Indicate.get_g().getFontMetrics();
		int adder_y = title_y + title_metrics.getHeight() + adder_metrics.getAscent();
		int icon_size = adder_metrics.getHeight();
		BufferedImage icon = Identicon.generate_icon(pi.get_adder());
		Indicate.get_g().drawImage(icon, title_x, adder_y - adder_metrics.getAscent(), icon_size, icon_size, null);
		Indicate.get_g().drawString(pi.get_adder().getHostAddress() + "が追加", title_x + icon_size + 8, adder_y);

		Indicate.redraw();
	}

	/**
	 * プレイリストにイベントハンドラする
	 */
	public static void add_playqueue_listener(ObservableList.ChangeListener<PlayItem> listener) {
		play_queue.add_listener(listener);
	}

	/**
	 * プレイリストのイベントハンドラを解除する
	 */
	public static void detach_playqueue_listener(ObservableList.ChangeListener<PlayItem> listener) {
		play_queue.remove_listener(listener);
	}

	/**
	 * プレイリストを取る
	 */
	public static ObservableList<PlayItem> get_play_queue() {
		return play_queue;
	}

	/**
	 * プレイアイテムを取る
	 */
	public static Optional<PlayItem> get_playitem_from_id(UUID id) {
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				return Optional.of(play_queue.get(i));
			}
		}

		return Optional.empty();
	}

	//指定したIDの次にあるアイテムを取る(無ければ空)
	public static Optional<PlayItem> get_next_playitem(UUID id) {
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				if (i + 1 < play_queue.size()) {
					return Optional.of(play_queue.get(i + 1));
				}
				return Optional.empty();
			}
		}
		return Optional.empty();
	}

	//指定したIDの前にあるアイテムを取る(無ければ空)
	public static Optional<PlayItem> get_prev_playitem(UUID id) {
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				if (i - 1 >= 0) {
					return Optional.of(play_queue.get(i - 1));
				}
				return Optional.empty();
			}
		}
		return Optional.empty();
	}

	//play_queueの何番目を再生中か(再生していなければ-1)
	public static int get_playing_index() {
		UUID playing_id = Player.get_playing_id();
		if (playing_id == null) {
			return -1;
		}
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(playing_id)) {
				return i;
			}
		}
		return -1;
	}

	//キューからアイテムを削除する(再生中なら次を再生し、次が無ければ停止する)
	public static boolean delete_playitem(UUID id) {
		int index = -1;
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				index = i;
				break;
			}
		}
		if (index < 0) {
			return false;
		}

		//削除するアイテムの次にあったアイテム(再生中を消した時の移動先)
		UUID next_id = null;
		if (index + 1 < play_queue.size()) {
			next_id = play_queue.get(index + 1).get_id();
		}
		boolean is_playing = id.equals(Player.get_playing_id());

		play_queue.remove(index);
		download_queue.remove(id);
		Player.remove_wait_queue(id);

		if (is_playing) {
			if (next_id != null) {
				Player.jump_to(next_id);
			} else {
				Player.stop();
			}
		}
		return true;
	}

	//キューを全部消す(再生中なら停止する)
	public static void clear_queue() {
		boolean playing = Player.get_playing_id() != null;
		while (play_queue.size() > 0) {
			play_queue.remove(play_queue.size() - 1);
		}
		download_queue.clear();
		Player.clear_wait_queue();
		if (playing) {
			Player.stop();
		}
	}

	//キューのアイテムを1つ前と入れ替える
	public static boolean move_playitem_up(UUID id) {
		return move_playitem(id, -1);
	}

	//キューのアイテムを1つ後と入れ替える
	public static boolean move_playitem_down(UUID id) {
		return move_playitem(id, 1);
	}

	//キューのアイテムを指定位置へ移動する(ドラッグ&ドロップ用)
	public static boolean move_playitem_to(UUID id, int target_index) {
		int index = -1;
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				index = i;
				break;
			}
		}
		if (index < 0) {
			return false;
		}
		if (target_index < 0) {
			target_index = 0;
		}
		if (target_index >= play_queue.size()) {
			target_index = play_queue.size() - 1;
		}
		if (target_index == index) {
			return true;
		}
		PlayItem item = play_queue.remove(index);
		play_queue.add(target_index, item);
		return true;
	}

	private static boolean move_playitem(UUID id, int delta) {
		int index = -1;
		for (int i = 0; i < play_queue.size(); i++) {
			if (play_queue.get(i).get_id().equals(id)) {
				index = i;
				break;
			}
		}
		if (index < 0) {
			return false;
		}
		int target = index + delta;
		if (target < 0 || target >= play_queue.size()) {
			return false;
		}
		PlayItem item = play_queue.get(index);
		PlayItem target_item = play_queue.get(target);
		play_queue.set(index, target_item);
		play_queue.set(target, item);
		return true;
	}

	//再生する直前にライブが終わっていたアイテムを、通常の動画としてダウンロードへ回し直す
	public static void requeue_download(PlayItem pi) {
		pi.set_live(false);
		pi.set_downloaded(false);
		download_queue.add(pi.get_id());
	}

	public static boolean add_play(String input_url, InetAddress adder) throws Exception{
		//前後の空白は取り除く
		input_url = input_url.strip();

		//URLとして解釈できないものは受け付けない
		URI url;
		try {
			url = URI.create(input_url);
		} catch (IllegalArgumentException ex) {
			return false;
		}
		if (url.getHost() == null) {
			return false;
		}
		String scheme = url.getScheme();
		if ("http".equals(scheme) == false && "https".equals(scheme) == false) {
			return false;
		}

		//対応サイトの判定(YouTube→ニコニコ→ビリビリの順に試し、当たったサイトの種別と正規化済みURLを使う)
		PlayItemType type = null;
		URI site_url = normalize_youtube_url(url);
		if (site_url != null) {
			type = PlayItemType.YoutubeVideo;
		} else {
			site_url = normalize_niconico_url(url);
			if (site_url != null) {
				type = PlayItemType.NiconicoVideo;
			} else {
				site_url = normalize_bilibili_url(url);
				if (site_url != null) {
					type = PlayItemType.BilibiliVideo;
				}
			}
		}

		if (type != null) {
			url = site_url;

			String video_id;
			String title;
			String author;
			BufferedImage thumbnail;
			Path cache_dir;
			boolean live;

			//動画の概要はキャッシュ(info.json)があればそれを使う。無ければ取得してキャッシュへ書く
			String url_video_id;
			if (type == PlayItemType.YoutubeVideo) {
				url_video_id = get_video_id(url);
			} else if (type == PlayItemType.NiconicoVideo) {
				url_video_id = get_niconico_video_id(url);
			} else {
				url_video_id = get_bilibili_video_id(url);
			}
			Path url_cache_dir = null;
			if (url_video_id != null) {
				url_cache_dir = Main.cache_dir.resolve(url_video_id.replaceAll("[^A-Za-z0-9_-]", "_"));
			}
			JsonNode cached_info = null;
			if (url_cache_dir != null && Files.exists(url_cache_dir.resolve("info.json"))) {
				try {
					cached_info = JSON_MAPPER.readTree(Files.readString(url_cache_dir.resolve("info.json")));
				} catch (Exception ex) {
					cached_info = null;
				}
			}

			if (cached_info != null) {
				video_id = cached_info.get("id").asText();
				title = cached_info.get("title").asText();
				author = cached_info.get("author").asText();
				cache_dir = url_cache_dir;
				//古いキャッシュにはliveが無いので、その場合はfalse
				JsonNode live_node = cached_info.get("live");
				live = live_node != null && live_node.asBoolean(false);
			} else {
				//動画の概要を取得
				JsonNode info = YtDlp.get_info(url);
				video_id = info.get("id").asText().replaceAll("[^A-Za-z0-9_-]", "_");
				title = info.get("title").asText();
				author = info.get("uploader").asText();
				live = YtDlp.is_live(info);

				cache_dir = Main.cache_dir.resolve(video_id);
				Files.createDirectories(cache_dir);

				//次回からは取得しなくて済むよう、概要をキャッシュへ書く
				try {
					Map<String, Object> info_map = new HashMap<>();
					info_map.put("id", video_id);
					info_map.put("title", title);
					info_map.put("author", author);
					info_map.put("live", live);
					Files.writeString(cache_dir.resolve("info.json"), JSON_MAPPER.writeValueAsString(info_map));
				} catch (Exception ex) {
					//キャッシュは書けなくても続行する
				}
			}

			//サムネイルを取得
			Path thumbnail_path = cache_dir.resolve("thumbnail.jpeg");
			if (Files.exists(thumbnail_path)) {
				thumbnail = ImageIO.read(thumbnail_path.toFile());
			} else {
				thumbnail = YtDlp.get_thumbnail(url);
				if (thumbnail == null) {
					throw new IllegalStateException("なぜかサムネがnull");
				}
				ImageIO.write(thumbnail, "jpg", thumbnail_path.toFile());
			}

			PlayItem pi = new PlayItem(
				UUID.randomUUID(),
				LocalDateTime.now(),
				adder,
				url,
				cache_dir.resolve("video.mkv"),
				type,

				title,
				author,
				thumbnail,

				false,
				false,
				0
			);
			pi.set_live(live);

			play_queue.add(pi);
			download_queue.add(pi.get_id());

			return true;
		}

		return false;
	}

	//YouTubeのURLなら、動画IDが取れるものは通常のwatch形式へそろえたURLを返す(YouTubeでなければnull、動画IDが取れなければ元のURLをそのまま返す)
	static URI normalize_youtube_url(URI url) {
		String host = url.getHost();
		if (host.equals("www.youtube.com") || host.equals("youtube.com") || host.equals("m.youtube.com") || host.equals("music.youtube.com") || host.equals("youtu.be")) {
			//動画IDが取れるURL(youtu.be、/shorts/、/live/等)は、通常のwatch形式へそろえる
			//(ショート動画も通常の動画と全く同じ扱いにできる)
			String normalized_id = get_video_id(url);
			if (normalized_id == null && host.equals("youtu.be")) {
				String path = url.getPath();
				if (path != null && path.length() > 1) {
					normalized_id = path.substring(1).split("/")[0];
				}
			}
			if (normalized_id != null && normalized_id.isEmpty() == false) {
				return URI.create("https://www.youtube.com/watch?v=" + normalized_id);
			}
			return url;
		}
		return null;
	}

	static String get_video_id(URI uri) {
		// /shorts/<ID> のようなパス形式
		String path = uri.getPath();
		if (path != null) {
			String[] part_list = path.split("/");
			if (part_list.length >= 3 && (part_list[1].equals("shorts") || part_list[1].equals("live") || part_list[1].equals("embed"))) {
				return part_list[2];
			}
		}

		String query = uri.getQuery();
		if (query == null) {
			return null;
		}
		for (String param : query.split("&")) {
			String[] pair = param.split("=", 2);
			if (pair.length == 2 && pair[0].equals("v")) {
				return pair[1];
			}
		}
		return null;
	}

	//ニコニコ動画のURLなら、動画IDが取れるものは通常のwatch形式へそろえたURLを返す(ニコニコでなければnull、動画IDが取れなければ元のURLをそのまま返す)
	static URI normalize_niconico_url(URI url) {
		String host = url.getHost();
		if (host.equals("www.nicovideo.jp") || host.equals("nicovideo.jp") || host.equals("sp.nicovideo.jp") || host.equals("nico.ms")) {
			String normalized_id = get_niconico_video_id(url);
			if (normalized_id != null && normalized_id.isEmpty() == false) {
				return URI.create("https://www.nicovideo.jp/watch/" + normalized_id);
			}
			return url;
		}
		return null;
	}

	static String get_niconico_video_id(URI uri) {
		// /watch/<ID> 形式(nico.msは /<ID> 形式)
		String path = uri.getPath();
		if (path == null) {
			return null;
		}
		String[] part_list = path.split("/");
		String candidate = null;
		if (part_list.length >= 3 && part_list[1].equals("watch")) {
			candidate = part_list[2];
		} else if (uri.getHost().equals("nico.ms") && part_list.length >= 2) {
			candidate = part_list[1];
		}
		if (candidate == null) {
			return null;
		}
		//IDの形は sm/nm/so + 数字、または数字のみ
		if (candidate.matches("(sm|nm|so)?[0-9]+")) {
			return candidate;
		}
		return null;
	}

	//ビリビリ動画のURLなら、動画IDが取れるものは通常の/video/形式へそろえたURLを返す(ビリビリでなければnull、動画IDが取れなければ元のURLをそのまま返す)
	static URI normalize_bilibili_url(URI url) {
		String host = url.getHost();
		if (host.equals("www.bilibili.com") || host.equals("bilibili.com") || host.equals("m.bilibili.com") || host.equals("b23.tv")) {
			//b23.tvは短縮URLで動画IDが取れないので、そのまま返してyt-dlp側で解決させる
			String normalized_id = get_bilibili_video_id(url);
			if (normalized_id != null && normalized_id.isEmpty() == false) {
				String normalized = "https://www.bilibili.com/video/" + normalized_id;
				//分P指定(p=)は落とすと別のパートがダウンロードされてしまうので保持する
				String query = url.getQuery();
				if (query != null) {
					for (String param : query.split("&")) {
						String[] pair = param.split("=", 2);
						if (pair.length == 2 && pair[0].equals("p")) {
							normalized += "?p=" + pair[1];
							break;
						}
					}
				}
				return URI.create(normalized);
			}
			return url;
		}
		return null;
	}

	static String get_bilibili_video_id(URI uri) {
		// /video/<ID> 形式。地域別ページは /ja/video/<ID> のように前に言語コードが付く
		//(付けたまま yt-dlp へ渡すと bilibili 用の抽出器に当たらず、汎用抽出で失敗する)
		String path = uri.getPath();
		if (path == null) {
			return null;
		}
		String[] part_list = path.split("/");
		int id_index = -1;
		if (part_list.length >= 3 && part_list[1].equals("video")) {
			id_index = 2;
		} else if (part_list.length >= 4 && part_list[2].equals("video")) {
			id_index = 3;
		}
		if (id_index < 0) {
			return null;
		}
		String candidate = part_list[id_index];
		//IDの形は BV + 英数字、または av + 数字
		if (candidate.matches("BV[A-Za-z0-9]+") || candidate.matches("av[0-9]+")) {
			return candidate;
		}
		return null;
	}
}
