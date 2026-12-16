#!/usr/bin/env bash
# Builds the MP3 library (the same C files Android builds), encodes test sounds into every export format,
# then decodes the files again with ffmpeg and checks them. Needs kotlinc, a JDK, gcc, ffmpeg, python3 + numpy.
# Linux only. Usage: tools/export-test/run.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT="$(mktemp -d)"
JDK="$(dirname "$(dirname "$(readlink -f "$(which javac)")")")"
SRC=app/src/main/java/com/prism/musicplayer

gcc -shared -fPIC -O2 -w -DHAVE_CONFIG_H -Iapp/src/main/cpp/lame -I"$JDK/include" -I"$JDK/include/linux" \
    app/src/main/cpp/prism_lame.c app/src/main/cpp/lame/*.c -lm -o "$OUT/libprismlame.so"

kotlinc $SRC/export/ExportCore.kt $SRC/export/WavEncoder.kt $SRC/export/FlacEncoder.kt $SRC/export/Lame.kt \
        $SRC/data/AlbumNaming.kt tools/export-test/ExportTest.kt \
        -include-runtime -d "$OUT/test.jar" 2>&1 | grep -v "^warning:" || true

java -Djava.library.path="$OUT" -jar "$OUT/test.jar" "$OUT/files"
python3 -I tools/export-test/verify.py "$OUT/files"
