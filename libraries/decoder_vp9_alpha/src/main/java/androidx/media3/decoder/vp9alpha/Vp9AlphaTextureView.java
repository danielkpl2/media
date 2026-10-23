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

import static androidx.media3.common.util.Assertions.checkNotNull;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.AttributeSet;
import android.util.Log;
import android.view.TextureView;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import androidx.media3.exoplayer.video.VideoDecoderOutputBufferRenderer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * TextureView that renders YUVA frames with alpha transparency using OpenGL ES.
 *
 * <p>This view converts YUVA420P data to RGBA using a GL shader and composites it with alpha
 * blending. Unlike GLSurfaceView, TextureView integrates properly with React Native's view
 * hierarchy and supports proper clipping, scrolling, and z-ordering.
 *
 * <p>The fragment shader performs YUV-to-RGB conversion and multiplies by the alpha channel for
 * proper premultiplied alpha compositing.
 */
@UnstableApi
public class Vp9AlphaTextureView extends TextureView
    implements TextureView.SurfaceTextureListener, VideoDecoderOutputBufferRenderer {

  private static final String TAG = "Vp9AlphaTextureView";

  // Vertex shader - passes through position and texture coordinates
  private static final String VERTEX_SHADER =
      "attribute vec4 aPosition;\n"
          + "attribute vec2 aTexCoord;\n"
          + "varying vec2 vTexCoord;\n"
          + "void main() {\n"
          + "    gl_Position = aPosition;\n"
          + "    vTexCoord = aTexCoord;\n"
          + "}\n";

  // Fragment shader - converts YUVA to RGBA with premultiplied alpha
  private static final String FRAGMENT_SHADER =
      "precision mediump float;\n"
          + "varying vec2 vTexCoord;\n"
          + "uniform sampler2D yTexture;\n"
          + "uniform sampler2D uTexture;\n"
          + "uniform sampler2D vTexture;\n"
          + "uniform sampler2D aTexture;\n"
          + "uniform mat3 yuvToRgb;\n"
          + "uniform vec3 yuvOffset;\n"
          + "void main() {\n"
          + "    vec3 yuv = vec3(texture2D(yTexture, vTexCoord).r,\n"
          + "                    texture2D(uTexture, vTexCoord).r,\n"
          + "                    texture2D(vTexture, vTexCoord).r) - yuvOffset;\n"
          + "    float a = texture2D(aTexture, vTexCoord).r;\n"
          + "    vec3 rgb = clamp(yuvToRgb * yuv, 0.0, 1.0);\n"
          // Output premultiplied alpha (r*a, g*a, b*a, a)
          + "    gl_FragColor = vec4(rgb * a, a);\n"
          + "}\n";

  // EGL resources (managed on render thread)
  private EGLDisplay eglDisplay;
  private EGLContext eglContext;
  private EGLSurface eglSurface;
  private EGLConfig eglConfig;

  // OpenGL resources
  private int programId;
  private int[] textures = new int[4]; // Y, U, V, A textures
  private FloatBuffer vertexBuffer;
  private int currentWidth, currentHeight;

  // Surface state
  private SurfaceTexture surfaceTexture;
  private final AtomicBoolean surfaceAvailable = new AtomicBoolean(false);
  private int surfaceWidth, surfaceHeight;

  // Frames are copied out of the decoder's buffers into these, which are reused. The decoder
  // thread fills a free one and swaps it in as pending; the render thread uploads the pending one
  // and keeps it as the shown frame, to draw again after a resize or a new surface.
  private final AtomicReference<FrameData> pendingFrame = new AtomicReference<>();
  private final ConcurrentLinkedQueue<FrameData> freeFrames = new ConcurrentLinkedQueue<>();
  @Nullable private FrameData shownFrame; // render thread only
  private boolean texturesStale = true; // render thread only

  // Render thread, replaced when the view is attached again
  private volatile ExecutorService renderThread;
  private final AtomicBoolean renderPending = new AtomicBoolean(false);
  private volatile boolean released = false;

  /** Holds YUVA frame data for rendering, packed: each row is exactly the plane's width. */
  private static class FrameData {
    @Nullable ByteBuffer y, u, v, a;
    int width, height;
    int colorspace;
    boolean fullRange;

    void setSize(int width, int height) {
      this.width = width;
      this.height = height;
      int uvSize = ((width + 1) / 2) * ((height + 1) / 2);
      y = ensureCapacity(y, width * height);
      u = ensureCapacity(u, uvSize);
      v = ensureCapacity(v, uvSize);
      a = ensureCapacity(a, width * height);
    }

    private static ByteBuffer ensureCapacity(@Nullable ByteBuffer buffer, int size) {
      if (buffer == null || buffer.capacity() < size) {
        buffer = ByteBuffer.allocateDirect(size);
      }
      buffer.clear();
      buffer.limit(size);
      return buffer;
    }
  }

  public Vp9AlphaTextureView(Context context) {
    super(context);
    init();
  }

  public Vp9AlphaTextureView(Context context, @Nullable AttributeSet attrs) {
    super(context, attrs);
    init();
  }

  private void init() {
    setSurfaceTextureListener(this);
    setOpaque(false); // Enable transparency
    renderThread = createRenderThread();
  }

  private static ExecutorService createRenderThread() {
    return Executors.newSingleThreadExecutor(
        r -> {
          Thread t = new Thread(r, "Vp9AlphaGLRender");
          t.setPriority(Thread.MAX_PRIORITY);
          return t;
        });
  }

  /**
   * Sets the output buffer to be rendered. Implements {@link VideoDecoderOutputBufferRenderer}.
   *
   * <p>Call this method from the decoder output thread to queue a frame for rendering. The frame
   * data is copied, so the buffer can be released after this call returns.
   *
   * @param outputBuffer The output buffer from the decoder.
   */
  @Override
  public void setOutputBuffer(VideoDecoderOutputBuffer outputBuffer) {
    if (outputBuffer instanceof VideoDecoderOutputBufferYuva) {
      setOutputBufferYuva((VideoDecoderOutputBufferYuva) outputBuffer);
    } else {
      // Handle regular VideoDecoderOutputBuffer (YUV without alpha)
      setOutputBufferYuv(outputBuffer);
    }
    outputBuffer.release();
  }

  /**
   * Sets a YUVA output buffer to be rendered. The planes are copied, so the buffer can be released
   * once this returns.
   *
   * @param outputBuffer The YUVA output buffer from the decoder.
   */
  public void setOutputBufferYuva(VideoDecoderOutputBufferYuva outputBuffer) {
    if (released) {
      return;
    }
    if (outputBuffer.yuvPlanes == null
        || outputBuffer.yuvPlanes.length < 3
        || outputBuffer.alphaPlane == null) {
      Log.w(TAG, "Output buffer missing YUVA plane data");
      return;
    }

    FrameData frame = takeFreeFrame(outputBuffer);
    frame.fullRange = outputBuffer.fullRange;
    copyPlanes(outputBuffer, frame);
    copyPlane(outputBuffer.alphaPlane, outputBuffer.alphaStride, frame.a, frame.width, frame.height);
    queueFrame(frame);
  }

  /**
   * Sets a regular YUV output buffer (without alpha) to be rendered.
   * Alpha will be set to fully opaque.
   *
   * @param outputBuffer The YUV output buffer from the decoder.
   */
  private void setOutputBufferYuv(VideoDecoderOutputBuffer outputBuffer) {
    if (released) {
      return;
    }
    if (outputBuffer.yuvPlanes == null || outputBuffer.yuvPlanes.length < 3) {
      Log.w(TAG, "Output buffer missing YUV plane data");
      return;
    }

    FrameData frame = takeFreeFrame(outputBuffer);
    frame.fullRange = false;
    copyPlanes(outputBuffer, frame);
    ByteBuffer alpha = checkNotNull(frame.a);
    for (int i = 0; i < alpha.limit(); i++) {
      alpha.put(i, (byte) 255);
    }
    queueFrame(frame);
  }

  private FrameData takeFreeFrame(VideoDecoderOutputBuffer outputBuffer) {
    @Nullable FrameData frame = freeFrames.poll();
    if (frame == null) {
      frame = new FrameData();
    }
    frame.setSize(outputBuffer.width, outputBuffer.height);
    frame.colorspace = outputBuffer.colorspace;
    return frame;
  }

  private static void copyPlanes(VideoDecoderOutputBuffer outputBuffer, FrameData frame) {
    ByteBuffer[] planes = checkNotNull(outputBuffer.yuvPlanes);
    int[] strides = outputBuffer.yuvStrides;
    int yStride = strides != null ? strides[0] : frame.width;
    int uvStride = strides != null ? strides[1] : (frame.width + 1) / 2;
    int uvWidth = (frame.width + 1) / 2;
    int uvHeight = (frame.height + 1) / 2;
    copyPlane(planes[0], yStride, frame.y, frame.width, frame.height);
    copyPlane(planes[1], uvStride, frame.u, uvWidth, uvHeight);
    copyPlane(planes[2], uvStride, frame.v, uvWidth, uvHeight);
  }

  private static void copyPlane(
      ByteBuffer src, int srcStride, @Nullable ByteBuffer dst, int width, int height) {
    ByteBuffer out = checkNotNull(dst);
    ByteBuffer in = src.duplicate();
    if (srcStride == width) {
      in.position(0).limit(width * height);
      out.position(0);
      out.put(in);
    } else {
      for (int row = 0; row < height; row++) {
        in.limit(row * srcStride + width).position(row * srcStride);
        out.position(row * width);
        out.put(in);
      }
    }
    out.position(0);
  }

  private void queueFrame(FrameData frame) {
    @Nullable FrameData dropped = pendingFrame.getAndSet(frame);
    if (dropped != null) {
      freeFrames.offer(dropped);
    }
    requestRender();
  }

  private void requestRender() {
    if (renderPending.compareAndSet(false, true)) {
      if (!runOnRenderThread(this::doRender)) {
        renderPending.set(false);
      }
    }
  }

  /** Returns false if the view has been released, which stops the render thread. */
  private boolean runOnRenderThread(Runnable task) {
    try {
      renderThread.execute(task);
      return true;
    } catch (RejectedExecutionException e) {
      return false;
    }
  }

  /**
   * Stops rendering for good. Leaving the window only pauses it, as a parent reordering its
   * children (React Native does for a zIndex change) detaches and attaches the view again.
   */
  public void release() {
    released = true;
    runOnRenderThread(this::destroyEGL);
    renderThread.shutdown();
  }

  // TextureView.SurfaceTextureListener implementation

  @Override
  public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "Surface available: " + width + "x" + height);
    this.surfaceTexture = surface;
    this.surfaceWidth = width;
    this.surfaceHeight = height;
    surfaceAvailable.set(true);

    runOnRenderThread(
        () -> {
          initEGL();
          doRender();
        });
  }

  @Override
  public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "Surface size changed: " + width + "x" + height);
    this.surfaceWidth = width;
    this.surfaceHeight = height;

    runOnRenderThread(
        () -> {
          if (eglSurface != null && eglContext != null) {
            makeCurrent();
            GLES20.glViewport(0, 0, width, height);
            doRender();
          }
        });
  }

  @Override
  public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
    Log.i(TAG, "Surface destroyed");
    surfaceAvailable.set(false);
    this.surfaceTexture = null;

    runOnRenderThread(this::destroyEGL);

    return true;
  }

  @Override
  public void onSurfaceTextureUpdated(SurfaceTexture surface) {
    // Nothing to do
  }

  // EGL/GL setup (runs on render thread)

  private void initEGL() {
    Log.i(TAG, "Initializing EGL");

    eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
      Log.e(TAG, "Unable to get EGL display");
      return;
    }

    int[] version = new int[2];
    if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
      Log.e(TAG, "Unable to initialize EGL");
      return;
    }

    // Choose config with alpha support
    int[] configAttribs = {
      EGL14.EGL_RED_SIZE, 8,
      EGL14.EGL_GREEN_SIZE, 8,
      EGL14.EGL_BLUE_SIZE, 8,
      EGL14.EGL_ALPHA_SIZE, 8,
      EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
      EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
      EGL14.EGL_NONE
    };

    EGLConfig[] configs = new EGLConfig[1];
    int[] numConfigs = new int[1];
    if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)) {
      Log.e(TAG, "Unable to choose EGL config");
      return;
    }
    eglConfig = configs[0];

    // Create context
    int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
    eglContext =
        EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
    if (eglContext == EGL14.EGL_NO_CONTEXT) {
      Log.e(TAG, "Unable to create EGL context");
      return;
    }

    // Create window surface
    int[] surfaceAttribs = {EGL14.EGL_NONE};
    eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surfaceTexture, surfaceAttribs, 0);
    if (eglSurface == EGL14.EGL_NO_SURFACE) {
      Log.e(TAG, "Unable to create EGL surface");
      return;
    }

    makeCurrent();
    initGL();

    Log.i(TAG, "EGL initialized successfully");
  }

  private void destroyEGL() {
    Log.i(TAG, "Destroying EGL");

    if (eglDisplay != null) {
      EGL14.eglMakeCurrent(
          eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);

      if (eglSurface != null) {
        EGL14.eglDestroySurface(eglDisplay, eglSurface);
        eglSurface = null;
      }

      if (eglContext != null) {
        EGL14.eglDestroyContext(eglDisplay, eglContext);
        eglContext = null;
      }

      EGL14.eglTerminate(eglDisplay);
      eglDisplay = null;
    }

    programId = 0;
    textures = new int[4];
    currentWidth = currentHeight = 0;
    texturesStale = true;
  }

  private void makeCurrent() {
    if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
      Log.e(TAG, "eglMakeCurrent failed");
    }
  }

  private void initGL() {
    GLES20.glClearColor(0f, 0f, 0f, 0f);

    // Create shader program
    int vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
    int fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);

    programId = GLES20.glCreateProgram();
    GLES20.glAttachShader(programId, vertexShader);
    GLES20.glAttachShader(programId, fragmentShader);
    GLES20.glLinkProgram(programId);

    // Create textures (Y, U, V, A)
    GLES20.glGenTextures(4, textures, 0);

    // Set up vertex buffer (fullscreen quad with flipped Y for TextureView)
    float[] vertices = {
      -1f, -1f, 0f, 1f, // bottom-left (pos, tex)
      1f, -1f, 1f, 1f, // bottom-right
      -1f, 1f, 0f, 0f, // top-left
      1f, 1f, 1f, 0f // top-right
    };
    vertexBuffer = ByteBuffer.allocateDirect(vertices.length * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(vertices);
    vertexBuffer.position(0);

    // Enable blending for transparency (premultiplied alpha)
    GLES20.glEnable(GLES20.GL_BLEND);
    GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);

    GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);

    Log.i(TAG, "OpenGL initialized");
  }

  private int loadShader(int type, String source) {
    int shader = GLES20.glCreateShader(type);
    GLES20.glShaderSource(shader, source);
    GLES20.glCompileShader(shader);
    return shader;
  }

  private void doRender() {
    renderPending.set(false);

    if (!surfaceAvailable.get() || eglSurface == null || eglContext == null || released) {
      return;
    }

    @Nullable FrameData next = pendingFrame.getAndSet(null);
    if (next != null) {
      if (shownFrame != null) {
        freeFrames.offer(shownFrame);
      }
      shownFrame = next;
      texturesStale = true;
    }

    try {
      makeCurrent();
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

      FrameData frame = shownFrame;
      if (frame == null) {
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        return;
      }
      if (texturesStale) {
        uploadTextures(frame);
        texturesStale = false;
      }

      // Draw
      GLES20.glUseProgram(programId);

      int positionHandle = GLES20.glGetAttribLocation(programId, "aPosition");
      int texCoordHandle = GLES20.glGetAttribLocation(programId, "aTexCoord");

      vertexBuffer.position(0);
      GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);
      GLES20.glEnableVertexAttribArray(positionHandle);

      vertexBuffer.position(2);
      GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);
      GLES20.glEnableVertexAttribArray(texCoordHandle);

      GLES20.glUniform1i(GLES20.glGetUniformLocation(programId, "yTexture"), 0);
      GLES20.glUniform1i(GLES20.glGetUniformLocation(programId, "uTexture"), 1);
      GLES20.glUniform1i(GLES20.glGetUniformLocation(programId, "vTexture"), 2);
      GLES20.glUniform1i(GLES20.glGetUniformLocation(programId, "aTexture"), 3);
      GLES20.glUniformMatrix3fv(
          GLES20.glGetUniformLocation(programId, "yuvToRgb"),
          1,
          false,
          yuvToRgb(frame.colorspace, frame.fullRange),
          0);
      GLES20.glUniform3fv(
          GLES20.glGetUniformLocation(programId, "yuvOffset"),
          1,
          frame.fullRange ? FULL_RANGE_OFFSET : LIMITED_RANGE_OFFSET,
          0);

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

      EGL14.eglSwapBuffers(eglDisplay, eglSurface);

    } catch (Exception e) {
      Log.w(TAG, "Render exception: " + e.getMessage());
    }
  }

  private void uploadTextures(FrameData frame) {
    int width = frame.width;
    int height = frame.height;
    int uvWidth = (width + 1) / 2;
    int uvHeight = (height + 1) / 2;
    boolean resized = currentWidth != width || currentHeight != height;

    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
    uploadPlane(0, frame.y, width, height, resized);
    uploadPlane(1, frame.u, uvWidth, uvHeight, resized);
    uploadPlane(2, frame.v, uvWidth, uvHeight, resized);
    uploadPlane(3, frame.a, width, height, resized);

    currentWidth = width;
    currentHeight = height;
  }

  private void uploadPlane(
      int unit, @Nullable ByteBuffer data, int width, int height, boolean resized) {
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[unit]);
    if (resized) {
      GLES20.glTexImage2D(
          GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
          width, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, data);
      setupTexture();
    } else {
      GLES20.glTexSubImage2D(
          GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
          GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, data);
    }
  }

  /**
   * The column-major YUV to RGB matrix for a colorspace (BT.601 when unknown), scaled for the
   * range. It applies after {@link #FULL_RANGE_OFFSET} or {@link #LIMITED_RANGE_OFFSET}.
   */
  private static float[] yuvToRgb(int colorspace, boolean fullRange) {
    float kr;
    float kb;
    switch (colorspace) {
      case VideoDecoderOutputBuffer.COLORSPACE_BT709:
        kr = 0.2126f;
        kb = 0.0722f;
        break;
      case VideoDecoderOutputBuffer.COLORSPACE_BT2020:
        kr = 0.2627f;
        kb = 0.0593f;
        break;
      default:
        kr = 0.299f;
        kb = 0.114f;
        break;
    }
    float kg = 1f - kr - kb;
    float ys = fullRange ? 1f : 255f / 219f;
    float cs = fullRange ? 1f : 255f / 224f;
    float rv = 2f * (1f - kr) * cs;
    float bu = 2f * (1f - kb) * cs;
    float gu = -bu * kb / kg;
    float gv = -rv * kr / kg;
    return new float[] {
      ys, ys, ys, // Y column
      0f, gu, bu, // U column
      rv, gv, 0f // V column
    };
  }

  private static final float[] FULL_RANGE_OFFSET = {0f, 128f / 255f, 128f / 255f};
  private static final float[] LIMITED_RANGE_OFFSET = {16f / 255f, 128f / 255f, 128f / 255f};

  private void setupTexture() {
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    if (!released && renderThread.isShutdown()) {
      // The GL state is the render thread's: the new one starts once the old one has freed it
      ExecutorService previous = renderThread;
      renderThread = createRenderThread();
      runOnRenderThread(() -> awaitTermination(previous));
    }
  }

  /**
   * Frees the GL resources and the render thread, keeping the last frame. Frames that arrive
   * while detached replace it, and a new surface draws it when the view is attached again.
   */
  @Override
  protected void onDetachedFromWindow() {
    super.onDetachedFromWindow();
    surfaceAvailable.set(false);
    runOnRenderThread(this::destroyEGL);
    renderThread.shutdown();
  }

  private static void awaitTermination(ExecutorService executor) {
    try {
      executor.awaitTermination(1, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
