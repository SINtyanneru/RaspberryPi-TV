package jp.rumi_room.raspberrypi_tv.partymode;

import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;

//Vulkanオフスクリーン描画キャンバス。
//jar単体デプロイを維持するため、ネイティブライブラリは追加せず
//Java FFM(java.lang.foreign)でlibvulkan.so.1を直接呼ぶ。
//描画はbegin()〜end()の間に溜めて、end()でまとめてGPUへ投げ、
//読み戻した生ピクセル(TYPE_INT_ARGBのnative orderと同一のバイト列)を返す。
//ターゲットはプリマルチプライド形式で持ち、ブレンドはONE/ONE_MINUS_SRC_ALPHA。
//読み戻し時にアルファで割って通常のARGBへ戻すので、
//旧AWT描画のSRC_OVERと同じ合成結果になる。
//文字のグリフ生成(カバレッジ)とフォントメトリクスはAWTのまま使い、
//カバレッジをテクスチャとしてアップロードして合成だけVulkanで行う。
//Vulkanデバイスが無い環境ではコンストラクタがIOExceptionを投げる(CPU描画への代替はしない)。
//スレッドセーフではない。呼び出し側で直列化すること。
public class VkCanvas {
	//VkFormat
	private final static int FORMAT_BGRA8 = 44;//VK_FORMAT_B8G8R8A8_UNORM
	private final static int FORMAT_R8 = 9;//VK_FORMAT_R8_UNORM
	//描画モード(シェーダーのmodeと対応)
	private final static int MODE_RECT = 0;
	private final static int MODE_IMAGE = 1;
	private final static int MODE_TEXT = 2;
	//テクスチャキャッシュの上限(超えたら古いものから破棄)
	private final static int IMAGE_CACHE_LIMIT = 16;
	private final static int TEXT_CACHE_LIMIT = 128;
	//文字カバレッジの左右の余白(グリフのはみ出し対策)
	private final static int TEXT_PAD_X = 8;

	private final int canvas_width;
	private final int canvas_height;
	private final Arena arena = Arena.ofShared();
	private final Linker linker = Linker.nativeLinker();

	private MethodHandle vk_create_instance;
	private MethodHandle vk_enumerate_physical_device;
	private MethodHandle vk_get_physical_device_properties;
	private MethodHandle vk_get_physical_device_format_properties;
	private MethodHandle vk_get_physical_device_queue_family_properties;
	private MethodHandle vk_get_physical_device_memory_properties;
	private MethodHandle vk_create_device;
	private MethodHandle vk_get_device_queue;
	private MethodHandle vk_create_image;
	private MethodHandle vk_get_image_memory_requirements;
	private MethodHandle vk_allocate_memory;
	private MethodHandle vk_bind_image_memory;
	private MethodHandle vk_create_image_view;
	private MethodHandle vk_create_buffer;
	private MethodHandle vk_get_buffer_memory_requirements;
	private MethodHandle vk_bind_buffer_memory;
	private MethodHandle vk_map_memory;
	private MethodHandle vk_create_sampler;
	private MethodHandle vk_create_render_pass;
	private MethodHandle vk_create_framebuffer;
	private MethodHandle vk_create_shader_module;
	private MethodHandle vk_destroy_shader_module;
	private MethodHandle vk_create_descriptor_set_layout;
	private MethodHandle vk_create_pipeline_layout;
	private MethodHandle vk_create_graphics_pipeline;
	private MethodHandle vk_create_descriptor_pool;
	private MethodHandle vk_allocate_descriptor_set;
	private MethodHandle vk_update_descriptor_set;
	private MethodHandle vk_free_descriptor_set;
	private MethodHandle vk_create_command_pool;
	private MethodHandle vk_allocate_command_buffer;
	private MethodHandle vk_reset_command_buffer;
	private MethodHandle vk_begin_command_buffer;
	private MethodHandle vk_end_command_buffer;
	private MethodHandle vk_cmd_begin_render_pass;
	private MethodHandle vk_cmd_end_render_pass;
	private MethodHandle vk_cmd_bind_pipeline;
	private MethodHandle vk_cmd_set_viewport;
	private MethodHandle vk_cmd_set_scissor;
	private MethodHandle vk_cmd_bind_descriptor_set;
	private MethodHandle vk_cmd_push_constant;
	private MethodHandle vk_cmd_draw;
	private MethodHandle vk_cmd_pipeline_barrier;
	private MethodHandle vk_cmd_copy_buffer_to_image;
	private MethodHandle vk_cmd_copy_image_to_buffer;
	private MethodHandle vk_queue_submit;
	private MethodHandle vk_create_fence;
	private MethodHandle vk_wait_for_fence;
	private MethodHandle vk_reset_fence;
	private MethodHandle vk_destroy_image;
	private MethodHandle vk_destroy_image_view;
	private MethodHandle vk_destroy_buffer;
	private MethodHandle vk_free_memory;

	private MemorySegment physical_device;
	private int queue_family;
	private MemorySegment device;
	private MemorySegment queue;
	private MemorySegment render_pass;
	private MemorySegment pipeline_layout;
	private MemorySegment pipeline;
	private MemorySegment descriptor_layout;
	private MemorySegment descriptor_pool;
	private MemorySegment sampler_linear;
	private MemorySegment sampler_nearest;
	private MemorySegment command_buffer;
	private MemorySegment fence;
	private MemorySegment target_image;
	private MemorySegment framebuffer;
	private MemorySegment readback_buffer;
	private MemorySegment readback_mapped;
	private MemorySegment staging_buffer = MemorySegment.NULL;
	private MemorySegment staging_memory = MemorySegment.NULL;
	private MemorySegment staging_mapped = MemorySegment.NULL;
	private long staging_size = 0;
	private String device_name = "";

	private final ByteBuffer pixel_buffer;
	private final byte[] pixel_byte_list;
	private final MemorySegment push_segment;

	//フレーム描画中の状態
	private int clear_argb = 0;
	private final ArrayList<Op> op_list = new ArrayList<>();
	private int clip_x;
	private int clip_y;
	private int clip_width;
	private int clip_height;

	private final LinkedHashMap<BufferedImage, Texture> image_cache = new LinkedHashMap<>(16, 0.75f, true);
	private final LinkedHashMap<Long, Texture> image_hash_cache = new LinkedHashMap<>(16, 0.75f, true);
	private final LinkedHashMap<String, Texture> text_cache = new LinkedHashMap<>(16, 0.75f, true);
	private Texture white_texture;
	private final HashMap<Font, FontMetrics> metrics_cache = new HashMap<>();
	private Graphics2D metrics_graphics;

	private static class Texture {
		MemorySegment image = MemorySegment.NULL;
		MemorySegment memory = MemorySegment.NULL;
		MemorySegment view = MemorySegment.NULL;
		MemorySegment descriptor_set = MemorySegment.NULL;
		int width;
		int height;
		int format;
		byte[] pending_data;//アップロード待ちのピクセル(済んだらnull)
	}

	private static class Op {
		int mode;
		int x;
		int y;
		int width;
		int height;
		int argb;
		Texture texture;//MODE_RECTではnull
		int clip_x;
		int clip_y;
		int clip_width;
		int clip_height;
	}

