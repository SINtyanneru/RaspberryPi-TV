#include "display_internal.h"

static void surface_handle_destroy(struct wl_client *client, struct wl_resource *resource) {
	wl_resource_destroy(resource);
}

static void surface_handle_attach(struct wl_client *client, struct wl_resource *resource, struct wl_resource *buffer, int32_t x, int32_t y) {
	struct surface *surface = wl_resource_get_user_data(resource);
	surface->pending_buffer = buffer;
	surface->has_pending_buffer = 1;
}

static void surface_handle_damage(struct wl_client *client, struct wl_resource *resource, int32_t x, int32_t y, int32_t width, int32_t height) {
	//全面再描画するのでダメージ領域は使わない
}

static void surface_handle_frame(struct wl_client *client, struct wl_resource *resource, uint32_t callback_id) {
	struct surface *surface = wl_resource_get_user_data(resource);
	struct wl_resource *callback = wl_resource_create(client, &wl_callback_interface, 1, callback_id);
	wl_list_insert(surface->frame_callbacks.prev, wl_resource_get_link(callback));
}

static void surface_handle_set_opaque_region(struct wl_client *client, struct wl_resource *resource, struct wl_resource *region) {
}

static void surface_handle_set_input_region(struct wl_client *client, struct wl_resource *resource, struct wl_resource *region) {
}

static void surface_handle_commit(struct wl_client *client, struct wl_resource *resource) {
	struct surface *surface = wl_resource_get_user_data(resource);
	if (surface->has_pending_buffer) {
		if (surface->buffer != NULL) {
			wl_buffer_send_release(surface->buffer);
		}
		surface->buffer = surface->pending_buffer;
		surface->pending_buffer = NULL;
		surface->has_pending_buffer = 0;
	}
	surface->server->surface_dirty = 1;
	schedule_render(surface->server);
	send_frame_callbacks(surface);
}

static void surface_handle_set_buffer_transform(struct wl_client *client, struct wl_resource *resource, int32_t transform) {
}

static void surface_handle_set_buffer_scale(struct wl_client *client, struct wl_resource *resource, int32_t scale) {
}

static void surface_handle_damage_buffer(struct wl_client *client, struct wl_resource *resource, int32_t x, int32_t y, int32_t width, int32_t height) {
}

static const struct wl_surface_interface surface_impl = {
	.destroy = surface_handle_destroy,
	.attach = surface_handle_attach,
	.damage = surface_handle_damage,
	.frame = surface_handle_frame,
	.set_opaque_region = surface_handle_set_opaque_region,
	.set_input_region = surface_handle_set_input_region,
	.commit = surface_handle_commit,
	.set_buffer_transform = surface_handle_set_buffer_transform,
	.set_buffer_scale = surface_handle_set_buffer_scale,
	.damage_buffer = surface_handle_damage_buffer,
};

static void surface_destructor(struct wl_resource *resource) {
	struct surface *surface = wl_resource_get_user_data(resource);
	surface->server->force_full_render = 1;
	if (surface->buffer != NULL) {
		wl_buffer_send_release(surface->buffer);
	}
	struct wl_resource *callback;
	struct wl_resource *tmp;
	wl_resource_for_each_safe(callback, tmp, &surface->frame_callbacks) {
		wl_resource_destroy(callback);
	}
	wl_list_remove(&surface->link);
	free(surface);
}

//--- wl_compositor ------------------------------------------------------------

static void compositor_handle_create_surface(struct wl_client *client, struct wl_resource *resource, uint32_t id) {
	struct server *server = wl_resource_get_user_data(resource);
	struct surface *surface = calloc(1, sizeof(*surface));
	surface->server = server;
	wl_list_init(&surface->frame_callbacks);
	surface->resource = wl_resource_create(client, &wl_surface_interface, wl_resource_get_version(resource), id);
	wl_resource_set_implementation(surface->resource, &surface_impl, surface, surface_destructor);
	wl_list_insert(&server->surfaces, &surface->link);
}

static void region_handle_add(struct wl_client *client, struct wl_resource *resource, int32_t x, int32_t y, int32_t width, int32_t height) {
}

static void region_handle_subtract(struct wl_client *client, struct wl_resource *resource, int32_t x, int32_t y, int32_t width, int32_t height) {
}

