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

/**
 * VP9 Alpha Decoder JNI Implementation
 *
 * Uses FFmpeg with libvpx-vp9 to decode VP9 video with alpha transparency.
 * The decoder outputs YUVA420P format (4 planes: Y, U, V, Alpha).
 */

#include <jni.h>
#include <android/log.h>

#include <cstring>
#include <memory>
#include <string>
#include <mutex>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/imgutils.h>
#include <libavutil/intreadwrite.h>
#include <libavutil/opt.h>
}

#define LOG_TAG "vp9alpha_jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Decoder macros
#define DECODER_FUNC(RETURN_TYPE, NAME, ...)                                              \
  extern "C" {                                                                            \
  JNIEXPORT RETURN_TYPE                                                                   \
      Java_androidx_media3_decoder_vp9alpha_Vp9AlphaDecoder_##NAME(                        \
          JNIEnv* env, jobject thiz, ##__VA_ARGS__);                                      \
  }                                                                                       \
  JNIEXPORT RETURN_TYPE                                                                   \
      Java_androidx_media3_decoder_vp9alpha_Vp9AlphaDecoder_##NAME(                        \
          JNIEnv* env, jobject thiz, ##__VA_ARGS__)

#define LIBRARY_FUNC(RETURN_TYPE, NAME, ...)                                              \
  extern "C" {                                                                            \
  JNIEXPORT RETURN_TYPE                                                                   \
      Java_androidx_media3_decoder_vp9alpha_Vp9AlphaLibrary_##NAME(                        \
          JNIEnv* env, jclass clazz, ##__VA_ARGS__);                                      \
  }                                                                                       \
  JNIEXPORT RETURN_TYPE                                                                   \
      Java_androidx_media3_decoder_vp9alpha_Vp9AlphaLibrary_##NAME(                        \
          JNIEnv* env, jclass clazz, ##__VA_ARGS__)

// JNI method references for VideoDecoderOutputBufferYuva
static jmethodID initForYuvaFrameMethod;
static jfieldID yuvPlanesField;
static jfieldID yuvStridesField;
static jfieldID alphaPlaneField;
static jfieldID alphaStrideField;
static jfieldID fullRangeField;
static jfieldID outputModeField;

// Output modes (must match C.java constants)
static const int kOutputModeYuv = 0;

/**
 * Decoder context holding FFmpeg state
 */
struct DecoderContext {
    // For packet-by-packet decoding (ExoPlayer mode)
    AVCodecContext* codecCtx = nullptr;
    AVFrame* frame = nullptr;
    AVPacket* packet = nullptr;
    
    // For file-based decoding (standalone mode with proper alpha support)
    AVFormatContext* formatCtx = nullptr;
    int videoStreamIndex = -1;
    bool useFileMode = false;
    
    std::string lastError;
    std::mutex mutex;
    
    // Current frame info
    int width = 0;
    int height = 0;
    bool hasAlpha = false;
    int totalFrames = 0;
    double frameRate = 30.0;
    
    ~DecoderContext() {
        if (frame) {
            av_frame_free(&frame);
        }
        if (packet) {
            av_packet_free(&packet);
        }
        if (codecCtx) {
            avcodec_free_context(&codecCtx);
        }
        if (formatCtx) {
            avformat_close_input(&formatCtx);
        }
    }
};

jint JNI_OnLoad(JavaVM* vm, void* reserved) {
    JNIEnv* env;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    
    // Cache JNI method and field IDs for VideoDecoderOutputBufferYuva
    jclass bufferClass = env->FindClass("androidx/media3/decoder/vp9alpha/VideoDecoderOutputBufferYuva");
    if (bufferClass) {
        initForYuvaFrameMethod = env->GetMethodID(bufferClass, "initForYuvaFrame", "(IIIIII)Z");
        alphaPlaneField = env->GetFieldID(bufferClass, "alphaPlane", "Ljava/nio/ByteBuffer;");
        alphaStrideField = env->GetFieldID(bufferClass, "alphaStride", "I");
        fullRangeField = env->GetFieldID(bufferClass, "fullRange", "Z");
        
        // Fields from parent VideoDecoderOutputBuffer
        jclass parentClass = env->FindClass("androidx/media3/decoder/VideoDecoderOutputBuffer");
        if (parentClass) {
            yuvPlanesField = env->GetFieldID(parentClass, "yuvPlanes", "[Ljava/nio/ByteBuffer;");
            yuvStridesField = env->GetFieldID(parentClass, "yuvStrides", "[I");
            outputModeField = env->GetFieldID(parentClass, "mode", "I");
        }
    }
    
    LOGI("JNI_OnLoad: VP9 Alpha decoder initialized");
    return JNI_VERSION_1_6;
}

