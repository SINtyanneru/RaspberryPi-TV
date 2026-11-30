package jp.rumi_room.raspberrypi_tv;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.websocket.WsBinaryMessageContext;
import io.javalin.websocket.WsBinaryMessageHandler;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsCloseHandler;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsConnectHandler;
import io.javalin.websocket.WsMessageContext;
import io.javalin.websocket.WsMessageHandler;
import jp.rumi_room.raspberrypi_tv.Tool.Resource;

public class HTTPServer {
	public static BlockingQueue<byte[]> ws_queue = new LinkedBlockingQueue<>();

	//現在表示すべき子アプリのWebUIポート(0=なし)。イベントとして流すだけだと後から開いたブラウザへ伝わらないので、状態として保持する
	public static volatile int webpage_port = 0;

	//WEBPAGE表示先の通知パケット(0x31+ポート)を作る
	private static byte[] webpage_packet(int port) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		baos.write(new byte[] { 0x31 });
		baos.write(ByteBuffer.allocate(4).putInt(port).array());
		return baos.toByteArray();
	}

	//WEBPAGE表示先の変更を記録し、接続中のブラウザへも知らせる
	public static void set_webpage_port(int port) {
		webpage_port = port;
		try {
			ws_queue.put(webpage_packet(port));
		} catch (Exception ex) {
			Main.logger.print_exception(ex);
		}
	}

	public static void start() {
		//同期モニタ用に、自分の時刻を共有スロットへ書き続ける
		Thread sync_thread = new Thread(new Runnable() {
			@Override
			public void run() {
				while (true) {
					SyncSlot.write("core", String.valueOf(System.nanoTime()));
					try {
						Thread.sleep(100);
					} catch (InterruptedException ex) {
						return;
					}
				}
			}
		});
		sync_thread.setDaemon(true);
		sync_thread.start();

		Javalin app = Javalin.create().start(80);
		app.get("/", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				ctx.redirect("/index.html");
			}
		});

		app.get("/index.html", new Handler() {
			@Override
			public void handle(Context ctx) throws Exception {
				ctx.header("Content-Type", "text/html; charset=UTF-8");
				//古いページをブラウザに残さない(バージョンアップ時に古い画面で動く事故防止)
				ctx.header("Cache-Control", "no-cache");
				ctx.result(Resource.load("/html/index.html").get());
			}
		});

		app.ws("/ws", new Consumer<WsConfig>() {
			@Override
			public void accept(WsConfig ws) {
				ws.onConnect(new WsConnectHandler() {
					@Override
					public void handleConnect(WsConnectContext ctx) {
						try {
							ByteArrayOutputStream baos = new ByteArrayOutputStream();
							baos.write(new byte[] { 0x20 });
							baos.write(ByteBuffer.allocate(4).putInt(Main.VERSION.length()).array());
							baos.write(Main.VERSION.getBytes(StandardCharsets.UTF_8));

							ctx.send(ByteBuffer.wrap(baos.toByteArray()));

							//後から開いたブラウザにも、現在の表示先をすぐ伝える
							ctx.send(ByteBuffer.wrap(webpage_packet(webpage_port)));
						} catch (Exception e) {
							ctx.closeSession();
						}

						new Thread(new Runnable() {
							@Override
							public void run() {
								try {
									//接続が生きている間、キューを送り続ける
									while (ctx.session.isOpen()) {
										byte[] data = ws_queue.poll(1, TimeUnit.SECONDS);
										if (data == null) {
											continue;
										}
										ctx.send(ByteBuffer.wrap(data));
									}
								} catch (InterruptedException ex) {
									return;
								} catch (Exception ex) {
									return;
								}
							}
						}).start();
					}
				});

				ws.onBinaryMessage(new WsBinaryMessageHandler() {
					@Override
					public void handleBinaryMessage(WsBinaryMessageContext ctx) {
						byte[] data = ctx.data();
						ByteArrayInputStream in = new ByteArrayInputStream(data);

						try {
							byte cmd = in.readNBytes(1)[0];

							if (cmd == 0x00) {
								ctx.send(ByteBuffer.wrap(new byte[] { 0x20 }));
								return;
							}

							if (cmd == 0x01) {
								Core.key_queue.put(in.readNBytes(1)[0]);
								return ;
							}
						} catch (Exception ex) {
							return;
						}
					}
				});

				// ws.onClose(new WsCloseHandler() {
				// 	@Override
				// 	public void handleClose(WsCloseContext ctx) {
				// 	}
				// });
			}
		});
	}
}
