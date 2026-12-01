#!/bin/bash
# Builds app/libs/media3-decoder-ffmpeg-1.11.1.aar: Media3's FFmpeg audio
# decoders (AC3, E-AC3, DTS, TrueHD/MLP, MP2), from Media3's and FFmpeg's
# sources, for Android 7 (API 24) and later. Needs the Android SDK
# (ANDROID_HOME), NDK r28c (NDK, the version Media3 1.11.1 asks), CMake,
# Ninja, git and about 2 GB in WORK.
set -euo pipefail
MEDIA3=1.11.1
FFMPEG=release/6.0
DECODERS=(ac3 eac3 dca truehd mlp mp2)
NDK=${NDK:?the path of Android NDK r28c}
WORK=${WORK:-$HOME/.cache/media3-ffmpeg}
HERE=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$WORK" && cd "$WORK"
[ -d media ] || git clone --depth 1 --branch "$MEDIA3" https://github.com/androidx/media.git
[ -d ffmpeg ] || git clone --depth 1 --branch "$FFMPEG" https://git.ffmpeg.org/ffmpeg.git
M=$WORK/media/libraries/decoder_ffmpeg/src/main
ln -sfn "$WORK/ffmpeg" "$M/jni/ffmpeg"
(cd ffmpeg && git clean -qfdx)
(cd "$M/jni" && ./build_ffmpeg.sh "$M" "$NDK" linux-x86_64 24 "${DECODERS[@]}")
printf 'sdk.dir=%s\nndk.dir=%s\n' "${ANDROID_HOME:-$HOME/Android/Sdk}" "$NDK" > media/local.properties
(cd media && ./gradlew --console=plain -q :lib-decoder-ffmpeg:assembleRelease)
cp media/libraries/decoder_ffmpeg/buildout/outputs/aar/lib-decoder-ffmpeg-release.aar "$HERE/app/libs/media3-decoder-ffmpeg-$MEDIA3.aar"
echo "app/libs/media3-decoder-ffmpeg-$MEDIA3.aar built"
