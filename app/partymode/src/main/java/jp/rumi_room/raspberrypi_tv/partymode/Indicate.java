package jp.rumi_room.raspberrypi_tv.partymode;

import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;

//ダウンロード進捗インジケーターのフレームバッファ。
//描画はVulkan(VkCanvas)で行い、生ピクセルをUnixドメインソケットでdisplayへ送る。
//Vulkanデバイスが無ければopen_fbが失敗して起動できない(CPU描画への代替はしない)。
public class Indicate {
	private static SocketChannel fb = null;
	private static VkCanvas canvas;

	public static void open_fb(String path) throws IOException {
		fb = SocketChannel.open(UnixDomainSocketAddress.of(path));
		try {
			canvas = new VkCanvas(Main.indicate_width, Main.indicate_height);
		} catch (IOException ex) {
			//標準エラーはRSDF通信に混ざるので、理由はLOGで親へ送ってから落とす
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", "IndicateのVulkan初期化に失敗: " + ex.getMessage()));
			} catch (Exception ignored) {
			}
			throw ex;
		}
		try {
			Main.send_message(Main.message_map(
				"TYPE", "LOG",
				"TEXT", "Indicate Vulkanデバイス: " + canvas.get_device_name()));
		} catch (Exception ignored) {
		}
	}

	//フレーム開始。argbで全面を初期化する
	public static void begin(int argb) {
		canvas.begin(argb);
	}

	public static void fill_rect(int x, int y, int width, int height, int argb) {
		canvas.fill_rect(x, y, width, height, argb);
	}

	public static void draw_image(BufferedImage image, int x, int y, int width, int height) {
		canvas.draw_image(image, x, y, width, height);
	}

	//文字列を描く。yはベースライン
	public static void draw_text(String text, Font font, int x, int y, int argb) {
		canvas.draw_text(text, font, x, y, argb);
	}

	public static void set_clip(int x, int y, int width, int height) {
		canvas.set_clip(x, y, width, height);
	}

	public static void clear_clip() {
		canvas.clear_clip();
	}

	public static FontMetrics font_metrics(Font font) {
		return canvas.font_metrics(font);
	}

	//描いたフレームを1枚送信する(begin〜描画の後に呼ぶ)
	public static void redraw() {
		ByteBuffer buffer;
		try {
			buffer = canvas.end();
		} catch (IOException ex) {
			//描画自体の失敗は回復できないので、理由をLOGで送って落とす
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", "IndicateのVulkan描画に失敗: " + ex.getMessage()));
			} catch (Exception ignored) {
			}
			System.exit(1);
			return;
		}
		try {
			while (buffer.hasRemaining()) {
				fb.write(buffer);
			}
		} catch (Exception ex) {
		}
	}
}