//==============================================================================
// Library functions
//==============================================================================

LIBRARY_FUNC(jstring, nativeGetFFmpegVersion) {
    return env->NewStringUTF(av_version_info());
}

LIBRARY_FUNC(jstring, nativeGetLibvpxVersion) {
    // FFmpeg doesn't expose libvpx version directly, return codec info instead
    const AVCodec* codec = avcodec_find_decoder_by_name("libvpx-vp9");
    if (codec) {
        return env->NewStringUTF(codec->long_name);
    }
    return env->NewStringUTF("libvpx-vp9 (unknown version)");
}

LIBRARY_FUNC(jboolean, nativeSupportsAlpha) {
    // Check if libvpx-vp9 decoder is available (it supports alpha via YUVA420P output)
    const AVCodec* codec = avcodec_find_decoder_by_name("libvpx-vp9");
    if (!codec) {
        return JNI_FALSE;
    }
    // Check if YUVA420P is in the supported pixel formats
    if (codec->pix_fmts) {
        for (int i = 0; codec->pix_fmts[i] != AV_PIX_FMT_NONE; i++) {
            if (codec->pix_fmts[i] == AV_PIX_FMT_YUVA420P) {
                return JNI_TRUE;
            }
        }
    }
    // Even if not explicitly listed, libvpx-vp9 can output YUVA420P for alpha videos
    return JNI_TRUE;
}

//==============================================================================
// Decoder functions
//==============================================================================

DECODER_FUNC(jlong, nativeInit, jint threads) {
    LOGI("nativeInit: Creating decoder context with %d threads", threads);
    
    // Find libvpx-vp9 decoder (prefer over generic VP9 for alpha support)
    const AVCodec* codec = avcodec_find_decoder_by_name("libvpx-vp9");
    if (!codec) {
        LOGI("libvpx-vp9 not found, trying generic VP9 decoder");
        codec = avcodec_find_decoder(AV_CODEC_ID_VP9);
    }
    if (!codec) {
        LOGE("VP9 codec not found");
        return 0;
    }
    
    LOGI("Using decoder: %s (%s)", codec->name, codec->long_name);
    
    // List supported pixel formats
    if (codec->pix_fmts) {
        LOGI("Supported pixel formats:");
        for (int i = 0; codec->pix_fmts[i] != AV_PIX_FMT_NONE; i++) {
            LOGI("  pix_fmt[%d] = %d (YUVA420P=%d, YUV420P=%d)", 
                 i, codec->pix_fmts[i], AV_PIX_FMT_YUVA420P, AV_PIX_FMT_YUV420P);
        }
    }
    
    // Create decoder context
    auto* ctx = new DecoderContext();
    
    ctx->codecCtx = avcodec_alloc_context3(codec);
    if (!ctx->codecCtx) {
        LOGE("Failed to allocate codec context");
        delete ctx;
        return 0;
    }
    
    // Configure threading
    ctx->codecCtx->thread_count = threads;
    ctx->codecCtx->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
    
    // Open codec
    int ret = avcodec_open2(ctx->codecCtx, codec, nullptr);
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        LOGE("Failed to open codec: %s", err);
        ctx->lastError = std::string("Failed to open codec: ") + err;
        delete ctx;
        return 0;
    }
    
    // Allocate frame and packet
    ctx->frame = av_frame_alloc();
    ctx->packet = av_packet_alloc();
    if (!ctx->frame || !ctx->packet) {
        LOGE("Failed to allocate frame/packet");
        delete ctx;
        return 0;
    }
    
    LOGI("Decoder initialized successfully");
    return reinterpret_cast<jlong>(ctx);
}

DECODER_FUNC(void, nativeClose, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (ctx) {
        LOGI("Closing decoder context");
        delete ctx;
    }
}

// Return codes for nativeDecode (must match Vp9AlphaDecoder)
static const int kFrameReady = 0;
static const int kNoFrame = 1;
static const int kDecodeError = -1;

