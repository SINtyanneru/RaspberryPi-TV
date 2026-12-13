#!/bin/sh
#GLSLをSPIR-Vへコンパイルし、Javaのbyte配列定数(VkShader.java)を生成する。
#シェーダーを変えたときだけ手で実行する。ビルド時には不要
#(実機にglslangValidatorを入れなくて済むよう、生成物をリポジトリに含める)。
set -e
cd "$(dirname "$0")"
GLSLANG=${GLSLANG:-glslangValidator}
OUT=../src/main/java/jp/rumi_room/raspberrypi_tv/partymode/VkShader.java
{
	echo "package jp.rumi_room.raspberrypi_tv.partymode;"
	echo ""
	echo "//shader/quad.vert, shader/quad.frag から shader/gen.sh で生成。手で編集しないこと"
	echo "class VkShader {"
	for name in quad_vert quad_frag; do
		case "$name" in
			quad_vert) src=quad.vert ;;
			quad_frag) src=quad.frag ;;
		esac
		"$GLSLANG" -V "$src" -o "$name.spv" >/dev/null
		echo "	final static byte[] $name = {"
		od -An -v -td1 "$name.spv" | tr -s ' ' '\n' | grep -v '^$' | awk '{printf "%s%s,", (NR % 16 == 1 ? "\t\t" : " "), $0; if (NR % 16 == 0) printf "\n"} END {if (NR % 16 != 0) printf "\n"}'
		echo "	};"
		rm -f "$name.spv"
	done
	echo "}"
} > "$OUT"
echo "generated: $OUT"