	public VkCanvas(int width, int height) throws IOException {
		canvas_width = width;
		canvas_height = height;
		pixel_buffer = ByteBuffer.allocateDirect(width * height * 4);
		pixel_buffer.order(ByteOrder.nativeOrder());
		pixel_byte_list = new byte[width * height * 4];
		push_segment = arena.allocate(48, 8);
		clip_width = width;
		clip_height = height;

		SymbolLookup lookup;
		try {
			lookup = SymbolLookup.libraryLookup("libvulkan.so.1", arena);
		} catch (IllegalArgumentException ex) {
			throw new IOException("libvulkan.so.1が無い");
		}
		resolve_function(lookup);
		init_device();
		init_target();
		init_pipeline();
		init_command();

		//単色矩形のときにバインドする1x1白テクスチャ
		white_texture = new Texture();
		white_texture.width = 1;
		white_texture.height = 1;
		white_texture.format = FORMAT_BGRA8;
		white_texture.pending_data = new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255};
	}

	public String get_device_name() {
		return device_name;
	}

	//設定ファイル($RTV_BASE_DIR/config.txt、無ければホーム)のGPU_DEVICEを読む。
	//coreの設定画面が書き、display・partymodeが読む。無ければ"AUTO"
	static String read_gpu_device_setting() {
		String base_dir = System.getenv("RTV_BASE_DIR");
		if (base_dir == null || base_dir.isEmpty()) {
			base_dir = System.getProperty("user.home");
		}
		try {
			for (String line : Files.readAllLines(Path.of(base_dir, "config.txt"))) {
				if (line.startsWith("GPU_DEVICE=")) {
					String value = line.substring("GPU_DEVICE=".length()).trim();
					if (value.isEmpty() == false) {
						return value;
					}
				}
			}
		} catch (IOException ex) {
			//設定ファイルが無ければ自動選択
		}
		return "AUTO";
	}

	//フレーム開始。clear_argbで全面を初期化する
	public void begin(int argb) {
		clear_argb = argb;
		op_list.clear();
		clear_clip();
	}

	public void fill_rect(int x, int y, int width, int height, int argb) {
		if (width <= 0 || height <= 0 || (argb >>> 24) == 0) {
			return;
		}
		Op op = new_op(MODE_RECT, x, y, width, height, argb);
		op_list.add(op);
	}

	//画像をbilinear拡大縮小して描く(旧AWTのVALUE_INTERPOLATION_BILINEARと同じ対応付け)
	public void draw_image(BufferedImage image, int x, int y, int width, int height) {
		if (width <= 0 || height <= 0) {
			return;
		}
		Op op = new_op(MODE_IMAGE, x, y, width, height, 0xFFFFFFFF);
		op.texture = image_texture(image);
		op_list.add(op);
	}

	//文字列を描く。yはベースライン(AWTのdrawStringと同じ)
	public void draw_text(String text, Font font, int x, int y, int argb) {
		if (text.isEmpty() || (argb >>> 24) == 0) {
			return;
		}
		Texture texture = text_texture(text, font);
		if (texture == null) {
			return;
		}
		FontMetrics metrics = font_metrics(font);
		Op op = new_op(MODE_TEXT, x - TEXT_PAD_X, y - metrics.getMaxAscent(), texture.width, texture.height, argb);
		op.texture = texture;
		op_list.add(op);
	}

	public void set_clip(int x, int y, int width, int height) {
		clip_x = x;
		clip_y = y;
		clip_width = width;
		clip_height = height;
	}

	public void clear_clip() {
		clip_x = 0;
		clip_y = 0;
		clip_width = canvas_width;
		clip_height = canvas_height;
	}

	//AWTのフォントメトリクス(レイアウト計算は従来どおりこれを使う)
	public FontMetrics font_metrics(Font font) {
		FontMetrics metrics = metrics_cache.get(font);
		if (metrics == null) {
			if (metrics_graphics == null) {
				metrics_graphics = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
			}
			metrics_graphics.setFont(font);
			metrics = metrics_graphics.getFontMetrics();
			metrics_cache.put(font, metrics);
		}
		return metrics;
	}

	private Op new_op(int mode, int x, int y, int width, int height, int argb) {
		Op op = new Op();
		op.mode = mode;
		op.x = x;
		op.y = y;
		op.width = width;
		op.height = height;
		op.argb = argb;
		op.clip_x = clip_x;
		op.clip_y = clip_y;
		op.clip_width = clip_width;
		op.clip_height = clip_height;
		return op;
	}

	//フレーム確定。GPUで描いて読み戻し、生ピクセル(native order)を返す。
	//返るバッファは次回end()で上書きされるので、保持せずすぐ使うこと
	public ByteBuffer end() throws IOException {
		evict_cache();
		upload_pending();

		check(call(vk_reset_command_buffer, command_buffer, 0), "vkResetCommandBuffer");
		MemorySegment begin_info = struct(32, 42);//VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO
		check(call(vk_begin_command_buffer, command_buffer, begin_info), "vkBeginCommandBuffer");

		MemorySegment clear_value = arena.allocate(16, 8);
		float clear_alpha = (clear_argb >>> 24) / 255.0f;
		set_f32(clear_value, 0, ((clear_argb >> 16) & 0xFF) / 255.0f * clear_alpha);
		set_f32(clear_value, 4, ((clear_argb >> 8) & 0xFF) / 255.0f * clear_alpha);
		set_f32(clear_value, 8, (clear_argb & 0xFF) / 255.0f * clear_alpha);
		set_f32(clear_value, 12, clear_alpha);
		MemorySegment pass_begin = struct(64, 43);//VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO
		set_ptr(pass_begin, 16, render_pass);
		set_ptr(pass_begin, 24, framebuffer);
		set_i32(pass_begin, 32 + 8, canvas_width);//renderArea.extent
		set_i32(pass_begin, 32 + 12, canvas_height);
		set_i32(pass_begin, 48, 1);//clearValueCount
		set_ptr(pass_begin, 56, clear_value);
		call_void(vk_cmd_begin_render_pass, command_buffer, pass_begin, 0);

		call_void(vk_cmd_bind_pipeline, command_buffer, 0, pipeline);
		MemorySegment viewport = arena.allocate(24, 8);
		set_f32(viewport, 8, canvas_width);
		set_f32(viewport, 12, canvas_height);
		set_f32(viewport, 20, 1.0f);//maxDepth
		call_void(vk_cmd_set_viewport, command_buffer, 0, 1, viewport);
		MemorySegment scissor = arena.allocate(16, 8);

		for (Op op : op_list) {
			//クリップをキャンバス内へ収める
			int sx = Math.max(op.clip_x, 0);
			int sy = Math.max(op.clip_y, 0);
			int sx1 = Math.min(op.clip_x + op.clip_width, canvas_width);
			int sy1 = Math.min(op.clip_y + op.clip_height, canvas_height);
			if (sx1 <= sx || sy1 <= sy) {
				continue;
			}
			set_i32(scissor, 0, sx);
			set_i32(scissor, 4, sy);
			set_i32(scissor, 8, sx1 - sx);
			set_i32(scissor, 12, sy1 - sy);
			call_void(vk_cmd_set_scissor, command_buffer, 0, 1, scissor);

			set_f32(push_segment, 0, op.x);
			set_f32(push_segment, 4, op.y);
			set_f32(push_segment, 8, op.width);
			set_f32(push_segment, 12, op.height);
			set_f32(push_segment, 16, ((op.argb >> 16) & 0xFF) / 255.0f);
			set_f32(push_segment, 20, ((op.argb >> 8) & 0xFF) / 255.0f);
			set_f32(push_segment, 24, (op.argb & 0xFF) / 255.0f);
			set_f32(push_segment, 28, (op.argb >>> 24) / 255.0f);
			set_f32(push_segment, 32, canvas_width);
			set_f32(push_segment, 36, canvas_height);
			set_i32(push_segment, 40, op.mode);
			//VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT
			call_void(vk_cmd_push_constant, command_buffer, pipeline_layout, 0x1 | 0x10, 0, 48, push_segment);

			Texture texture = op.texture;
			if (texture == null) {
				texture = white_texture;
			}
			MemorySegment set_list = arena.allocate(8, 8);
			set_ptr(set_list, 0, texture.descriptor_set);
			call_void(vk_cmd_bind_descriptor_set, command_buffer, 0, pipeline_layout, 0, 1, set_list, 0, MemorySegment.NULL);
			call_void(vk_cmd_draw, command_buffer, 4, 1, 0, 0);
		}
		call_void(vk_cmd_end_render_pass, command_buffer);

		//読み戻し: COLOR_ATTACHMENT_OPTIMAL -> TRANSFER_SRC_OPTIMAL へ移してバッファへコピー
		image_barrier(target_image,
			0x100, 0x800,//COLOR_ATTACHMENT_WRITE -> TRANSFER_READ
			2, 6,//COLOR_ATTACHMENT_OPTIMAL -> TRANSFER_SRC_OPTIMAL
			0x400, 0x1000);//COLOR_ATTACHMENT_OUTPUT -> TRANSFER
		MemorySegment copy = arena.allocate(56, 8);//VkBufferImageCopy
		set_i32(copy, 16, 1);//imageSubresource.aspectMask = COLOR
		set_i32(copy, 16 + 12, 1);//layerCount
		set_i32(copy, 44, canvas_width);//imageExtent
		set_i32(copy, 48, canvas_height);
		set_i32(copy, 52, 1);
		call_void(vk_cmd_copy_image_to_buffer, command_buffer, target_image, 6, readback_buffer, 1, copy);

		check(call(vk_end_command_buffer, command_buffer), "vkEndCommandBuffer");
		submit_and_wait();

		MemorySegment.copy(readback_mapped, ValueLayout.JAVA_BYTE, 0, pixel_byte_list, 0, pixel_byte_list.length);
		unpremultiply(pixel_byte_list);
		pixel_buffer.clear();
		pixel_buffer.put(pixel_byte_list);
		pixel_buffer.flip();
		return pixel_buffer;
	}

	//プリマルチプライドのBGRAを通常のARGB(native orderのバイト列)へ戻す
	private static void unpremultiply(byte[] byte_list) {
		for (int i = 0; i < byte_list.length; i += 4) {
			int alpha = byte_list[i + 3] & 0xFF;
			if (alpha == 0) {
				byte_list[i] = 0;
				byte_list[i + 1] = 0;
				byte_list[i + 2] = 0;
			} else if (alpha != 255) {
				for (int c = 0; c < 3; c++) {
					int value = ((byte_list[i + c] & 0xFF) * 255 + alpha / 2) / alpha;
					if (value > 255) {
						value = 255;
					}
					byte_list[i + c] = (byte) value;
				}
			}
		}
	}

	//画像テクスチャ(キャッシュ付き)。小さい画像は内容ハッシュでも引く
	//(Identiconのように毎フレーム生成し直される画像でアップロードを繰り返さないため)
	private Texture image_texture(BufferedImage image) {
		Texture texture = image_cache.get(image);
		if (texture != null) {
			return texture;
		}
		int width = image.getWidth();
		int height = image.getHeight();
		int[] argb_list = image.getRGB(0, 0, width, height, null, 0, width);
		Long hash = null;
		if ((long) width * height <= 65536) {
			long h = 0xcbf29ce484222325L ^ width ^ ((long) height << 32);
			for (int argb : argb_list) {
				h ^= argb & 0xFFFFFFFFL;
				h *= 0x100000001b3L;
			}
			hash = h;
			texture = image_hash_cache.get(hash);
			if (texture != null) {
				image_cache.put(image, texture);
				return texture;
			}
		}
		texture = new Texture();
		texture.width = width;
		texture.height = height;
		texture.format = FORMAT_BGRA8;
		byte[] data = new byte[width * height * 4];
		for (int i = 0; i < argb_list.length; i++) {
			int argb = argb_list[i];
			data[i * 4] = (byte) argb;
			data[i * 4 + 1] = (byte) (argb >> 8);
			data[i * 4 + 2] = (byte) (argb >> 16);
			data[i * 4 + 3] = (byte) (argb >> 24);
		}
		texture.pending_data = data;
		image_cache.put(image, texture);
		if (hash != null) {
			image_hash_cache.put(hash, texture);
		}
		return texture;
	}

	//文字カバレッジテクスチャ(キャッシュ付き)。AWTで白文字を描いたアルファ面を使う
	private Texture text_texture(String text, Font font) {
		String key = font.getFamily() + "/" + font.getStyle() + "/" + font.getSize2D() + "/" + text;
		Texture texture = text_cache.get(key);
		if (texture != null) {
			return texture;
		}
		FontMetrics metrics = font_metrics(font);
		int width = metrics.stringWidth(text) + TEXT_PAD_X * 2;
		int height = metrics.getMaxAscent() + metrics.getMaxDescent();
		if (width <= TEXT_PAD_X * 2 || height <= 0) {
			return null;
		}
		BufferedImage coverage = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
		Graphics2D g = coverage.createGraphics();
		g.setFont(font);
		g.setColor(java.awt.Color.WHITE);
		g.drawString(text, TEXT_PAD_X, metrics.getMaxAscent());
		g.dispose();
		texture = new Texture();
		texture.width = width;
		texture.height = height;
		texture.format = FORMAT_R8;
		texture.pending_data = ((DataBufferByte) coverage.getRaster().getDataBuffer()).getData().clone();
		text_cache.put(key, texture);
		return texture;
	}

	//キャッシュ上限を超えた分を古い順に破棄する(今フレームで使うものは除く)
	private void evict_cache() {
		HashSet<Texture> used_set = new HashSet<>();
		used_set.add(white_texture);
		for (Op op : op_list) {
			if (op.texture != null) {
				used_set.add(op.texture);
			}
		}
		evict_map(image_cache, IMAGE_CACHE_LIMIT, used_set);
		evict_map(image_hash_cache, IMAGE_CACHE_LIMIT, used_set);
		evict_map(text_cache, TEXT_CACHE_LIMIT, used_set);
	}

	private <K> void evict_map(LinkedHashMap<K, Texture> cache, int limit, HashSet<Texture> used_set) {
		while (cache.size() > limit) {
			K oldest_key = null;
			Texture oldest = null;
			for (java.util.Map.Entry<K, Texture> entry : cache.entrySet()) {
				if (used_set.contains(entry.getValue()) == false) {
					oldest_key = entry.getKey();
					oldest = entry.getValue();
					break;
				}
			}
			if (oldest_key == null) {
				break;
			}
			cache.remove(oldest_key);
			//同じテクスチャを指す他のキャッシュからも外してから破棄する
			if (image_cache.containsValue(oldest) == false
				&& image_hash_cache.containsValue(oldest) == false
				&& text_cache.containsValue(oldest) == false) {
				destroy_texture(oldest);
			}
		}
	}

	private void destroy_texture(Texture texture) {
		if (texture.descriptor_set.equals(MemorySegment.NULL) == false) {
			MemorySegment set_list = arena.allocate(8, 8);
			set_ptr(set_list, 0, texture.descriptor_set);
			call(vk_free_descriptor_set, device, descriptor_pool, 1, set_list);
			texture.descriptor_set = MemorySegment.NULL;
		}
		if (texture.view.equals(MemorySegment.NULL) == false) {
			call_void(vk_destroy_image_view, device, texture.view, MemorySegment.NULL);
			texture.view = MemorySegment.NULL;
		}
		if (texture.image.equals(MemorySegment.NULL) == false) {
			call_void(vk_destroy_image, device, texture.image, MemorySegment.NULL);
			texture.image = MemorySegment.NULL;
		}
		if (texture.memory.equals(MemorySegment.NULL) == false) {
			call_void(vk_free_memory, device, texture.memory, MemorySegment.NULL);
			texture.memory = MemorySegment.NULL;
		}
		texture.pending_data = null;
	}

	//アップロード待ちテクスチャをまとめてGPUへ送る
	private void upload_pending() throws IOException {
		ArrayList<Texture> pending_list = new ArrayList<>();
		if (white_texture.pending_data != null) {
			pending_list.add(white_texture);
		}
		for (Op op : op_list) {
			if (op.texture != null && op.texture.pending_data != null && pending_list.contains(op.texture) == false) {
				pending_list.add(op.texture);
			}
		}
		if (pending_list.isEmpty()) {
			return;
		}
		long total = 0;
		for (Texture texture : pending_list) {
			total += (texture.pending_data.length + 255) & ~255L;
		}
		ensure_staging(total);

		for (Texture texture : pending_list) {
			MemorySegment[] image_memory = create_image_with_memory(texture.width, texture.height, texture.format,
				0x2 | 0x4);//TRANSFER_DST | SAMPLED
			texture.image = image_memory[0];
			texture.memory = image_memory[1];
			texture.view = create_image_view(texture.image, texture.format);
			texture.descriptor_set = allocate_descriptor_set(texture);
		}

		check(call(vk_reset_command_buffer, command_buffer, 0), "vkResetCommandBuffer");
		MemorySegment begin_info = struct(32, 42);
		check(call(vk_begin_command_buffer, command_buffer, begin_info), "vkBeginCommandBuffer");
		long offset = 0;
		for (Texture texture : pending_list) {
			MemorySegment.copy(texture.pending_data, 0, staging_mapped, ValueLayout.JAVA_BYTE, offset, texture.pending_data.length);
			image_barrier(texture.image,
				0, 0x1000,//(なし) -> TRANSFER_WRITE
				0, 7,//UNDEFINED -> TRANSFER_DST_OPTIMAL
				0x1, 0x1000);//TOP_OF_PIPE -> TRANSFER
			MemorySegment copy = arena.allocate(56, 8);//VkBufferImageCopy
			set_i64(copy, 0, offset);//bufferOffset
			set_i32(copy, 16, 1);//aspectMask = COLOR
			set_i32(copy, 16 + 12, 1);//layerCount
			set_i32(copy, 44, texture.width);
			set_i32(copy, 48, texture.height);
			set_i32(copy, 52, 1);
			call_void(vk_cmd_copy_buffer_to_image, command_buffer, staging_buffer, texture.image, 7, 1, copy);
			image_barrier(texture.image,
				0x1000, 0x20,//TRANSFER_WRITE -> SHADER_READ
				7, 5,//TRANSFER_DST_OPTIMAL -> SHADER_READ_ONLY_OPTIMAL
				0x1000, 0x80);//TRANSFER -> FRAGMENT_SHADER
			offset += (texture.pending_data.length + 255) & ~255L;
			texture.pending_data = null;
		}
		check(call(vk_end_command_buffer, command_buffer), "vkEndCommandBuffer");
		submit_and_wait();
	}

	private void ensure_staging(long size) throws IOException {
		if (staging_size >= size) {
			return;
		}
		if (staging_buffer.equals(MemorySegment.NULL) == false) {
			call_void(vk_destroy_buffer, device, staging_buffer, MemorySegment.NULL);
			call_void(vk_free_memory, device, staging_memory, MemorySegment.NULL);
		}
		MemorySegment[] buffer_memory = create_buffer_with_memory(size, 0x1,//TRANSFER_SRC
			0x2 | 0x4);//HOST_VISIBLE | HOST_COHERENT
		staging_buffer = buffer_memory[0];
		staging_memory = buffer_memory[1];
		staging_size = size;
		staging_mapped = map_memory(staging_memory, size);
	}

	private void submit_and_wait() throws IOException {
		MemorySegment command_list = arena.allocate(8, 8);
		set_ptr(command_list, 0, command_buffer);
		MemorySegment submit = struct(72, 4);//VK_STRUCTURE_TYPE_SUBMIT_INFO
		set_i32(submit, 40, 1);//commandBufferCount
		set_ptr(submit, 48, command_list);
		check(call(vk_queue_submit, queue, 1, submit, fence), "vkQueueSubmit");
		MemorySegment fence_list = arena.allocate(8, 8);
		set_ptr(fence_list, 0, fence);
		check(call(vk_wait_for_fence, device, 1, fence_list, 1, -1L), "vkWaitForFences");
		check(call(vk_reset_fence, device, 1, fence_list), "vkResetFences");
	}

	private void image_barrier(MemorySegment image, int src_access, int dst_access,
		int old_layout, int new_layout, int src_stage, int dst_stage) {
		MemorySegment barrier = struct(72, 45);//VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER
		set_i32(barrier, 16, src_access);
		set_i32(barrier, 20, dst_access);
		set_i32(barrier, 24, old_layout);
		set_i32(barrier, 28, new_layout);
		set_i32(barrier, 32, -1);//srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED
		set_i32(barrier, 36, -1);
		set_ptr(barrier, 40, image);
		set_i32(barrier, 48, 1);//subresourceRange.aspectMask = COLOR
		set_i32(barrier, 48 + 8, 1);//levelCount
		set_i32(barrier, 48 + 16, 1);//layerCount
		call_void(vk_cmd_pipeline_barrier, command_buffer, src_stage, dst_stage, 0,
			0, MemorySegment.NULL, 0, MemorySegment.NULL, 1, barrier);
	}

	private MemorySegment allocate_descriptor_set(Texture texture) throws IOException {
		MemorySegment layout_list = arena.allocate(8, 8);
		set_ptr(layout_list, 0, descriptor_layout);
		MemorySegment alloc = struct(40, 34);//VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO
		set_ptr(alloc, 16, descriptor_pool);
		set_i32(alloc, 24, 1);//descriptorSetCount
		set_ptr(alloc, 32, layout_list);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_allocate_descriptor_set, device, alloc, out), "vkAllocateDescriptorSets");
		MemorySegment set = get_ptr(out, 0);

		MemorySegment image_info = arena.allocate(24, 8);//VkDescriptorImageInfo
		if (texture.format == FORMAT_R8) {
			set_ptr(image_info, 0, sampler_nearest);
		} else {
			set_ptr(image_info, 0, sampler_linear);
		}
		set_ptr(image_info, 8, texture.view);
		set_i32(image_info, 16, 5);//SHADER_READ_ONLY_OPTIMAL
		MemorySegment write = struct(64, 35);//VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET
		set_ptr(write, 16, set);
		set_i32(write, 32, 1);//descriptorCount
		set_i32(write, 36, 1);//COMBINED_IMAGE_SAMPLER
		set_ptr(write, 40, image_info);
		call_void(vk_update_descriptor_set, device, 1, write, 0, MemorySegment.NULL);
		return set;
	}

	private void check_format(int format, int wanted_feature, String format_name) throws IOException {
		MemorySegment format_prop = arena.allocate(12, 8);//VkFormatProperties
		call_void(vk_get_physical_device_format_properties, physical_device, format, format_prop);
		int optimal_feature = get_i32(format_prop, 4);//optimalTilingFeatures
		if ((optimal_feature & wanted_feature) != wanted_feature) {
			throw new IOException("Vulkanの" + format_name + "に必要機能が無い: 0x"
				+ Integer.toHexString(optimal_feature));
		}
	}

	private void init_device() throws IOException {
		MemorySegment app_name = arena.allocateFrom("partymode");
		MemorySegment app_info = struct(48, 0);//VK_STRUCTURE_TYPE_APPLICATION_INFO
		set_ptr(app_info, 16, app_name);
		set_i32(app_info, 44, 4198400);//apiVersion = VK_API_VERSION_1_1
		MemorySegment instance_info = struct(64, 1);//VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
		set_ptr(instance_info, 24, app_info);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_instance, instance_info, MemorySegment.NULL, out), "vkCreateInstance");
		MemorySegment instance = get_ptr(out, 0);

		MemorySegment count = arena.allocate(4, 8);
		check(call(vk_enumerate_physical_device, instance, count, MemorySegment.NULL), "vkEnumeratePhysicalDevices");
		int device_count = get_i32(count, 0);
		if (device_count == 0) {
			throw new IOException("Vulkanデバイスが無い");
		}
		MemorySegment device_list = arena.allocate(8L * device_count, 8);
		check(call(vk_enumerate_physical_device, instance, count, device_list), "vkEnumeratePhysicalDevices");
		//設定で指定されたデバイスがあればそれを使い、無ければ自動選択
		//(displayと同じくGPUを優先し、無ければ先頭のソフトウェア実装等)へ
		//フォールバックする
		String setting_name = read_gpu_device_setting();
		MemorySegment physical = null;
		if (setting_name.equals("AUTO") == false) {
			for (int i = 0; i < device_count; i++) {
				MemorySegment candidate = get_ptr(device_list, 8L * i);
				MemorySegment prop = arena.allocate(824, 8);//VkPhysicalDeviceProperties
				call_void(vk_get_physical_device_properties, candidate, prop);
				String name = prop.asSlice(20, 256).getString(0);
				if (name.equals(setting_name)) {
					physical = candidate;
					device_name = name;
					break;
				}
			}
			if (physical == null) {
				System.err.println("vk: 設定のGPU " + setting_name + " が見つからないので自動選択します");
			}
		}
		if (physical == null) {
			physical = get_ptr(device_list, 0);
			for (int i = 0; i < device_count; i++) {
				MemorySegment candidate = get_ptr(device_list, 8L * i);
				MemorySegment prop = arena.allocate(824, 8);//VkPhysicalDeviceProperties
				call_void(vk_get_physical_device_properties, candidate, prop);
				int type = get_i32(prop, 16);
				if (type == 2 || type == 1) {//DISCRETE_GPU / INTEGRATED_GPU
					physical = candidate;
					device_name = prop.asSlice(20, 256).getString(0);
					break;
				}
				if (i == 0) {
					device_name = prop.asSlice(20, 256).getString(0);
				}
			}
		}
		this.physical_device = physical;
		System.err.println("vk: device " + device_name);

		//使うフォーマットとpush constantサイズがこのデバイスで使えるか先に確かめる。
		//対応していない使い方をするとドライバによってはエラーでなくsegfaultする
		MemorySegment prop = arena.allocate(824, 8);//VkPhysicalDeviceProperties
		call_void(vk_get_physical_device_properties, physical, prop);
		int max_push_constant_size = get_i32(prop, 324);//limits.maxPushConstantsSize
		if (max_push_constant_size < 48) {
			throw new IOException("Vulkanのpush constant上限が不足している: " + max_push_constant_size);
		}
		check_format(FORMAT_BGRA8,
			0x1 | 0x1000 | 0x80 | 0x100 | 0x4000 | 0x8000,
			//SAMPLED_IMAGE | SAMPLED_IMAGE_FILTER_LINEAR | COLOR_ATTACHMENT |
			//COLOR_ATTACHMENT_BLEND | TRANSFER_SRC | TRANSFER_DST
			"B8G8R8A8_UNORM");
		check_format(FORMAT_R8,
			0x1 | 0x8000,//SAMPLED_IMAGE | TRANSFER_DST
			"R8_UNORM");

		call_void(vk_get_physical_device_queue_family_properties, physical, count, MemorySegment.NULL);
		int family_count = get_i32(count, 0);
		MemorySegment family_list = arena.allocate(24L * family_count, 8);
		call_void(vk_get_physical_device_queue_family_properties, physical, count, family_list);
		int queue_family = -1;
		for (int i = 0; i < family_count; i++) {
			if ((get_i32(family_list, 24L * i) & 0x1) != 0) {//VK_QUEUE_GRAPHICS_BIT
				queue_family = i;
				break;
			}
		}
		if (queue_family < 0) {
			throw new IOException("Vulkanのグラフィックスキューが無い");
		}
		this.queue_family = queue_family;

		MemorySegment priority = arena.allocate(4, 8);
		set_f32(priority, 0, 1.0f);
		MemorySegment queue_info = struct(40, 2);//VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO
		set_i32(queue_info, 20, queue_family);
		set_i32(queue_info, 24, 1);//queueCount
		set_ptr(queue_info, 32, priority);
		MemorySegment device_info = struct(72, 3);//VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO
		set_i32(device_info, 20, 1);//queueCreateInfoCount
		set_ptr(device_info, 24, queue_info);
		check(call(vk_create_device, physical, device_info, MemorySegment.NULL, out), "vkCreateDevice");
		device = get_ptr(out, 0);
		call_void(vk_get_device_queue, device, queue_family, 0, out);
		queue = get_ptr(out, 0);
	}

	private void init_target() throws IOException {
		MemorySegment[] image_memory = create_image_with_memory(canvas_width, canvas_height, FORMAT_BGRA8,
			0x10 | 0x1);//COLOR_ATTACHMENT | TRANSFER_SRC
		target_image = image_memory[0];
		MemorySegment target_view = create_image_view(target_image, FORMAT_BGRA8);

		MemorySegment attachment = arena.allocate(36, 8);//VkAttachmentDescription
		set_i32(attachment, 4, FORMAT_BGRA8);
		set_i32(attachment, 8, 1);//samples
		set_i32(attachment, 12, 1);//loadOp = CLEAR
		set_i32(attachment, 16, 0);//storeOp = STORE
		set_i32(attachment, 20, 2);//stencilLoadOp = DONT_CARE
		set_i32(attachment, 24, 1);//stencilStoreOp = DONT_CARE
		set_i32(attachment, 28, 0);//initialLayout = UNDEFINED(毎フレームclearするので捨ててよい)
		set_i32(attachment, 32, 2);//finalLayout = COLOR_ATTACHMENT_OPTIMAL
		MemorySegment reference = arena.allocate(8, 8);//VkAttachmentReference
		set_i32(reference, 4, 2);//layout = COLOR_ATTACHMENT_OPTIMAL
		MemorySegment subpass = arena.allocate(72, 8);//VkSubpassDescription
		set_i32(subpass, 24, 1);//colorAttachmentCount
		set_ptr(subpass, 32, reference);
		MemorySegment dependency = arena.allocate(28, 8);//VkSubpassDependency
		set_i32(dependency, 0, -1);//srcSubpass = VK_SUBPASS_EXTERNAL
		set_i32(dependency, 8, 0x400 | 0x1000);//srcStageMask = COLOR_ATTACHMENT_OUTPUT | TRANSFER
		set_i32(dependency, 12, 0x400);//dstStageMask = COLOR_ATTACHMENT_OUTPUT
		set_i32(dependency, 16, 0x800);//srcAccessMask = TRANSFER_READ
		set_i32(dependency, 20, 0x100);//dstAccessMask = COLOR_ATTACHMENT_WRITE
		MemorySegment pass_info = struct(64, 38);//VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO
		set_i32(pass_info, 20, 1);//attachmentCount
		set_ptr(pass_info, 24, attachment);
		set_i32(pass_info, 32, 1);//subpassCount
		set_ptr(pass_info, 40, subpass);
		set_i32(pass_info, 48, 1);//dependencyCount
		set_ptr(pass_info, 56, dependency);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_render_pass, device, pass_info, MemorySegment.NULL, out), "vkCreateRenderPass");
		render_pass = get_ptr(out, 0);

		MemorySegment view_list = arena.allocate(8, 8);
		set_ptr(view_list, 0, target_view);
		MemorySegment framebuffer_info = struct(64, 37);//VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO
		set_ptr(framebuffer_info, 24, render_pass);
		set_i32(framebuffer_info, 32, 1);//attachmentCount
		set_ptr(framebuffer_info, 40, view_list);
		set_i32(framebuffer_info, 48, canvas_width);
		set_i32(framebuffer_info, 52, canvas_height);
		set_i32(framebuffer_info, 56, 1);//layers
		check(call(vk_create_framebuffer, device, framebuffer_info, MemorySegment.NULL, out), "vkCreateFramebuffer");
		framebuffer = get_ptr(out, 0);

		long readback_size = (long) canvas_width * canvas_height * 4;
		MemorySegment[] buffer_memory = create_buffer_with_memory(readback_size, 0x2,//TRANSFER_DST
			0x2 | 0x4);//HOST_VISIBLE | HOST_COHERENT
		readback_buffer = buffer_memory[0];
		readback_mapped = map_memory(buffer_memory[1], readback_size);
	}

	private void init_pipeline() throws IOException {
		MemorySegment out = arena.allocate(8, 8);

		MemorySegment binding = arena.allocate(24, 8);//VkDescriptorSetLayoutBinding
		set_i32(binding, 4, 1);//descriptorType = COMBINED_IMAGE_SAMPLER
		set_i32(binding, 8, 1);//descriptorCount
		set_i32(binding, 12, 0x10);//stageFlags = FRAGMENT
		MemorySegment layout_info = struct(32, 32);//VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO
		set_i32(layout_info, 20, 1);//bindingCount
		set_ptr(layout_info, 24, binding);
		check(call(vk_create_descriptor_set_layout, device, layout_info, MemorySegment.NULL, out),
			"vkCreateDescriptorSetLayout");
		descriptor_layout = get_ptr(out, 0);

		MemorySegment layout_list = arena.allocate(8, 8);
		set_ptr(layout_list, 0, descriptor_layout);
		MemorySegment push_range = arena.allocate(12, 8);//VkPushConstantRange
		set_i32(push_range, 0, 0x1 | 0x10);//VERTEX | FRAGMENT
		set_i32(push_range, 8, 48);//size
		MemorySegment pipeline_layout_info = struct(48, 30);//VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO
		set_i32(pipeline_layout_info, 20, 1);//setLayoutCount
		set_ptr(pipeline_layout_info, 24, layout_list);
		set_i32(pipeline_layout_info, 32, 1);//pushConstantRangeCount
		set_ptr(pipeline_layout_info, 40, push_range);
		check(call(vk_create_pipeline_layout, device, pipeline_layout_info, MemorySegment.NULL, out),
			"vkCreatePipelineLayout");
		pipeline_layout = get_ptr(out, 0);

		MemorySegment pool_size = arena.allocate(8, 8);//VkDescriptorPoolSize
		set_i32(pool_size, 0, 1);//COMBINED_IMAGE_SAMPLER
		set_i32(pool_size, 4, 512);
		MemorySegment pool_info = struct(40, 33);//VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO
		set_i32(pool_info, 16, 0x1);//flags = FREE_DESCRIPTOR_SET
		set_i32(pool_info, 20, 512);//maxSets
		set_i32(pool_info, 24, 1);//poolSizeCount
		set_ptr(pool_info, 32, pool_size);
		check(call(vk_create_descriptor_pool, device, pool_info, MemorySegment.NULL, out), "vkCreateDescriptorPool");
		descriptor_pool = get_ptr(out, 0);

		sampler_linear = create_sampler(1);//LINEAR
		sampler_nearest = create_sampler(0);//NEAREST

		MemorySegment vert_module = create_shader_module(VkShader.quad_vert);
		MemorySegment frag_module = create_shader_module(VkShader.quad_frag);
		MemorySegment main_name = arena.allocateFrom("main");
		MemorySegment stage_list = arena.allocate(48L * 2, 8);//VkPipelineShaderStageCreateInfo[2]
		set_i32(stage_list, 0, 18);
		set_i32(stage_list, 20, 0x1);//stage = VERTEX
		set_ptr(stage_list, 24, vert_module);
		set_ptr(stage_list, 32, main_name);
		set_i32(stage_list, 48, 18);
		set_i32(stage_list, 48 + 20, 0x10);//stage = FRAGMENT
		set_ptr(stage_list, 48 + 24, frag_module);
		set_ptr(stage_list, 48 + 32, main_name);

		MemorySegment vertex_input = struct(48, 19);//VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO
		MemorySegment input_assembly = struct(32, 20);//VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO
		set_i32(input_assembly, 20, 4);//topology = TRIANGLE_STRIP
		MemorySegment viewport_state = struct(48, 22);//VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO
		set_i32(viewport_state, 20, 1);//viewportCount
		set_i32(viewport_state, 32, 1);//scissorCount
		MemorySegment rasterization = struct(64, 23);//VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO
		set_f32(rasterization, 56, 1.0f);//lineWidth
		MemorySegment multisample = struct(48, 24);//VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO
		set_i32(multisample, 20, 1);//rasterizationSamples
		MemorySegment blend_attachment = arena.allocate(32, 8);//VkPipelineColorBlendAttachmentState
		set_i32(blend_attachment, 0, 1);//blendEnable
		set_i32(blend_attachment, 4, 1);//srcColorBlendFactor = ONE
		set_i32(blend_attachment, 8, 7);//dstColorBlendFactor = ONE_MINUS_SRC_ALPHA
		set_i32(blend_attachment, 16, 1);//srcAlphaBlendFactor = ONE
		set_i32(blend_attachment, 20, 7);//dstAlphaBlendFactor = ONE_MINUS_SRC_ALPHA
		set_i32(blend_attachment, 28, 0xF);//colorWriteMask = RGBA
		MemorySegment blend = struct(56, 26);//VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO
		set_i32(blend, 28, 1);//attachmentCount
		set_ptr(blend, 32, blend_attachment);
		MemorySegment dynamic_state_list = arena.allocate(8, 8);
		set_i32(dynamic_state_list, 0, 0);//VIEWPORT
		set_i32(dynamic_state_list, 4, 1);//SCISSOR
		MemorySegment dynamic = struct(32, 27);//VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO
		set_i32(dynamic, 20, 2);//dynamicStateCount
		set_ptr(dynamic, 24, dynamic_state_list);

		MemorySegment pipeline_info = struct(144, 28);//VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO
		set_i32(pipeline_info, 20, 2);//stageCount
		set_ptr(pipeline_info, 24, stage_list);
		set_ptr(pipeline_info, 32, vertex_input);
		set_ptr(pipeline_info, 40, input_assembly);
		set_ptr(pipeline_info, 56, viewport_state);
		set_ptr(pipeline_info, 64, rasterization);
		set_ptr(pipeline_info, 72, multisample);
		set_ptr(pipeline_info, 88, blend);
		set_ptr(pipeline_info, 96, dynamic);
		set_ptr(pipeline_info, 104, pipeline_layout);
		set_ptr(pipeline_info, 112, render_pass);
		set_i32(pipeline_info, 136, -1);//basePipelineIndex
		check(call(vk_create_graphics_pipeline, device, MemorySegment.NULL, 1, pipeline_info,
			MemorySegment.NULL, out), "vkCreateGraphicsPipelines");
		pipeline = get_ptr(out, 0);
		call_void(vk_destroy_shader_module, device, vert_module, MemorySegment.NULL);
		call_void(vk_destroy_shader_module, device, frag_module, MemorySegment.NULL);
	}

	private void init_command() throws IOException {
		MemorySegment out = arena.allocate(8, 8);
		MemorySegment pool_info = struct(24, 39);//VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO
		set_i32(pool_info, 16, 0x2);//flags = RESET_COMMAND_BUFFER
		set_i32(pool_info, 20, queue_family);
		check(call(vk_create_command_pool, device, pool_info, MemorySegment.NULL, out), "vkCreateCommandPool");
		MemorySegment command_pool = get_ptr(out, 0);

		MemorySegment alloc = struct(32, 40);//VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO
		set_ptr(alloc, 16, command_pool);
		set_i32(alloc, 28, 1);//commandBufferCount
		check(call(vk_allocate_command_buffer, device, alloc, out), "vkAllocateCommandBuffers");
		command_buffer = get_ptr(out, 0);

		MemorySegment fence_info = struct(24, 8);//VK_STRUCTURE_TYPE_FENCE_CREATE_INFO
		check(call(vk_create_fence, device, fence_info, MemorySegment.NULL, out), "vkCreateFence");
		fence = get_ptr(out, 0);
	}

	private MemorySegment create_sampler(int filter) throws IOException {
		MemorySegment info = struct(80, 31);//VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO
		set_i32(info, 20, filter);//magFilter
		set_i32(info, 24, filter);//minFilter
		set_i32(info, 32, 2);//addressModeU = CLAMP_TO_EDGE
		set_i32(info, 36, 2);//addressModeV
		set_i32(info, 40, 2);//addressModeW
		set_f32(info, 68, 0.0f);//maxLod(ミップマップなし)
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_sampler, device, info, MemorySegment.NULL, out), "vkCreateSampler");
		return get_ptr(out, 0);
	}

	private MemorySegment create_shader_module(byte[] code) throws IOException {
		MemorySegment code_segment = arena.allocate(code.length, 8);
		MemorySegment.copy(code, 0, code_segment, ValueLayout.JAVA_BYTE, 0, code.length);
		MemorySegment info = struct(40, 16);//VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO
		set_i64(info, 24, code.length);//codeSize
		set_ptr(info, 32, code_segment);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_shader_module, device, info, MemorySegment.NULL, out), "vkCreateShaderModule");
		return get_ptr(out, 0);
	}

	private MemorySegment[] create_image_with_memory(int width, int height, int format, int usage)
		throws IOException {
		MemorySegment info = struct(88, 14);//VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO
		set_i32(info, 20, 1);//imageType = 2D
		set_i32(info, 24, format);
		set_i32(info, 28, width);//extent
		set_i32(info, 32, height);
		set_i32(info, 36, 1);
		set_i32(info, 40, 1);//mipLevels
		set_i32(info, 44, 1);//arrayLayers
		set_i32(info, 48, 1);//samples
		set_i32(info, 56, usage);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_image, device, info, MemorySegment.NULL, out), "vkCreateImage");
		MemorySegment image = get_ptr(out, 0);
		MemorySegment memory = allocate_memory_for_image(image);
		check(call(vk_bind_image_memory, device, image, memory, 0L), "vkBindImageMemory");
		return new MemorySegment[]{image, memory};
	}

	private MemorySegment create_image_view(MemorySegment image, int format) throws IOException {
		MemorySegment info = struct(80, 15);//VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO
		set_ptr(info, 24, image);
		set_i32(info, 32, 1);//viewType = 2D
		set_i32(info, 36, format);
		set_i32(info, 56, 1);//subresourceRange.aspectMask = COLOR
		set_i32(info, 56 + 8, 1);//levelCount
		set_i32(info, 56 + 16, 1);//layerCount
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_image_view, device, info, MemorySegment.NULL, out), "vkCreateImageView");
		return get_ptr(out, 0);
	}

	private MemorySegment[] create_buffer_with_memory(long size, int usage, int memory_property)
		throws IOException {
		MemorySegment info = struct(56, 12);//VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO
		set_i64(info, 24, size);
		set_i32(info, 32, usage);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_create_buffer, device, info, MemorySegment.NULL, out), "vkCreateBuffer");
		MemorySegment buffer = get_ptr(out, 0);
		MemorySegment req = arena.allocate(24, 8);//VkMemoryRequirements
		call_void(vk_get_buffer_memory_requirements, device, buffer, req);
		MemorySegment memory = allocate_memory(get_i64(req, 0), get_i32(req, 16), memory_property);
		check(call(vk_bind_buffer_memory, device, buffer, memory, 0L), "vkBindBufferMemory");
		return new MemorySegment[]{buffer, memory};
	}

	private MemorySegment allocate_memory_for_image(MemorySegment image) throws IOException {
		MemorySegment req = arena.allocate(24, 8);
		call_void(vk_get_image_memory_requirements, device, image, req);
		//DEVICE_LOCALを優先し、無ければ何でもよい(ソフトウェア実装等)
		try {
			return allocate_memory(get_i64(req, 0), get_i32(req, 16), 0x1);
		} catch (IOException ex) {
			return allocate_memory(get_i64(req, 0), get_i32(req, 16), 0);
		}
	}

	private MemorySegment allocate_memory(long size, int type_bits, int wanted_property) throws IOException {
		MemorySegment prop = arena.allocate(520, 8);//VkPhysicalDeviceMemoryProperties
		call_void(vk_get_physical_device_memory_properties, physical_device, prop);
		int type_count = get_i32(prop, 0);
		int type_index = -1;
		for (int i = 0; i < type_count; i++) {
			if ((type_bits & (1 << i)) == 0) {
				continue;
			}
			int property = get_i32(prop, 4 + 8L * i);
			if ((property & wanted_property) == wanted_property) {
				type_index = i;
				break;
			}
		}
		if (type_index < 0) {
			throw new IOException("Vulkanのメモリタイプが見つからない");
		}
		MemorySegment info = struct(32, 5);//VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO
		set_i64(info, 16, size);
		set_i32(info, 24, type_index);
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_allocate_memory, device, info, MemorySegment.NULL, out), "vkAllocateMemory");
		return get_ptr(out, 0);
	}

	private MemorySegment map_memory(MemorySegment memory, long size) throws IOException {
		MemorySegment out = arena.allocate(8, 8);
		check(call(vk_map_memory, device, memory, 0L, size, 0, out), "vkMapMemory");
		return get_ptr(out, 0).reinterpret(size);
	}

	private void resolve_function(SymbolLookup lookup) throws IOException {
		ValueLayout a = ValueLayout.ADDRESS;
		ValueLayout i = ValueLayout.JAVA_INT;
		ValueLayout l = ValueLayout.JAVA_LONG;
		vk_create_instance = downcall(lookup, "vkCreateInstance", i, a, a, a);
		vk_enumerate_physical_device = downcall(lookup, "vkEnumeratePhysicalDevices", i, a, a, a);
		vk_get_physical_device_properties = downcall(lookup, "vkGetPhysicalDeviceProperties", null, a, a);
		vk_get_physical_device_format_properties =
			downcall(lookup, "vkGetPhysicalDeviceFormatProperties", null, a, i, a);
		vk_get_physical_device_queue_family_properties =
			downcall(lookup, "vkGetPhysicalDeviceQueueFamilyProperties", null, a, a, a);
		vk_get_physical_device_memory_properties =
			downcall(lookup, "vkGetPhysicalDeviceMemoryProperties", null, a, a);
		vk_create_device = downcall(lookup, "vkCreateDevice", i, a, a, a, a);
		vk_get_device_queue = downcall(lookup, "vkGetDeviceQueue", null, a, i, i, a);
		vk_create_image = downcall(lookup, "vkCreateImage", i, a, a, a, a);
		vk_get_image_memory_requirements = downcall(lookup, "vkGetImageMemoryRequirements", null, a, a, a);
		vk_allocate_memory = downcall(lookup, "vkAllocateMemory", i, a, a, a, a);
		vk_bind_image_memory = downcall(lookup, "vkBindImageMemory", i, a, a, a, l);
		vk_create_image_view = downcall(lookup, "vkCreateImageView", i, a, a, a, a);
		vk_create_buffer = downcall(lookup, "vkCreateBuffer", i, a, a, a, a);
		vk_get_buffer_memory_requirements = downcall(lookup, "vkGetBufferMemoryRequirements", null, a, a, a);
		vk_bind_buffer_memory = downcall(lookup, "vkBindBufferMemory", i, a, a, a, l);
		vk_map_memory = downcall(lookup, "vkMapMemory", i, a, a, l, l, i, a);
		vk_create_sampler = downcall(lookup, "vkCreateSampler", i, a, a, a, a);
		vk_create_render_pass = downcall(lookup, "vkCreateRenderPass", i, a, a, a, a);
		vk_create_framebuffer = downcall(lookup, "vkCreateFramebuffer", i, a, a, a, a);
		vk_create_shader_module = downcall(lookup, "vkCreateShaderModule", i, a, a, a, a);
		vk_destroy_shader_module = downcall(lookup, "vkDestroyShaderModule", null, a, a, a);
		vk_create_descriptor_set_layout = downcall(lookup, "vkCreateDescriptorSetLayout", i, a, a, a, a);
		vk_create_pipeline_layout = downcall(lookup, "vkCreatePipelineLayout", i, a, a, a, a);
		vk_create_graphics_pipeline = downcall(lookup, "vkCreateGraphicsPipelines", i, a, a, i, a, a, a);
		vk_create_descriptor_pool = downcall(lookup, "vkCreateDescriptorPool", i, a, a, a, a);
		vk_allocate_descriptor_set = downcall(lookup, "vkAllocateDescriptorSets", i, a, a, a);
		vk_update_descriptor_set = downcall(lookup, "vkUpdateDescriptorSets", null, a, i, a, i, a);
		vk_free_descriptor_set = downcall(lookup, "vkFreeDescriptorSets", i, a, a, i, a);
		vk_create_command_pool = downcall(lookup, "vkCreateCommandPool", i, a, a, a, a);
		vk_allocate_command_buffer = downcall(lookup, "vkAllocateCommandBuffers", i, a, a, a);
		vk_reset_command_buffer = downcall(lookup, "vkResetCommandBuffer", i, a, i);
		vk_begin_command_buffer = downcall(lookup, "vkBeginCommandBuffer", i, a, a);
		vk_end_command_buffer = downcall(lookup, "vkEndCommandBuffer", i, a);
		vk_cmd_begin_render_pass = downcall(lookup, "vkCmdBeginRenderPass", null, a, a, i);
		vk_cmd_end_render_pass = downcall(lookup, "vkCmdEndRenderPass", null, a);
		vk_cmd_bind_pipeline = downcall(lookup, "vkCmdBindPipeline", null, a, i, a);
		vk_cmd_set_viewport = downcall(lookup, "vkCmdSetViewport", null, a, i, i, a);
		vk_cmd_set_scissor = downcall(lookup, "vkCmdSetScissor", null, a, i, i, a);
		vk_cmd_bind_descriptor_set = downcall(lookup, "vkCmdBindDescriptorSets", null, a, i, a, i, i, a, i, a);
		vk_cmd_push_constant = downcall(lookup, "vkCmdPushConstants", null, a, a, i, i, i, a);
		vk_cmd_draw = downcall(lookup, "vkCmdDraw", null, a, i, i, i, i);
		vk_cmd_pipeline_barrier = downcall(lookup, "vkCmdPipelineBarrier", null, a, i, i, i, i, a, i, a, i, a);
		vk_cmd_copy_buffer_to_image = downcall(lookup, "vkCmdCopyBufferToImage", null, a, a, a, i, i, a);
		vk_cmd_copy_image_to_buffer = downcall(lookup, "vkCmdCopyImageToBuffer", null, a, a, i, a, i, a);
		vk_queue_submit = downcall(lookup, "vkQueueSubmit", i, a, i, a, a);
		vk_create_fence = downcall(lookup, "vkCreateFence", i, a, a, a, a);
		vk_wait_for_fence = downcall(lookup, "vkWaitForFences", i, a, i, a, i, l);
		vk_reset_fence = downcall(lookup, "vkResetFences", i, a, i, a);
		vk_destroy_image = downcall(lookup, "vkDestroyImage", null, a, a, a);
		vk_destroy_image_view = downcall(lookup, "vkDestroyImageView", null, a, a, a);
		vk_destroy_buffer = downcall(lookup, "vkDestroyBuffer", null, a, a, a);
		vk_free_memory = downcall(lookup, "vkFreeMemory", null, a, a, a);
	}

	private MethodHandle downcall(SymbolLookup lookup, String name, ValueLayout return_layout,
		ValueLayout... arg_layout_list) throws IOException {
		MemorySegment address = lookup.find(name).orElse(null);
		if (address == null) {
			throw new IOException("libvulkan.so.1に" + name + "が無い");
		}
		FunctionDescriptor descriptor;
		if (return_layout == null) {
			descriptor = FunctionDescriptor.ofVoid(arg_layout_list);
		} else {
			descriptor = FunctionDescriptor.of(return_layout, arg_layout_list);
		}
		return linker.downcallHandle(address, descriptor);
	}

	//sType入りのゼロ埋め構造体を作る(オフセットはvulkan_core.hの実物で確認済み)
	private MemorySegment struct(long size, int s_type) {
		MemorySegment segment = arena.allocate(size, 8);
		set_i32(segment, 0, s_type);
		return segment;
	}

	private static void set_i32(MemorySegment segment, long offset, int value) {
		segment.set(ValueLayout.JAVA_INT, offset, value);
	}

	private static void set_i64(MemorySegment segment, long offset, long value) {
		segment.set(ValueLayout.JAVA_LONG, offset, value);
	}

	private static void set_f32(MemorySegment segment, long offset, float value) {
		segment.set(ValueLayout.JAVA_FLOAT, offset, value);
	}

	private static void set_ptr(MemorySegment segment, long offset, MemorySegment value) {
		segment.set(ValueLayout.ADDRESS, offset, value);
	}

	private static int get_i32(MemorySegment segment, long offset) {
		return segment.get(ValueLayout.JAVA_INT, offset);
	}

	private static long get_i64(MemorySegment segment, long offset) {
		return segment.get(ValueLayout.JAVA_LONG, offset);
	}

	private static MemorySegment get_ptr(MemorySegment segment, long offset) {
		return segment.get(ValueLayout.ADDRESS, offset);
	}

	private static int call(MethodHandle handle, Object... arg_list) {
		try {
			return (int) handle.invokeWithArguments(arg_list);
		} catch (Throwable ex) {
			throw new RuntimeException(ex);
		}
	}

	private static void call_void(MethodHandle handle, Object... arg_list) {
		try {
			handle.invokeWithArguments(arg_list);
		} catch (Throwable ex) {
			throw new RuntimeException(ex);
		}
	}

	private static void check(int result, String function_name) throws IOException {
		if (result != 0) {
			throw new IOException(function_name + "が失敗した(VkResult=" + result + ")");
		}
	}
}