// BlockAddID of a WebM BlockAdditional that holds the alpha frame
static const uint64_t kBlockAddIdAlpha = 1;

static void setError(DecoderContext* ctx, const char* what, int ret) {
    char err[AV_ERROR_MAX_STRING_SIZE];
    av_strerror(ret, err, sizeof(err));
    ctx->lastError = std::string(what) + ": " + err;
}

// VideoDecoderOutputBuffer.COLORSPACE_*
static int toBufferColorspace(AVColorSpace colorspace) {
    switch (colorspace) {
        case AVCOL_SPC_BT709:
            return 2;
        case AVCOL_SPC_BT2020_NCL:
        case AVCOL_SPC_BT2020_CL:
            return 3;
        case AVCOL_SPC_BT470BG:
        case AVCOL_SPC_SMPTE170M:
            return 1;
        default:
            return 0;
    }
}

static void copyPlane(uint8_t* dst, int dstStride, const uint8_t* src, int srcStride,
                      int width, int height) {
    for (int y = 0; y < height; y++) {
        memcpy(dst + y * dstStride, src + y * srcStride, width);
    }
}

DECODER_FUNC(void, nativeFlush, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->codecCtx) {
        return;
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    avcodec_flush_buffers(ctx->codecCtx);
}

DECODER_FUNC(jint, nativeDecode, jlong jContext, jobject encoded, jint length,
             jbyteArray alphaData, jint alphaOffset, jint alphaLength) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->codecCtx) {
        return kDecodeError;
    }

    std::lock_guard<std::mutex> lock(ctx->mutex);

    uint8_t* inputData = static_cast<uint8_t*>(env->GetDirectBufferAddress(encoded));
    if (!inputData) {
        ctx->lastError = "Failed to get direct buffer address";
        return kDecodeError;
    }

    // The packet borrows the Java buffer; avcodec_send_packet copies what it keeps.
    ctx->packet->data = inputData;
    ctx->packet->size = length;

    // FFmpeg's libvpx-vp9 wrapper decodes the alpha frame from this side data, as FFmpeg's own
    // Matroska demuxer attaches it: the BlockAddID as 8 bytes big-endian, then the BlockAdditional.
    if (alphaData && alphaLength > 0) {
        uint8_t* side = av_packet_new_side_data(
            ctx->packet, AV_PKT_DATA_MATROSKA_BLOCKADDITIONAL, 8 + alphaLength);
        if (!side) {
            av_packet_unref(ctx->packet);
            ctx->lastError = "Failed to allocate alpha side data";
            return kDecodeError;
        }
        AV_WB64(side, kBlockAddIdAlpha);
        env->GetByteArrayRegion(alphaData, alphaOffset, alphaLength,
                                reinterpret_cast<jbyte*>(side + 8));
    }

    int ret = avcodec_send_packet(ctx->codecCtx, ctx->packet);
    av_packet_unref(ctx->packet);
    if (ret < 0) {
        setError(ctx, "Send packet failed", ret);
        return kDecodeError;
    }

    av_frame_unref(ctx->frame);
    ret = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
    if (ret == AVERROR(EAGAIN)) {
        return kNoFrame;
    }
    if (ret < 0) {
        setError(ctx, "Receive frame failed", ret);
        return kDecodeError;
    }
    return kFrameReady;
}

