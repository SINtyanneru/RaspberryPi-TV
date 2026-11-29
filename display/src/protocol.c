#include "display_internal.h"

static uint64_t read_u64be(const uint8_t *data) {
	uint64_t value = 0;
	for (int i = 0; i < 8; i++) {
		value = (value << 8) | data[i];
	}
	return value;
}

static void write_u32be(uint8_t *data, uint32_t value) {
	for (int i = 3; i >= 0; i--) {
		data[i] = value & 0xFF;
		value >>= 8;
	}
}

static struct display_object *find_object(struct server *server, uint64_t id) {
	struct display_object *object;
	wl_list_for_each(object, &server->objects, link) {
		if (object->id == id) {
			return object;
		}
	}
	return NULL;
}

//--- フレームバッファーの映像受け入れ -------------------------------------
// /tmp/rpitv-buffer-{ID}.sock というUNIXソケットでBGRAの映像を受ける。


static void apply_color(struct display_object *object, const uint8_t *color) {
	object->r = color[0];
	object->g = color[1];
	object->b = color[2];
	object->a = color[3];
}

//テキストのラスタライズキャッシュを捨てる（文字列やサイズが変わったら作り直す）
void text_cache_clear(struct display_object *object) {
	free(object->text_cache);
	object->text_cache = NULL;
	object->text_cache_width = 0;
	object->text_cache_height = 0;
	object->text_cache_font_size = 0;
}

//テキストオブジェクトの文字列を差し替える（dataがNULLなら解放だけ）。
static void set_object_text(struct display_object *object, const uint8_t *data, uint8_t size) {
	text_cache_clear(object);
	free(object->text);
	object->text = NULL;
	if (data == NULL) {
		return;
	}
	object->text = malloc((size_t)size + 1);
	memcpy(object->text, data, size);
	object->text[size] = '\0';
}

//種類ごとの内容（IDと種類の後ろに続く引数列）をオブジェクトへ反映する。
//args[first]から末尾までを使う。形が合わなければ0を返す（その場合オブジェクトは変更しない）。
static int apply_object_args(struct server *server, struct display_object *object, struct proto_arg *args, int argc, int first) {
	const uint8_t *geometry = NULL;
	const uint8_t *color = NULL;
	if (argc - first >= 2) {
		geometry = args[first].data;
		color = args[first + 1].data;
	}
	switch (object->type) {
	case OBJECT_TYPE_RECT:
		if (argc - first != 2 || args[first].size != 32 || args[first + 1].size != 4) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->width = read_u64be(geometry + 16);
		object->height = read_u64be(geometry + 24);
		apply_color(object, color);
		return 1;
	case OBJECT_TYPE_TRIANGLE:
		if (argc - first != 2 || args[first].size != 48 || args[first + 1].size != 4) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->x2 = read_u64be(geometry + 16);
		object->y2 = read_u64be(geometry + 24);
		object->x3 = read_u64be(geometry + 32);
		object->y3 = read_u64be(geometry + 40);
		apply_color(object, color);
		return 1;
	case OBJECT_TYPE_LINE:
		if (argc - first != 2 || args[first].size != 32 || args[first + 1].size != 4) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->x2 = read_u64be(geometry + 16);
		object->y2 = read_u64be(geometry + 24);
		apply_color(object, color);
		return 1;
	case OBJECT_TYPE_CIRCLE:
		if (argc - first != 2 || args[first].size != 24 || args[first + 1].size != 4) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->radius = read_u64be(geometry + 16);
		apply_color(object, color);
		return 1;
	case OBJECT_TYPE_TEXT:
		//引数: 位置とサイズ(24バイト)、色(4バイト)、文字列(UTF-8)
		if (argc - first != 3 || args[first].size != 24 || args[first + 1].size != 4) {
			return 0;
		}
		if (!ensure_font(server)) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->size = read_u64be(geometry + 16);
		apply_color(object, color);
		set_object_text(object, args[first + 2].data, args[first + 2].size);
		return 1;
	case OBJECT_TYPE_FRAMEBUFFER: {
		//引数: 表示位置とサイズ(32バイト)、映像のサイズ(16バイト)、
		//任意でフラグ(1バイト、bit0=アルファ有効)
		int rest = argc - first;
		if ((rest != 2 && rest != 3) || args[first].size != 32 || args[first + 1].size != 16) {
			return 0;
		}
		if (rest == 3 && args[first + 2].size != 1) {
			return 0;
		}
		uint64_t src_width = read_u64be(args[first + 1].data);
		uint64_t src_height = read_u64be(args[first + 1].data + 8);
		if (src_width == 0 || src_height == 0 || src_width > 7680 || src_height > 4320 ||
			src_width * src_height > 3840 * 2160) {
			return 0;
		}
		object->x = read_u64be(geometry);
		object->y = read_u64be(geometry + 8);
		object->width = read_u64be(geometry + 16);
		object->height = read_u64be(geometry + 24);
		object->src_width = src_width;
		object->src_height = src_height;
		object->fb_alpha = (rest == 3 && (args[first + 2].data[0] & 0x01) != 0) ? 1 : 0;
		object->a = 0xFF;
		if (!framebuffer_setup(server, object)) {
			return 0;
		}
		return 1;
	}
	default:
		return 0;
	}
}