static const struct wl_region_interface region_impl = {
	.add = region_handle_add,
	.subtract = region_handle_subtract,
};

static void compositor_handle_create_region(struct wl_client *client, struct wl_resource *resource, uint32_t id) {
	//リージョンの内容自体は使わない
	struct wl_resource *region = wl_resource_create(client, &wl_region_interface, 1, id);
	wl_resource_set_implementation(region, &region_impl, NULL, NULL);
}

static const struct wl_compositor_interface compositor_impl = {
	.create_surface = compositor_handle_create_surface,
	.create_region = compositor_handle_create_region,
};

static void compositor_bind(struct wl_client *client, void *data, uint32_t version, uint32_t id) {
	struct wl_resource *resource = wl_resource_create(client, &wl_compositor_interface, version, id);
	wl_resource_set_implementation(resource, &compositor_impl, data, NULL);
}

//--- wl_output ------------------------------------------------------------------

static void output_bind(struct wl_client *client, void *data, uint32_t version, uint32_t id) {
	struct server *server = data;
	struct wl_resource *resource = wl_resource_create(client, &wl_output_interface, version, id);
	wl_resource_set_implementation(resource, NULL, NULL, NULL);
	wl_output_send_geometry(resource, 0, 0, 527, 296, WL_OUTPUT_SUBPIXEL_UNKNOWN, "Rumi", "RaspberryPi TV", WL_OUTPUT_TRANSFORM_NORMAL);
	wl_output_send_mode(resource, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED, server->width, server->height, 60000);
	if (version >= WL_OUTPUT_SCALE_SINCE_VERSION) {
		wl_output_send_scale(resource, 1);
	}
	if (version >= WL_OUTPUT_DONE_SINCE_VERSION) {
		wl_output_send_done(resource);
	}
}

//--- xdg-shell --------------------------------------------------------------------

static void xdg_toplevel_handle_destroy(struct wl_client *client, struct wl_resource *resource) {
	wl_resource_destroy(resource);
}

static void xdg_toplevel_handle_set_title(struct wl_client *client, struct wl_resource *resource, const char *title) {
}

static void xdg_toplevel_handle_set_app_id(struct wl_client *client, struct wl_resource *resource, const char *app_id) {
}

static const struct xdg_toplevel_interface xdg_toplevel_impl = {
	.destroy = xdg_toplevel_handle_destroy,
	.set_title = xdg_toplevel_handle_set_title,
	.set_app_id = xdg_toplevel_handle_set_app_id,
};

static void xdg_surface_handle_destroy(struct wl_client *client, struct wl_resource *resource) {
	wl_resource_destroy(resource);
}

static void xdg_surface_handle_get_toplevel(struct wl_client *client, struct wl_resource *resource, uint32_t id) {
	struct xdg_surface_data *xdg = wl_resource_get_user_data(resource);
	struct server *server = xdg->surface->server;
	struct wl_resource *toplevel = wl_resource_create(client, &xdg_toplevel_interface, wl_resource_get_version(resource), id);
	xdg->toplevel = toplevel;
	wl_resource_set_implementation(toplevel, &xdg_toplevel_impl, xdg, NULL);
	//初期configure: ウィンドウは画面の中央に分数サイズで出す
	int win_w = server->width * WINDOW_WIDTH_FRACTION / 3;
	int win_h = server->height * WINDOW_HEIGHT_FRACTION / 3;
	struct wl_array states;
	wl_array_init(&states);
	enum xdg_toplevel_state *state = wl_array_add(&states, sizeof(*state));
	*state = XDG_TOPLEVEL_STATE_ACTIVATED;
	xdg_toplevel_send_configure(toplevel, win_w, win_h, &states);
	wl_array_release(&states);
	xdg_surface_send_configure(resource, ++server->configure_serial);
}

static void xdg_surface_handle_set_window_geometry(struct wl_client *client, struct wl_resource *resource, int32_t x, int32_t y, int32_t width, int32_t height) {
}

static void xdg_surface_handle_ack_configure(struct wl_client *client, struct wl_resource *resource, uint32_t serial) {
}

