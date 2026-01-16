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
import androidx.media3.common.MediaLibraryInfo;
import androidx.media3.common.util.LibraryLoader;
import androidx.media3.common.util.UnstableApi;

/**
 * Configures and queries the underlying FFmpeg-based VP9 alpha native library.
 *
 * <p>This library uses FFmpeg with libvpx-vp9 to decode VP9 video with alpha transparency
 * (YUVA420P output format).
 */
@UnstableApi
public final class Vp9AlphaLibrary {

  static {
    MediaLibraryInfo.registerModule("media3.decoder.vp9alpha");
  }

  private static final LibraryLoader LOADER =
      new LibraryLoader("vp9alphaJNI") {
        @Override
        protected void loadLibrary(String name) {
          System.loadLibrary(name);
        }
      };

  private Vp9AlphaLibrary() {}

  /**
   * Override the names of the VP9 alpha native libraries. If an application wishes to call this
   * method, it must do so before calling any other method defined by this class, and before
   * instantiating a {@link Vp9AlphaVideoRenderer} instance.
   *
   * @param libraries The names of the VP9 alpha native libraries.
   */
  public static void setLibraries(String... libraries) {
    LOADER.setLibraries(libraries);
  }

  /** Returns whether the underlying library is available, loading it if necessary. */
  public static boolean isAvailable() {
    return LOADER.isAvailable();
  }

  /** Returns the version of FFmpeg if available, or null otherwise. */
  @Nullable
  public static String getFFmpegVersion() {
    return isAvailable() ? nativeGetFFmpegVersion() : null;
  }

  /** Returns the version of libvpx if available, or null otherwise. */
  @Nullable
  public static String getLibvpxVersion() {
    return isAvailable() ? nativeGetLibvpxVersion() : null;
  }

  /** Returns whether the decoder supports alpha channel output. */
  public static boolean supportsAlpha() {
    return isAvailable() && nativeSupportsAlpha();
  }

  private static native String nativeGetFFmpegVersion();

  private static native String nativeGetLibvpxVersion();

  private static native boolean nativeSupportsAlpha();
}
