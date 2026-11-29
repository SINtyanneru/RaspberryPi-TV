package jp.rumi_room.raspberrypi_tv;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import jp.rumi_room.raspberrypi_tv.Type.DisplayCircle;
import jp.rumi_room.raspberrypi_tv.Type.DisplayFramebuffer;
import jp.rumi_room.raspberrypi_tv.Type.DisplayLine;
import jp.rumi_room.raspberrypi_tv.Type.DisplayObject;
import jp.rumi_room.raspberrypi_tv.Type.DisplayRect;
import jp.rumi_room.raspberrypi_tv.Type.DisplayText;
import jp.rumi_room.raspberrypi_tv.Type.DisplayTriangle;

//DisplayObjectのbuild_args(プロトコルの引数バイト列)の特性テスト
public class DisplayObjectTest {
	private static String hex(byte[] data) {
		StringBuilder builder = new StringBuilder();
		for (byte b : data) {
			builder.append(String.format("%02x", b));
		}
		return builder.toString();
	}

	@Test
	public void 種別コード() {
		assertEquals(0x01, new DisplayRect(0, 0, 0, 0, 0, 0, 0, 0).get_type().get_code());
		assertEquals(0x02, new DisplayTriangle(0, 0, 0, 0, 0, 0, 0, 0, 0, 0).get_type().get_code());
		assertEquals(0x03, new DisplayLine(0, 0, 0, 0, 0, 0, 0, 0).get_type().get_code());
		assertEquals(0x04, new DisplayCircle(0, 0, 0, 0, 0, 0, 0).get_type().get_code());
		assertEquals(0x05, new DisplayText(0, 0, 0, "", 0, 0, 0, 0).get_type().get_code());
		assertEquals(0x06, new DisplayFramebuffer(0, 0, 0, 0, 0, 0).get_type().get_code());
	}

	@Test
	public void 初期状態はidとzが0() {
		DisplayObject object = new DisplayRect(0, 0, 0, 0, 0, 0, 0, 0);
		assertEquals(0, object.get_id());
		assertEquals(0, object.get_z());
	}

	@Test
	public void rectの引数() {
		byte[][] args = new DisplayRect(1, 2, 3, 4, 0x10, 0x20, 0x30, 0x40).build_args();
		assertEquals(2, args.length);
		assertEquals("0000000000000001" + "0000000000000002" + "0000000000000003" + "0000000000000004", hex(args[0]));
		assertEquals("10203040", hex(args[1]));
	}

	@Test
	public void rectの負座標は符号付きで入る() {
		byte[][] args = new DisplayRect(-1, -2, 3, 4, 0, 0, 0, 255).build_args();
		assertEquals("ffffffffffffffff" + "fffffffffffffffe" + "0000000000000003" + "0000000000000004", hex(args[0]));
		assertEquals("000000ff", hex(args[1]));
	}

	@Test
	public void triangleの引数() {
		byte[][] args = new DisplayTriangle(1, 2, 3, 4, 5, 6, 255, 128, 0, 64).build_args();
		assertEquals(2, args.length);
		assertEquals(48, args[0].length);
		assertEquals("0000000000000001" + "0000000000000002" + "0000000000000003" + "0000000000000004" + "0000000000000005" + "0000000000000006", hex(args[0]));
		assertEquals("ff800040", hex(args[1]));
	}

	@Test
	public void lineの引数() {
		byte[][] args = new DisplayLine(10, 20, 30, 40, 1, 2, 3, 4).build_args();
		assertEquals(2, args.length);
		assertEquals("000000000000000a" + "0000000000000014" + "000000000000001e" + "0000000000000028", hex(args[0]));
		assertEquals("01020304", hex(args[1]));
	}

	@Test
	public void circleの引数() {
		byte[][] args = new DisplayCircle(100, 200, 50, 9, 8, 7, 6).build_args();
		assertEquals(2, args.length);
		assertEquals("0000000000000064" + "00000000000000c8" + "0000000000000032", hex(args[0]));
		assertEquals("09080706", hex(args[1]));
	}

	@Test
	public void textの引数() {
		byte[][] args = new DisplayText(1, 2, 48, "ABあ", 1, 2, 3, 4).build_args();
		assertEquals(3, args.length);
		assertEquals("0000000000000001" + "0000000000000002" + "0000000000000030", hex(args[0]));
		assertEquals("01020304", hex(args[1]));
		assertEquals("ABあ", new String(args[2], StandardCharsets.UTF_8));
	}

	@Test
	public void textが255バイトを超えると例外() {
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < 256; i++) {
			builder.append("a");
		}
		try {
			new DisplayText(0, 0, 48, builder.toString(), 0, 0, 0, 0).build_args();
			fail("例外が投げられるはず");
		} catch (IllegalArgumentException ex) {
			assertTrue(ex.getMessage().contains("255"));
		}
	}

	@Test
	public void framebufferの引数() {
		DisplayFramebuffer fb = new DisplayFramebuffer(0, 0, 1920, 1080, 1280, 720);
		byte[][] args = fb.build_args();
		assertEquals(3, args.length);
		assertEquals("0000000000000000" + "0000000000000000" + "0000000000000780" + "0000000000000438", hex(args[0]));
		assertEquals("0000000000000500" + "00000000000002d0", hex(args[1]));
		assertEquals("00", hex(args[2]));
	}

	@Test
	public void framebufferのアルファフラグ() {
		DisplayFramebuffer fb = new DisplayFramebuffer(0, 0, 100, 100, 100, 100);
		fb.set_alpha(true);
		assertEquals("01", hex(fb.build_args()[2]));
	}
}
