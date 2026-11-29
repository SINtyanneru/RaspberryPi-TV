package jp.rumi_room.raspberrypi_tv.partymode;

import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jp.rumi_room.raspberrypi_tv.partymode.Tool.TestPattern;

//待機中のテストパターン表示と、テストトーンの再生
public class PatternTone {
	//テストパターンのテストトーン用ffmpegプロセス
	private static AtomicReference<Process> tone_process = new AtomicReference<>(null);

	//待機中のテストパターン表示
	private static AtomicBoolean pattern_running = new AtomicBoolean(false);
	private static Thread pattern_thread = null;

	//何も再生していない間、RCK-2テストパターンを映像フレームバッファへ流し続ける
	public static void start_pattern() {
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

	public static void stop_pattern() {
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

	//テストトーン(左500Hz・右600Hzのサイン波、振幅0.5)を出す/止める
	public static void toggle_tone() {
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
			command.add(Player.audio_device());
			Process tone = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.appendTo(Main.cache_dir.resolve("ffmpeg.log").toFile())).start();
			tone_process.set(tone);
		} catch (Exception ex) {
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
		}
	}

	public static void stop_tone() {
		Process process = tone_process.getAndSet(null);
		if (process != null) {
			process.destroyForcibly();
		}
	}
}
