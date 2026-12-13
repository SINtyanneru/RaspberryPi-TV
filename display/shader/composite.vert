#version 450
//クアッド（矩形）をpush constantのrectから生成する頂点シェーダー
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
	vec2 corner = vec2(float(gl_VertexIndex & 1), float((gl_VertexIndex >> 1) & 1));
	vec2 pos = push.rect.xy + corner * push.rect.zw;
	gl_Position = vec4(pos / push.target_size * 2.0 - 1.0, 0.0, 1.0);
}
