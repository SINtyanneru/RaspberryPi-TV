#!/bin/sh
#GLSLをSPIR-Vへコンパイルし、C配列のヘッダー（src/vk_shader.h）を生成する。
#シェーダーを変えたときだけ手で実行する。ビルド時には不要
#（実機にglslangValidatorを入れなくて済むよう、生成物をリポジトリに含める）。
set -e
cd "$(dirname "$0")"
GLSLANG=${GLSLANG:-glslangValidator}
OUT=../src/vk_shader.h
{
	echo "//shader/*.vert, shader/*.frag から shader/gen.sh で生成。手で編集しないこと"
	for name in composite_vert point_vert composite_frag; do
		case "$name" in
			composite_vert) src=composite.vert ;;
			point_vert) src=point.vert ;;
			composite_frag) src=composite.frag ;;
		esac
		"$GLSLANG" -V "$src" -o "$name.spv" >/dev/null
		echo "static const uint32_t vk_shader_${name}[] = {"
		od -An -v -tu4 "$name.spv" | tr -s ' ' '\n' | grep -v '^$' | sed 's/^/\t/;s/$/,/'
		echo "};"
		rm -f "$name.spv"
	done
} > "$OUT"
echo "generated: $OUT"
