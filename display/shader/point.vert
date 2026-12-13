#version 450
//直線の点列用。頂点は画素座標（画素中心に置く）
layout(location = 0) in vec2 pos;
layout(push_constant) uniform Push {
	vec4 rect;
	vec4 color;
	int mode;
	int premul;
	vec2 target_size;
	vec4 param0;
	vec4 param1;
} push;

void main() {
	gl_Position = vec4(pos / push.target_size * 2.0 - 1.0, 0.0, 1.0);
	gl_PointSize = 1.0;
}
