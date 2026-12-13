#version 450
//クアッドのフラグメントシェーダー。modeで描画内容を切り替える。
//ブレンドはONE / ONE_MINUS_SRC_ALPHA固定で、ここでプリマルチプライドした色を出す。
//ターゲットはプリマルチプライド形式で持ち、読み戻し時に割って通常のARGBへ戻す
//(旧AWT描画のSRC_OVERと同じ合成結果になる)。
layout(push_constant) uniform Push {
	vec4 rect;
	vec4 color;
	vec2 target_size;
	int mode;
} push;
layout(binding = 0) uniform sampler2D image_sampler;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 out_color;

void main() {
	if (push.mode == 1) {
		//画像: テクスチャ(RGBA)に色を掛ける
		vec4 tex = texture(image_sampler, uv);
		float alpha = tex.a * push.color.a;
		out_color = vec4(tex.rgb * push.color.rgb * alpha, alpha);
		return;
	}
	if (push.mode == 2) {
		//文字カバレッジ: Rチャンネルを色のアルファへ掛ける
		float coverage = texture(image_sampler, uv).r;
		float alpha = push.color.a * coverage;
		out_color = vec4(push.color.rgb * alpha, alpha);
		return;
	}
	//単色矩形
	out_color = vec4(push.color.rgb * push.color.a, push.color.a);
}
