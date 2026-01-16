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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
          + "void main() {\n"
          // Sample YUV values (Y: 16-235, UV: 16-240 range)
          + "    float y = texture2D(yTexture, vTexCoord).r;\n"
          + "    float u = texture2D(uTexture, vTexCoord).r - 0.5;\n"
          + "    float v = texture2D(vTexture, vTexCoord).r - 0.5;\n"
          + "    float a = texture2D(aTexture, vTexCoord).r;\n"
          // BT.601 YUV to RGB conversion
          + "    float r = clamp(y + 1.402 * v, 0.0, 1.0);\n"
          + "    float g = clamp(y - 0.344136 * u - 0.714136 * v, 0.0, 1.0);\n"
          + "    float b = clamp(y + 1.772 * u, 0.0, 1.0);\n"
          // Output premultiplied alpha (r*a, g*a, b*a, a)
          + "    gl_FragColor = vec4(r * a, g * a, b * a, a);\n"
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

  // Frame data (protected by lock)
  private final Object frameDataLock = new Object();
  private final AtomicReference<FrameData> pendingFrame = new AtomicReference<>();

  // Render thread
  private ExecutorService renderThread;
  private final AtomicBoolean renderPending = new AtomicBoolean(false);
  private volatile boolean released = false;

  /** Holds YUVA frame data for rendering. */
  private static class FrameData {
    ByteBuffer y, u, v, a;
    int width, height;
    int yStride, uvStride, aStride;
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
    renderThread =
        Executors.newSingleThreadExecutor(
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
   * Sets a YUVA output buffer to be rendered.
   *
   * @param outputBuffer The YUVA output buffer from the decoder.
   */
  public void setOutputBufferYuva(VideoDecoderOutputBufferYuva outputBuffer) {
    if (released || !surfaceAvailable.get()) {
      return;
    }

    if (outputBuffer.yuvPlanes == null
        || outputBuffer.yuvPlanes.length < 3
        || outputBuffer.alphaPlane == null) {
      Log.w(TAG, "Output buffer missing YUVA plane data");
      return;
    }

    FrameData frame = new FrameData();
    frame.width = outputBuffer.width;
    frame.height = outputBuffer.height;
    frame.yStride = outputBuffer.yuvStrides != null ? outputBuffer.yuvStrides[0] : outputBuffer.width;
    frame.uvStride =
        outputBuffer.yuvStrides != null ? outputBuffer.yuvStrides[1] : outputBuffer.width / 2;
    frame.aStride = outputBuffer.alphaStride;

    // Copy plane data (direct ByteBuffers from JNI may be invalidated)
    frame.y = copyBuffer(outputBuffer.yuvPlanes[0]);
    frame.u = copyBuffer(outputBuffer.yuvPlanes[1]);
    frame.v = copyBuffer(outputBuffer.yuvPlanes[2]);
    frame.a = copyBuffer(outputBuffer.alphaPlane);

    pendingFrame.set(frame);
    requestRender();
  }

  /**
   * Sets a regular YUV output buffer (without alpha) to be rendered.
   * Alpha will be set to fully opaque.
   *
   * @param outputBuffer The YUV output buffer from the decoder.
   */
  private void setOutputBufferYuv(VideoDecoderOutputBuffer outputBuffer) {
    if (released || !surfaceAvailable.get()) {
      return;
    }

    if (outputBuffer.yuvPlanes == null || outputBuffer.yuvPlanes.length < 3) {
      Log.w(TAG, "Output buffer missing YUV plane data");
      return;
    }

    FrameData frame = new FrameData();
    frame.width = outputBuffer.width;
    frame.height = outputBuffer.height;
    frame.yStride = outputBuffer.yuvStrides != null ? outputBuffer.yuvStrides[0] : outputBuffer.width;
    frame.uvStride =
        outputBuffer.yuvStrides != null ? outputBuffer.yuvStrides[1] : outputBuffer.width / 2;
    frame.aStride = outputBuffer.width;

    // Copy YUV plane data
    frame.y = copyBuffer(outputBuffer.yuvPlanes[0]);
    frame.u = copyBuffer(outputBuffer.yuvPlanes[1]);
    frame.v = copyBuffer(outputBuffer.yuvPlanes[2]);

    // Create fully opaque alpha plane
    int alphaSize = frame.aStride * outputBuffer.height;
    frame.a = ByteBuffer.allocateDirect(alphaSize);
    for (int i = 0; i < alphaSize; i++) {
      frame.a.put((byte) 255);
    }
    frame.a.rewind();

    pendingFrame.set(frame);
    requestRender();
  }

  private ByteBuffer copyBuffer(ByteBuffer src) {
    if (src == null) {
      return null;
    }
    src.rewind();
    int size = src.remaining();
    ByteBuffer dst = ByteBuffer.allocateDirect(size);
    dst.put(src);
    dst.rewind();
    return dst;
  }

  private void requestRender() {
    if (renderPending.compareAndSet(false, true)) {
      renderThread.execute(this::doRender);
    }
  }

  public void release() {
    released = true;
    if (renderThread != null && !renderThread.isShutdown()) {
      renderThread.shutdown();
    }
  }

  // TextureView.SurfaceTextureListener implementation

  @Override
  public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "Surface available: " + width + "x" + height);
    this.surfaceTexture = surface;
    this.surfaceWidth = width;
    this.surfaceHeight = height;
    surfaceAvailable.set(true);

    renderThread.execute(this::initEGL);
  }

  @Override
  public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
    Log.i(TAG, "Surface size changed: " + width + "x" + height);
    this.surfaceWidth = width;
    this.surfaceHeight = height;

    renderThread.execute(
        () -> {
          if (eglSurface != null && eglContext != null) {
            makeCurrent();
            GLES20.glViewport(0, 0, width, height);
          }
        });
  }

  @Override
  public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
    Log.i(TAG, "Surface destroyed");
    surfaceAvailable.set(false);
    this.surfaceTexture = null;

    renderThread.execute(this::destroyEGL);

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

    try {
      makeCurrent();
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

      FrameData frame = pendingFrame.getAndSet(null);
      if (frame == null || frame.y == null || frame.u == null || frame.v == null || frame.a == null) {
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        return;
      }

      int width = frame.width;
      int height = frame.height;

      GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);

      // Y texture
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0]);
      if (currentWidth != width || currentHeight != height) {
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            width, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.y);
        setupTexture();
      } else {
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.y);
      }

      // U texture
      int uvWidth = width / 2;
      int uvHeight = height / 2;
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1]);
      if (currentWidth != width || currentHeight != height) {
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            uvWidth, uvHeight, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.u);
        setupTexture();
      } else {
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, uvWidth, uvHeight,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.u);
      }

      // V texture
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[2]);
      if (currentWidth != width || currentHeight != height) {
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            uvWidth, uvHeight, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.v);
        setupTexture();
      } else {
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, uvWidth, uvHeight,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.v);
      }

      // A (alpha) texture
      GLES20.glActiveTexture(GLES20.GL_TEXTURE3);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[3]);
      if (currentWidth != width || currentHeight != height) {
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            width, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.a);
        setupTexture();
      } else {
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, frame.a);
      }

      currentWidth = width;
      currentHeight = height;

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

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

      EGL14.eglSwapBuffers(eglDisplay, eglSurface);

    } catch (Exception e) {
      Log.w(TAG, "Render exception: " + e.getMessage());
    }
  }

  private void setupTexture() {
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
  }

  @Override
  protected void onDetachedFromWindow() {
    super.onDetachedFromWindow();
    release();
  }
}
