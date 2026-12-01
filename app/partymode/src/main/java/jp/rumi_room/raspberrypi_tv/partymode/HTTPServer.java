package jp.rumi_room.raspberrypi_tv.partymode;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import javax.imageio.ImageIO;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.javalin.Javalin;
import io.javalin.http.*;
import io.javalin.http.sse.SseClient;
import jp.rumi_room.raspberrypi_tv.partymode.Tool.Identicon;
import jp.rumi_room.raspberrypi_tv.partymode.Type.ObservableList;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItemType;

public class HTTPServer {
	private final static ObjectMapper OM = new ObjectMapper();

	private static CountDownLatch cdl = new CountDownLatch(1);

	//接続中のSSEクライアント(ダウンロード進捗など、キューの変化以外でもplayqueueを送るために保持する)
	private static List<SseClient> sse_client_list = new CopyOnWriteArrayList<>();

	//キューの一覧をJSON文字列で組み立てる(/api/queueとSSEのplayqueueで共用)
	private static String build_queue_json() throws JsonProcessingException {
		List<Map<String, Object>> queue_list = new ArrayList<>();

		for (int i = 0; i < Core.get_play_queue().size(); i++) {
			PlayItem pi = Core.get_play_queue().get(i);

			Map<String, Object> queue = new HashMap<>();
			queue.put("ID", pi.get_id());
			queue.put("ADD_AT", pi.get_add_at().atOffset(ZoneOffset.ofHours(9)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
			queue.put("ADDER", pi.get_adder().getHostAddress());
			queue.put("SOURCE", pi.get_type().name());
			String title = pi.get_title();
			if (pi.get_type() == PlayItemType.YoutubeVideo) {
				title = "[Youtube]" + title;
			}
			if (pi.get_type() == PlayItemType.NiconicoVideo) {
				title = "[ニコニコ]" + title;
			}
			if (pi.get_type() == PlayItemType.BilibiliVideo) {
				title = "[ビリビリ]" + title;
			}
			queue.put("CONTENTS_TITLE", title);
			queue.put("CONTENTS_AUTHOR", pi.get_author());
			queue.put("LIVE", pi.get_live());
			queue.put("DOWNLOADED", pi.get_downloaded());
			queue.put("ERROR", pi.get_error());
			queue.put("DOWNLOAD_STEP", pi.get_download_step());
			queue.put("DOWNLOAD_STEP_COUNT", pi.get_download_step_count());
			queue.put("DOWNLOAD_PROGRESS", pi.get_download_progress());
			queue_list.add(queue);
		}

		Map<String, Object> result = new HashMap<>();
		result.put("STATUS", true);
		result.put("LIST", queue_list);

		return OM.writeValueAsString(result);
	}

	//パスパラメータのIDをUUIDとして読む(読めなければnull)
	//各プロセスの共有スロットを読み、同期モニタ用のデータを組み立てる
	private static Map<String, Object> build_sync() {
		Map<String, Object> sync = new HashMap<>();
		long now_ns = System.nanoTime();
		String[] name_list = { "core", "partymode", "display" };
		for (String name : name_list) {
			long[] value_list = SyncSlot.read(name);
			if (value_list == null || value_list.length == 0) {
				continue;
			}
			Map<String, Object> entry = new HashMap<>();
			entry.put("time_ns", value_list[0]);
			entry.put("age_ms", (now_ns - value_list[0]) / 1000000L);
			if (name.equals("partymode") && value_list.length > 1) {
				entry.put("position_ms", value_list[1]);
			}
			if (name.equals("display") && value_list.length > 1 && value_list[1] != 0) {
				entry.put("frame_age_ms", (now_ns - value_list[1]) / 1000000L);
			}
			sync.put(name, entry);
		}
		//audio: 音声の時計はスロットを持たないので、partymodeの時刻へ
		//「聞こえている位置と再生時計の差」を足して、他の行と同じ形に乗せる
		Object partymode_entry = sync.get("partymode");
		long[] audio_sync = Player.get_audio_sync();
		if (partymode_entry instanceof Map && audio_sync != null && now_ns - audio_sync[1] < 2000000000L) {
			@SuppressWarnings("unchecked")
			Map<String, Object> pm = (Map<String, Object>) partymode_entry;
			Map<String, Object> entry = new HashMap<>();
			entry.put("time_ns", ((Number) pm.get("time_ns")).longValue() + audio_sync[0] * 1000000L);
			entry.put("age_ms", (now_ns - audio_sync[1]) / 1000000L);
			sync.put("audio", entry);
		}
		return sync;
	}

	private static UUID parse_id(Context ctx) {
		try {
			return UUID.fromString(ctx.pathParam("id"));
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	//playqueueイベントでキューの一覧を送る
	private static void send_playqueue(SseClient client) {
		try {
			client.sendEvent("playqueue", build_queue_json());
		} catch (Exception ex) {
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		}
	}

	//接続中の全クライアントへキューの一覧を送る(ダウンロード進捗の変化などで使う)
	public static void broadcast_playqueue() {
		for (SseClient client : sse_client_list) {
			send_playqueue(client);
		}
	}

	private static final Metrics metrics = new Metrics();

	//メトリクス(同期状態・パフォーマンス・FPS)を組み立ててSSEで送る。
	//クライアントが居なくてもサンプルだけは進める(差分の基準を新しく保つため)
	private static void broadcast_metrics() {
		try {
			Map<String, Object> payload = new HashMap<>();
			payload.put("sync", build_sync());
			payload.putAll(metrics.sample());
			if (Player.get_playing_id() != null) {
				Map<String, Object> video = new HashMap<>();
				video.put("codec", Player.get_video_codec());
				video.put("fps", Player.get_video_fps());
				payload.put("video", video);
			}
			if (sse_client_list.isEmpty()) {
				return;
			}
			String json = OM.writeValueAsString(payload);
			for (SseClient client : sse_client_list) {
				try {
					client.sendEvent("metrics", json);
				} catch (Exception ignored) {
				}
			}
		} catch (Exception ignored) {
		}
	}

	public static void start() {
		try {
			start_server();
		} catch (Exception ex) {
			//起動失敗してもawaitで永久に止まらないようにする(ウェブページだけ死んで、本体は動く)
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", "HTTPServer起動失敗: " + Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		} finally {
			cdl.countDown();
		}
	}

	private static void start_server() {
		Javalin app = Javalin.create().start(81);

		//メトリクスを1秒ごとに送る
		Thread metrics_thread = new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					try {
						Thread.sleep(1000);
					} catch (InterruptedException ignored) {
					}
					broadcast_metrics();
				}
			}
		});
		metrics_thread.setDaemon(true);
		metrics_thread.start();

		app.get("/", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				ctx.header("Content-Type", "text/html; charset=UTF-8");
				//古いページをブラウザに残さない(バージョンアップ時に古い画面で動く事故防止)
				ctx.header("Cache-Control", "no-cache");
				ctx.result(Resource.load("/html/index.html").get());
			}
		});

		//WebDialogライブラリのビルド品
		app.get("/webdialog.js", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				ctx.header("Content-Type", "text/javascript; charset=UTF-8");
				ctx.result(Resource.load("/js/webdialog.js").get());
			}
		});

		app.get("/api/queue", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				try {
					ctx.status(200);
					ctx.header("Content-Type", "text/json; charset=UTF-8");
					ctx.result(build_queue_json());
				} catch (Exception ex) {
					Map<String, Object> error_result = new HashMap<>();
					error_result.put("STATUS", false);

					error_result.put("EX", Main.stack_trace_string(ex));

					ctx.status(500);
					ctx.result(OM.writeValueAsString(error_result));
				}
			}
		});

		app.get("/api/queue/{id}/thumbnail", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				String id = ctx.pathParam("id");
				UUID uuid;
				try {
					uuid = UUID.fromString(id);
				} catch (IllegalArgumentException ex) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}

				Optional<PlayItem> pi = Core.get_playitem_from_id(uuid);
				if (pi.isEmpty() || pi.get().get_thumbnail() == null) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}

				BufferedImage image = pi.get().get_thumbnail();
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				ImageIO.write(image, "jpg", baos);
				ctx.contentType("image/jpeg");
				ctx.result(baos.toByteArray());
			}
		});

		app.get("/api/queue/{id}/identicon", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				String id = ctx.pathParam("id");
				UUID uuid;
				try {
					uuid = UUID.fromString(id);
				} catch (IllegalArgumentException ex) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}

				Optional<PlayItem> pi = Core.get_playitem_from_id(uuid);
				if (pi.isEmpty()) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}

				BufferedImage image = Identicon.generate_icon(pi.get().get_adder());
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				ImageIO.write(image, "png", baos);
				ctx.contentType("image/png");
				ctx.result(baos.toByteArray());
			}
		});

		//ページを開いた人自身の情報(挨拶表示用)とバージョン(表示と更新検知用)
		app.get("/api/self", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				ctx.contentType("application/json");
				ctx.result("{\"IP\": \"" + ctx.ip() + "\", \"VERSION\": \"" + Main.VERSION + "\"}");
			}
		});

		app.get("/api/self/identicon", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				BufferedImage image = Identicon.generate_icon(InetAddress.getByName(ctx.ip()));
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				ImageIO.write(image, "png", baos);
				ctx.contentType("image/png");
				ctx.result(baos.toByteArray());
			}
		});

		app.post("/api/queue/clear", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Core.clear_queue();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/queue/{id}/delete", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				UUID id = parse_id(ctx);
				if (id == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				if (Core.delete_playitem(id) == false) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/queue/{id}/up", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				UUID id = parse_id(ctx);
				if (id == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				if (Core.move_playitem_up(id) == false) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/queue/{id}/down", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				UUID id = parse_id(ctx);
				if (id == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				if (Core.move_playitem_down(id) == false) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/queue/{id}/move", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				UUID id = parse_id(ctx);
				if (id == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				JsonNode root;
				try {
					root = OM.readTree(ctx.body());
				} catch (JsonProcessingException e) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				JsonNode index_node = root.get("INDEX");
				if (index_node == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				if (Core.move_playitem_to(id, index_node.asInt()) == false) {
					ctx.status(404);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/queue", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				JsonNode root;
				try {
					root = OM.readTree(ctx.body());
				} catch (JsonProcessingException e) {
					ctx.status(400);
					return;
				}

				try {
					boolean status = Core.add_play(root.get("URL").asText(), InetAddress.getByName(ctx.ip()));

					if (status) {
						ctx.status(200);
						ctx.result("{\"STATUS\": true}");
					} else {
						ctx.status(400);
						ctx.result("{\"STATUS\": false}");
					}
				} catch (Exception ex) {
					Map<String, Object> error_result = new HashMap<>();
					error_result.put("STATUS", false);

					error_result.put("EX", Main.stack_trace_string(ex));

					ctx.status(500);
					ctx.result(OM.writeValueAsString(error_result));
				}
			}
		});

		app.post("/api/seek", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				JsonNode root;
				try {
					root = OM.readTree(ctx.body());
				} catch (JsonProcessingException e) {
					ctx.status(400);
					return;
				}

				Player.seek(root.get("position_ms").asLong());
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/pause", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.pause();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/play", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.play();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/stop", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.stop();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/prev", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.prev();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/next", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.next();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/fast_forward", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.fast_forward();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/rewind", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				Player.rewind();
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.post("/api/subtitle", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				JsonNode root;
				try {
					root = OM.readTree(ctx.body());
				} catch (JsonProcessingException e) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				JsonNode index_node = root.get("INDEX");
				if (index_node == null) {
					ctx.status(400);
					ctx.result("{\"STATUS\": false}");
					return;
				}
				Player.set_subtitle(index_node.asInt());
				ctx.status(200);
				ctx.result("{\"STATUS\": true}");
			}
		});

		app.sse("/api/sse", new Consumer<SseClient>() {
			@Override
			public void accept(SseClient client) {
				client.keepAlive();
				sse_client_list.add(client);
				client.onClose(new Runnable() {
					@Override
					public void run() {
						sse_client_list.remove(client);
					}
				});
				client.sendEvent("init", "hello");

				final ObservableList.ChangeListener<PlayItem> listener = new ObservableList.ChangeListener<PlayItem>() {
					@Override
					public void on_add(int index, PlayItem element) {
						send_playqueue(client);
					}
					@Override
					public void on_remove(int index, PlayItem element) {
						send_playqueue(client);
					}
					@Override
					public void on_set(int index, PlayItem old_element, PlayItem new_element) {
						send_playqueue(client);
					}
				};
				Core.add_playqueue_listener(listener);
				//接続直後に現在のキューを1回送る
				send_playqueue(client);

				//再生位置の変化をplaytimeイベントで流す
				final Player.PositionListener position_listener = new Player.PositionListener() {
					@Override
					public void on_update() {
						try {
							Map<String, Object> payload = new HashMap<>();
							UUID playing_id = Player.get_playing_id();
							PlayItem playing = playing_id != null ? Core.get_playitem_from_id(playing_id).orElse(null) : null;
							payload.put("playing", playing_id != null);
							payload.put("index", Core.get_playing_index());
							payload.put("paused", Player.is_pause());
							payload.put("title", playing != null ? playing.get_title() : null);
							payload.put("live", playing != null && playing.get_live());
							payload.put("subtitles", Player.get_subtitle_list());
							payload.put("subtitle_selected", Player.get_subtitle_selected());
							payload.put("position_ms", Player.get_position_ms());
							payload.put("duration_ms", Player.get_duration_ms());
							payload.put("sync", build_sync());
							client.sendEvent("playtime", OM.writeValueAsString(payload));
						} catch (Exception ex) {
						}
					}
				};
				Player.add_position_listener(position_listener);
				//接続直後に現在の状態を1回送る
				position_listener.on_update();

				client.onClose(new Runnable() {
					@Override
					public void run() {
						Core.detach_playqueue_listener(listener);
						Player.remove_position_listener(position_listener);
					}
				});
			}
		});

		cdl.countDown();
	}

	public static void await() throws InterruptedException {
		cdl.await();
	}
}