DECODER_FUNC(jint, nativeCopyFrame, jlong jContext, jobject jOutputBuffer) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx) {
        return kDecodeError;
    }

    std::lock_guard<std::mutex> lock(ctx->mutex);

    const AVFrame* frame = ctx->frame;
    if (!frame->data[0]) {
        ctx->lastError = "No decoded frame";
        return kDecodeError;
    }

    int width = frame->width;
    int height = frame->height;
    int uvWidth = (width + 1) / 2;
    int uvHeight = (height + 1) / 2;
    bool hasAlpha = frame->format == AV_PIX_FMT_YUVA420P && frame->data[3];

    // Packed rows: Vp9AlphaTextureView uploads each plane as width bytes a row.
    jboolean initResult = env->CallBooleanMethod(
        jOutputBuffer, initForYuvaFrameMethod, width, height, width, uvWidth, width,
        toBufferColorspace(frame->colorspace));
    if (env->ExceptionCheck() || !initResult) {
        ctx->lastError = "Failed to initialize output buffer";
        return kDecodeError;
    }
    env->SetBooleanField(jOutputBuffer, fullRangeField,
                         frame->color_range == AVCOL_RANGE_JPEG ? JNI_TRUE : JNI_FALSE);

    auto* yuvPlanes = static_cast<jobjectArray>(env->GetObjectField(jOutputBuffer, yuvPlanesField));
    jobject alphaPlane = env->GetObjectField(jOutputBuffer, alphaPlaneField);
    if (!yuvPlanes || !alphaPlane) {
        ctx->lastError = "Output buffer has no planes";
        return kDecodeError;
    }

    uint8_t* dst[4];
    for (int i = 0; i < 3; i++) {
        jobject plane = env->GetObjectArrayElement(yuvPlanes, i);
        dst[i] = static_cast<uint8_t*>(env->GetDirectBufferAddress(plane));
        env->DeleteLocalRef(plane);
    }
    dst[3] = static_cast<uint8_t*>(env->GetDirectBufferAddress(alphaPlane));
    env->DeleteLocalRef(alphaPlane);
    env->DeleteLocalRef(yuvPlanes);
    if (!dst[0] || !dst[1] || !dst[2] || !dst[3]) {
        ctx->lastError = "Failed to get plane addresses";
        return kDecodeError;
    }

    copyPlane(dst[0], width, frame->data[0], frame->linesize[0], width, height);
    copyPlane(dst[1], uvWidth, frame->data[1], frame->linesize[1], uvWidth, uvHeight);
    copyPlane(dst[2], uvWidth, frame->data[2], frame->linesize[2], uvWidth, uvHeight);
    if (hasAlpha) {
        copyPlane(dst[3], width, frame->data[3], frame->linesize[3], width, height);
    } else {
        memset(dst[3], 255, static_cast<size_t>(width) * height);
    }
    return 0;
}

DECODER_FUNC(jstring, nativeGetErrorMessage, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (ctx) {
        return env->NewStringUTF(ctx->lastError.c_str());
    }
    return env->NewStringUTF("Unknown error");
}

//==============================================================================
// File-based decoding (uses FFmpeg demuxer for proper WebM alpha support)
//==============================================================================

