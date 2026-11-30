#include "display_internal.h"

//最後にフレームが表へ入れ替わった時刻(CLOCK_MONOTONIC、ns)。同期モニタ用
uint64_t last_frame_nsec = 0;
uint64_t frame_count = 0;

static void framebuffer_socket_path(struct display_object *object, char *buffer, size_t size) {
	snprintf(buffer, size, "/tmp/rpitv-buffer-%llu.sock", (unsigned long long)object->id);
}

//ソケットとフレームバッファを片付ける（どの種類のオブジェクトに呼んでも安全）。
//受け取りスレッドを止めて合流する（スレッドがフレームバッファを触らなくなるまで待つ）
static void framebuffer_stop_reader(struct display_object *object) {
	if (object->reader_active == 0) {
		return;
	}
	if (object->client_fd >= 0) {
		//read()で待っているスレッドを起こす（closeだけでは起きないことがある）
		shutdown(object->client_fd, SHUT_RDWR);
	}
	pthread_join(object->reader_thread, NULL);
	object->reader_active = 0;
	object->disconnect_pending = 0;
}

void framebuffer_close(struct display_object *object) {
	//受け取りスレッドが走っていたら、バッファ解放より先に止める
	framebuffer_stop_reader(object);
	if (object->plane != NULL) {
		if (object->server != NULL && object->server->backend != NULL) {
			backend_destroy_plane(object->server->backend, object->plane);
		}
		object->plane = NULL;
	}
	object->plane_layer = -1;
	if (object->client_source != NULL) {
		wl_event_source_remove(object->client_source);
		object->client_source = NULL;
	}
	if (object->client_fd >= 0) {
		close(object->client_fd);
		object->client_fd = -1;
	}
	if (object->listen_source != NULL) {
		wl_event_source_remove(object->listen_source);
		object->listen_source = NULL;
	}
	if (object->listen_fd >= 0) {
		close(object->listen_fd);
		object->listen_fd = -1;
		char path[64];
		framebuffer_socket_path(object, path, sizeof(path));
		unlink(path);
	}
	free(object->frame_front);
	free(object->frame_back);
	object->frame_front = NULL;
	object->frame_back = NULL;
	object->frame_size = 0;
	object->frame_received = 0;
	object->has_frame = 0;
}

static void framebuffer_disconnect_client(struct display_object *object) {
	//受け取りスレッドが走っていたら止める（切断検知で既に終わっている場合も合流する）
	framebuffer_stop_reader(object);
	if (object->client_source != NULL) {
		wl_event_source_remove(object->client_source);
		object->client_source = NULL;
	}
	if (object->client_fd >= 0) {
		close(object->client_fd);
		object->client_fd = -1;
	}
	object->frame_received = 0;
	object->frame_dirty = 0;
}

void refresh_framebuffer_layers(struct server *server);

//受け取りスレッドからイベントループを起こす（パイプへ1バイト書くだけ。満杯なら既に起床予定）
static void framebuffer_wakeup(struct server *server) {
	if (server->wakeup_fd[1] >= 0) {
		ssize_t n = write(server->wakeup_fd[1], "x", 1);
		(void)n;
	}
}

