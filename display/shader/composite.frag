#version 450
//合成フラグメントシェーダー。modeで描画内容を切り替える。
//ブレンドはONE / ONE_MINUS_SRC_ALPHA固定で、ここでプリマルチプライドした色を出す。
//通常面は下地のアルファが1（背景で不透明化済み）なので結果のアルファも1になり、
//上位キャンバスではアルファも含めたプリマルチプライド合成になる。
//どちらも同じ式でよい。
layout(push_constant) uniform Push {
	vec4 rect;
	vec4 color;
	int mode;
	int premul;
	vec2 target_size;
	vec4 param0;
	vec4 param1;
} push;
layout(binding = 0) uniform sampler2D image_sampler;
layout(location = 0) out vec4 out_color;

vec4 premultiply(vec3 rgb, float a) {
	return vec4(rgb * a, a);
}

void main() {
	ivec2 pixel = ivec2(floor(gl_FragCoord.xy));
	if (push.mode == 1) {
		//円: param0=(中心x,中心y,半径)。旧CPU合成と同じ包含判定
		vec2 d = vec2(pixel) - push.param0.xy;
		if (dot(d, d) > push.param0.z * push.param0.z) {
			discard;
		}
	} else if (push.mode == 2) {
		//三角形: param0=(x0,y0,x1,y1), param1=(x2,y2)。旧CPU合成と同じ辺関数判定
		vec2 p = vec2(pixel);
		float e0 = (p.x - push.param0.x) * (push.param0.w - push.param0.y) - (p.y - push.param0.y) * (push.param0.z - push.param0.x);
		float e1 = (p.x - push.param0.z) * (push.param1.y - push.param0.w) - (p.y - push.param0.w) * (push.param1.x - push.param0.z);
		float e2 = (p.x - push.param1.x) * (push.param0.y - push.param1.y) - (p.y - push.param1.y) * (push.param0.x - push.param1.x);
		bool inside = (e0 >= 0.0 && e1 >= 0.0 && e2 >= 0.0) || (e0 <= 0.0 && e1 <= 0.0 && e2 <= 0.0);
		if (!inside) {
			discard;
		}
	}
	if (push.mode == 3 || push.mode == 4) {
		//画像: param0=(原点x,原点y,ソース幅,ソース高さ), param1=(表示幅,表示高さ)
		//最近傍の対応付けを旧CPU合成と同じ整数演算で求める
		int sx = int((pixel.x - int(push.param0.x)) * int(push.param0.z) / int(push.param1.x));
		int sy = int((pixel.y - int(push.param0.y)) * int(push.param0.w) / int(push.param1.y));
		vec4 tex = texelFetch(image_sampler, ivec2(sx, sy), 0);
		if (push.mode == 3) {
			out_color = vec4(tex.rgb, 1.0);
		} else {
			out_color = premultiply(tex.rgb, tex.a);
		}
		return;
	}
	if (push.mode == 5) {
		//テキストカバレッジ: param0=(原点x,原点y)
		int sx = pixel.x - int(push.param0.x);
		int sy = pixel.y - int(push.param0.y);
		float coverage = texelFetch(image_sampler, ivec2(sx, sy), 0).r;
		out_color = premultiply(push.color.rgb, push.color.a * coverage);
		return;
	}
	out_color = premultiply(push.color.rgb, push.color.a);
}