DECODER_FUNC(jint, nativeLoadFile, jlong jContext, jstring jFilePath) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx) {
        return -1;
    }
    
    std::lock_guard<std::mutex> lock(ctx->mutex);
    
    const char* filePath = env->GetStringUTFChars(jFilePath, nullptr);
    LOGI("nativeLoadFile: Loading %s", filePath);
    
    // Close existing format context if any
    if (ctx->formatCtx) {
        avformat_close_input(&ctx->formatCtx);
        ctx->formatCtx = nullptr;
    }
    if (ctx->codecCtx) {
        avcodec_free_context(&ctx->codecCtx);
        ctx->codecCtx = nullptr;
    }
    
    // Open file with FFmpeg demuxer
    int ret = avformat_open_input(&ctx->formatCtx, filePath, nullptr, nullptr);
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        ctx->lastError = std::string("Failed to open file: ") + err;
        LOGE("Failed to open file: %s", err);
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    ret = avformat_find_stream_info(ctx->formatCtx, nullptr);
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        ctx->lastError = std::string("Failed to find stream info: ") + err;
        LOGE("Failed to find stream info: %s", err);
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    // Find video stream
    ctx->videoStreamIndex = -1;
    for (unsigned i = 0; i < ctx->formatCtx->nb_streams; i++) {
        if (ctx->formatCtx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
            ctx->videoStreamIndex = i;
            break;
        }
    }
    
    if (ctx->videoStreamIndex < 0) {
        ctx->lastError = "No video stream found";
        LOGE("No video stream found");
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    AVStream* videoStream = ctx->formatCtx->streams[ctx->videoStreamIndex];
    AVCodecParameters* codecPar = videoStream->codecpar;
    
    LOGI("Video stream: codec_id=%d, pix_fmt=%d, %dx%d", 
         codecPar->codec_id, codecPar->format, codecPar->width, codecPar->height);
    
    // Find and open decoder - prefer libvpx-vp9 for alpha support
    const AVCodec* codec = avcodec_find_decoder_by_name("libvpx-vp9");
    if (!codec) {
        codec = avcodec_find_decoder(codecPar->codec_id);
    }
    if (!codec) {
        ctx->lastError = "Failed to find decoder";
        LOGE("Failed to find decoder");
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    LOGI("Using decoder: %s (%s)", codec->name, codec->long_name);
    
    ctx->codecCtx = avcodec_alloc_context3(codec);
    if (!ctx->codecCtx) {
        ctx->lastError = "Failed to allocate codec context";
        LOGE("Failed to allocate codec context");
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    ret = avcodec_parameters_to_context(ctx->codecCtx, codecPar);
    if (ret < 0) {
        ctx->lastError = "Failed to copy codec params";
        LOGE("Failed to copy codec params");
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    ctx->codecCtx->thread_count = 2;
    ctx->codecCtx->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
    
    ret = avcodec_open2(ctx->codecCtx, codec, nullptr);
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        ctx->lastError = std::string("Failed to open codec: ") + err;
        LOGE("Failed to open codec: %s", err);
        env->ReleaseStringUTFChars(jFilePath, filePath);
        return -1;
    }
    
    // Get video info
    ctx->width = codecPar->width;
    ctx->height = codecPar->height;
    
    if (videoStream->avg_frame_rate.num > 0 && videoStream->avg_frame_rate.den > 0) {
        ctx->frameRate = av_q2d(videoStream->avg_frame_rate);
    } else {
        ctx->frameRate = 30.0;
    }
    
    if (videoStream->nb_frames > 0) {
        ctx->totalFrames = videoStream->nb_frames;
    } else if (ctx->formatCtx->duration > 0) {
        ctx->totalFrames = (int)(ctx->formatCtx->duration / AV_TIME_BASE * ctx->frameRate);
    } else {
        ctx->totalFrames = 0;
    }
    
    ctx->useFileMode = true;
    
    LOGI("Loaded: %dx%d, %.2f fps, ~%d frames", ctx->width, ctx->height, ctx->frameRate, ctx->totalFrames);
    
    env->ReleaseStringUTFChars(jFilePath, filePath);
    return 0;
}

DECODER_FUNC(jint, nativeDecodeNextFrame, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->useFileMode || !ctx->formatCtx || !ctx->codecCtx) {
        return -1;
    }
    
    std::lock_guard<std::mutex> lock(ctx->mutex);
    
    while (true) {
        // Try to receive a frame from decoder
        int ret = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
        if (ret == 0) {
            // Got a frame
            ctx->width = ctx->frame->width;
            ctx->height = ctx->frame->height;
            ctx->hasAlpha = (ctx->frame->format == AV_PIX_FMT_YUVA420P) && 
                            ctx->frame->data[3] && ctx->frame->linesize[3] > 0;
            
            static int frameCount = 0;
            if (frameCount++ == 0) {
                LOGI("First decoded frame: %dx%d, format=%d (YUVA420P=%d), hasAlpha=%d",
                     ctx->width, ctx->height, ctx->frame->format, AV_PIX_FMT_YUVA420P, ctx->hasAlpha);
                LOGI("  linesize: [%d, %d, %d, %d]",
                     ctx->frame->linesize[0], ctx->frame->linesize[1],
                     ctx->frame->linesize[2], ctx->frame->linesize[3]);
            }
            return 0;
        } else if (ret == AVERROR_EOF) {
            return 1; // End of file
        } else if (ret != AVERROR(EAGAIN)) {
            char err[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err, sizeof(err));
            ctx->lastError = std::string("Receive frame failed: ") + err;
            return -1;
        }
        
        // Need more data - read next packet
        ret = av_read_frame(ctx->formatCtx, ctx->packet);
        if (ret == AVERROR_EOF) {
            // Flush decoder
            avcodec_send_packet(ctx->codecCtx, nullptr);
            continue;
        } else if (ret < 0) {
            char err[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err, sizeof(err));
            ctx->lastError = std::string("Read frame failed: ") + err;
            return -1;
        }
        
        if (ctx->packet->stream_index == ctx->videoStreamIndex) {
            ret = avcodec_send_packet(ctx->codecCtx, ctx->packet);
            if (ret < 0 && ret != AVERROR(EAGAIN)) {
                av_packet_unref(ctx->packet);
                char err[AV_ERROR_MAX_STRING_SIZE];
                av_strerror(ret, err, sizeof(err));
                ctx->lastError = std::string("Send packet failed: ") + err;
                return -1;
            }
        }
        av_packet_unref(ctx->packet);
    }
}

DECODER_FUNC(jint, nativeSeekToStart, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->useFileMode || !ctx->formatCtx) {
        return -1;
    }
    
    std::lock_guard<std::mutex> lock(ctx->mutex);
    
    avcodec_flush_buffers(ctx->codecCtx);
    int ret = av_seek_frame(ctx->formatCtx, ctx->videoStreamIndex, 0, AVSEEK_FLAG_BACKWARD);
    if (ret < 0) {
        // Try seeking on default stream
        ret = av_seek_frame(ctx->formatCtx, -1, 0, AVSEEK_FLAG_BACKWARD);
    }
    
    return ret < 0 ? -1 : 0;
}

