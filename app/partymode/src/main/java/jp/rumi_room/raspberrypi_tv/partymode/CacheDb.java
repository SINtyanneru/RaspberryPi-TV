package jp.rumi_room.raspberrypi_tv.partymode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;

import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItem;
import jp.rumi_room.raspberrypi_tv.partymode.Type.PlayItemType;

//動画キャッシュの管理DB(SQLite)。キャッシュした動画のタイプ・URL・
//キャッシュ日・最終使用日を記録する。DBファイルはキャッシュディレクトリ内の
//cache.db。DBファイルが無い初回起動時は、SQLite導入前のキャッシュが記録無しに
//残ってしまうため、今までのキャッシュを全クリアしてからDBを作る
public class CacheDb {
	//VIDEO_CACHEの1行分
	public static record Entry(String id, String type, String url, long cached_at, long last_used_at) {
	}

	private static Connection connection = null;

	//DBを開く(無ければ作る)。初回だけ旧キャッシュを全クリアする
	public static synchronized void init(Path cache_dir) throws Exception {
		Path db_path = cache_dir.resolve("cache.db");
		if (Files.exists(db_path) == false) {
			//初回: 今までのキャッシュを全クリアする
			clear_dir(cache_dir);
		}
		if (connection != null) {
			connection.close();
			connection = null;
		}
		Class.forName("org.sqlite.JDBC");
		connection = DriverManager.getConnection("jdbc:sqlite:" + db_path.toAbsolutePath());
		try (Statement statement = connection.createStatement()) {
			statement.executeUpdate("CREATE TABLE IF NOT EXISTS VIDEO_CACHE(ID TEXT PRIMARY KEY, TYPE TEXT NOT NULL, URL TEXT NOT NULL, CACHED_AT INTEGER NOT NULL, LAST_USED_AT INTEGER NOT NULL)");
		}
	}

	//ディレクトリの中身を全部消す(ディレクトリ自体は残す)
	private static void clear_dir(Path dir) throws Exception {
		if (Files.exists(dir) == false) {
			return;
		}
		try (Stream<Path> stream = Files.walk(dir)) {
			for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
				if (path.equals(dir) == false) {
					Files.deleteIfExists(path);
				}
			}
		}
	}

	//ダウンロードが完了した動画を記録する(キャッシュ日・最終使用日とも今)
	public static synchronized void regist(PlayItem pi) {
		upsert(pi, true);
	}

	//キャッシュ済みの動画が使われた時に、最終使用日だけを更新する
	//(行が無ければ新規に記録する)
	public static synchronized void touch(PlayItem pi) {
		upsert(pi, false);
	}

	private static void upsert(PlayItem pi, boolean downloaded_now) {
		if (connection == null) {
			return;
		}
		try {
			long now = System.currentTimeMillis();
			String sql;
			if (downloaded_now) {
				sql = "INSERT INTO VIDEO_CACHE(ID, TYPE, URL, CACHED_AT, LAST_USED_AT) VALUES(?, ?, ?, ?, ?) ON CONFLICT(ID) DO UPDATE SET TYPE = excluded.TYPE, URL = excluded.URL, CACHED_AT = excluded.CACHED_AT, LAST_USED_AT = excluded.LAST_USED_AT";
			} else {
				sql = "INSERT INTO VIDEO_CACHE(ID, TYPE, URL, CACHED_AT, LAST_USED_AT) VALUES(?, ?, ?, ?, ?) ON CONFLICT(ID) DO UPDATE SET LAST_USED_AT = excluded.LAST_USED_AT";
			}
			try (PreparedStatement statement = connection.prepareStatement(sql)) {
				statement.setString(1, cache_id(pi));
				statement.setString(2, type_name(pi.get_type()));
				statement.setString(3, pi.get_url().toString());
				statement.setLong(4, now);
				statement.setLong(5, now);
				statement.executeUpdate();
			}
		} catch (Exception ex) {
			//記録に失敗しても再生は止めない
			log("キャッシュDBへの記録に失敗: " + ex.getMessage());
		}
	}

	//記録を1件取得する(無ければnull)
	public static synchronized Entry get_entry(String id) {
		if (connection == null) {
			return null;
		}
		try (PreparedStatement statement = connection.prepareStatement("SELECT ID, TYPE, URL, CACHED_AT, LAST_USED_AT FROM VIDEO_CACHE WHERE ID = ?")) {
			statement.setString(1, id);
			try (ResultSet result = statement.executeQuery()) {
				if (result.next()) {
					return new Entry(result.getString(1), result.getString(2), result.getString(3), result.getLong(4), result.getLong(5));
				}
			}
		} catch (Exception ex) {
			log("キャッシュDBの取得に失敗: " + ex.getMessage());
		}
		return null;
	}

	//ログ送信(送信に失敗しても何もできないので握りつぶす)
	private static void log(String text) {
		try {
			Main.send_message(Main.message_map(
				"TYPE", "LOG",
				"TEXT", text));
		} catch (Exception ignored) {
		}
	}

	//キャッシュのキーはキャッシュディレクトリ名(サイト側の動画ID)
	private static String cache_id(PlayItem pi) {
		return pi.get_file_path().getParent().getFileName().toString();
	}

	private static String type_name(PlayItemType type) {
		if (type == PlayItemType.YoutubeVideo) {
			return "youtube";
		}
		if (type == PlayItemType.NiconicoVideo) {
			return "niconico";
		}
		if (type == PlayItemType.BilibiliVideo) {
			return "bilibili";
		}
		return type.name();
	}
}
