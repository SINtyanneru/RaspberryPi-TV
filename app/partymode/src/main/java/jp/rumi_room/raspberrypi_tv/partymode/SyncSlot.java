package jp.rumi_room.raspberrypi_tv.partymode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

//同期モニタ用の共有スロット(tmpfs上のファイル群)。
//各プロセスが時刻を取得するたびに自分のファイルへ単調時刻(ns)を書き込み、
//WebUIが読み比べて、各プロセスが生きて時刻を取り続けているかを見せる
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

	//スロットを読む(スペース区切りの数値列。無い・壊れていればnull)
	public static long[] read(String name) {
		try {
			String content = Files.readString(DIR.resolve(name)).trim();
			if (content.length() == 0) {
				return null;
			}
			String[] part_list = content.split(" ");
			long[] value_list = new long[part_list.length];
			for (int i = 0; i < part_list.length; i++) {
				value_list[i] = Long.parseLong(part_list[i]);
			}
			return value_list;
		} catch (Exception ex) {
			return null;
		}
	}
}
