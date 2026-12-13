//Vulkan合成レンダラの実装。詳細はvk_render.h参照。
#define _POSIX_C_SOURCE 200809L
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <vulkan/vulkan.h>

#include "vk_render.h"
#include "vk_shader.h"

#define TARGET_COUNT 2
#define COLOR_FORMAT VK_FORMAT_B8G8R8A8_UNORM

struct vk_target {
	VkImage image;
	VkDeviceMemory memory;
	VkImageView view;
	VkFramebuffer framebuffer;
	int width;
	int height;
	int initialized;
};

//一時リソース（アップロード用バッファ＋テクスチャ）。
//毎フレーム作り直すと確保コストが支配的になるので、フレームをまたいで再利用する
struct vk_temp {
	VkBuffer buffer;
	VkDeviceMemory memory;
	VkDeviceSize buffer_size;
	VkImage image;
	VkDeviceMemory image_memory;
	VkImageView view;
	int width;
	int height;
	VkFormat format;
	int used;
	struct vk_temp *next;
};

struct vk_push {
	float rect[4];
	float color[4];
	int32_t mode;
	int32_t premul;
	float target_size[2];
	float param0[4];
	float param1[4];
};

struct vk_renderer {
	VkInstance instance;
	VkPhysicalDevice physical;
	VkDevice device;
	VkQueue queue;
	uint32_t queue_family;
	char device_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE];
	VkRenderPass render_pass;
	VkDescriptorSetLayout descriptor_layout;
	VkPipelineLayout pipeline_layout;
	VkPipeline quad_pipeline;
	VkPipeline point_pipeline;
	VkSampler sampler;
	VkCommandPool command_pool;
	VkCommandBuffer command;
	VkFence fence;
	VkDescriptorPool descriptor_pool;
	//単色描画のときにバインドする1x1ダミーテクスチャ。
	//フラグメントシェーダーはサンプラーを静的に使うため、
	//画像を使わない描画でもディスクリプタセットのバインドが必須。
	//バインドしないとlavapipeでは動くがhasvk(ANV)でsegfaultする
	VkImage dummy_image;
	VkDeviceMemory dummy_memory;
	VkImageView dummy_view;
	VkDescriptorSet dummy_set;
	struct vk_target target_list[TARGET_COUNT];
	//描画中の状態
	struct vk_target *current_target;
	int premul;
	int64_t clip_x0;
	int64_t clip_y0;
	int64_t clip_x1;
	int64_t clip_y1;
	struct vk_temp *temp_list;
	//読み戻し用バッファ（再利用）
	VkBuffer readback_buffer;
	VkDeviceMemory readback_memory;
	VkDeviceSize readback_size;
};

static uint32_t find_memory_type(struct vk_renderer *renderer, uint32_t type_bits, VkMemoryPropertyFlags wanted) {
	VkPhysicalDeviceMemoryProperties prop;
	vkGetPhysicalDeviceMemoryProperties(renderer->physical, &prop);
	for (uint32_t i = 0; i < prop.memoryTypeCount; i++) {
		if ((type_bits & (1u << i)) && (prop.memoryTypes[i].propertyFlags & wanted) == wanted) {
			return i;
		}
	}
	return UINT32_MAX;
}

static int create_buffer(struct vk_renderer *renderer, VkDeviceSize size, VkBufferUsageFlags usage,
		VkMemoryPropertyFlags wanted, VkBuffer *buffer_out, VkDeviceMemory *memory_out) {
	VkBufferCreateInfo info;
	memset(&info, 0, sizeof(info));
	info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
	info.size = size;
	info.usage = usage;
	info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
	if (vkCreateBuffer(renderer->device, &info, NULL, buffer_out) != VK_SUCCESS) {
		return 0;
	}
	VkMemoryRequirements req;
	vkGetBufferMemoryRequirements(renderer->device, *buffer_out, &req);
	uint32_t type = find_memory_type(renderer, req.memoryTypeBits, wanted);
	if (type == UINT32_MAX) {
		vkDestroyBuffer(renderer->device, *buffer_out, NULL);
		return 0;
	}
	VkMemoryAllocateInfo alloc;
	memset(&alloc, 0, sizeof(alloc));
	alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
	alloc.allocationSize = req.size;
	alloc.memoryTypeIndex = type;
	if (vkAllocateMemory(renderer->device, &alloc, NULL, memory_out) != VK_SUCCESS) {
		vkDestroyBuffer(renderer->device, *buffer_out, NULL);
		return 0;
	}
	if (vkBindBufferMemory(renderer->device, *buffer_out, *memory_out, 0) != VK_SUCCESS) {
		vkDestroyBuffer(renderer->device, *buffer_out, NULL);
		vkFreeMemory(renderer->device, *memory_out, NULL);
		return 0;
	}
	return 1;
}