DECODER_FUNC(jint, nativeGetVideoWidth, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    return ctx ? ctx->width : 0;
}

DECODER_FUNC(jint, nativeGetVideoHeight, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    return ctx ? ctx->height : 0;
}

DECODER_FUNC(jint, nativeGetTotalFrames, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    return ctx ? ctx->totalFrames : 0;
}

DECODER_FUNC(jdouble, nativeGetFrameRate, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    return ctx ? ctx->frameRate : 30.0;
}

DECODER_FUNC(jboolean, nativeHasAlpha, jlong jContext) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    return ctx && ctx->hasAlpha ? JNI_TRUE : JNI_FALSE;
}

DECODER_FUNC(void, nativeCopyFrameToBuffer, jlong jContext, 
             jobject jYBuffer, jobject jUBuffer, jobject jVBuffer, jobject jABuffer) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->frame || !ctx->frame->data[0]) {
        return;
    }
    
    int width = ctx->frame->width;
    int height = ctx->frame->height;
    int uvWidth = (width + 1) / 2;
    int uvHeight = (height + 1) / 2;
    
    // Copy Y plane
    if (jYBuffer) {
        uint8_t* yDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(jYBuffer));
        if (yDst) {
            for (int y = 0; y < height; y++) {
                memcpy(yDst + y * width, 
                       ctx->frame->data[0] + y * ctx->frame->linesize[0], 
                       width);
            }
        }
    }
    
    // Copy U plane
    if (jUBuffer) {
        uint8_t* uDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(jUBuffer));
        if (uDst) {
            for (int y = 0; y < uvHeight; y++) {
                memcpy(uDst + y * uvWidth,
                       ctx->frame->data[1] + y * ctx->frame->linesize[1],
                       uvWidth);
            }
        }
    }
    
    // Copy V plane
    if (jVBuffer) {
        uint8_t* vDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(jVBuffer));
        if (vDst) {
            for (int y = 0; y < uvHeight; y++) {
                memcpy(vDst + y * uvWidth,
                       ctx->frame->data[2] + y * ctx->frame->linesize[2],
                       uvWidth);
            }
        }
    }
    
    // Copy A (alpha) plane
    if (jABuffer) {
        uint8_t* aDst = static_cast<uint8_t*>(env->GetDirectBufferAddress(jABuffer));
        if (aDst) {
            if (ctx->hasAlpha && ctx->frame->data[3]) {
                for (int y = 0; y < height; y++) {
                    memcpy(aDst + y * width,
                           ctx->frame->data[3] + y * ctx->frame->linesize[3],
                           width);
                }
            } else {
                // No alpha - fill with opaque
                memset(aDst, 255, width * height);
            }
        }
    }
}

//==============================================================================
// File-based demuxing functions (bypass ExoPlayer's MatroskaExtractor)
// These use FFmpeg's libavformat to properly extract VP9 alpha from WebM
//==============================================================================

