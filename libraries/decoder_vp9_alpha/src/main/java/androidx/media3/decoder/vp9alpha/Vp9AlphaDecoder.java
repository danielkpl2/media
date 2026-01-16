/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.decoder.vp9alpha;

import static androidx.annotation.VisibleForTesting.PACKAGE_PRIVATE;

import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.SimpleDecoder;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import java.nio.ByteBuffer;

/**
 * VP9 alpha decoder using FFmpeg with libvpx-vp9.
 *
 * <p>This decoder supports VP9 videos with alpha transparency encoded using WebM BlockAdditional.
 * The output format is YUVA420P (4 planes: Y, U, V, Alpha).
 */
@VisibleForTesting(otherwise = PACKAGE_PRIVATE)
@UnstableApi
public final class Vp9AlphaDecoder
    extends SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBufferYuva, Vp9AlphaDecoderException> {

  // Error codes from native layer
  private static final int NO_ERROR = 0;
  private static final int DECODE_ERROR = -1;
  private static final int INIT_ERROR = -2;

  private final long decoderContext;
  private volatile @C.VideoOutputMode int outputMode;

  /**
   * Creates a VP9 alpha decoder.
   *
   * @param numInputBuffers The number of input buffers.
   * @param numOutputBuffers The number of output buffers.
   * @param initialInputBufferSize The initial size of each input buffer.
   * @param threads Number of threads FFmpeg will use to decode.
   * @throws Vp9AlphaDecoderException Thrown if an exception occurs when initializing the decoder.
   */
  public Vp9AlphaDecoder(
      int numInputBuffers, int numOutputBuffers, int initialInputBufferSize, int threads)
      throws Vp9AlphaDecoderException {
    super(
        new DecoderInputBuffer[numInputBuffers],
        new VideoDecoderOutputBufferYuva[numOutputBuffers]);
    if (!Vp9AlphaLibrary.isAvailable()) {
      throw new Vp9AlphaDecoderException("Failed to load decoder native libraries.");
    }
    decoderContext = nativeInit(threads);
    if (decoderContext == 0) {
      throw new Vp9AlphaDecoderException("Failed to initialize FFmpeg VP9 alpha decoder");
    }
    setInitialInputBufferSize(initialInputBufferSize);
  }

  @Override
  public String getName() {
    return "vp9alpha-ffmpeg" + Vp9AlphaLibrary.getFFmpegVersion();
  }

  @Override
  protected DecoderInputBuffer createInputBuffer() {
    return new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT);
  }

  @Override
  protected VideoDecoderOutputBufferYuva createOutputBuffer() {
    return new VideoDecoderOutputBufferYuva(
        outputBuffer -> releaseOutputBuffer((VideoDecoderOutputBufferYuva) outputBuffer));
  }

  @Override
  protected void releaseOutputBuffer(VideoDecoderOutputBufferYuva outputBuffer) {
    // Release native frame reference if using surface mode
    if (outputMode == C.VIDEO_OUTPUT_MODE_SURFACE_YUV && !outputBuffer.shouldBeSkipped) {
      nativeReleaseFrame(decoderContext, outputBuffer);
    }
    super.releaseOutputBuffer(outputBuffer);
  }

  @Override
  protected Vp9AlphaDecoderException createUnexpectedDecodeException(Throwable error) {
    return new Vp9AlphaDecoderException("Unexpected decode error", error);
  }

  @Override
  @Nullable
  protected Vp9AlphaDecoderException decode(
      DecoderInputBuffer inputBuffer,
      VideoDecoderOutputBufferYuva outputBuffer,
      boolean reset) {

    ByteBuffer inputData = Util.castNonNull(inputBuffer.data);
    int inputSize = inputData.limit();

    // Send packet to decoder
    long result = nativeDecode(decoderContext, inputData, inputSize);
    if (result != NO_ERROR) {
      return new Vp9AlphaDecoderException("Decode error: " + nativeGetErrorMessage(decoderContext));
    }

    // Get the decoded frame
    if (isAtLeastOutputStartTimeUs(inputBuffer.timeUs)) {
      outputBuffer.init(inputBuffer.timeUs, outputMode, /* supplementalData= */ null);
      int getFrameResult = nativeGetFrame(decoderContext, outputBuffer);
      if (getFrameResult == 1) {
        // No frame available yet (buffering)
        outputBuffer.shouldBeSkipped = true;
      } else if (getFrameResult < 0) {
        return new Vp9AlphaDecoderException(
            "Buffer initialization failed: " + nativeGetErrorMessage(decoderContext));
      }
      outputBuffer.format = inputBuffer.format;
    } else {
      outputBuffer.shouldBeSkipped = true;
    }

    return null;
  }

  @Override
  public void release() {
    super.release();
    nativeClose(decoderContext);
  }

  /**
   * Sets the output mode for frames rendered by the decoder.
   *
   * @param outputMode The output mode. One of {@link C#VIDEO_OUTPUT_MODE_NONE}, {@link
   *     C#VIDEO_OUTPUT_MODE_YUV} and {@link C#VIDEO_OUTPUT_MODE_SURFACE_YUV}.
   */
  public void setOutputMode(@C.VideoOutputMode int outputMode) {
    this.outputMode = outputMode;
  }

  /**
   * Renders the outputBuffer to the surface using ANativeWindow. Used with OUTPUT_MODE_SURFACE_YUV.
   *
   * <p>Note: For alpha rendering, prefer using {@link Vp9AlphaTextureView} which handles YUVA
   * conversion via GL shaders.
   */
  public void renderToSurface(VideoDecoderOutputBufferYuva outputBuffer, Surface surface)
      throws Vp9AlphaDecoderException {
    int result = nativeRenderFrame(decoderContext, surface, outputBuffer);
    if (result < 0) {
      throw new Vp9AlphaDecoderException("Buffer render failed.");
    }
  }

  // Native methods

  /** Initialize the decoder context. Returns 0 on failure. */
  private native long nativeInit(int threads);

  /** Close and free the decoder context. */
  private native void nativeClose(long context);

  /** Decode an input packet. Returns 0 on success, negative on error. */
  private native long nativeDecode(long context, ByteBuffer encoded, int length);

  /**
   * Get the decoded frame into the output buffer.
   *
   * @return 0 on success with frame available, 1 if no frame (buffering), negative on error.
   */
  private native int nativeGetFrame(long context, VideoDecoderOutputBufferYuva outputBuffer);

  /** Render a frame to a Surface via ANativeWindow. Returns 0 on success. */
  private native int nativeRenderFrame(
      long context, Surface surface, VideoDecoderOutputBufferYuva outputBuffer);

  /** Release a frame (decrements reference count). */
  private native void nativeReleaseFrame(long context, VideoDecoderOutputBufferYuva outputBuffer);

  /** Get the last error message. */
  private native String nativeGetErrorMessage(long context);

  // ============================================================================
  // File-based decoding methods (uses FFmpeg demuxer for proper WebM alpha support)
  // These methods bypass ExoPlayer's demuxer to properly extract VP9 alpha from WebM
  // ============================================================================

  /**
   * Initialize a decoder context from a file path using FFmpeg's demuxer.
   *
   * <p>This bypasses ExoPlayer's MatroskaExtractor which doesn't support VP9 alpha.
   * Use this for direct file-based playback with proper alpha support.
   *
   * @param filePath Path to the WebM file
   * @return Decoder context handle, or 0 on failure
   */
  public static native long nativeInitFromFile(String filePath);

  /**
   * Decode the next frame from a file-based context.
   * Does not copy to a buffer - use nativeCopyFrameToBuffer to retrieve data.
   *
   * @param context The context from nativeInitFromFile
   * @return 0 on success, 1 on EOF, -1 on error
   */
  public static native int nativeDecodeNextFrame(long context);

  /**
   * Decode the next frame and copy it to the output buffer.
   *
   * @param context The context from nativeInitFromFile
   * @param outputBuffer The output buffer to fill
   * @return 0 on success, 1 on EOF, -1 on error
   */
  public static native int nativeDecodeNextFrameToBuffer(long context, VideoDecoderOutputBufferYuva outputBuffer);

  /**
   * Seek to the beginning of the file for looping.
   *
   * @param context The context from nativeInitFromFile
   * @return 0 on success, -1 on error
   */
  public static native int nativeSeekToStart(long context);

  /** Get the video width after loading. */
  public static native int nativeGetVideoWidth(long context);

  /** Get the video height after loading. */
  public static native int nativeGetVideoHeight(long context);

  /** Get the total number of frames (estimate). */
  public static native int nativeGetTotalFrames(long context);

  /** Get the frame rate. */
  public static native double nativeGetFrameRate(long context);

  /** Check if the loaded video has alpha. */
  public static native boolean nativeHasAlpha(long context);

  /** Copy the current frame to ByteBuffers. */
  public static native void nativeCopyFrameToBuffer(
      long context, java.nio.ByteBuffer yBuffer, java.nio.ByteBuffer uBuffer,
      java.nio.ByteBuffer vBuffer, java.nio.ByteBuffer aBuffer);
}