static const struct xdg_surface_interface xdg_surface_impl = {
	.destroy = xdg_surface_handle_destroy,
	.get_toplevel = xdg_surface_handle_get_toplevel,
	.set_window_geometry = xdg_surface_handle_set_window_geometry,
	.ack_configure = xdg_surface_handle_ack_configure,
};

static void xdg_surface_destructor(struct wl_resource *resource) {
	struct xdg_surface_data *xdg = wl_resource_get_user_data(resource);
	if (xdg->surface != NULL) {
		xdg->surface->xdg = NULL;
	}
	free(xdg);
}

static void wm_base_handle_destroy(struct wl_client *client, struct wl_resource *resource) {
	wl_resource_destroy(resource);
}

static void wm_base_handle_get_xdg_surface(struct wl_client *client, struct wl_resource *resource, uint32_t id, struct wl_resource *surface_resource) {
	struct surface *surface = wl_resource_get_user_data(surface_resource);
	struct xdg_surface_data *xdg = calloc(1, sizeof(*xdg));
	xdg->surface = surface;
	xdg->resource = wl_resource_create(client, &xdg_surface_interface, wl_resource_get_version(resource), id);
	wl_resource_set_implementation(xdg->resource, &xdg_surface_impl, xdg, xdg_surface_destructor);
	surface->xdg = xdg;
}

static void wm_base_handle_pong(struct wl_client *client, struct wl_resource *resource, uint32_t serial) {
}

static const struct xdg_wm_base_interface wm_base_impl = {
	.destroy = wm_base_handle_destroy,
	.get_xdg_surface = wm_base_handle_get_xdg_surface,
	.pong = wm_base_handle_pong,
};

static void wm_base_bind(struct wl_client *client, void *data, uint32_t version, uint32_t id) {
	struct wl_resource *resource = wl_resource_create(client, &xdg_wm_base_interface, version, id);
	wl_resource_set_implementation(resource, &wm_base_impl, data, NULL);
}

//--- coreとのプロトコル -----------------------------------------------------------

struct backend *create_backend(struct server *server) {
	if (strcmp(server->backend_name, "headless") == 0) {
		return backend_headless_create(server->width, server->height, server->dump_path);
	}
	if (strcmp(server->backend_name, "drm") == 0) {
		return backend_drm_create(server->drm_device, server->width, server->height);
	}
	if (strcmp(server->backend_name, "window") == 0) {
		return backend_window_create(server->display, server->width, server->height);
	}
	fprintf(stderr, "rtv-display: unknown backend '%s'\n", server->backend_name);
	return NULL;
}


//同期モニタ用: 描画が無い間もスロットが古くならないよう、100msごとに書き直す
static struct wl_event_source *sync_timer_source = NULL;

static int sync_timer_callback(void *data) {
	(void)data;
	write_sync_slot(now_nsec());
	wl_event_source_timer_update(sync_timer_source, 100);
	return 0;
}

static int stdin_callback(int fd, uint32_t mask, void *data) {
	struct server *server = data;
	if (mask & (WL_EVENT_HANGUP | WL_EVENT_ERROR)) {
		wl_display_terminate(server->display);
		return 0;
	}
	ssize_t n = read(fd, server->in_buffer + server->in_length, sizeof(server->in_buffer) - server->in_length);
	if (n == 0) {
		//coreが標準入力を閉じた（＝終了した）ので自分も終わる
		fprintf(stderr, "rtv-display: stdin closed, exiting\n");
		wl_display_terminate(server->display);
		return 0;
	}
	if (n < 0) {
		return 0;
	}
	server->in_length += (size_t)n;
	for (;;) {
		struct proto_arg args[MAX_ARGS];
		uint8_t command = 0;
		int argc = 0;
		size_t consumed = parse_frame(server, args, &command, &argc);
		if (consumed == 0) {
			break;
		}
		uint8_t payload[8];
		size_t payload_length = 0;
		uint8_t status = handle_command(server, command, args, argc, payload, &payload_length);
		uint8_t response[1 + 8];
		response[0] = status;
		memcpy(response + 1, payload, payload_length);
		if (write(STDOUT_FILENO, response, 1 + payload_length) < 0) {
			fprintf(stderr, "rtv-display: failed to write response\n");
		}
		memmove(server->in_buffer, server->in_buffer + consumed, server->in_length - consumed);
		server->in_length -= consumed;
	}
	if (server->in_length == sizeof(server->in_buffer)) {
		fprintf(stderr, "rtv-display: protocol buffer overflow, exiting\n");
		wl_display_terminate(server->display);
	}
	return 0;
}