DECODER_FUNC(jlong, nativeInitFromFile, jstring jPath) {
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (!path) {
        LOGE("Failed to get file path");
        return 0;
    }
    
    LOGI("nativeInitFromFile: %s", path);
    
    auto* ctx = new DecoderContext();
    ctx->useFileMode = true;
    
    // Open input file
    int ret = avformat_open_input(&ctx->formatCtx, path, nullptr, nullptr);
    env->ReleaseStringUTFChars(jPath, path);
    
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        LOGE("Failed to open file: %s", err);
        ctx->lastError = std::string("Failed to open file: ") + err;
        delete ctx;
        return 0;
    }
    
    // Find stream info
    ret = avformat_find_stream_info(ctx->formatCtx, nullptr);
    if (ret < 0) {
        LOGE("Failed to find stream info");
        delete ctx;
        return 0;
    }
    
    // Find video stream
    for (unsigned i = 0; i < ctx->formatCtx->nb_streams; i++) {
        if (ctx->formatCtx->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
            ctx->videoStreamIndex = i;
            break;
        }
    }
    
    if (ctx->videoStreamIndex < 0) {
        LOGE("No video stream found");
        delete ctx;
        return 0;
    }
    
    AVCodecParameters* codecpar = ctx->formatCtx->streams[ctx->videoStreamIndex]->codecpar;
    
    // Use libvpx-vp9 decoder for alpha support
    const AVCodec* codec = avcodec_find_decoder_by_name("libvpx-vp9");
    if (!codec) {
        codec = avcodec_find_decoder(codecpar->codec_id);
    }
    
    if (!codec) {
        LOGE("VP9 decoder not found");
        delete ctx;
        return 0;
    }
    
    LOGI("Using decoder: %s", codec->name);
    
    ctx->codecCtx = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx->codecCtx, codecpar);
    
    // Set threading
    ctx->codecCtx->thread_count = 4;
    ctx->codecCtx->thread_type = FF_THREAD_FRAME;
    
    ret = avcodec_open2(ctx->codecCtx, codec, nullptr);
    if (ret < 0) {
        char err[AV_ERROR_MAX_STRING_SIZE];
        av_strerror(ret, err, sizeof(err));
        LOGE("Failed to open codec: %s", err);
        delete ctx;
        return 0;
    }
    
    ctx->frame = av_frame_alloc();
    ctx->packet = av_packet_alloc();
    
    // Get frame rate
    AVRational fr = ctx->formatCtx->streams[ctx->videoStreamIndex]->avg_frame_rate;
    if (fr.num > 0 && fr.den > 0) {
        ctx->frameRate = av_q2d(fr);
    }
    
    // Get duration and estimate total frames
    if (ctx->formatCtx->duration > 0) {
        double durationSec = ctx->formatCtx->duration / (double)AV_TIME_BASE;
        ctx->totalFrames = (int)(durationSec * ctx->frameRate);
    }
    
    // Decode first frame to get format info
    while (av_read_frame(ctx->formatCtx, ctx->packet) >= 0) {
        if (ctx->packet->stream_index == ctx->videoStreamIndex) {
            ret = avcodec_send_packet(ctx->codecCtx, ctx->packet);
            if (ret >= 0) {
                ret = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
                if (ret >= 0) {
                    ctx->width = ctx->frame->width;
                    ctx->height = ctx->frame->height;
                    ctx->hasAlpha = (ctx->frame->format == AV_PIX_FMT_YUVA420P);
                    
                    LOGI("First frame: %dx%d, format=%d (YUVA420P=%d), hasAlpha=%d",
                         ctx->width, ctx->height, ctx->frame->format,
                         AV_PIX_FMT_YUVA420P, ctx->hasAlpha);
                    LOGI("  linesize: [%d, %d, %d, %d]",
                         ctx->frame->linesize[0], ctx->frame->linesize[1],
                         ctx->frame->linesize[2], ctx->frame->linesize[3]);
                    break;
                }
            }
        }
        av_packet_unref(ctx->packet);
    }
    
    // Seek back to beginning
    av_seek_frame(ctx->formatCtx, ctx->videoStreamIndex, 0, AVSEEK_FLAG_BACKWARD);
    avcodec_flush_buffers(ctx->codecCtx);
    
    LOGI("File mode initialized: %dx%d, %.2f fps, %d frames, hasAlpha=%d",
         ctx->width, ctx->height, ctx->frameRate, ctx->totalFrames, ctx->hasAlpha);
    
    return reinterpret_cast<jlong>(ctx);
}