//フレームバッファーの受け取り専用スレッド。描画の速さに関係なく、来たフレームを
//読み切って表バッファへ入れ替える。表示が追いつかないフレームは次のフレームに
//上書きされるだけで、書き込み側（ffmpeg）は決して待たされない。
//その代わり、表示側が合成中のバッファを上書きすることがあり、映像に
//ブロックノイズ（一部だけ新しいフレーム）が入ることがある（本人の了承済み）。
static void *framebuffer_reader_main(void *data) {
	struct display_object *object = data;
	struct server *server = object->server;
	uint32_t last_complete_msec = 0;
	uint32_t last_swap_msec = 0;
	int frame_waited = 0;
	int saw_live = 0;
	for (;;) {
		while (object->frame_received < object->frame_size) {
			uint64_t read_start_usec = now_usec();
			ssize_t n = read(object->client_fd, object->frame_back + object->frame_received, object->frame_size - object->frame_received);
			if (now_usec() - read_start_usec >= 3000) {
				//読み取りが3ms以上待たされた=書き込み側の実時間ペースに追いついている
				frame_waited = 1;
			}
			if (n > 0) {
				object->frame_received += (size_t)n;
				continue;
			}
			if (n < 0 && errno == EINTR) {
				continue;
			}
			//切断またはエラー。後始末はイベントループ側に任せて終わる
			object->disconnect_pending = 1;
			framebuffer_wakeup(server);
			return NULL;
		}
		//1フレーム揃った。ただし、詰まっていた在庫をまとめて吐き出している最中の
		//フレームは表示に回さず捨てて、実時間の流れに戻った所で最新のフレームへ
		//バツンと切り替える（在庫を順番に表示すると早送りのように見えるため）。
		//在庫かどうかの判定は「読み取り側が待たされたか」で行う。実時間の書き込み
		//側は次フレームのデコードと変換に時間がかかるので、読み取りは必ずどこかで
		//待たされる（またはフレームの到着自体に時間がかかる）。在庫の吐き出し中は
		//データが常に用意されていて、待たされることがない。
		uint32_t complete_msec = now_msec();
		int queued = 0;
		ioctl(object->client_fd, FIONREAD, &queued);
		int live = frame_waited != 0 || (last_complete_msec != 0 && complete_msec - last_complete_msec >= 20);
		if (live) {
			saw_live = 1;
		}
		int stale = queued >= (int)(object->frame_size / 2) || live == 0;
		last_complete_msec = complete_msec;
		frame_waited = 0;
		if (stale && (saw_live != 0 || complete_msec - last_swap_msec < 500)) {
			object->frame_received = 0;
			continue;
		}
		//最新のフレームなので表と入れ替える。
		//（在庫でも、実時間フレームを一度も見たことがない書き込み側からは500ms
		//以上何も表示できていない場合に最新を出す。書き込み側が実時間より速い
		//のが通常の状態なら、固まらずに済むための逃げ道）
		last_swap_msec = complete_msec;
		last_frame_nsec = now_nsec();
		frame_count++;
		pthread_mutex_lock(&server->frame_mutex);
		uint8_t *tmp = object->frame_front;
		object->frame_front = object->frame_back;
		object->frame_back = tmp;
		object->frame_received = 0;
		object->has_frame = 1;
		object->frame_dirty = 1;
		pthread_mutex_unlock(&server->frame_mutex);
		framebuffer_wakeup(server);
	}
}

//起床パイプのコールバック（イベントループ側）。切断の後始末と、再描画の予約をする
int framebuffer_wakeup_callback(int fd, uint32_t mask, void *data) {
	struct server *server = data;
	uint8_t buf[64];
	ssize_t n = read(fd, buf, sizeof(buf));
	(void)n;
	int need_render = 0;
	struct display_object *object;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type != OBJECT_TYPE_FRAMEBUFFER) {
			continue;
		}
		if (object->disconnect_pending) {
			//最後のフレームは表示したままにする
			fprintf(stderr, "rtv-display: framebuffer %llu: producer disconnected\n", (unsigned long long)object->id);
			framebuffer_disconnect_client(object);
			continue;
		}
		if (object->frame_dirty) {
			need_render = 1;
		}
	}
	if (need_render) {
		schedule_render(server);
	}
	return 0;
}

//プレーン付きフレームバッファーに新しいフレームがあれば、プレーンへ移してフリップする（描画の先頭で呼ぶ）
void update_framebuffer_planes(struct server *server) {
	struct display_object *object;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type != OBJECT_TYPE_FRAMEBUFFER || object->plane == NULL || object->frame_dirty == 0) {
			continue;
		}
		object->frame_dirty = 0;
		//合成対象のバッファを取り出す（入れ替えだけMutexで守る。中身は上書きされ得る）
		pthread_mutex_lock(&server->frame_mutex);
		uint8_t *frame = object->frame_front;
		pthread_mutex_unlock(&server->frame_mutex);
		if (frame == NULL) {
			continue;
		}
		uint8_t *dst = object->plane_pixels[object->plane_next];
		for (uint64_t row = 0; row < object->src_height; row++) {
			memcpy(dst + row * object->plane_stride,
				frame + row * object->src_width * 4,
				(size_t)object->src_width * 4);
		}
		int flip_result = backend_plane_flip(server->backend, object->plane, dst);
		if (flip_result == 0) {
			object->plane_next ^= 1;
		} else if (flip_result == -EBUSY || flip_result == -EAGAIN) {
			//前のフリップがまだ垂直帰線待ちなだけ。このフレームは捨ててプレーンは維持する
		} else {
			fprintf(stderr, "rtv-display: framebuffer %llu: plane flip failed; falling back to software rendering\n", (unsigned long long)object->id);
			backend_destroy_plane(server->backend, object->plane);
			object->plane = NULL;
			object->plane_layer = -1;
			refresh_framebuffer_layers(server);
			schedule_render(server);
		}
	}
}

