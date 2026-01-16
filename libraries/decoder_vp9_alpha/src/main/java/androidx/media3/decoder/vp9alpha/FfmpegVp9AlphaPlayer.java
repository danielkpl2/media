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

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

/**
 * A simple VP9 alpha video player that uses FFmpeg for demuxing and decoding.
 *
 * <p>This player bypasses ExoPlayer's MediaSource/Extractor architecture to use FFmpeg's demuxer
 * directly, which is required to properly extract VP9 alpha data from WebM files. ExoPlayer's
 * built-in MatroskaExtractor doesn't support BlockAdditional alpha data.
 *
 * <p>Usage:
 *
 * <pre>{@code
 * FfmpegVp9AlphaPlayer player = new FfmpegVp9AlphaPlayer();
 * player.setOutputView(vp9AlphaTextureView);
 * player.setFilePath("/path/to/video.webm");
 * player.setLooping(true);
 * player.start();
 * // ...
 * player.release();
 * }</pre>
 */
@UnstableApi
public class FfmpegVp9AlphaPlayer {

  private static final String TAG = "FfmpegVp9AlphaPlayer";

  /** Listener for player events. */
  public interface Listener {
    /** Called when the player is ready to play. */
    default void onReady(int width, int height, double frameRate, boolean hasAlpha) {}

    /** Called when playback ends (if not looping). */
    default void onEnded() {}

    /** Called on error. */
    default void onError(String message) {}
  }

  // Native context
  private long nativeContext;

  // Playback state
  private boolean isPlaying;
  private boolean isLooping = true;
  private double frameRate = 30.0;
  private long frameIntervalNanos;

  // Output
  @Nullable private Vp9AlphaTextureView outputView;
  @Nullable private VideoDecoderOutputBufferYuva outputBuffer;

  // Threading
  private HandlerThread decodeThread;
  private Handler decodeHandler;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());

  // Listener
  @Nullable private Listener listener;

  public FfmpegVp9AlphaPlayer() {
    if (!Vp9AlphaLibrary.isAvailable()) {
      throw new IllegalStateException("VP9 alpha native library not available");
    }
  }

  /** Sets the output view for rendering. */
  public void setOutputView(Vp9AlphaTextureView view) {
    this.outputView = view;
  }

  /** Sets whether playback should loop. */
  public void setLooping(boolean looping) {
    this.isLooping = looping;
  }

  /** Sets the listener for player events. */
  public void setListener(@Nullable Listener listener) {
    this.listener = listener;
  }

  /**
   * Loads a video file for playback.
   *
   * @param filePath Path to the WebM file
   * @return true if loading succeeded
   */
  public boolean setFilePath(String filePath) {
    if (nativeContext != 0) {
      Vp9AlphaDecoder.nativeSeekToStart(nativeContext);
      // Would need nativeClose, but we don't have it for file mode - just create new context
    }

    nativeContext = Vp9AlphaDecoder.nativeInitFromFile(filePath);
    if (nativeContext == 0) {
      Log.e(TAG, "Failed to open file: " + filePath);
      if (listener != null) {
        mainHandler.post(() -> listener.onError("Failed to open file: " + filePath));
      }
      return false;
    }

    int width = Vp9AlphaDecoder.nativeGetVideoWidth(nativeContext);
    int height = Vp9AlphaDecoder.nativeGetVideoHeight(nativeContext);
    frameRate = Vp9AlphaDecoder.nativeGetFrameRate(nativeContext);
    boolean hasAlpha = Vp9AlphaDecoder.nativeHasAlpha(nativeContext);

    frameIntervalNanos = (long) (1_000_000_000.0 / frameRate);

    Log.i(
        TAG,
        "Loaded: "
            + width
            + "x"
            + height
            + " @ "
            + frameRate
            + " fps, hasAlpha="
            + hasAlpha);

    // Create output buffer
    outputBuffer =
        new VideoDecoderOutputBufferYuva(
            buffer -> {
              /* no-op owner */
            });
    outputBuffer.init(0, C.VIDEO_OUTPUT_MODE_YUV, null);

    if (listener != null) {
      final int w = width, h = height;
      final double fr = frameRate;
      final boolean ha = hasAlpha;
      mainHandler.post(() -> listener.onReady(w, h, fr, ha));
    }

    return true;
  }

  /** Starts playback. */
  public void start() {
    if (nativeContext == 0) {
      Log.e(TAG, "Cannot start: no file loaded");
      return;
    }

    if (isPlaying) {
      return;
    }

    isPlaying = true;

    // Create decode thread
    decodeThread = new HandlerThread("Vp9AlphaDecoder", android.os.Process.THREAD_PRIORITY_AUDIO);
    decodeThread.start();
    decodeHandler = new Handler(decodeThread.getLooper());

    // Start decode loop
    decodeHandler.post(this::decodeLoop);
  }

  /** Pauses playback. */
  public void pause() {
    isPlaying = false;
  }

  /** Releases all resources. */
  public void release() {
    isPlaying = false;

    if (decodeHandler != null) {
      decodeHandler.removeCallbacksAndMessages(null);
    }

    if (decodeThread != null) {
      decodeThread.quitSafely();
      try {
        decodeThread.join(500);
      } catch (InterruptedException e) {
        // Ignore
      }
      decodeThread = null;
      decodeHandler = null;
    }

    // Note: We'd need a nativeCloseFile method to properly release the file context
    // For now, the context will be released when the process ends
    nativeContext = 0;

    if (outputBuffer != null) {
      outputBuffer.release();
      outputBuffer = null;
    }
  }

  private void decodeLoop() {
    if (!isPlaying || nativeContext == 0 || outputBuffer == null) {
      return;
    }

    long startTimeNanos = System.nanoTime();

    // Decode next frame
    int result = Vp9AlphaDecoder.nativeDecodeNextFrameToBuffer(nativeContext, outputBuffer);

    if (result == 0) {
      // Success - render the frame
      if (outputView != null) {
        outputView.setOutputBuffer(outputBuffer);
      }
    } else if (result == 1) {
      // EOF
      if (isLooping) {
        Vp9AlphaDecoder.nativeSeekToStart(nativeContext);
      } else {
        isPlaying = false;
        if (listener != null) {
          mainHandler.post(() -> listener.onEnded());
        }
        return;
      }
    } else {
      // Error
      Log.e(TAG, "Decode error");
      isPlaying = false;
      if (listener != null) {
        mainHandler.post(() -> listener.onError("Decode error"));
      }
      return;
    }

    // Schedule next frame
    if (isPlaying) {
      long elapsedNanos = System.nanoTime() - startTimeNanos;
      long delayNanos = Math.max(0, frameIntervalNanos - elapsedNanos);
      long delayMs = delayNanos / 1_000_000;
      int delayNanosRemainder = (int) (delayNanos % 1_000_000);

      decodeHandler.postDelayed(this::decodeLoop, delayMs);
    }
  }

  /** Returns whether the player is currently playing. */
  public boolean isPlaying() {
    return isPlaying;
  }

  /** Returns the video width, or 0 if not loaded. */
  public int getVideoWidth() {
    return nativeContext != 0 ? Vp9AlphaDecoder.nativeGetVideoWidth(nativeContext) : 0;
  }

  /** Returns the video height, or 0 if not loaded. */
  public int getVideoHeight() {
    return nativeContext != 0 ? Vp9AlphaDecoder.nativeGetVideoHeight(nativeContext) : 0;
  }

  /** Returns whether the video has alpha, or false if not loaded. */
  public boolean hasAlpha() {
    return nativeContext != 0 && Vp9AlphaDecoder.nativeHasAlpha(nativeContext);
  }
}
