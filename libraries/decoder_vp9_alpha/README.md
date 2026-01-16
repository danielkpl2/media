# VP9 Alpha decoder module

The VP9 Alpha module provides `Vp9AlphaVideoRenderer`, which uses FFmpeg with
libvpx-vp9 to decode VP9 video with alpha transparency (YUVA420P output).

## Key Features

* Decodes VP9 WebM videos with alpha transparency (BlockAdditional encoded)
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

### Basic Setup

1. Add the dependency:

```kotlin
implementation(project(":lib-decoder-vp9-alpha"))
```

2. Create the renderer and player:

```kotlin
val renderer = Vp9AlphaVideoRenderer(
    /* allowedJoiningTimeMs= */ 2000,
    /* eventHandler= */ handler,
    /* eventListener= */ listener,
    /* maxDroppedFramesToNotify= */ 50
)

val player = ExoPlayer.Builder(context)
    .setRenderersFactory { handler, _, audioListener, videoListener, textOutput, _ ->
        arrayOf(renderer)
    }
    .build()
```

### Using with React Native

For React Native integration, use the `Vp9AlphaTextureView` which properly
handles alpha compositing:

```kotlin
// In your ViewManager
val textureView = Vp9AlphaTextureView(context)

// Set up output buffer callback
decoder.setOutputCallback { buffer ->
    if (buffer is VideoDecoderOutputBufferYuva) {
        textureView.setOutputBuffer(buffer)
    }
}
```

## Rendering Options

There are two possibilities for rendering the output:

### 1. GL rendering via `Vp9AlphaTextureView` (Recommended)

This uses GL shaders to convert YUVA to RGBA with proper alpha compositing:

```kotlin
val textureView = Vp9AlphaTextureView(context)
// ... configure and add to view hierarchy
```

The TextureView:
- Respects z-ordering and stacking
- Works correctly inside ScrollView
- Supports proper clipping
- Integrates with React Native view hierarchy

### 2. Native rendering via ANativeWindow

This renders via ANativeWindow but **does not support alpha transparency**.
Use only when alpha is not needed:

```kotlin
renderer.setOutputMode(C.VIDEO_OUTPUT_MODE_SURFACE_YUV)
```

## Architecture

```
Vp9AlphaVideoRenderer (extends DecoderVideoRenderer)
    └── Vp9AlphaDecoder (extends SimpleDecoder)
            └── vp9_alpha_jni.cc (JNI bridge)
                    └── FFmpeg (libavcodec, libavformat)
                            └── libvpx-vp9 (VP9 decoder with alpha support)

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

1. Verify the WebM file has alpha (profile 1 or 3)
2. Check adb logcat for "YUVA420P" in decoder output
3. Ensure using `Vp9AlphaTextureView` (not raw Surface)

### Performance issues

1. Reduce decode threads: `Vp9AlphaDecoder(4, 4, 768*1024, /* threads= */ 2)`
2. For short loops, preload all frames
3. For long videos, use streaming mode
