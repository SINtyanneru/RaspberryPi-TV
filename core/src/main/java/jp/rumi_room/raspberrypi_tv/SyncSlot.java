package jp.rumi_room.raspberrypi_tv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

//同期モニタ用の共有スロット(tmpfs上のファイル群)。
//各プロセスが時刻を取得するたびに自分のファイルへ単調時刻(ns)を書き込み、
//partymodeのWebUIが読み比べて、各プロセスが生きて時刻を取り続けているかを見せる
public class SyncSlot {
	private static final Path DIR = Path.of("/dev/shm/rtv-sync");
	private static boolean dir_ready = false;

	public static synchronized void write(String name, String content) {
		try {
			if (dir_ready == false) {
				Files.createDirectories(DIR);
				dir_ready = true;
			}
			Path tmp = DIR.resolve(name + ".tmp");
			Files.writeString(tmp, content);
			Files.move(tmp, DIR.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (Exception ignored) {
			//書けなくても本処理は止めない
		}
	}
}