static int create_image(struct vk_renderer *renderer, int width, int height, VkFormat format,
		VkImageUsageFlags usage, VkImage *image_out, VkDeviceMemory *memory_out, VkImageView *view_out) {
	VkImageCreateInfo info;
	memset(&info, 0, sizeof(info));
	info.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
	info.imageType = VK_IMAGE_TYPE_2D;
	info.format = format;
	info.extent.width = (uint32_t)width;
	info.extent.height = (uint32_t)height;
	info.extent.depth = 1;
	info.mipLevels = 1;
	info.arrayLayers = 1;
	info.samples = VK_SAMPLE_COUNT_1_BIT;
	info.tiling = VK_IMAGE_TILING_OPTIMAL;
	info.usage = usage;
	info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
	info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
	if (vkCreateImage(renderer->device, &info, NULL, image_out) != VK_SUCCESS) {
		return 0;
	}
	VkMemoryRequirements req;
	vkGetImageMemoryRequirements(renderer->device, *image_out, &req);
	uint32_t type = find_memory_type(renderer, req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
	if (type == UINT32_MAX) {
		type = find_memory_type(renderer, req.memoryTypeBits, 0);
	}
	if (type == UINT32_MAX) {
		vkDestroyImage(renderer->device, *image_out, NULL);
		return 0;
	}
	VkMemoryAllocateInfo alloc;
	memset(&alloc, 0, sizeof(alloc));
	alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
	alloc.allocationSize = req.size;
	alloc.memoryTypeIndex = type;
	if (vkAllocateMemory(renderer->device, &alloc, NULL, memory_out) != VK_SUCCESS) {
		vkDestroyImage(renderer->device, *image_out, NULL);
		return 0;
	}
	if (vkBindImageMemory(renderer->device, *image_out, *memory_out, 0) != VK_SUCCESS) {
		vkDestroyImage(renderer->device, *image_out, NULL);
		vkFreeMemory(renderer->device, *memory_out, NULL);
		return 0;
	}
	VkImageViewCreateInfo view_info;
	memset(&view_info, 0, sizeof(view_info));
	view_info.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
	view_info.image = *image_out;
	view_info.viewType = VK_IMAGE_VIEW_TYPE_2D;
	view_info.format = format;
	view_info.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	view_info.subresourceRange.levelCount = 1;
	view_info.subresourceRange.layerCount = 1;
	if (vkCreateImageView(renderer->device, &view_info, NULL, view_out) != VK_SUCCESS) {
		vkDestroyImage(renderer->device, *image_out, NULL);
		vkFreeMemory(renderer->device, *memory_out, NULL);
		return 0;
	}
	return 1;
}

static void image_barrier(struct vk_renderer *renderer, VkImage image,
		VkImageLayout old_layout, VkImageLayout new_layout,
		VkAccessFlags src_access, VkAccessFlags dst_access,
		VkPipelineStageFlags src_stage, VkPipelineStageFlags dst_stage) {
	VkImageMemoryBarrier barrier;
	memset(&barrier, 0, sizeof(barrier));
	barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
	barrier.oldLayout = old_layout;
	barrier.newLayout = new_layout;
	barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
	barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
	barrier.image = image;
	barrier.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	barrier.subresourceRange.levelCount = 1;
	barrier.subresourceRange.layerCount = 1;
	barrier.srcAccessMask = src_access;
	barrier.dstAccessMask = dst_access;
	vkCmdPipelineBarrier(renderer->command, src_stage, dst_stage, 0, 0, NULL, 0, NULL, 1, &barrier);
}

static VkShaderModule create_shader(struct vk_renderer *renderer, const uint32_t *code, size_t size) {
	VkShaderModuleCreateInfo info;
	memset(&info, 0, sizeof(info));
	info.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
	info.codeSize = size;
	info.pCode = code;
	VkShaderModule module = VK_NULL_HANDLE;
	vkCreateShaderModule(renderer->device, &info, NULL, &module);
	return module;
}

static VkPipeline create_pipeline(struct vk_renderer *renderer, VkShaderModule vert, VkShaderModule frag, int point) {
	VkPipelineShaderStageCreateInfo stage_list[2];
	memset(stage_list, 0, sizeof(stage_list));
	stage_list[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
	stage_list[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
	stage_list[0].module = vert;
	stage_list[0].pName = "main";
	stage_list[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
	stage_list[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
	stage_list[1].module = frag;
	stage_list[1].pName = "main";

	VkVertexInputBindingDescription binding;
	memset(&binding, 0, sizeof(binding));
	binding.binding = 0;
	binding.stride = sizeof(float) * 2;
	binding.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;
	VkVertexInputAttributeDescription attribute;
	memset(&attribute, 0, sizeof(attribute));
	attribute.location = 0;
	attribute.binding = 0;
	attribute.format = VK_FORMAT_R32G32_SFLOAT;
	VkPipelineVertexInputStateCreateInfo vertex_input;
	memset(&vertex_input, 0, sizeof(vertex_input));
	vertex_input.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
	if (point) {
		vertex_input.vertexBindingDescriptionCount = 1;
		vertex_input.pVertexBindingDescriptions = &binding;
		vertex_input.vertexAttributeDescriptionCount = 1;
		vertex_input.pVertexAttributeDescriptions = &attribute;
	}

	VkPipelineInputAssemblyStateCreateInfo assembly;
	memset(&assembly, 0, sizeof(assembly));
	assembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
	if (point) {
		assembly.topology = VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
	} else {
		assembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
	}

	VkPipelineViewportStateCreateInfo viewport_state;
	memset(&viewport_state, 0, sizeof(viewport_state));
	viewport_state.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
	viewport_state.viewportCount = 1;
	viewport_state.scissorCount = 1;

	VkPipelineRasterizationStateCreateInfo raster;
	memset(&raster, 0, sizeof(raster));
	raster.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
	raster.polygonMode = VK_POLYGON_MODE_FILL;
	raster.cullMode = VK_CULL_MODE_NONE;
	raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
	raster.lineWidth = 1.0f;

	VkPipelineMultisampleStateCreateInfo multisample;
	memset(&multisample, 0, sizeof(multisample));
	multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
	multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

	//ブレンドはONE / ONE_MINUS_SRC_ALPHA（シェーダー側でプリマルチプライド済み）
	VkPipelineColorBlendAttachmentState blend_attachment;
	memset(&blend_attachment, 0, sizeof(blend_attachment));
	blend_attachment.blendEnable = VK_TRUE;
	blend_attachment.srcColorBlendFactor = VK_BLEND_FACTOR_ONE;
	blend_attachment.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
	blend_attachment.colorBlendOp = VK_BLEND_OP_ADD;
	blend_attachment.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
	blend_attachment.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
	blend_attachment.alphaBlendOp = VK_BLEND_OP_ADD;
	blend_attachment.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
		VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
	VkPipelineColorBlendStateCreateInfo blend;
	memset(&blend, 0, sizeof(blend));
	blend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
	blend.attachmentCount = 1;
	blend.pAttachments = &blend_attachment;

	VkDynamicState dynamic_list[2] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
	VkPipelineDynamicStateCreateInfo dynamic;
	memset(&dynamic, 0, sizeof(dynamic));
	dynamic.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
	dynamic.dynamicStateCount = 2;
	dynamic.pDynamicStates = dynamic_list;

	VkGraphicsPipelineCreateInfo info;
	memset(&info, 0, sizeof(info));
	info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
	info.stageCount = 2;
	info.pStages = stage_list;
	info.pVertexInputState = &vertex_input;
	info.pInputAssemblyState = &assembly;
	info.pViewportState = &viewport_state;
	info.pRasterizationState = &raster;
	info.pMultisampleState = &multisample;
	info.pColorBlendState = &blend;
	info.pDynamicState = &dynamic;
	info.layout = renderer->pipeline_layout;
	info.renderPass = renderer->render_pass;
	info.subpass = 0;
	VkPipeline pipeline = VK_NULL_HANDLE;
	vkCreateGraphicsPipelines(renderer->device, VK_NULL_HANDLE, 1, &info, NULL, &pipeline);
	return pipeline;
}

//設定ファイル($RTV_BASE_DIR/config.txt、無ければ$HOME/config.txt)の
//GPU_DEVICEを読む。coreの設定画面が書き、display・partymodeが読む。
//見つからなければ空文字(=自動選択)を返す
static void read_gpu_device_setting(char *out, size_t out_size) {
	out[0] = '\0';
	const char *base_dir = getenv("RTV_BASE_DIR");
	if (base_dir == NULL || base_dir[0] == '\0') {
		base_dir = getenv("HOME");
	}
	if (base_dir == NULL || base_dir[0] == '\0') {
		return;
	}
	char path[1024];
	snprintf(path, sizeof(path), "%s/config.txt", base_dir);
	FILE *fp = fopen(path, "r");
	if (fp == NULL) {
		return;
	}
	char line[512];
	while (fgets(line, sizeof(line), fp) != NULL) {
		if (strncmp(line, "GPU_DEVICE=", 11) == 0) {
			const char *value = line + 11;
			size_t len = strlen(value);
			while (len > 0 && (value[len - 1] == '\n' || value[len - 1] == '\r' || value[len - 1] == ' ')) {
				len--;
			}
			if (len >= out_size) {
				len = out_size - 1;
			}
			memcpy(out, value, len);
			out[len] = '\0';
			break;
		}
	}
	fclose(fp);
}

struct vk_renderer *vk_renderer_create(void) {
	struct vk_renderer *renderer = calloc(1, sizeof(*renderer));
	if (renderer == NULL) {
		return NULL;
	}
	VkApplicationInfo app;
	memset(&app, 0, sizeof(app));
	app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
	app.pApplicationName = "rtv-display";
	app.apiVersion = VK_API_VERSION_1_1;
	VkInstanceCreateInfo instance_info;
	memset(&instance_info, 0, sizeof(instance_info));
	instance_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
	instance_info.pApplicationInfo = &app;
	if (vkCreateInstance(&instance_info, NULL, &renderer->instance) != VK_SUCCESS) {
		fprintf(stderr, "vk: vkCreateInstance failed\n");
		free(renderer);
		return NULL;
	}
	uint32_t device_count = 0;
	vkEnumeratePhysicalDevices(renderer->instance, &device_count, NULL);
	if (device_count == 0) {
		fprintf(stderr, "vk: no physical device\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkPhysicalDevice *device_list = malloc(sizeof(VkPhysicalDevice) * device_count);
	vkEnumeratePhysicalDevices(renderer->instance, &device_count, device_list);
	//設定で指定されたデバイスがあればそれを使い、無ければ自動選択
	//(実GPUを優先し、無ければソフトウェア実装lavapipe等)へフォールバックする
	char setting_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE];
	read_gpu_device_setting(setting_name, sizeof(setting_name));
	renderer->physical = VK_NULL_HANDLE;
	if (setting_name[0] != '\0' && strcmp(setting_name, "AUTO") != 0) {
		for (uint32_t i = 0; i < device_count; i++) {
			VkPhysicalDeviceProperties prop;
			vkGetPhysicalDeviceProperties(device_list[i], &prop);
			if (strcmp(prop.deviceName, setting_name) == 0) {
				renderer->physical = device_list[i];
				break;
			}
		}
		if (renderer->physical == VK_NULL_HANDLE) {
			fprintf(stderr, "vk: 設定のGPU %s が見つからないので自動選択します\n", setting_name);
		}
	}
	if (renderer->physical == VK_NULL_HANDLE) {
		renderer->physical = device_list[0];
		for (uint32_t i = 0; i < device_count; i++) {
			VkPhysicalDeviceProperties prop;
			vkGetPhysicalDeviceProperties(device_list[i], &prop);
			if (prop.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ||
					prop.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) {
				renderer->physical = device_list[i];
				break;
			}
		}
	}
	free(device_list);
	VkPhysicalDeviceProperties prop;
	vkGetPhysicalDeviceProperties(renderer->physical, &prop);
	snprintf(renderer->device_name, sizeof(renderer->device_name), "%s", prop.deviceName);
	fprintf(stderr, "vk: device %s (type %d)\n", prop.deviceName, prop.deviceType);

	//使うフォーマットとpush constantサイズがこのデバイスで使えるか先に確かめる。
	//対応していない使い方をするとドライバによってはエラーでなくsegfaultする
	if (prop.limits.maxPushConstantsSize < sizeof(struct vk_push)) {
		fprintf(stderr, "vk: push constant上限 %u が不足しています\n", prop.limits.maxPushConstantsSize);
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkFormatProperties format_prop;
	vkGetPhysicalDeviceFormatProperties(renderer->physical, COLOR_FORMAT, &format_prop);
	VkFormatFeatureFlags color_wanted = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT |
		VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
		VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
	if ((format_prop.optimalTilingFeatures & color_wanted) != color_wanted) {
		fprintf(stderr, "vk: B8G8R8A8_UNORMの必要機能がありません (0x%x)\n", format_prop.optimalTilingFeatures);
		vk_renderer_destroy(renderer);
		return NULL;
	}
	vkGetPhysicalDeviceFormatProperties(renderer->physical, VK_FORMAT_R8_UNORM, &format_prop);
	VkFormatFeatureFlags coverage_wanted = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT |
		VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
	if ((format_prop.optimalTilingFeatures & coverage_wanted) != coverage_wanted) {
		fprintf(stderr, "vk: R8_UNORMの必要機能がありません (0x%x)\n", format_prop.optimalTilingFeatures);
		vk_renderer_destroy(renderer);
		return NULL;
	}

	uint32_t family_count = 0;
	vkGetPhysicalDeviceQueueFamilyProperties(renderer->physical, &family_count, NULL);
	VkQueueFamilyProperties *family_list = malloc(sizeof(VkQueueFamilyProperties) * family_count);
	vkGetPhysicalDeviceQueueFamilyProperties(renderer->physical, &family_count, family_list);
	renderer->queue_family = UINT32_MAX;
	for (uint32_t i = 0; i < family_count; i++) {
		if (family_list[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
			renderer->queue_family = i;
			break;
		}
	}
	free(family_list);
	if (renderer->queue_family == UINT32_MAX) {
		fprintf(stderr, "vk: no graphics queue\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	float priority = 1.0f;
	VkDeviceQueueCreateInfo queue_info;
	memset(&queue_info, 0, sizeof(queue_info));
	queue_info.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
	queue_info.queueFamilyIndex = renderer->queue_family;
	queue_info.queueCount = 1;
	queue_info.pQueuePriorities = &priority;
	VkDeviceCreateInfo device_info;
	memset(&device_info, 0, sizeof(device_info));
	device_info.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
	device_info.queueCreateInfoCount = 1;
	device_info.pQueueCreateInfos = &queue_info;
	if (vkCreateDevice(renderer->physical, &device_info, NULL, &renderer->device) != VK_SUCCESS) {
		fprintf(stderr, "vk: vkCreateDevice failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	vkGetDeviceQueue(renderer->device, renderer->queue_family, 0, &renderer->queue);

	//レンダーパス（読み込み保持。部分再描画のため）
	VkAttachmentDescription attachment;
	memset(&attachment, 0, sizeof(attachment));
	attachment.format = COLOR_FORMAT;
	attachment.samples = VK_SAMPLE_COUNT_1_BIT;
	attachment.loadOp = VK_ATTACHMENT_LOAD_OP_LOAD;
	attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
	attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
	attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
	attachment.initialLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
	attachment.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
	VkAttachmentReference reference;
	memset(&reference, 0, sizeof(reference));
	reference.attachment = 0;
	reference.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
	VkSubpassDescription subpass;
	memset(&subpass, 0, sizeof(subpass));
	subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
	subpass.colorAttachmentCount = 1;
	subpass.pColorAttachments = &reference;
	VkRenderPassCreateInfo render_pass_info;
	memset(&render_pass_info, 0, sizeof(render_pass_info));
	render_pass_info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
	render_pass_info.attachmentCount = 1;
	render_pass_info.pAttachments = &attachment;
	render_pass_info.subpassCount = 1;
	render_pass_info.pSubpasses = &subpass;
	if (vkCreateRenderPass(renderer->device, &render_pass_info, NULL, &renderer->render_pass) != VK_SUCCESS) {
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkDescriptorSetLayoutBinding binding;
	memset(&binding, 0, sizeof(binding));
	binding.binding = 0;
	binding.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
	binding.descriptorCount = 1;
	binding.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
	VkDescriptorSetLayoutCreateInfo descriptor_layout_info;
	memset(&descriptor_layout_info, 0, sizeof(descriptor_layout_info));
	descriptor_layout_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
	descriptor_layout_info.bindingCount = 1;
	descriptor_layout_info.pBindings = &binding;
	if (vkCreateDescriptorSetLayout(renderer->device, &descriptor_layout_info, NULL, &renderer->descriptor_layout) != VK_SUCCESS) {
		fprintf(stderr, "vk: descriptor set layout create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkPushConstantRange push_range;
	memset(&push_range, 0, sizeof(push_range));
	push_range.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
	push_range.offset = 0;
	push_range.size = sizeof(struct vk_push);
	VkPipelineLayoutCreateInfo pipeline_layout_info;
	memset(&pipeline_layout_info, 0, sizeof(pipeline_layout_info));
	pipeline_layout_info.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
	pipeline_layout_info.setLayoutCount = 1;
	pipeline_layout_info.pSetLayouts = &renderer->descriptor_layout;
	pipeline_layout_info.pushConstantRangeCount = 1;
	pipeline_layout_info.pPushConstantRanges = &push_range;
	if (vkCreatePipelineLayout(renderer->device, &pipeline_layout_info, NULL, &renderer->pipeline_layout) != VK_SUCCESS) {
		fprintf(stderr, "vk: pipeline layout create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkShaderModule quad_vert = create_shader(renderer, vk_shader_composite_vert, sizeof(vk_shader_composite_vert));
	VkShaderModule point_vert = create_shader(renderer, vk_shader_point_vert, sizeof(vk_shader_point_vert));
	VkShaderModule frag = create_shader(renderer, vk_shader_composite_frag, sizeof(vk_shader_composite_frag));
	if (quad_vert == VK_NULL_HANDLE || point_vert == VK_NULL_HANDLE || frag == VK_NULL_HANDLE) {
		fprintf(stderr, "vk: shader module create failed\n");
		vkDestroyShaderModule(renderer->device, quad_vert, NULL);
		vkDestroyShaderModule(renderer->device, point_vert, NULL);
		vkDestroyShaderModule(renderer->device, frag, NULL);
		vk_renderer_destroy(renderer);
		return NULL;
	}
	renderer->quad_pipeline = create_pipeline(renderer, quad_vert, frag, 0);
	renderer->point_pipeline = create_pipeline(renderer, point_vert, frag, 1);
	vkDestroyShaderModule(renderer->device, quad_vert, NULL);
	vkDestroyShaderModule(renderer->device, point_vert, NULL);
	vkDestroyShaderModule(renderer->device, frag, NULL);
	if (renderer->quad_pipeline == VK_NULL_HANDLE || renderer->point_pipeline == VK_NULL_HANDLE) {
		fprintf(stderr, "vk: pipeline create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkSamplerCreateInfo sampler_info;
	memset(&sampler_info, 0, sizeof(sampler_info));
	sampler_info.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
	sampler_info.magFilter = VK_FILTER_NEAREST;
	sampler_info.minFilter = VK_FILTER_NEAREST;
	sampler_info.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
	sampler_info.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
	sampler_info.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
	if (vkCreateSampler(renderer->device, &sampler_info, NULL, &renderer->sampler) != VK_SUCCESS) {
		fprintf(stderr, "vk: sampler create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkCommandPoolCreateInfo pool_info;
	memset(&pool_info, 0, sizeof(pool_info));
	pool_info.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
	pool_info.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
	pool_info.queueFamilyIndex = renderer->queue_family;
	if (vkCreateCommandPool(renderer->device, &pool_info, NULL, &renderer->command_pool) != VK_SUCCESS) {
		fprintf(stderr, "vk: command pool create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkCommandBufferAllocateInfo command_info;
	memset(&command_info, 0, sizeof(command_info));
	command_info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
	command_info.commandPool = renderer->command_pool;
	command_info.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
	command_info.commandBufferCount = 1;
	if (vkAllocateCommandBuffers(renderer->device, &command_info, &renderer->command) != VK_SUCCESS) {
		fprintf(stderr, "vk: command buffer allocate failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkFenceCreateInfo fence_info;
	memset(&fence_info, 0, sizeof(fence_info));
	fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
	if (vkCreateFence(renderer->device, &fence_info, NULL, &renderer->fence) != VK_SUCCESS) {
		fprintf(stderr, "vk: fence create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	VkDescriptorPoolSize pool_size;
	memset(&pool_size, 0, sizeof(pool_size));
	pool_size.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
	pool_size.descriptorCount = 1024;
	VkDescriptorPoolCreateInfo descriptor_pool_info;
	memset(&descriptor_pool_info, 0, sizeof(descriptor_pool_info));
	descriptor_pool_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
	descriptor_pool_info.maxSets = 1024;
	descriptor_pool_info.poolSizeCount = 1;
	descriptor_pool_info.pPoolSizes = &pool_size;
	if (vkCreateDescriptorPool(renderer->device, &descriptor_pool_info, NULL, &renderer->descriptor_pool) != VK_SUCCESS) {
		fprintf(stderr, "vk: descriptor pool create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}

	//ダミーテクスチャを作り、SHADER_READ_ONLYへ移しておく（中身は読まない）
	if (create_image(renderer, 1, 1, COLOR_FORMAT,
			VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
			&renderer->dummy_image, &renderer->dummy_memory, &renderer->dummy_view) == 0) {
		fprintf(stderr, "vk: dummy texture create failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkCommandBufferBeginInfo dummy_begin;
	memset(&dummy_begin, 0, sizeof(dummy_begin));
	dummy_begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
	dummy_begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
	if (vkBeginCommandBuffer(renderer->command, &dummy_begin) != VK_SUCCESS) {
		fprintf(stderr, "vk: dummy texture command begin failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	image_barrier(renderer, renderer->dummy_image,
		VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
		0, VK_ACCESS_SHADER_READ_BIT,
		VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
	if (vkEndCommandBuffer(renderer->command) != VK_SUCCESS) {
		fprintf(stderr, "vk: dummy texture command end failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	VkSubmitInfo dummy_submit;
	memset(&dummy_submit, 0, sizeof(dummy_submit));
	dummy_submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
	dummy_submit.commandBufferCount = 1;
	dummy_submit.pCommandBuffers = &renderer->command;
	if (vkQueueSubmit(renderer->queue, 1, &dummy_submit, renderer->fence) != VK_SUCCESS ||
			vkWaitForFences(renderer->device, 1, &renderer->fence, VK_TRUE, UINT64_MAX) != VK_SUCCESS) {
		fprintf(stderr, "vk: dummy texture submit failed\n");
		vk_renderer_destroy(renderer);
		return NULL;
	}
	vkResetFences(renderer->device, 1, &renderer->fence);
	return renderer;
}

static void destroy_target(struct vk_renderer *renderer, struct vk_target *target) {
	if (target->framebuffer != VK_NULL_HANDLE) {
		vkDestroyFramebuffer(renderer->device, target->framebuffer, NULL);
	}
	if (target->view != VK_NULL_HANDLE) {
		vkDestroyImageView(renderer->device, target->view, NULL);
	}
	if (target->image != VK_NULL_HANDLE) {
		vkDestroyImage(renderer->device, target->image, NULL);
	}
	if (target->memory != VK_NULL_HANDLE) {
		vkFreeMemory(renderer->device, target->memory, NULL);
	}
	memset(target, 0, sizeof(*target));
}

void vk_renderer_destroy(struct vk_renderer *renderer) {
	if (renderer == NULL) {
		return;
	}
	if (renderer->device != VK_NULL_HANDLE) {
		vkDeviceWaitIdle(renderer->device);
		struct vk_temp *temp = renderer->temp_list;
		while (temp != NULL) {
			struct vk_temp *next = temp->next;
			if (temp->view != VK_NULL_HANDLE) {
				vkDestroyImageView(renderer->device, temp->view, NULL);
			}
			if (temp->image != VK_NULL_HANDLE) {
				vkDestroyImage(renderer->device, temp->image, NULL);
			}
			if (temp->image_memory != VK_NULL_HANDLE) {
				vkFreeMemory(renderer->device, temp->image_memory, NULL);
			}
			if (temp->buffer != VK_NULL_HANDLE) {
				vkDestroyBuffer(renderer->device, temp->buffer, NULL);
			}
			if (temp->memory != VK_NULL_HANDLE) {
				vkFreeMemory(renderer->device, temp->memory, NULL);
			}
			free(temp);
			temp = next;
		}
		if (renderer->readback_buffer != VK_NULL_HANDLE) {
			vkDestroyBuffer(renderer->device, renderer->readback_buffer, NULL);
			vkFreeMemory(renderer->device, renderer->readback_memory, NULL);
		}
		for (int i = 0; i < TARGET_COUNT; i++) {
			destroy_target(renderer, &renderer->target_list[i]);
		}
		if (renderer->dummy_view != VK_NULL_HANDLE) {
			vkDestroyImageView(renderer->device, renderer->dummy_view, NULL);
		}
		if (renderer->dummy_image != VK_NULL_HANDLE) {
			vkDestroyImage(renderer->device, renderer->dummy_image, NULL);
		}
		if (renderer->dummy_memory != VK_NULL_HANDLE) {
			vkFreeMemory(renderer->device, renderer->dummy_memory, NULL);
		}
		if (renderer->descriptor_pool != VK_NULL_HANDLE) {
			vkDestroyDescriptorPool(renderer->device, renderer->descriptor_pool, NULL);
		}
		if (renderer->fence != VK_NULL_HANDLE) {
			vkDestroyFence(renderer->device, renderer->fence, NULL);
		}
		if (renderer->command_pool != VK_NULL_HANDLE) {
			vkDestroyCommandPool(renderer->device, renderer->command_pool, NULL);
		}
		if (renderer->sampler != VK_NULL_HANDLE) {
			vkDestroySampler(renderer->device, renderer->sampler, NULL);
		}
		if (renderer->quad_pipeline != VK_NULL_HANDLE) {
			vkDestroyPipeline(renderer->device, renderer->quad_pipeline, NULL);
		}
		if (renderer->point_pipeline != VK_NULL_HANDLE) {
			vkDestroyPipeline(renderer->device, renderer->point_pipeline, NULL);
		}
		if (renderer->pipeline_layout != VK_NULL_HANDLE) {
			vkDestroyPipelineLayout(renderer->device, renderer->pipeline_layout, NULL);
		}
		if (renderer->descriptor_layout != VK_NULL_HANDLE) {
			vkDestroyDescriptorSetLayout(renderer->device, renderer->descriptor_layout, NULL);
		}
		if (renderer->render_pass != VK_NULL_HANDLE) {
			vkDestroyRenderPass(renderer->device, renderer->render_pass, NULL);
		}
		vkDestroyDevice(renderer->device, NULL);
	}
	if (renderer->instance != VK_NULL_HANDLE) {
		vkDestroyInstance(renderer->instance, NULL);
	}
	free(renderer);
}

const char *vk_renderer_device_name(struct vk_renderer *renderer) {
	return renderer->device_name;
}

//ダミーテクスチャをバインドする。単色描画でもサンプラーの
//ディスクリプタセットが要るため、レンダーパス開始のたびに呼ぶ
static void bind_dummy(struct vk_renderer *renderer) {
	vkCmdBindDescriptorSets(renderer->command, VK_PIPELINE_BIND_POINT_GRAPHICS,
		renderer->pipeline_layout, 0, 1, &renderer->dummy_set, 0, NULL);
}

void vk_begin(struct vk_renderer *renderer, int target_id, int width, int height, int premul,
		int64_t clip_x0, int64_t clip_y0, int64_t clip_x1, int64_t clip_y1) {
	struct vk_target *target = &renderer->target_list[target_id];
	if (target->image == VK_NULL_HANDLE || target->width != width || target->height != height) {
		destroy_target(renderer, target);
		if (create_image(renderer, width, height, COLOR_FORMAT,
				VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
				&target->image, &target->memory, &target->view) == 0) {
			fprintf(stderr, "vk: target image create failed\n");
			exit(1);
		}
		VkFramebufferCreateInfo info;
		memset(&info, 0, sizeof(info));
		info.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
		info.renderPass = renderer->render_pass;
		info.attachmentCount = 1;
		info.pAttachments = &target->view;
		info.width = (uint32_t)width;
		info.height = (uint32_t)height;
		info.layers = 1;
		if (vkCreateFramebuffer(renderer->device, &info, NULL, &target->framebuffer) != VK_SUCCESS) {
			fprintf(stderr, "vk: framebuffer create failed\n");
			exit(1);
		}
		target->width = width;
		target->height = height;
		target->initialized = 0;
	}
	renderer->current_target = target;
	renderer->premul = premul;
	if (clip_x0 < 0) clip_x0 = 0;
	if (clip_y0 < 0) clip_y0 = 0;
	if (clip_x0 > width) clip_x0 = width;
	if (clip_y0 > height) clip_y0 = height;
	if (clip_x1 < clip_x0) clip_x1 = clip_x0;
	if (clip_y1 < clip_y0) clip_y1 = clip_y0;
	if (clip_x1 > width) clip_x1 = width;
	if (clip_y1 > height) clip_y1 = height;
	renderer->clip_x0 = clip_x0;
	renderer->clip_y0 = clip_y0;
	renderer->clip_x1 = clip_x1;
	renderer->clip_y1 = clip_y1;
	for (struct vk_temp *temp = renderer->temp_list; temp != NULL; temp = temp->next) {
		temp->used = 0;
	}
	vkResetDescriptorPool(renderer->device, renderer->descriptor_pool, 0);
	//ダミーテクスチャのディスクリプタセットを確保し直す（プールリセットで無効になるため）
	renderer->dummy_set = VK_NULL_HANDLE;
	VkDescriptorSetAllocateInfo dummy_alloc;
	memset(&dummy_alloc, 0, sizeof(dummy_alloc));
	dummy_alloc.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
	dummy_alloc.descriptorPool = renderer->descriptor_pool;
	dummy_alloc.descriptorSetCount = 1;
	dummy_alloc.pSetLayouts = &renderer->descriptor_layout;
	if (vkAllocateDescriptorSets(renderer->device, &dummy_alloc, &renderer->dummy_set) != VK_SUCCESS) {
		fprintf(stderr, "vk: dummy descriptor set allocate failed\n");
		exit(1);
	}
	VkDescriptorImageInfo dummy_image_info;
	memset(&dummy_image_info, 0, sizeof(dummy_image_info));
	dummy_image_info.sampler = renderer->sampler;
	dummy_image_info.imageView = renderer->dummy_view;
	dummy_image_info.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
	VkWriteDescriptorSet dummy_write;
	memset(&dummy_write, 0, sizeof(dummy_write));
	dummy_write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
	dummy_write.dstSet = renderer->dummy_set;
	dummy_write.dstBinding = 0;
	dummy_write.descriptorCount = 1;
	dummy_write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
	dummy_write.pImageInfo = &dummy_image_info;
	vkUpdateDescriptorSets(renderer->device, 1, &dummy_write, 0, NULL);

	vkResetCommandBuffer(renderer->command, 0);
	VkCommandBufferBeginInfo begin_info;
	memset(&begin_info, 0, sizeof(begin_info));
	begin_info.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
	begin_info.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
	vkBeginCommandBuffer(renderer->command, &begin_info);
	if (target->initialized == 0) {
		image_barrier(renderer, target->image,
			VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
			0, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
			VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
		target->initialized = 1;
	}
	VkRenderPassBeginInfo render_pass_info;
	memset(&render_pass_info, 0, sizeof(render_pass_info));
	render_pass_info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
	render_pass_info.renderPass = renderer->render_pass;
	render_pass_info.framebuffer = target->framebuffer;
	render_pass_info.renderArea.extent.width = (uint32_t)width;
	render_pass_info.renderArea.extent.height = (uint32_t)height;
	vkCmdBeginRenderPass(renderer->command, &render_pass_info, VK_SUBPASS_CONTENTS_INLINE);
	VkViewport viewport;
	memset(&viewport, 0, sizeof(viewport));
	viewport.width = (float)width;
	viewport.height = (float)height;
	viewport.maxDepth = 1.0f;
	vkCmdSetViewport(renderer->command, 0, 1, &viewport);
	VkRect2D scissor;
	memset(&scissor, 0, sizeof(scissor));
	scissor.offset.x = (int32_t)clip_x0;
	scissor.offset.y = (int32_t)clip_y0;
	scissor.extent.width = (uint32_t)(clip_x1 - clip_x0);
	scissor.extent.height = (uint32_t)(clip_y1 - clip_y0);
	vkCmdSetScissor(renderer->command, 0, 1, &scissor);
	bind_dummy(renderer);
}

static struct vk_push make_push(struct vk_renderer *renderer, int mode,
		float x, float y, float width, float height, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	struct vk_push push;
	memset(&push, 0, sizeof(push));
	push.rect[0] = x;
	push.rect[1] = y;
	push.rect[2] = width;
	push.rect[3] = height;
	push.color[0] = r / 255.0f;
	push.color[1] = g / 255.0f;
	push.color[2] = b / 255.0f;
	push.color[3] = a / 255.0f;
	push.mode = mode;
	push.premul = renderer->premul;
	push.target_size[0] = (float)renderer->current_target->width;
	push.target_size[1] = (float)renderer->current_target->height;
	return push;
}

static void draw_quad(struct vk_renderer *renderer, struct vk_push *push) {
	vkCmdBindPipeline(renderer->command, VK_PIPELINE_BIND_POINT_GRAPHICS, renderer->quad_pipeline);
	vkCmdPushConstants(renderer->command, renderer->pipeline_layout,
		VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(*push), push);
	vkCmdDraw(renderer->command, 4, 1, 0, 0);
}

void vk_clear_rect(struct vk_renderer *renderer, int64_t x0, int64_t y0, int64_t x1, int64_t y1, uint32_t color) {
	if (x0 < renderer->clip_x0) x0 = renderer->clip_x0;
	if (y0 < renderer->clip_y0) y0 = renderer->clip_y0;
	if (x1 > renderer->clip_x1) x1 = renderer->clip_x1;
	if (y1 > renderer->clip_y1) y1 = renderer->clip_y1;
	if (x0 >= x1 || y0 >= y1) {
		return;
	}
	VkClearAttachment clear;
	memset(&clear, 0, sizeof(clear));
	clear.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	clear.colorAttachment = 0;
	clear.clearValue.color.float32[0] = ((color >> 16) & 0xFF) / 255.0f;
	clear.clearValue.color.float32[1] = ((color >> 8) & 0xFF) / 255.0f;
	clear.clearValue.color.float32[2] = (color & 0xFF) / 255.0f;
	clear.clearValue.color.float32[3] = ((color >> 24) & 0xFF) / 255.0f;
	VkClearRect rect;
	memset(&rect, 0, sizeof(rect));
	rect.rect.offset.x = (int32_t)x0;
	rect.rect.offset.y = (int32_t)y0;
	rect.rect.extent.width = (uint32_t)(x1 - x0);
	rect.rect.extent.height = (uint32_t)(y1 - y0);
	rect.layerCount = 1;
	vkCmdClearAttachments(renderer->command, 1, &clear, 1, &rect);
}

void vk_draw_rect(struct vk_renderer *renderer, int64_t x, int64_t y, int64_t width, int64_t height,
		uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0 || width <= 0 || height <= 0) {
		return;
	}
	struct vk_push push = make_push(renderer, 0, (float)x, (float)y, (float)width, (float)height, r, g, b, a);
	draw_quad(renderer, &push);
}

void vk_draw_triangle(struct vk_renderer *renderer,
		int64_t x0, int64_t y0, int64_t x1, int64_t y1, int64_t x2, int64_t y2,
		uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0) {
		return;
	}
	int64_t min_x = x0;
	int64_t max_x = x0;
	int64_t min_y = y0;
	int64_t max_y = y0;
	if (x1 < min_x) min_x = x1;
	if (x1 > max_x) max_x = x1;
	if (y1 < min_y) min_y = y1;
	if (y1 > max_y) max_y = y1;
	if (x2 < min_x) min_x = x2;
	if (x2 > max_x) max_x = x2;
	if (y2 < min_y) min_y = y2;
	if (y2 > max_y) max_y = y2;
	struct vk_push push = make_push(renderer, 2,
		(float)min_x, (float)min_y, (float)(max_x - min_x + 1), (float)(max_y - min_y + 1), r, g, b, a);
	push.param0[0] = (float)x0;
	push.param0[1] = (float)y0;
	push.param0[2] = (float)x1;
	push.param0[3] = (float)y1;
	push.param1[0] = (float)x2;
	push.param1[1] = (float)y2;
	draw_quad(renderer, &push);
}

void vk_draw_circle(struct vk_renderer *renderer, int64_t cx, int64_t cy, int64_t radius,
		uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0 || radius < 0) {
		return;
	}
	struct vk_push push = make_push(renderer, 1,
		(float)(cx - radius), (float)(cy - radius),
		(float)(radius * 2 + 1), (float)(radius * 2 + 1), r, g, b, a);
	push.param0[0] = (float)cx;
	push.param0[1] = (float)cy;
	push.param0[2] = (float)radius;
	draw_quad(renderer, &push);
}

//未使用の一時リソースを探す。無ければ新規作成してリストへ足す
static struct vk_temp *acquire_temp(struct vk_renderer *renderer) {
	for (struct vk_temp *temp = renderer->temp_list; temp != NULL; temp = temp->next) {
		if (temp->used == 0) {
			temp->used = 1;
			return temp;
		}
	}
	struct vk_temp *temp = calloc(1, sizeof(*temp));
	if (temp == NULL) {
		return NULL;
	}
	temp->used = 1;
	temp->next = renderer->temp_list;
	renderer->temp_list = temp;
	return temp;
}

//一時リソースのバッファを必要サイズに合わせる（足りなければ作り直す）
static int ensure_temp_buffer(struct vk_renderer *renderer, struct vk_temp *temp, VkDeviceSize size, VkBufferUsageFlags usage) {
	if (temp->buffer != VK_NULL_HANDLE && temp->buffer_size >= size) {
		return 1;
	}
	if (temp->buffer != VK_NULL_HANDLE) {
		vkDestroyBuffer(renderer->device, temp->buffer, NULL);
		vkFreeMemory(renderer->device, temp->memory, NULL);
		temp->buffer = VK_NULL_HANDLE;
		temp->memory = VK_NULL_HANDLE;
		temp->buffer_size = 0;
	}
	//バッファはフレームをまたいで再利用され、転送元と頂点の両方に
	//使われる。usageは作成時に固定なので両方付けておく。
	//付け忘れたusageで使うとドライバによってはsegfaultする
	if (create_buffer(renderer, size,
			usage | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
			&temp->buffer, &temp->memory) == 0) {
		return 0;
	}
	temp->buffer_size = size;
	return 1;
}

void vk_draw_line(struct vk_renderer *renderer, int64_t x0, int64_t y0, int64_t x1, int64_t y1,
		uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0) {
		return;
	}
	//旧CPU合成と同じDDAで点列を作り、点として描く（画素単位で一致させるため）
	int64_t dx = x1 - x0;
	int64_t dy = y1 - y0;
	int64_t adx = dx < 0 ? -dx : dx;
	int64_t ady = dy < 0 ? -dy : dy;
	int64_t steps = adx > ady ? adx : ady;
	int64_t count = steps + 1;
	if (count > 1048576) {
		count = 1048576;
	}
	float *point_list = malloc(sizeof(float) * 2 * (size_t)count);
	if (point_list == NULL) {
		return;
	}
	for (int64_t i = 0; i < count; i++) {
		int64_t x;
		int64_t y;
		if (steps == 0) {
			x = x0;
			y = y0;
		} else {
			x = x0 + (int64_t)llround((double)dx * (double)i / (double)steps);
			y = y0 + (int64_t)llround((double)dy * (double)i / (double)steps);
		}
		point_list[i * 2] = (float)x + 0.5f;
		point_list[i * 2 + 1] = (float)y + 0.5f;
	}
	struct vk_temp *temp = acquire_temp(renderer);
	if (temp == NULL) {
		free(point_list);
		return;
	}
	VkDeviceSize size = sizeof(float) * 2 * (size_t)count;
	if (ensure_temp_buffer(renderer, temp, size, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT) == 0) {
		free(point_list);
		return;
	}
	void *mapped = NULL;
	if (vkMapMemory(renderer->device, temp->memory, 0, size, 0, &mapped) != VK_SUCCESS) {
		free(point_list);
		return;
	}
	memcpy(mapped, point_list, (size_t)size);
	vkUnmapMemory(renderer->device, temp->memory);
	free(point_list);

	struct vk_push push = make_push(renderer, 0, 0, 0, 0, 0, r, g, b, a);
	vkCmdBindPipeline(renderer->command, VK_PIPELINE_BIND_POINT_GRAPHICS, renderer->point_pipeline);
	vkCmdPushConstants(renderer->command, renderer->pipeline_layout,
		VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(push), &push);
	VkDeviceSize offset = 0;
	vkCmdBindVertexBuffers(renderer->command, 0, 1, &temp->buffer, &offset);
	vkCmdDraw(renderer->command, (uint32_t)count, 1, 0, 0);
}


//テクスチャ転送のために閉じたレンダーパスを開き直す
static void reopen_render_pass(struct vk_renderer *renderer) {
	struct vk_target *target = renderer->current_target;
	VkRenderPassBeginInfo render_pass_info;
	memset(&render_pass_info, 0, sizeof(render_pass_info));
	render_pass_info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
	render_pass_info.renderPass = renderer->render_pass;
	render_pass_info.framebuffer = target->framebuffer;
	render_pass_info.renderArea.extent.width = (uint32_t)target->width;
	render_pass_info.renderArea.extent.height = (uint32_t)target->height;
	vkCmdBeginRenderPass(renderer->command, &render_pass_info, VK_SUBPASS_CONTENTS_INLINE);
	VkViewport viewport;
	memset(&viewport, 0, sizeof(viewport));
	viewport.width = (float)target->width;
	viewport.height = (float)target->height;
	viewport.maxDepth = 1.0f;
	vkCmdSetViewport(renderer->command, 0, 1, &viewport);
	VkRect2D scissor;
	memset(&scissor, 0, sizeof(scissor));
	scissor.offset.x = (int32_t)renderer->clip_x0;
	scissor.offset.y = (int32_t)renderer->clip_y0;
	scissor.extent.width = (uint32_t)(renderer->clip_x1 - renderer->clip_x0);
	scissor.extent.height = (uint32_t)(renderer->clip_y1 - renderer->clip_y0);
	vkCmdSetScissor(renderer->command, 0, 1, &scissor);
	bind_dummy(renderer);
}

//アップロード済みテクスチャをディスクリプタに結び付ける。失敗したら0
static int bind_texture(struct vk_renderer *renderer, struct vk_temp *temp) {
	VkDescriptorSet descriptor_set;
	VkDescriptorSetAllocateInfo descriptor_info;
	memset(&descriptor_info, 0, sizeof(descriptor_info));
	descriptor_info.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
	descriptor_info.descriptorPool = renderer->descriptor_pool;
	descriptor_info.descriptorSetCount = 1;
	descriptor_info.pSetLayouts = &renderer->descriptor_layout;
	if (vkAllocateDescriptorSets(renderer->device, &descriptor_info, &descriptor_set) != VK_SUCCESS) {
		return 0;
	}
	VkDescriptorImageInfo image_info;
	memset(&image_info, 0, sizeof(image_info));
	image_info.sampler = renderer->sampler;
	image_info.imageView = temp->view;
	image_info.imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
	VkWriteDescriptorSet write;
	memset(&write, 0, sizeof(write));
	write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
	write.dstSet = descriptor_set;
	write.dstBinding = 0;
	write.descriptorCount = 1;
	write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
	write.pImageInfo = &image_info;
	vkUpdateDescriptorSets(renderer->device, 1, &write, 0, NULL);
	vkCmdBindDescriptorSets(renderer->command, VK_PIPELINE_BIND_POINT_GRAPHICS,
		renderer->pipeline_layout, 0, 1, &descriptor_set, 0, NULL);
	return 1;
}

//一時テクスチャの転送コマンドを積む（レンダーパスの外で呼ぶこと）
static void record_texture_upload(struct vk_renderer *renderer, struct vk_temp *temp, int width, int height) {
	image_barrier(renderer, temp->image,
		VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
		0, VK_ACCESS_TRANSFER_WRITE_BIT,
		VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
	VkBufferImageCopy copy;
	memset(&copy, 0, sizeof(copy));
	copy.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	copy.imageSubresource.layerCount = 1;
	copy.imageExtent.width = (uint32_t)width;
	copy.imageExtent.height = (uint32_t)height;
	copy.imageExtent.depth = 1;
	vkCmdCopyBufferToImage(renderer->command, temp->buffer, temp->image,
		VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
	image_barrier(renderer, temp->image,
		VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
		VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
		VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
}


//テクスチャをアップロードしてディスクリプタに結び付ける。失敗したら0
static int upload_texture(struct vk_renderer *renderer, const void *pixels, int width, int height,
		int stride, int bytes_per_pixel, VkFormat format) {
	struct vk_temp *temp = acquire_temp(renderer);
	if (temp == NULL) {
		return 0;
	}
	//呼び出し側がrenderer->temp_listの先頭として参照するので先頭へ移す
	if (renderer->temp_list != temp) {
		struct vk_temp **link = &renderer->temp_list;
		while (*link != temp) {
			link = &(*link)->next;
		}
		*link = temp->next;
		temp->next = renderer->temp_list;
		renderer->temp_list = temp;
	}
	VkDeviceSize size = (VkDeviceSize)width * height * bytes_per_pixel;
	if (ensure_temp_buffer(renderer, temp, size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT) == 0) {
		return 0;
	}
	void *mapped = NULL;
	if (vkMapMemory(renderer->device, temp->memory, 0, size, 0, &mapped) != VK_SUCCESS) {
		return 0;
	}
	const uint8_t *src = pixels;
	uint8_t *dst = mapped;
	for (int y = 0; y < height; y++) {
		memcpy(dst + (size_t)y * width * bytes_per_pixel, src + (size_t)y * stride, (size_t)width * bytes_per_pixel);
	}
	vkUnmapMemory(renderer->device, temp->memory);
	if (temp->image == VK_NULL_HANDLE || temp->width != width || temp->height != height || temp->format != format) {
		if (temp->view != VK_NULL_HANDLE) {
			vkDestroyImageView(renderer->device, temp->view, NULL);
			temp->view = VK_NULL_HANDLE;
		}
		if (temp->image != VK_NULL_HANDLE) {
			vkDestroyImage(renderer->device, temp->image, NULL);
			vkFreeMemory(renderer->device, temp->image_memory, NULL);
			temp->image = VK_NULL_HANDLE;
			temp->image_memory = VK_NULL_HANDLE;
		}
		if (create_image(renderer, width, height, format,
				VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
				&temp->image, &temp->image_memory, &temp->view) == 0) {
			return 0;
		}
		temp->width = width;
		temp->height = height;
		temp->format = format;
	}
	return 1;
}

void vk_draw_image(struct vk_renderer *renderer, int64_t x, int64_t y, int64_t width, int64_t height,
		const void *pixels, int src_width, int src_height, int src_stride, enum vk_image_mode mode,
		uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	(void)r;
	(void)g;
	(void)b;
	(void)a;
	if (width <= 0 || height <= 0 || src_width <= 0 || src_height <= 0 || pixels == NULL) {
		return;
	}
	//テクスチャ転送はレンダーパスの外でしかできないため、いったん閉じて開き直す
	vkCmdEndRenderPass(renderer->command);
	int uploaded = upload_texture(renderer, pixels, src_width, src_height, src_stride, 4, COLOR_FORMAT);
	if (uploaded) {
		record_texture_upload(renderer, renderer->temp_list, src_width, src_height);
	}
	reopen_render_pass(renderer);
	if (uploaded == 0 || bind_texture(renderer, renderer->temp_list) == 0) {
		return;
	}
	int mode_value = 4;
	if (mode == VK_IMAGE_OPAQUE) {
		mode_value = 3;
	}
	struct vk_push push = make_push(renderer, mode_value,
		(float)x, (float)y, (float)width, (float)height, 0, 0, 0, 255);
	push.param0[0] = (float)x;
	push.param0[1] = (float)y;
	push.param0[2] = (float)src_width;
	push.param0[3] = (float)src_height;
	push.param1[0] = (float)width;
	push.param1[1] = (float)height;
	draw_quad(renderer, &push);
}

void vk_draw_coverage(struct vk_renderer *renderer, int64_t x, int64_t y, int width, int height,
		const uint8_t *coverage, int stride, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
	if (a == 0 || width <= 0 || height <= 0 || coverage == NULL) {
		return;
	}
	vkCmdEndRenderPass(renderer->command);
	int uploaded = upload_texture(renderer, coverage, width, height, stride, 1, VK_FORMAT_R8_UNORM);
	if (uploaded) {
		record_texture_upload(renderer, renderer->temp_list, width, height);
	}
	reopen_render_pass(renderer);
	if (uploaded == 0 || bind_texture(renderer, renderer->temp_list) == 0) {
		return;
	}
	struct vk_push push = make_push(renderer, 5,
		(float)x, (float)y, (float)width, (float)height, r, g, b, a);
	push.param0[0] = (float)x;
	push.param0[1] = (float)y;
	draw_quad(renderer, &push);
}

void vk_end(struct vk_renderer *renderer, uint32_t *dst, int dst_stride) {
	struct vk_target *target = renderer->current_target;
	vkCmdEndRenderPass(renderer->command);
	int64_t clip_width = renderer->clip_x1 - renderer->clip_x0;
	int64_t clip_height = renderer->clip_y1 - renderer->clip_y0;
	int readback = 0;
	if (dst != NULL && clip_width > 0 && clip_height > 0) {
		VkDeviceSize size = (VkDeviceSize)clip_width * clip_height * 4;
		if (renderer->readback_buffer == VK_NULL_HANDLE || renderer->readback_size < size) {
			if (renderer->readback_buffer != VK_NULL_HANDLE) {
				vkDestroyBuffer(renderer->device, renderer->readback_buffer, NULL);
				vkFreeMemory(renderer->device, renderer->readback_memory, NULL);
				renderer->readback_buffer = VK_NULL_HANDLE;
				renderer->readback_size = 0;
			}
			if (create_buffer(renderer, size, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
					VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
					&renderer->readback_buffer, &renderer->readback_memory)) {
				renderer->readback_size = size;
			}
		}
		if (renderer->readback_buffer != VK_NULL_HANDLE) {
			readback = 1;
			image_barrier(renderer, target->image,
				VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
				VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
				VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
			VkBufferImageCopy copy;
			memset(&copy, 0, sizeof(copy));
			copy.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
			copy.imageSubresource.layerCount = 1;
			copy.imageOffset.x = (int32_t)renderer->clip_x0;
			copy.imageOffset.y = (int32_t)renderer->clip_y0;
			copy.imageExtent.width = (uint32_t)clip_width;
			copy.imageExtent.height = (uint32_t)clip_height;
			copy.imageExtent.depth = 1;
			vkCmdCopyImageToBuffer(renderer->command, target->image,
				VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, renderer->readback_buffer, 1, &copy);
			image_barrier(renderer, target->image,
				VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
				VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
				VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
		}
	}
	if (vkEndCommandBuffer(renderer->command) != VK_SUCCESS) {
		fprintf(stderr, "vk: command buffer end failed\n");
		exit(1);
	}
	VkSubmitInfo submit;
	memset(&submit, 0, sizeof(submit));
	submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
	submit.commandBufferCount = 1;
	submit.pCommandBuffers = &renderer->command;
	vkResetFences(renderer->device, 1, &renderer->fence);
	if (vkQueueSubmit(renderer->queue, 1, &submit, renderer->fence) != VK_SUCCESS ||
			vkWaitForFences(renderer->device, 1, &renderer->fence, VK_TRUE, UINT64_MAX) != VK_SUCCESS) {
		fprintf(stderr, "vk: queue submit failed\n");
		exit(1);
	}
	if (readback) {
		void *mapped = NULL;
		VkDeviceSize size = (VkDeviceSize)clip_width * clip_height * 4;
		if (vkMapMemory(renderer->device, renderer->readback_memory, 0, size, 0, &mapped) != VK_SUCCESS) {
			fprintf(stderr, "vk: readback map failed\n");
			exit(1);
		}
		const uint32_t *src = mapped;
		for (int64_t y = 0; y < clip_height; y++) {
			memcpy(dst + (size_t)(renderer->clip_y0 + y) * dst_stride + renderer->clip_x0,
				src + (size_t)y * clip_width, (size_t)clip_width * 4);
		}
		vkUnmapMemory(renderer->device, renderer->readback_memory);
	}
}
