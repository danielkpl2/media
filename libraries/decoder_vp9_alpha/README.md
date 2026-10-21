# VP9 Alpha decoder module

The VP9 Alpha module provides `Vp9AlphaVideoRenderer`, which uses FFmpeg with
libvpx-vp9 to decode VP9 video with alpha transparency (YUVA420P output).

## Key Features

* Decodes VP9 WebM videos with alpha transparency (BlockAdditional encoded),
  demuxed by ExoPlayer's `MatroskaExtractor`
* Outputs YUVA420P format (4 planes: Y, U, V, Alpha)
* Includes `Vp9AlphaTextureView` for proper alpha compositing via GL shaders
* Works with React Native's view hierarchy (TextureView-based)

## Difference from decoder_vp9

The standard `decoder_vp9` module uses raw libvpx directly, which cannot decode
the alpha channel from WebM files (BlockAdditional data). This module uses
FFmpeg's `libvpx-vp9` decoder, which properly decodes VP9 alpha into YUVA420P
format.

## License note

Please note that whilst the code in this repository is licensed under
[Apache 2.0][], using this module also requires building and including one or
more external libraries as described below. These are licensed separately.

* FFmpeg: LGPL or GPL depending on configuration
* libvpx: BSD-style license

[Apache 2.0]: ../../LICENSE

## Build instructions (Linux, macOS)

To use the module you need to clone this GitHub project and depend on its
modules locally.

### 1. Build FFmpeg and libvpx

First, ensure you have the Android NDK installed and `ANDROID_NDK_HOME` set:

```bash
export ANDROID_NDK_HOME=/path/to/android-ndk
```

Run the build script:

```bash
cd libraries/decoder_vp9_alpha/src/main/jni
chmod +x build_ffmpeg.sh
./build_ffmpeg.sh
```

This will:
1. Download FFmpeg 6.1 and libvpx 1.14.0
2. Build static libraries for arm64-v8a, armeabi-v7a, and x86_64
3. Place output in `prebuilt/android/{abi}/lib/`

### 2. Build the module

The module uses CMake and will automatically link against the prebuilt libraries.
Building can be done via Android Studio or command line:

```bash
cd /path/to/media
./gradlew :lib-decoder-vp9-alpha:assembleRelease
```

## Using the module with ExoPlayer

The alpha frames reach the decoder through ExoPlayer's own `MatroskaExtractor`.
This fork's extractor reads a VP8 or VP9 track's `AlphaMode` and passes each
block's BlockAdditional with BlockAddID 1 on as the sample's supplemental data;
upstream Media3 drops it. So the module needs this fork's `lib-extractor` (and
the rest of Media3 from the same checkout), not Media3 from Maven.

ExoPlayer then opens, buffers and seeks as for any other video: anything its
`DataSource`s read (`asset:///`, `file://`, `content://`, `http(s)://`) and
frames decoded a few ahead of playback.

### Depending on the modules

From another Gradle project, include this checkout's modules as the root
README describes (`gradle.ext.androidxMediaModulePrefix` and
`core_settings.gradle`), then:

```gradle
implementation project(':media3-lib-exoplayer')
implementation project(':media3-lib-decoder-vp9-alpha')
```

### Playing a video

Build the player with `Vp9AlphaVideoRenderer` and hand it a
`Vp9AlphaTextureView` as its video output. A `Surface` can't carry alpha, so
use the message rather than `setVideoSurface`:

```java
Vp9AlphaVideoRenderer[] renderer = new Vp9AlphaVideoRenderer[1];
ExoPlayer player =
    new ExoPlayer.Builder(
            context,
            (handler, videoListener, audioListener, textOutput, metadataOutput) -> {
              renderer[0] =
                  new Vp9AlphaVideoRenderer(
                      /* allowedJoiningTimeMs= */ 0,
                      handler,
                      videoListener,
                      /* maxDroppedFramesToNotify= */ 50);
              return new Renderer[] {renderer[0]};
            })
        .build();

Vp9AlphaTextureView view = new Vp9AlphaTextureView(context);
player
    .createMessage(renderer[0])
    .setType(Renderer.MSG_SET_VIDEO_OUTPUT)
    .setPayload(view)
    .send();

player.setMediaItem(MediaItem.fromUri("asset:///clip.webm"));
player.setRepeatMode(Player.REPEAT_MODE_ONE);
player.prepare();
player.play();
```

The view is a `TextureView`, so it composites with the views around it, works
inside scrolling containers and clips like any view, which is also what React
Native needs.

`FfmpegVp9AlphaPlayer` is an older way round ExoPlayer: FFmpeg demuxes a local
file itself and decodes a frame per tick. It only opens file paths.

## Architecture

```
MatroskaExtractor (lib-extractor, this fork)
    └── BlockAdditional (BlockAddID 1) → sample supplemental data

Vp9AlphaVideoRenderer (extends DecoderVideoRenderer)
    └── Vp9AlphaDecoder (extends SimpleDecoder)
            └── vp9_alpha_jni.cc (JNI bridge: supplemental data →
                AV_PKT_DATA_MATROSKA_BLOCKADDITIONAL packet side data)
                    └── FFmpeg (libavcodec)
                            └── libvpx-vp9 (decodes the colour and alpha frames)

VideoDecoderOutputBufferYuva (extends VideoDecoderOutputBuffer)
    └── yuvPlanes[3] + alphaPlane (4-plane YUVA420P)

Vp9AlphaTextureView (extends TextureView)
    └── OpenGL ES 2.0 shader (YUVA → RGBA with premultiplied alpha)
```

## Troubleshooting

### FFmpeg libraries not found

Ensure the build script completed successfully and libraries exist:

```bash
ls -la libraries/decoder_vp9_alpha/prebuilt/android/arm64-v8a/lib/
# Should show: libavcodec.a, libavformat.a, libavutil.a, libswscale.a, libvpx.a
```

### Alpha not rendering

1. Check the file has `AlphaMode` 1 on its video track and BlockAdditionals:
   `ffprobe -show_streams clip.webm` shows `TAG:alpha_mode=1`
2. Check the app builds against this fork's `lib-extractor`, not Media3 from
   Maven, which drops the alpha frames
3. Use `Vp9AlphaTextureView` as the output, not a `Surface`

### Performance issues

1. Fewer decode threads: the renderer's constructor with `threads`, which
   defaults to the number of cores
2. A smaller `DefaultLoadControl` buffer when many players are on screen
