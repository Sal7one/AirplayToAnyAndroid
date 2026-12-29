# Playback performance

These changes apply to the development build after `1b87583`. The published alpha.7 APK still uses the older playback path.

## Choosing a mode

| Mode | Shared audio and video delay | Packet loss wait | Suggested use |
| --- | ---: | ---: | --- |
| Responsive | 70 ms | 35 ms | Interactive work on a stable LAN |
| Balanced | 120 ms | 60 ms | Default for mixed use |
| Smooth | 150 ms | 60 ms | More network jitter, up to 60 fps on capable hardware |

Reconnect after changing the mode. The receiver applies the new setting at session creation. Sender processing, network transit, hardware buffers and display refresh all affect the delay you see and hear. The loss wait overlaps the playout delay. If short interruptions occur on a busy network, try Balanced or Smooth.

## Changes in the media path

- One UDP worker waits for data, retransmits and deadlines. A fixed-size ring handles reordering across sequence wrap. RTSP FLUSH resets the audio receiver and sink together, preserving the video reference chain.
- The audio worker wakes on input and sleeps when idle. PCM from AAC and Apple Lossless decoders uses reusable storage with a 160 ms queue budget. The C++ ALAC wrapper keeps per-session scratch space and checks output bounds. A malformed packet can be dropped without ending playback.
- AudioTrack starts against its actual threshold, pads isolated short sounds, and re-primes after an underrun. A failed audio route gets a bounded recovery attempt. Session timing filters outliers and extends the sender's 32-bit sample counter across wraps.
- For four-byte H.264 lengths, the native parser checks bounded NAL prefixes and writes start codes into a private output copy. The decoder can skip an expired chain when an independent picture is ready. It keeps the initial keyframe during decoder startup.
- Discovery runs separately from playback and surface changes. The receiver can retain working interfaces while it retries an unsuccessful registration.

## Repeatable host replay

Run the following from the repository root with the Android SDK and a JDK configured.

```sh
FOSSMIRROR_BENCHMARK=1 ./gradlew :app:testDebugUnitTest --rerun \
  --tests '*MediaHotPathBenchmarkTest' --info
```

Search the console or JUnit XML for `MEDIA_BENCH`. The regular test suite runs just a correctness replay. To measure the previous version, copy only `MediaHotPathBenchmarkTest.kt` to the same test path in a separate checkout of `1b87583`. Use the same JVM for both versions.

### Local comparison

Two fresh JVMs per version on an ARM64 Mac, in baseline / changed / changed / baseline order. Each result is the median of 11 measured batches after six warmups. The comparison used the Gradle-compiled classes via JUnitCore on Temurin 17 with `-XX:ActiveProcessorCount=2 -Xms128m -Xmx256m`. Times below show the range of the two medians. The host had concurrent workloads, so allocation counts were more repeatable than elapsed times.

| Synthetic operation | Baseline heap bytes/op | Changed heap bytes/op | Baseline µs/op | Changed µs/op |
| --- | ---: | ---: | ---: | ---: |
| Parse and decrypt 1,408-byte RTP payload | 12,544 | 2,848 | 33.1–70.7 | 22.6–28.2 |
| Parse and decrypt 125-byte RTP payload | 6,096 | 544 | 6.15–10.45 | 2.20–2.56 |
| Reorder prebuilt packets, including retries | 128.3 | 1.5 | 0.051–0.087 | 0.017–0.053 |

These measurements exclude socket waits, decoding and output. The managed AVC and copy-only controls also run in the replay. Some control timings overlapped or regressed under load, including the 125-byte copy-only case. The managed parser does not measure the native Android AVC path.

## Device validation

The development build passed 284 JVM tests, five native suites and 11 packaging checks. The universal debug APK passed signature and 16 KB ZIP alignment checks. The Android test APK also built. On an earlier build during this work, two ALAC JNI tests passed on an API 35 ARM64 emulator, then PCM setup exceeded the five-second deadline under heavy host load. Low host disk space interrupted the follow-up run. Android playback and end-to-end latency remain unverified on the final build.

Build with `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest`. On an isolated emulator, run the instrumentation tests for full playback, decoder, protocol and lifecycle coverage. `RtpAudioPlaybackTest` exercises encrypted ALAC over UDP across sequence wrap, packet reordering, duplication and FLUSH. `AudioPlaybackRuntimeTest` covers PCM, AAC-LC, all three modes, early flush and deliberate underrun recovery. `MirrorPlaybackIntegrationTest` samples SurfaceView pixels after a startup burst and audio flush.

For hardware acceptance, test the actual sender and TV on both Ethernet and Wi-Fi. Check an extended AAC-ELD session, short sounds, mute, seeking, route changes, reconnects and a network handoff. Measure end-to-end delay with the same source and camera on each build. Track recurring late trims, PCM overflow and re-primes separately from startup calibration. A successful host replay cannot establish these device results.
