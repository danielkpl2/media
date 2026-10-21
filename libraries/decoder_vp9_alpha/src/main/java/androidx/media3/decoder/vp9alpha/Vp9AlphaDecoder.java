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

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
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

  // Return codes from the native layer
  private static final int NO_ERROR = 0;
  private static final int NO_FRAME = 1;
  private static final int DECODE_ERROR = -1;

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
  protected Vp9AlphaDecoderException createUnexpectedDecodeException(Throwable error) {
    return new Vp9AlphaDecoderException("Unexpected decode error", error);
  }

  @Override
  @Nullable
  protected Vp9AlphaDecoderException decode(
      DecoderInputBuffer inputBuffer,
      VideoDecoderOutputBufferYuva outputBuffer,
      boolean reset) {
    if (reset) {
      nativeFlush(decoderContext);
    }

    ByteBuffer inputData = Util.castNonNull(inputBuffer.data);
    int inputSize = inputData.limit();

    // The alpha frame, from the WebM BlockAdditional (BlockAddID 1) the extractor attaches.
    // Supplemental data is a heap buffer, so it goes over as its backing array.
    @Nullable byte[] alphaData = null;
    int alphaOffset = 0;
    int alphaSize = 0;
    @Nullable ByteBuffer supplementalData = inputBuffer.supplementalData;
    if (inputBuffer.hasSupplementalData()
        && supplementalData != null
        && supplementalData.hasArray()
        && supplementalData.remaining() > 0) {
      alphaData = supplementalData.array();
      alphaOffset = supplementalData.arrayOffset() + supplementalData.position();
      alphaSize = supplementalData.remaining();
    }

    // libvpx returns at most one frame per packet, which has to be taken even when it won't be
    // shown, or the next packet is refused.
    int result =
        nativeDecode(decoderContext, inputData, inputSize, alphaData, alphaOffset, alphaSize);
    if (result == DECODE_ERROR) {
      return new Vp9AlphaDecoderException("Decode error: " + nativeGetErrorMessage(decoderContext));
    }
    if (result == NO_FRAME || !isAtLeastOutputStartTimeUs(inputBuffer.timeUs)) {
      outputBuffer.shouldBeSkipped = true;
      return null;
    }

    outputBuffer.init(inputBuffer.timeUs, outputMode, /* supplementalData= */ null);
    if (outputMode == C.VIDEO_OUTPUT_MODE_YUV
        && nativeCopyFrame(decoderContext, outputBuffer) != NO_ERROR) {
      return new Vp9AlphaDecoderException(
          "Buffer initialization failed: " + nativeGetErrorMessage(decoderContext));
    }
    if (outputBuffer.colorspace == VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN) {
      outputBuffer.colorspace = colorspaceOf(inputBuffer.format);
    }
    outputBuffer.format = inputBuffer.format;
    return null;
  }

  /** The container's colorspace, for a bitstream that doesn't give one. */
  private static int colorspaceOf(@Nullable Format format) {
    @Nullable ColorInfo colorInfo = format != null ? format.colorInfo : null;
    if (colorInfo == null) {
      return VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN;
    }
    switch (colorInfo.colorSpace) {
      case C.COLOR_SPACE_BT709:
        return VideoDecoderOutputBuffer.COLORSPACE_BT709;
      case C.COLOR_SPACE_BT601:
        return VideoDecoderOutputBuffer.COLORSPACE_BT601;
      case C.COLOR_SPACE_BT2020:
        return VideoDecoderOutputBuffer.COLORSPACE_BT2020;
      default:
        return VideoDecoderOutputBuffer.COLORSPACE_UNKNOWN;
    }
  }

  @Override
  public void release() {
    super.release();
    nativeClose(decoderContext);
  }

  /**
   * Sets the output mode for frames rendered by the decoder.
   *
   * @param outputMode The output mode. Frames are only copied out in {@link
   *     C#VIDEO_OUTPUT_MODE_YUV}, the mode a {@link Vp9AlphaTextureView} output sets.
   */
  public void setOutputMode(@C.VideoOutputMode int outputMode) {
    this.outputMode = outputMode;
  }

  // Native methods

  /** Initialize the decoder context. Returns 0 on failure. */
  private native long nativeInit(int threads);

  /** Close and free the decoder context. */
  private native void nativeClose(long context);

  /** Drops the frames the decoder holds, after a seek. */
  private native void nativeFlush(long context);

  /**
   * Decodes a packet and takes the frame it produces, if any.
   *
   * @param alphaData The alpha frame's bytes, or null for a packet without one.
   * @return 0 with a frame ready for {@link #nativeCopyFrame}, 1 for none, -1 on error.
   */
  private native int nativeDecode(
      long context,
      ByteBuffer encoded,
      int length,
      @Nullable byte[] alphaData,
      int alphaOffset,
      int alphaLength);

  /** Copies the last decoded frame into the output buffer. Returns 0 on success, -1 on error. */
  private native int nativeCopyFrame(long context, VideoDecoderOutputBufferYuva outputBuffer);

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
