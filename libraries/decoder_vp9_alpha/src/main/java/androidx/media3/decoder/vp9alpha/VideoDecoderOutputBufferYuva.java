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

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import java.nio.ByteBuffer;

/**
 * Extension of VideoDecoderOutputBuffer that supports YUVA (4-plane) output for alpha transparency.
 *
 * <p>Standard VideoDecoderOutputBuffer only supports YUV (3 planes). This class adds an alpha plane
 * for VP9 videos encoded with alpha transparency.
 */
@UnstableApi
public class VideoDecoderOutputBufferYuva extends VideoDecoderOutputBuffer {

  /** Alpha plane buffer. Only valid when {@link #hasAlpha} is true. */
  @Nullable public ByteBuffer alphaPlane;

  /** Alpha plane stride (bytes per row). */
  public int alphaStride;

  /** Whether this buffer contains alpha data. */
  public boolean hasAlpha;

  /**
   * Whether Y, U and V use the full 0-255 range rather than the limited (16-235) one. Alpha is
   * always full range.
   */
  public boolean fullRange;

  /**
   * Creates VideoDecoderOutputBufferYuva.
   *
   * @param owner Buffer owner.
   */
  public VideoDecoderOutputBufferYuva(Owner<VideoDecoderOutputBuffer> owner) {
    super(owner);
  }

  /**
   * Resizes the buffer for a YUVA frame. Called via JNI after decoding completes.
   *
   * @param width Frame width.
   * @param height Frame height.
   * @param yStride Y plane stride.
   * @param uvStride UV plane stride.
   * @param aStride Alpha plane stride.
   * @param colorspace Colorspace constant.
   * @return Whether the buffer was resized successfully.
   */
  public boolean initForYuvaFrame(
      int width, int height, int yStride, int uvStride, int aStride, int colorspace) {
    // First initialize the YUV planes using the parent method
    if (!initForYuvFrame(width, height, yStride, uvStride, colorspace)) {
      return false;
    }

    // Now allocate and set up the alpha plane
    this.alphaStride = aStride;
    this.hasAlpha = true;

    int alphaLength = aStride * height;
    if (alphaLength <= 0) {
      return false;
    }

    if (alphaPlane == null || alphaPlane.capacity() < alphaLength) {
      alphaPlane = ByteBuffer.allocateDirect(alphaLength);
    } else {
      alphaPlane.position(0);
      alphaPlane.limit(alphaLength);
    }

    return true;
  }

  /**
   * Gets the YUVA planes as an array (Y, U, V, A).
   *
   * @return Array of 4 ByteBuffers, or null if YUVA data is not available.
   */
  @Nullable
  public ByteBuffer[] getYuvaPlanes() {
    if (yuvPlanes == null || yuvPlanes.length < 3 || alphaPlane == null) {
      return null;
    }
    return new ByteBuffer[] {yuvPlanes[0], yuvPlanes[1], yuvPlanes[2], alphaPlane};
  }

  /**
   * Gets the YUVA strides as an array.
   *
   * @return Array of 4 strides (yStride, uvStride, uvStride, alphaStride).
   */
  @Nullable
  public int[] getYuvaStrides() {
    if (yuvStrides == null || yuvStrides.length < 3) {
      return null;
    }
    return new int[] {yuvStrides[0], yuvStrides[1], yuvStrides[2], alphaStride};
  }

  @Override
  public void release() {
    // Clear alpha data but don't deallocate (will be reused)
    if (alphaPlane != null) {
      alphaPlane.clear();
    }
    hasAlpha = false;
    super.release();
  }
}