//--- main ---------------------------------------------------------------------------

int main(int argc, char **argv) {
	const char *socket_name = NULL;
	const char *dump_path = "frame.ppm";
	const char *backend_name = "headless";
	const char *drm_device = "/dev/dri/card0";
	int width = 1920;
	int height = 1080;
	for (int i = 1; i < argc; i++) {
		if (strcmp(argv[i], "--version") == 0) {
			printf("%s\n", RTV_DISPLAY_VERSION);
			return 0;
		} else if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) {
			socket_name = argv[++i];
		} else if (strcmp(argv[i], "--dump") == 0 && i + 1 < argc) {
			dump_path = argv[++i];
		} else if (strcmp(argv[i], "--backend") == 0 && i + 1 < argc) {
			backend_name = argv[++i];
		} else if (strcmp(argv[i], "--device") == 0 && i + 1 < argc) {
			drm_device = argv[++i];
		} else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) {
			width = atoi(argv[++i]);
		} else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) {
			height = atoi(argv[++i]);
		}
	}

	struct server server = {0};
	wl_list_init(&server.surfaces);
	wl_list_init(&server.objects);
	server.display = wl_display_create();
	if (server.display == NULL) {
		fprintf(stderr, "rtv-display: wl_display_create failed\n");
		return 1;
	}
	//バックエンドは作らない。初期化コマンド(0x00)が来て初めて画面が出る。
	server.backend_name = backend_name;
	server.dump_path = dump_path;
	server.drm_device = drm_device;
	server.width = width;
	server.height = height;
	wl_global_create(server.display, &wl_compositor_interface, 4, &server, compositor_bind);
	wl_display_init_shm(server.display);
	wl_global_create(server.display, &wl_output_interface, 2, &server, output_bind);
	wl_global_create(server.display, &xdg_wm_base_interface, 2, &server, wm_base_bind);

	const char *name;
	if (socket_name != NULL) {
		if (wl_display_add_socket(server.display, socket_name) != 0) {
			fprintf(stderr, "rtv-display: failed to add socket %s\n", socket_name);
			return 1;
		}
		name = socket_name;
	} else {
		name = wl_display_add_socket_auto(server.display);
		if (name == NULL) {
			fprintf(stderr, "rtv-display: failed to add socket\n");
			return 1;
		}
	}
	struct wl_event_loop *loop = wl_display_get_event_loop(server.display);
	wl_event_loop_add_fd(loop, STDIN_FILENO, WL_EVENT_READABLE, stdin_callback, &server);
	sync_timer_source = wl_event_loop_add_timer(loop, sync_timer_callback, NULL);
	if (sync_timer_source != NULL) {
		wl_event_source_timer_update(sync_timer_source, 100);
	}
	//フレームバッファー受け取りスレッドとの連携（起床パイプとバッファ入れ替え用Mutex）
	pthread_mutex_init(&server.frame_mutex, NULL);
	if (pipe(server.wakeup_fd) == 0) {
		fcntl(server.wakeup_fd[0], F_SETFL, O_NONBLOCK);
		fcntl(server.wakeup_fd[1], F_SETFL, O_NONBLOCK);
		fcntl(server.wakeup_fd[0], F_SETFD, FD_CLOEXEC);
		fcntl(server.wakeup_fd[1], F_SETFD, FD_CLOEXEC);
		server.wakeup_source = wl_event_loop_add_fd(loop, server.wakeup_fd[0], WL_EVENT_READABLE, framebuffer_wakeup_callback, &server);
	} else {
		server.wakeup_fd[0] = -1;
		server.wakeup_fd[1] = -1;
		fprintf(stderr, "rtv-display: wakeup pipe failed\n");
	}
	fprintf(stderr, "rtv-display: listening on %s (%dx%d, backend %s, waiting for init command)\n", name, width, height, backend_name);
	wl_display_run(server.display);
	wl_display_destroy(server.display);
	if (server.backend != NULL) {
		server.backend->destroy(server.backend);
	}
	return 0;
}