DECODER_FUNC(jint, nativeDecodeNextFrameToBuffer, jlong jContext, jobject jOutputBuffer) {
    auto* ctx = reinterpret_cast<DecoderContext*>(jContext);
    if (!ctx || !ctx->useFileMode || !ctx->formatCtx) {
        return -1;
    }
    
    std::lock_guard<std::mutex> lock(ctx->mutex);
    
    // Read packets until we get a frame
    while (true) {
        int ret = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
        if (ret == 0) {
            // Got a frame
            ctx->width = ctx->frame->width;
            ctx->height = ctx->frame->height;
            ctx->hasAlpha = (ctx->frame->format == AV_PIX_FMT_YUVA420P);
            
            // If output buffer provided, fill it
            if (jOutputBuffer != nullptr) {
                int outputMode = env->GetIntField(jOutputBuffer, outputModeField);
                
                if (outputMode == kOutputModeYuv) {
                    int width = ctx->frame->width;
                    int height = ctx->frame->height;
                    int uvWidth = (width + 1) / 2;
                    int uvHeight = (height + 1) / 2;
                    
                    // Use PACKED strides for GL texture upload compatibility
                    // GL expects width bytes per row, not FFmpeg's padded linesize
                    int packedYStride = width;
                    int packedUvStride = uvWidth;
                    int packedAStride = width;
                    
                    // Initialize YUVA output buffer with packed strides
                    jboolean initResult = env->CallBooleanMethod(
                        jOutputBuffer, initForYuvaFrameMethod,
                        width, height, packedYStride, packedUvStride, packedAStride, 0);
                    
                    if (!initResult) {
                        ctx->lastError = "Failed to initialize YUVA buffer";
                        return -1;
                    }
                    
                    // Get plane buffers
                    jobjectArray yuvPlanes = (jobjectArray)env->GetObjectField(jOutputBuffer, yuvPlanesField);
                    jobject alphaPlane = env->GetObjectField(jOutputBuffer, alphaPlaneField);
                    
                    if (yuvPlanes && env->GetArrayLength(yuvPlanes) >= 3) {
                        jobject yPlane = env->GetObjectArrayElement(yuvPlanes, 0);
                        jobject uPlane = env->GetObjectArrayElement(yuvPlanes, 1);
                        jobject vPlane = env->GetObjectArrayElement(yuvPlanes, 2);
                        
                        // Copy Y - pack data by removing FFmpeg padding
                        if (yPlane) {
                            uint8_t* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(yPlane));
                            if (dst) {
                                for (int y = 0; y < height; y++) {
                                    memcpy(dst + y * packedYStride,
                                           ctx->frame->data[0] + y * ctx->frame->linesize[0],
                                           width);
                                }
                            }
                        }
                        
                        // Copy U - pack data
                        if (uPlane) {
                            uint8_t* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(uPlane));
                            if (dst) {
                                for (int y = 0; y < uvHeight; y++) {
                                    memcpy(dst + y * packedUvStride,
                                           ctx->frame->data[1] + y * ctx->frame->linesize[1],
                                           uvWidth);
                                }
                            }
                        }
                        
                        // Copy V - pack data
                        if (vPlane) {
                            uint8_t* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(vPlane));
                            if (dst) {
                                for (int y = 0; y < uvHeight; y++) {
                                    memcpy(dst + y * packedUvStride,
                                           ctx->frame->data[2] + y * ctx->frame->linesize[2],
                                           uvWidth);
                                }
                            }
                        }
                        
                        // Copy Alpha - pack data
                        if (alphaPlane) {
                            uint8_t* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(alphaPlane));
                            if (dst) {
                                if (ctx->hasAlpha && ctx->frame->data[3]) {
                                    for (int y = 0; y < height; y++) {
                                        memcpy(dst + y * packedAStride,
                                               ctx->frame->data[3] + y * ctx->frame->linesize[3],
                                               width);
                                    }
                                } else {
                                    memset(dst, 255, packedAStride * height);
                                }
                            }
                        }
                    }
                }
            }
            
            return 0; // Success
        }
        
        if (ret == AVERROR_EOF) {
            return 1; // End of file
        }
        
        if (ret != AVERROR(EAGAIN)) {
            char err[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(ret, err, sizeof(err));
            ctx->lastError = std::string("Receive frame failed: ") + err;
            return -1;
        }
        
        // Need more packets
        int readRet = av_read_frame(ctx->formatCtx, ctx->packet);
        if (readRet < 0) {
            if (readRet == AVERROR_EOF) {
                // Flush decoder
                avcodec_send_packet(ctx->codecCtx, nullptr);
                continue;
            }
            return 1; // End of file or error
        }
        
        if (ctx->packet->stream_index == ctx->videoStreamIndex) {
            avcodec_send_packet(ctx->codecCtx, ctx->packet);
        }
        av_packet_unref(ctx->packet);
    }
}