//コマンドを処理する。データを返すコマンドは payload に続きのバイト列を入れ、
//payload_length にその長さを返す（呼び出し側がステータスの後に送る）。
uint8_t handle_command(struct server *server, uint8_t command, struct proto_arg *args, int argc, uint8_t *payload, size_t *payload_length) {
	*payload_length = 0;
	//オブジェクトの生成・削除と初期化は、部分再描画の差分では追えないので全面描画にする
	if (command == COMMAND_INIT || command == COMMAND_CREATE_OBJECT ||
		command == COMMAND_DELETE_OBJECT || command == COMMAND_DELETE_ALL_OBJECTS) {
		server->force_full_render = 1;
	}
	switch (command) {
	case COMMAND_INIT:
		//初期化: ここでバックエンドを作り、画面が出る/切り替わる
		if (server->backend != NULL) {
			return STATUS_OK;
		}
		server->backend = create_backend(server);
		if (server->backend == NULL) {
			return STATUS_ERROR;
		}
		//起動前に作られたフレームバッファーにもプレーンを割り当てる
		struct display_object *object;
		wl_list_for_each(object, &server->objects, link) {
			if (object->type == OBJECT_TYPE_FRAMEBUFFER) {
				framebuffer_setup(server, object);
			}
		}
		refresh_framebuffer_layers(server);
		schedule_render(server);
		return STATUS_OK;
	case COMMAND_CREATE_OBJECT: {
		//引数1: ID(u64 BE)、引数2: 種類(u8)、引数3: Z位置(i64 BE)、引数4以降: 種類ごとの内容
		if (argc < 3 || args[0].size != 8 || args[1].size != 1 || args[2].size != 8) {
			fprintf(stderr, "rtv-display: create object: bad args\n");
			return STATUS_ERROR;
		}
		uint8_t type = args[1].data[0];
		if (type != OBJECT_TYPE_RECT && type != OBJECT_TYPE_TRIANGLE && type != OBJECT_TYPE_LINE && type != OBJECT_TYPE_CIRCLE && type != OBJECT_TYPE_TEXT && type != OBJECT_TYPE_FRAMEBUFFER) {
			fprintf(stderr, "rtv-display: create object: unknown type 0x%02X\n", type);
			return STATUS_ERROR;
		}
		uint64_t id = read_u64be(args[0].data);
		int64_t z = (int64_t)read_u64be(args[2].data);
		struct display_object *object = find_object(server, id);
		int is_new = 0;
		if (object == NULL) {
			object = calloc(1, sizeof(*object));
			object->id = id;
			object->server = server;
			object->listen_fd = -1;
			object->client_fd = -1;
			object->plane_layer = -1;
			object->seq = server->next_seq;
			server->next_seq++;
			is_new = 1;
		}
		uint8_t old_type = object->type;
		object->type = type;
		if (!apply_object_args(server, object, args, argc, 3)) {
			fprintf(stderr, "rtv-display: create object: bad args for type 0x%02X\n", type);
			object->type = old_type;
			if (is_new) {
				framebuffer_close(object);
				free(object);
			}
			return STATUS_ERROR;
		}
		object->z = z;
		if (type != OBJECT_TYPE_TEXT) {
			set_object_text(object, NULL, 0);
		}
		if (old_type == OBJECT_TYPE_FRAMEBUFFER && type != OBJECT_TYPE_FRAMEBUFFER) {
			framebuffer_close(object);
		}
		if (is_new) {
			//リストの並びは作成順のまま保つ（描画順はzで決める）
			wl_list_insert(server->objects.prev, &object->link);
		}
		if (type == OBJECT_TYPE_FRAMEBUFFER || old_type == OBJECT_TYPE_FRAMEBUFFER) {
			refresh_framebuffer_layers(server);
		}
		schedule_render(server);
		return STATUS_OK;
	}
	case COMMAND_UPDATE_OBJECT: {
		//引数1: ID(u64 BE)、引数2: Z位置(i64 BE)、引数3以降: 種類ごとの内容（作成と同じ並び）
		if (argc < 2 || args[0].size != 8 || args[1].size != 8) {
			fprintf(stderr, "rtv-display: update object: bad args\n");
			return STATUS_ERROR;
		}
		struct display_object *object = find_object(server, read_u64be(args[0].data));
		if (object == NULL) {
			fprintf(stderr, "rtv-display: update object: no such id\n");
			return STATUS_ERROR;
		}
		int64_t z = (int64_t)read_u64be(args[1].data);
		if (!apply_object_args(server, object, args, argc, 2)) {
			fprintf(stderr, "rtv-display: update object: bad args\n");
			return STATUS_ERROR;
		}
		object->z = z;
		if (object->type == OBJECT_TYPE_FRAMEBUFFER) {
			refresh_framebuffer_layers(server);
		}
		schedule_render(server);
		return STATUS_OK;
	}
	case COMMAND_DELETE_OBJECT: {
		//引数1: ID(u64 BE)
		if (argc != 1 || args[0].size != 8) {
			fprintf(stderr, "rtv-display: delete object: bad args\n");
			return STATUS_ERROR;
		}
		struct display_object *object = find_object(server, read_u64be(args[0].data));
		if (object == NULL) {
			fprintf(stderr, "rtv-display: delete object: no such id\n");
			return STATUS_ERROR;
		}
		int was_framebuffer = object->type == OBJECT_TYPE_FRAMEBUFFER;
		wl_list_remove(&object->link);
		framebuffer_close(object);
		text_cache_clear(object);
		free(object->text);
		free(object);
		if (was_framebuffer) {
			refresh_framebuffer_layers(server);
		}
		schedule_render(server);
		return STATUS_OK;
	}
	case COMMAND_DELETE_ALL_OBJECTS: {
		//引数なし。全オブジェクトを消す。
		if (argc != 0) {
			fprintf(stderr, "rtv-display: delete all objects: bad args\n");
			return STATUS_ERROR;
		}
		struct display_object *object;
		struct display_object *tmp;
		wl_list_for_each_safe(object, tmp, &server->objects, link) {
			wl_list_remove(&object->link);
			framebuffer_close(object);
			text_cache_clear(object);
			free(object->text);
			free(object);
		}
		refresh_framebuffer_layers(server);
		schedule_render(server);
		return STATUS_OK;
	}
	case COMMAND_GET_SIZE: {
		//引数なし。応答はステータスの後に幅(u32 BE)、高さ(u32 BE)。
		//初期化前（バックエンドがまだ無い）ならエラー。
		if (argc != 0 || server->backend == NULL) {
			fprintf(stderr, "rtv-display: get size: not initialized\n");
			return STATUS_ERROR;
		}
		write_u32be(payload, (uint32_t)server->backend->width);
		write_u32be(payload + 4, (uint32_t)server->backend->height);
		*payload_length = 8;
		return STATUS_OK;
	}
	default:
		fprintf(stderr, "rtv-display: unknown command 0x%02X\n", command);
		return STATUS_ERROR;
	}
}

//バッファ先頭のフレームを1つ解釈する。完結していなければ0、
//解釈できたら消費したバイト数を返す。
size_t parse_frame(struct server *server, struct proto_arg *args, uint8_t *command_out, int *argc_out) {
	if (server->in_length < 2) {
		return 0;
	}
	uint8_t command = server->in_buffer[0];
	int argc = server->in_buffer[1];
	size_t pos = 2;
	for (int i = 0; i < argc; i++) {
		if (pos >= server->in_length) {
			return 0;
		}
		uint8_t size = server->in_buffer[pos];
		pos += 1;
		if (pos + size > server->in_length) {
			return 0;
		}
		args[i].data = server->in_buffer + pos;
		args[i].size = size;
		pos += size;
	}
	*command_out = command;
	*argc_out = argc;
	return pos;
}

