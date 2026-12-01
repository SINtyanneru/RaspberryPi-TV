package jp.rumi_room.raspberrypi_tv.partymode;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

//音声のマスター時計。ALSAの再生位置(hw_ptr)から「いま聞こえている再生位置」を推定する。
//映像はシステム時計で進むが、実際に聞こえる音はDACのレートで進むため、このままだと少しずつズレる。
//Playerはこの推定位置へ再生時計を寄せることで、字幕と進捗をDAC側に同期させる。
public class AudioSync {
	private long stream_base_ms = 0;
	private long epoch_hw0 = 0;
	private long last_hw = -1;
	private long last_estimate_ms = -1;
	private Path status_path = null;

	//新しいストリーム(再生開始・シーク)用に張り直す。hw_ptrはストリーム先頭が0なので絶対位置で見る
	public synchronized void reset_stream(long base_ms) {
		stream_base_ms = base_ms;
		epoch_hw0 = 0;
		last_hw = -1;
		last_estimate_ms = -1;
		status_path = null;
	}

	//hw_ptrとレートから、聞こえている位置(ms)を推定する。使えないサンプルでは直前の推定を返す
	public synchronized long estimate(long hw_ptr, int rate) {
		if (rate <= 0 || hw_ptr < 0) {
			return last_estimate_ms;
		}
		if (last_hw >= 0) {
			long advanced = hw_ptr - last_hw;
			//hw_ptrが戻った、または1秒分以上一気に進んだら、ストリームが作り直された
			//(XRUNからの復帰など)とみなして、最後の推定位置から相対で数え直す
			if (advanced < 0 || advanced > rate) {
				stream_base_ms = last_estimate_ms;
				epoch_hw0 = hw_ptr;
			}
		}
		last_hw = hw_ptr;
		last_estimate_ms = stream_base_ms + (hw_ptr - epoch_hw0) * 1000L / rate;
		return last_estimate_ms;
	}

	//時計へ適用する補正量(ms)。大きいズレは一気に寄せ、小さいズレは少しずつ寄せる
	public static long correction(long error_ms, boolean hard) {
		if (hard || Math.abs(error_ms) > 300) {
			return error_ms;
		}
		long step = error_ms / 4;
		if (step > 10) {
			step = 10;
		}
		if (step < -10) {
			step = -10;
		}
		if (step == 0 && error_ms != 0) {
			step = error_ms > 0 ? 1 : -1;
		}
		return step;
	}

	//statusの本文からstateを取り出す。無い時はnull
	public static String parse_state(String status_text) {
		String value = value_of(status_text, "state");
		return value;
	}

	//statusの本文からhw_ptrを取り出す。無い時は-1
	public static long parse_hw_ptr(String status_text) {
		String value = value_of(status_text, "hw_ptr");
		if (value == null) {
			return -1;
		}
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException ex) {
			return -1;
		}
	}

	//hw_paramsの本文からレートを取り出す。閉じている時は-1
	public static int parse_rate(String hw_params_text) {
		for (String line : hw_params_text.split("\n")) {
			String trimmed = line.trim();
			if (trimmed.startsWith("rate:")) {
				String rest = trimmed.substring("rate:".length()).trim();
				int space = rest.indexOf(' ');
				if (space >= 0) {
					rest = rest.substring(0, space);
				}
				try {
					return Integer.parseInt(rest);
				} catch (NumberFormatException ex) {
					return -1;
				}
			}
		}
		return -1;
	}

	//「名前 : 値」の形の行から値を取り出す
	private static String value_of(String text, String name) {
		for (String line : text.split("\n")) {
			String trimmed = line.trim();
			if (trimmed.startsWith(name)) {
				int colon = trimmed.indexOf(':');
				if (colon >= 0) {
					return trimmed.substring(colon + 1).trim();
				}
			}
		}
		return null;
	}

	//カード内で再生中(RUNNING)のサブストリームのstatusファイルを探す
	public static Path find_running_status(int card_index) {
		Path card_dir = Path.of("/proc/asound/card" + card_index);
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(card_dir, "pcm*p")) {
			for (Path pcm_dir : stream) {
				Path status = pcm_dir.resolve("sub0").resolve("status");
				try {
					String state = parse_state(Files.readString(status));
					if ("RUNNING".equals(state)) {
						return status;
					}
				} catch (IOException ex) {
					//読めないサブストリームは飛ばす
				}
			}
		} catch (IOException ex) {
			//カード自体が無い
		}
		return null;
	}

	//いま聞こえている位置(ms)を返す。取れない時は-1
	public synchronized long read_position_ms(int card_index) {
		if (card_index < 0) {
			return -1;
		}
		for (int retry = 0; retry < 2; retry++) {
			if (status_path == null) {
				status_path = find_running_status(card_index);
				if (status_path == null) {
					return -1;
				}
			}
			try {
				String status_text = Files.readString(status_path);
				if ("RUNNING".equals(parse_state(status_text)) == false) {
					status_path = null;
					continue;
				}
				long hw_ptr = parse_hw_ptr(status_text);
				int rate = parse_rate(Files.readString(status_path.getParent().resolve("hw_params")));
				if (hw_ptr < 0 || rate <= 0) {
					status_path = null;
					continue;
				}
				return estimate(hw_ptr, rate);
			} catch (IOException ex) {
				status_path = null;
			}
		}
		return -1;
	}
}