static int framebuffer_listen_callback(int fd, uint32_t mask, void *data) {
	struct display_object *object = data;
	int client = accept(fd, NULL, NULL);
	if (client < 0) {
		return 0;
	}
	fcntl(client, F_SETFD, FD_CLOEXEC);
	//接続は1つだけ。前の接続があれば切る。
	if (object->client_fd >= 0) {
		framebuffer_disconnect_client(object);
	}
	object->client_fd = client;
	object->frame_received = 0;
	object->disconnect_pending = 0;
	object->frame_dirty = 0;
	//受け取りは専用スレッドで行う（このfdはブロッキングのままにする）
	if (object->frame_back == NULL || object->frame_size == 0) {
		fprintf(stderr, "rtv-display: framebuffer %llu: no frame buffer; producer rejected\n", (unsigned long long)object->id);
		close(client);
		object->client_fd = -1;
		return 0;
	}
	object->reader_active = 1;
	if (pthread_create(&object->reader_thread, NULL, framebuffer_reader_main, object) != 0) {
		fprintf(stderr, "rtv-display: framebuffer %llu: failed to start reader thread\n", (unsigned long long)object->id);
		object->reader_active = 0;
		close(client);
		object->client_fd = -1;
		return 0;
	}
	fprintf(stderr, "rtv-display: framebuffer %llu: producer connected\n", (unsigned long long)object->id);
	return 0;
}

//ソケットを用意し、映像サイズに合わせてフレームバッファを確保する。
int framebuffer_setup(struct server *server, struct display_object *object) {
	if (object->listen_fd < 0) {
		char path[64];
		framebuffer_socket_path(object, path, sizeof(path));
		unlink(path);
		int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
		if (fd < 0) {
			return 0;
		}
		int flags = fcntl(fd, F_GETFL, 0);
		fcntl(fd, F_SETFL, flags | O_NONBLOCK);
		struct sockaddr_un addr;
		memset(&addr, 0, sizeof(addr));
		addr.sun_family = AF_UNIX;
		snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
		if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(fd, 4) != 0) {
			fprintf(stderr, "rtv-display: framebuffer: cannot bind %s\n", path);
			close(fd);
			return 0;
		}
		object->listen_fd = fd;
		struct wl_event_loop *loop = wl_display_get_event_loop(server->display);
		object->listen_source = wl_event_loop_add_fd(loop, fd, WL_EVENT_READABLE, framebuffer_listen_callback, object);
		fprintf(stderr, "rtv-display: framebuffer socket ready: %s (source %llux%llu, display %llux%llu)\n",
			path,
			(unsigned long long)object->src_width, (unsigned long long)object->src_height,
			(unsigned long long)object->width, (unsigned long long)object->height);
	}
	size_t frame_size = (size_t)object->src_width * (size_t)object->src_height * 4;
	if (object->frame_size != frame_size) {
		//受け取りスレッドが走っている間にバッファを作り直すと危ないので、先に切断する
		if (object->reader_active) {
			framebuffer_disconnect_client(object);
		}
		free(object->frame_front);
		free(object->frame_back);
		object->frame_front = malloc(frame_size);
		object->frame_back = malloc(frame_size);
		if (object->frame_front == NULL || object->frame_back == NULL) {
			free(object->frame_front);
			free(object->frame_back);
			object->frame_front = NULL;
			object->frame_back = NULL;
			object->frame_size = 0;
			object->frame_received = 0;
			object->has_frame = 0;
			return 0;
		}
		object->frame_size = frame_size;
		object->frame_received = 0;
		object->has_frame = 0;
	}
	//バックエンドがあるなら、ハードウェアプレーンの割り当ても試みる。
	//失敗したらソフトウェア描画のまま（planeはNULL）。
	//アルファ有効時はプレーンを使わない（プレーンでは下のソフトウェア
	//描画と画素単位で合成できないため）。既に持っていたら手放す。
	if (server->backend != NULL && object->fb_alpha && object->plane != NULL) {
		backend_destroy_plane(server->backend, object->plane);
		object->plane = NULL;
		object->plane_layer = -1;
	}
	if (server->backend != NULL && !object->fb_alpha) {
		if (object->plane != NULL &&
			(object->plane_src_width != object->src_width || object->plane_src_height != object->src_height)) {
			//映像サイズが変わったら、バッファを作り直すために一度手放す
			backend_destroy_plane(server->backend, object->plane);
			object->plane = NULL;
		}
		if (object->plane == NULL) {
			object->plane = backend_create_plane(server->backend,
				(uint32_t)object->src_width, (uint32_t)object->src_height,
				object->plane_pixels, &object->plane_stride);
			if (object->plane != NULL) {
				object->plane_src_width = object->src_width;
				object->plane_src_height = object->src_height;
				object->plane_next = 0;
			}
		}
		if (object->plane != NULL) {
			int geometry_result = backend_plane_set_geometry(server->backend, object->plane,
				(int)object->x, (int)object->y, (int)object->width, (int)object->height);
			//フリップ待ち(EBUSY)なら、位置と大きさは次のフリップのコミットで反映されるのでプレーンは維持する
			if (geometry_result != 0 && geometry_result != -EBUSY && geometry_result != -EAGAIN) {
				backend_destroy_plane(server->backend, object->plane);
				object->plane = NULL;
			}
		}
	}
	return 1;
}

