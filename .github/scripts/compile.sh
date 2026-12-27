#!/usr/bin/env bash
# Hosted CI only. A flaky repository should not hide a real test failure.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$RUNNER_OS" == Linux ]]
export JAVA_HOME="$JAVA_HOME_21_X64"
export PATH="$JAVA_HOME/bin:$PATH"
# Every mode runs the real unit suite. Only device runs need the offline codec assets.
mode=${BUILD_KIND:-release}
tasks=(:app:testDebugUnitTest)
case "$mode" in
    jvm) ;;
    debug|release)
        tasks+=(:app:assembleDebug :app:assembleDebugAndroidTest)
        if [[ "$mode" == release ]]; then tasks+=(:app:assembleRelease :app:lintRelease); fi
        ;;
    *) echo "::error::Unknown Android build kind"; exit 2 ;;
esac
if [[ "$mode" != jvm ]]; then
    # Real extractor, decoder and seek fixtures live only in the instrumentation APK.
    fixtures="$PWD/app/src/androidTest/assets/codec-fixture"
    mkdir -p "$fixtures"
    docker run --rm --network none --user "$(id -u):$(id -g)" --entrypoint ffmpeg \
        -v "$fixtures:/out" navidrome/navidrome:0.65.0 -loglevel error -y \
        -f lavfi -i 'sine=frequency=508:sample_rate=44100:duration=12' \
        -c:a libmp3lame /out/River.mp3 -c:a aac /out/Glass.m4a -c:a flac /out/Cedar.flac \
        -c:a libopus /out/Amber.opus -c:a libvorbis /out/Moon.ogg -c:a pcm_s16le /out/Canyon.wav
    # Long enough to drop and re-open a real FLAC at 3:16 with the display off.
    docker run --rm --network none --user "$(id -u):$(id -g)" --entrypoint ffmpeg \
        -v "$fixtures:/out" navidrome/navidrome:0.65.0 -loglevel error -y \
        -f lavfi -i 'sine=frequency=290:sample_rate=16000:duration=391' -c:a flac /out/Basin.flac
fi
for attempt in 1 2 3; do
    log="$RUNNER_TEMP/compile-$attempt.txt"
    if ./gradlew --no-daemon --max-workers=2 --stacktrace \
        "-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8" -PlitzHostedFixture=1 \
        "${tasks[@]}" 2>&1 | tee "$log"; then
        exit 0
    fi
    # Retry fetching dependencies only. In particular do not retry a flaky
    # unit test, a compilation error or a lint finding into a green build.
    if ((attempt == 3)) ||
        grep -Eq 'There were failing tests|^e: |[Cc]ompilation error|Lint found errors|:app:testDebugUnitTest FAILED' "$log" ||
        ! grep -Eiq 'could not resolve plugin artifact|Could not (GET|HEAD) .https://|Could not download .* from https://|Could not get resource .https://|UnknownHostException|Connection timed out.*gradle|Received status code (429|5[[:digit:]]{2}) from server' "$log"; then
        exit 1
    fi
    echo "::warning::Gradle dependency download failed on attempt $attempt. Retrying."
    echo "- 第 $attempt 次下载构建依赖失败，自动重试。" >> "$GITHUB_STEP_SUMMARY"
    sleep $((attempt * 12))
done
exit 1
