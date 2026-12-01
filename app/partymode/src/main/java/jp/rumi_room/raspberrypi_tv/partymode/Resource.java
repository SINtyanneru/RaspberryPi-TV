package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.*;
import java.util.Optional;

public class Resource {
	public static boolean is_exists(String path) {
		if (Main.class.getResource(path) == null) {
			return false;
		} else {
			return true;
		}
	}

	public static Optional<byte[]> load(String path) {
		InputStream in = Main.class.getResourceAsStream(path);
		if (in == null) {
			return Optional.empty();
		}

		try {
			return Optional.of(in.readAllBytes());
		} catch (IOException ex) {
			//標準エラーはRSDF通信へ合流しているため、ログとして送る
			try {
				Main.send_message(Main.message_map(
					"TYPE", "LOG",
					"TEXT", Main.stack_trace_string(ex)));
			} catch (Exception ignored) {
			}
			return Optional.empty();
		}
	}
}