//フレームバッファーのハードウェアプレーンの重なり順を、オブジェクトの
//z（同点は作成順）に合わせる。プレーンはプライマリ（ソフトウェア描画の
//面）より上に置き、その上のオブジェクトは上位キャンバスへ描く（分割描画）。
//ソフトウェア描画のフレームバッファーより上に来るプレーンや、プレーン
//同士の間に他のオブジェクトが挟まる場合は、順序が逆転してしまうので
//プレーンを手放してソフトウェア描画に落とす。
void refresh_framebuffer_layers(struct server *server) {
	//プレーンや分割描画の構成が変わり得るので、次回は全面描画にする
	server->force_full_render = 1;
	if (server->backend == NULL) {
		return;
	}
	//ソフトウェア描画になっているフレームバッファーのうち最も下のもの
	int have_software = 0;
	int64_t software_z = 0;
	uint64_t software_seq = 0;
	struct display_object *object;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type != OBJECT_TYPE_FRAMEBUFFER || object->plane != NULL || object->listen_fd < 0) {
			continue;
		}
		if (!have_software || object->z < software_z ||
			(object->z == software_z && object->seq < software_seq)) {
			have_software = 1;
			software_z = object->z;
			software_seq = object->seq;
		}
	}
	if (have_software) {
		wl_list_for_each(object, &server->objects, link) {
			if (object->type != OBJECT_TYPE_FRAMEBUFFER || object->plane == NULL) {
				continue;
			}
			if (object->z > software_z ||
				(object->z == software_z && object->seq > software_seq)) {
				fprintf(stderr, "rtv-display: framebuffer %llu: dropping hardware plane to keep z order (a framebuffer above it renders in software)\n",
					(unsigned long long)object->id);
				backend_destroy_plane(server->backend, object->plane);
				object->plane = NULL;
				object->plane_layer = -1;
				schedule_render(server);
			}
		}
	}
	//プレーン同士の間にプレーンでないオブジェクト（UIなど）があると、その
	//オブジェクトは分割描画では上位キャンバスへ行くため、間のプレーンより
	//上に出てしまう。その場合は上側のプレーンを手放す。
	{
		int have_lowest = 0;
		int64_t lowest_z = 0;
		uint64_t lowest_seq = 0;
		wl_list_for_each(object, &server->objects, link) {
			if (object->type != OBJECT_TYPE_FRAMEBUFFER || object->plane == NULL) {
				continue;
			}
			if (!have_lowest || object->z < lowest_z ||
				(object->z == lowest_z && object->seq < lowest_seq)) {
				have_lowest = 1;
				lowest_z = object->z;
				lowest_seq = object->seq;
			}
		}
		if (have_lowest) {
			struct display_object *plane_object;
			wl_list_for_each(plane_object, &server->objects, link) {
				if (plane_object->type != OBJECT_TYPE_FRAMEBUFFER || plane_object->plane == NULL) {
					continue;
				}
				if (plane_object->z == lowest_z && plane_object->seq == lowest_seq) {
					continue;
				}
				int blocked = 0;
				wl_list_for_each(object, &server->objects, link) {
					if (object->type == OBJECT_TYPE_FRAMEBUFFER) {
						continue;
					}
					int above_lowest = object->z > lowest_z ||
						(object->z == lowest_z && object->seq > lowest_seq);
					int below_plane = object->z < plane_object->z ||
						(object->z == plane_object->z && object->seq < plane_object->seq);
					if (above_lowest && below_plane) {
						blocked = 1;
						break;
					}
				}
				if (blocked) {
					fprintf(stderr, "rtv-display: framebuffer %llu: dropping hardware plane to keep z order (an object between planes would render above it)\n",
						(unsigned long long)plane_object->id);
					backend_destroy_plane(server->backend, plane_object->plane);
					plane_object->plane = NULL;
					plane_object->plane_layer = -1;
					schedule_render(server);
				}
			}
		}
	}
	//残ったプレーンへ、下にある順に層（プライマリ直上が0）を割り当てる
	int count = 0;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type == OBJECT_TYPE_FRAMEBUFFER && object->plane != NULL) {
			count++;
		}
	}
	if (count == 0) {
		return;
	}
	struct display_object **order = malloc(sizeof(*order) * (size_t)count);
	if (order == NULL) {
		return;
	}
	int i = 0;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type == OBJECT_TYPE_FRAMEBUFFER && object->plane != NULL) {
			order[i] = object;
			i++;
		}
	}
	qsort(order, (size_t)count, sizeof(*order), compare_objects);
	for (i = 0; i < count; i++) {
		//昇順の先頭が一番下。プライマリ直上を層0として数える
		int layer = i;
		struct display_object *target = order[i];
		if (target->plane_layer == layer) {
			continue;
		}
		int layer_result = backend_plane_set_layer(server->backend, target->plane, layer);
		if (layer_result == -EBUSY || layer_result == -EAGAIN) {
			//フリップ待ちでコミットできなかっただけ。zposは次のフリップのコミットで反映されるので、プレーンは維持する
			target->plane_layer = layer;
		} else if (layer_result != 0) {
			fprintf(stderr, "rtv-display: framebuffer %llu: cannot set plane layer %d; falling back to software rendering\n",
				(unsigned long long)target->id, layer);
			backend_destroy_plane(server->backend, target->plane);
			target->plane = NULL;
			target->plane_layer = -1;
			schedule_render(server);
		} else {
			target->plane_layer = layer;
		}
	}
	free(order);
	//残ったプレーンの状態に合わせて、上位キャンバスと分割境界を更新する
	int final_count = 0;
	int64_t lowest_z = 0;
	uint64_t lowest_seq = 0;
	wl_list_for_each(object, &server->objects, link) {
		if (object->type != OBJECT_TYPE_FRAMEBUFFER || object->plane == NULL) {
			continue;
		}
		if (final_count == 0 || object->z < lowest_z ||
			(object->z == lowest_z && object->seq < lowest_seq)) {
			lowest_z = object->z;
			lowest_seq = object->seq;
		}
		final_count++;
	}
	if (final_count == 0) {
		if (server->top_canvas != NULL) {
			backend_destroy_plane(server->backend, server->top_canvas);
			server->top_canvas = NULL;
		}
		server->split_valid = 0;
		return;
	}
	if (server->top_canvas == NULL) {
		server->top_canvas = backend_create_top_canvas(server->backend, server->top_pixels, &server->top_stride);
		if (server->top_canvas != NULL) {
			backend_plane_set_geometry(server->backend, server->top_canvas, 0, 0, server->backend->width, server->backend->height);
			if (server->top_shadow == NULL) {
				server->top_shadow = calloc((size_t)server->backend->width * server->backend->height, sizeof(uint32_t));
				if (server->top_shadow == NULL) {
					backend_destroy_plane(server->backend, server->top_canvas);
					server->top_canvas = NULL;
				}
			}
		}
	}
	int top_layer_result = 0;
	if (server->top_canvas != NULL) {
		top_layer_result = backend_plane_set_layer(server->backend, server->top_canvas, final_count);
	}
	if (server->top_canvas == NULL ||
		(top_layer_result != 0 && top_layer_result != -EBUSY && top_layer_result != -EAGAIN)) {
		//上位キャンバスを用意できなければ分割描画はできない。
		//全プレーンを手放してソフトウェア描画へ落とす
		fprintf(stderr, "rtv-display: top canvas unavailable; falling back to software rendering\n");
		wl_list_for_each(object, &server->objects, link) {
			if (object->type == OBJECT_TYPE_FRAMEBUFFER && object->plane != NULL) {
				backend_destroy_plane(server->backend, object->plane);
				object->plane = NULL;
				object->plane_layer = -1;
			}
		}
		if (server->top_canvas != NULL) {
			backend_destroy_plane(server->backend, server->top_canvas);
			server->top_canvas = NULL;
		}
		server->split_valid = 0;
		schedule_render(server);
		return;
	}
	server->split_z = lowest_z;
	server->split_seq = lowest_seq;
	server->split_valid = 1;
}

