package jp.rumi_room.raspberrypi_tv.partymode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

//VkCanvasの特性テスト。旧AWT描画と同じシーンを描き、画素を比べる。
//Vulkanデバイスが無い環境ではスキップする(本番では起動失敗になる)
public class VkCanvasTest {
	private final static int WIDTH = 480;
	private final static int HEIGHT = 160;

	private VkCanvas open_canvas() {
		try {
			return new VkCanvas(WIDTH, HEIGHT);
		} catch (IOException ex) {
			Assumptions.abort("Vulkanデバイスが無いのでスキップ: " + ex.getMessage());
			return null;
		}
	}

	@Test
	public void 全透明クリアと半透明背景と文字がAWTと一致する() throws Exception {
		VkCanvas canvas = open_canvas();
		Font font = new Font(Font.SANS_SERIF, Font.PLAIN, 32);

		BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = image.createGraphics();
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC));
		g.setColor(new Color(0, 0, 0, 0));
		g.fillRect(0, 0, WIDTH, HEIGHT);
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER));
		g.setColor(new Color(60, 0, 0, 160));
		g.fillRect(0, 0, WIDTH, HEIGHT);
		g.setFont(font);
		g.setColor(new Color(255, 150, 150));
		FontMetrics metrics = g.getFontMetrics();
		g.drawString("エラー: テスト", 20, (HEIGHT - metrics.getHeight()) / 2 + metrics.getAscent());
		int[] awt_pixel_list = ((DataBufferInt) image.getRaster().getDataBuffer()).getData().clone();

		canvas.begin(0x00000000);
		canvas.fill_rect(0, 0, WIDTH, HEIGHT, 0xA03C0000);
		FontMetrics vk_metrics = canvas.font_metrics(font);
		canvas.draw_text("エラー: テスト", font, 20,
			(HEIGHT - vk_metrics.getHeight()) / 2 + vk_metrics.getAscent(), 0xFFFF9696);
		int[] vk_pixel_list = to_int_list(canvas.end());

		assertEquals(0, count_diff(awt_pixel_list, vk_pixel_list));
	}

	@Test
	public void 画像拡大と矩形とクリップ付き文字がAWTとほぼ一致する() throws Exception {
		VkCanvas canvas = open_canvas();
		Font font = new Font(Font.SANS_SERIF, Font.PLAIN, 32);
		BufferedImage thumbnail = new BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB);
		Graphics2D tg = thumbnail.createGraphics();
		for (int y = 0; y < 120; y++) {
			tg.setColor(new Color(y * 255 / 120, 128, 255 - y * 255 / 120));
			tg.fillRect(0, y, 160, 1);
		}
		tg.dispose();

		BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = image.createGraphics();
		g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER));
		g.setColor(new Color(0, 0, 0, 128));
		g.fillRect(0, 0, WIDTH, HEIGHT);
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.drawImage(thumbnail, 0, 0, 213, HEIGHT, null);
		g.setColor(Color.GREEN);
		g.fillRect(250, 100, 120, 20);
		g.setColor(Color.WHITE);
		g.setFont(font);
		g.setClip(230, 0, 200, HEIGHT);
		g.drawString("とても長いタイトルのテストです", 200, 40);
		int[] awt_pixel_list = ((DataBufferInt) image.getRaster().getDataBuffer()).getData().clone();

		canvas.begin(0x00000000);
		canvas.fill_rect(0, 0, WIDTH, HEIGHT, 0x80000000);
		canvas.draw_image(thumbnail, 0, 0, 213, HEIGHT);
		canvas.fill_rect(250, 100, 120, 20, 0xFF00FF00);
		canvas.set_clip(230, 0, 200, HEIGHT);
		canvas.draw_text("とても長いタイトルのテストです", font, 200, 40, 0xFFFFFFFF);
		canvas.clear_clip();
		int[] vk_pixel_list = to_int_list(canvas.end());

		//差は画像拡大縮小の丸めだけのはず(最大でもチャンネルあたり2)
		int diff_count = count_diff(awt_pixel_list, vk_pixel_list);
		assertTrue(diff_count < WIDTH * HEIGHT / 100, "diff=" + diff_count);
		assertTrue(max_channel_diff(awt_pixel_list, vk_pixel_list) <= 2);
		//画像の外(矩形・文字・背景・クリップ)は完全一致
		for (int y = 0; y < HEIGHT; y++) {
			for (int x = 213; x < WIDTH; x++) {
				assertEquals(awt_pixel_list[y * WIDTH + x], vk_pixel_list[y * WIDTH + x],
					"(" + x + "," + y + ")");
			}
		}
	}

	private int[] to_int_list(ByteBuffer buffer) {
		ByteBuffer copy = ByteBuffer.allocate(buffer.remaining());
		copy.order(ByteOrder.nativeOrder());
		copy.put(buffer.duplicate());
		copy.flip();
		int[] result = new int[copy.remaining() / 4];
		copy.asIntBuffer().get(result);
		return result;
	}

	private int count_diff(int[] a, int[] b) {
		int count = 0;
		for (int i = 0; i < a.length; i++) {
			if (a[i] != b[i]) {
				count++;
			}
		}
		return count;
	}

	private int max_channel_diff(int[] a, int[] b) {
		int max = 0;
		for (int i = 0; i < a.length; i++) {
			for (int c = 0; c < 4; c++) {
				int diff = Math.abs(((a[i] >> (c * 8)) & 0xFF) - ((b[i] >> (c * 8)) & 0xFF));
				if (diff > max) {
					max = diff;
				}
			}
		}
		return max;
	}
}
