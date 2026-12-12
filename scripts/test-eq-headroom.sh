#!/usr/bin/env bash
# Runs the equalizer headroom probes (ClickUp 124ckhdh3z0) against the real DSP sources:
#   iOS:     EqualizerAudioTap.swift + AudioTap.swift (minus its AVPlayerWrapper extension), swiftc on macOS
#   Android: EqualizerAudioProcessor.kt with kotlinc, against media3-common 1.8.0 from the Gradle cache
#            (any app build of this package fills it), annotation jars, guava and an android.jar.
# Usage: scripts/test-eq-headroom.sh [ios|android|all]   (default all). Exit status 0 = all passed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WHAT="${1:-all}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
status=0

if [[ "$WHAT" == ios || "$WHAT" == all ]]; then
  SRC="$ROOT/ios/SwiftAudioEx/Sources/SwiftAudioEx"
  sed -n '1,/^extension AVPlayerWrapper/p' "$SRC/Processors/AudioTap.swift" | sed '$d' > "$TMP/AudioTap.swift"
  xcrun swiftc -O "$TMP/AudioTap.swift" "$SRC/EqualizerAudioTap.swift" "$ROOT/scripts/eq-headroom/ios/main.swift" -o "$TMP/eq-ios"
  "$TMP/eq-ios" | grep -v '^audioTap:' || status=1
fi

if [[ "$WHAT" == android || "$WHAT" == all ]]; then
  find_jar() { find "$HOME/.gradle/caches" -path "$1" 2>/dev/null | head -1; }
  M3="$(find_jar '*transformed/media3-common-1.8.0/jars/classes.jar')"
  AJ="$(find_jar '*annotation-jvm-1.*.jar')"
  AEA="$(find_jar '*annotation-experimental-1.*.aar')"
  GU="$(find_jar '*guava-*-android.jar')"
  AND="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/platforms/android-*/android.jar 2>/dev/null | tail -1)"
  KSTD="$(dirname "$(dirname "$(readlink -f "$(command -v kotlinc)")")")/libexec/lib/kotlin-stdlib.jar"
  if [[ -z "$M3" || -z "$AJ" || -z "$AEA" || -z "$GU" || -z "$AND" || ! -f "$KSTD" ]]; then
    echo "Android probe skipped: kotlinc, media3-common 1.8.0, annotation, guava or android.jar not found" >&2
    status=1
  else
    (cd "$TMP" && unzip -o -q "$AEA" classes.jar && mv classes.jar annotation-experimental.jar)
    CP="$M3:$AJ:$TMP/annotation-experimental.jar:$GU"
    kotlinc -nowarn -opt-in=androidx.media3.common.util.UnstableApi -cp "$CP" \
      "$ROOT/android/src/main/java/com/lovegaoshi/kotlinaudio/processors/EqualizerAudioProcessor.kt" \
      "$ROOT/scripts/eq-headroom/android/Probe.kt" -d "$TMP/eq-android.jar"
    java -cp "$TMP/eq-android.jar:$CP:$AND:$KSTD" ProbeKt || status=1
  fi
fi
exit $status
