#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include <jni.h>
#include <android/bitmap.h>
#include <mpv/client.h>

extern "C" {
    #include <libavformat/avformat.h>
    #include <libavcodec/avcodec.h>
    #include <libavutil/time.h>
    #include <libavutil/mathematics.h>
    #include <libswscale/swscale.h>
};

#include "jni_utils.h"
#include "globals.h"
#include "log.h"

#ifndef ALOGW
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#endif

extern "C" {
    jni_func(jobject, grabThumbnail, jint dimension);
    jni_func(jintArray, extractVideoThumbnail, jstring jurl, jint max_width, jint max_height, jfloat seek_fraction, jobject jcancel_flag);
};

static inline mpv_node make_node_str(const char *s)
{
    mpv_node r{};
    r.format = MPV_FORMAT_STRING;
    r.u.string = const_cast<char*>(s);
    return r;
}

jni_func(jobject, grabThumbnail, jint dimension) {
    CHECK_MPV_INIT();

    mpv_node result{};
    {
        mpv_node c{}, c_args[2];
        mpv_node_list c_array{};
        c_args[0] = make_node_str("screenshot-raw");
        c_args[1] = make_node_str("video");
        c_array.num = 2;
        c_array.values = c_args;
        c.format = MPV_FORMAT_NODE_ARRAY;
        c.u.list = &c_array;
        if (mpv_command_node(g_mpv, &c, &result) < 0) {
            ALOGE("screenshot-raw command failed");
            return NULL;
        }
    }

    // extract relevant property data from the node map mpv returns
    int w = 0, h = 0, stride = 0;
    bool format_ok = false;
    struct mpv_byte_array *data = NULL;
    do {
        if (result.format != MPV_FORMAT_NODE_MAP)
            break;
        for (int i = 0; i < result.u.list->num; i++) {
            std::string key(result.u.list->keys[i]);
            const mpv_node *val = &result.u.list->values[i];
            if (key == "w" || key == "h" || key == "stride") {
                if (val->format != MPV_FORMAT_INT64)
                    break;
                if (key == "w")
                    w = val->u.int64;
                else if (key == "h")
                    h = val->u.int64;
                else
                    stride = val->u.int64;
            } else if (key == "format") {
                if (val->format != MPV_FORMAT_STRING)
                    break;
                format_ok = !strcmp(val->u.string, "bgr0");
            } else if (key == "data") {
                if (val->format != MPV_FORMAT_BYTE_ARRAY)
                    break;
                data = val->u.ba;
            }
        }
    } while (0);
    if (!w || !h || !stride || !format_ok || !data) {
        ALOGE("extracting data failed");
        mpv_free_node_contents(&result);
        return NULL;
    }
    ALOGV("screenshot w:%d h:%d stride:%d", w, h, stride);

    // crop to square
    int crop_left = 0, crop_top = 0;
    int new_w = w, new_h = h;
    if (w > h) {
        crop_left = (w - h) / 2;
        new_w = h;
    } else {
        crop_top = (h - w) / 2;
        new_h = w;
    }
    ALOGV("cropped w:%u h:%u", new_w, new_h);

    uint8_t *new_data = reinterpret_cast<uint8_t*>(data->data);
    new_data += crop_left * sizeof(uint32_t); // move begin rightwards
    new_data += stride * crop_top; // move begin downwards

    // convert & scale to appropriate size
    struct SwsContext *ctx = sws_getContext(
        new_w, new_h, AV_PIX_FMT_BGR0,
        dimension, dimension, AV_PIX_FMT_RGB32,
        SWS_BICUBIC, NULL, NULL, NULL);
    if (!ctx) {
        mpv_free_node_contents(&result);
        return NULL;
    }

    jintArray arr = env->NewIntArray(dimension * dimension);
    jint *scaled = env->GetIntArrayElements(arr, NULL);

    uint8_t *src_p[4] = { new_data }, *dst_p[4] = { (uint8_t*) scaled };
    int src_stride[4] = { stride },
        dst_stride[4] = { (int) sizeof(jint) * dimension };
    sws_scale(ctx, src_p, src_stride, 0, new_h, dst_p, dst_stride);
    sws_freeContext(ctx);

    mpv_free_node_contents(&result); // frees data->data

    // create android.graphics.Bitmap
    env->ReleaseIntArrayElements(arr, scaled, 0);

    jobject bitmap_config =
        env->GetStaticObjectField(android_graphics_Bitmap_Config, android_graphics_Bitmap_Config_ARGB_8888);
    jobject bitmap =
        env->CallStaticObjectMethod(android_graphics_Bitmap, android_graphics_Bitmap_createBitmap,
        arr, dimension, dimension, bitmap_config);
    env->DeleteLocalRef(arr);
    env->DeleteLocalRef(bitmap_config);

    return bitmap;
}

namespace {

struct ThumbInterruptCtx {
    JNIEnv *env;
    jobject cancel_flag;
    jmethodID cancel_get_mid;
    int64_t deadline_us;
    int checks;
    bool aborted;
    bool timed_out;
    bool cancelled;
};

int thumb_interrupt_cb(void *opaque) {
    ThumbInterruptCtx *ctx = reinterpret_cast<ThumbInterruptCtx *>(opaque);
    if (!ctx) return 0;
    if (ctx->aborted) return 1;
    if ((++ctx->checks & 7) != 0) return 0;
    if (av_gettime_relative() >= ctx->deadline_us) {
        ctx->timed_out = true;
        ctx->aborted = true;
        return 1;
    }
    if (ctx->env && ctx->cancel_flag && ctx->cancel_get_mid) {
        jboolean cancelled = ctx->env->CallBooleanMethod(ctx->cancel_flag, ctx->cancel_get_mid);
        if (ctx->env->ExceptionCheck()) {
            ctx->env->ExceptionClear();
            return 0;
        }
        if (cancelled) {
            ctx->cancelled = true;
            ctx->aborted = true;
            return 1;
        }
    }
    return 0;
}

struct ThumbResources {
    JNIEnv *env;
    jstring jurl;
    const char *url_chars;
    AVDictionary *opts;
    AVFormatContext *fmt_ctx;
    AVCodecContext *dec_ctx;
    AVPacket *pkt;
    AVFrame *frame;
    SwsContext *sws;

    ~ThumbResources() {
        if (sws) sws_freeContext(sws);
        if (frame) av_frame_free(&frame);
        if (pkt) av_packet_free(&pkt);
        if (dec_ctx) avcodec_free_context(&dec_ctx);
        if (fmt_ctx) avformat_close_input(&fmt_ctx);
        if (opts) av_dict_free(&opts);
        if (env && jurl && url_chars) env->ReleaseStringUTFChars(jurl, url_chars);
    }
};

bool decode_one_video_frame(
    AVFormatContext *fmt_ctx,
    AVCodecContext *dec_ctx,
    int video_idx,
    AVPacket *pkt,
    AVFrame *frame,
    int max_video_packets,
    ThumbInterruptCtx *ictx
) {
    int video_packets = 0;
    int total_packets = 0;
    const int max_total_packets = max_video_packets * 6;
    while (video_packets < max_video_packets && total_packets < max_total_packets) {
        if (thumb_interrupt_cb(ictx)) return false;
        int ret = av_read_frame(fmt_ctx, pkt);
        if (ret < 0) break;
        total_packets++;
        if (pkt->stream_index != video_idx) {
            av_packet_unref(pkt);
            continue;
        }
        video_packets++;
        int send_ret = avcodec_send_packet(dec_ctx, pkt);
        av_packet_unref(pkt);
        if (send_ret < 0 && send_ret != AVERROR(EAGAIN) && send_ret != AVERROR_INVALIDDATA) {
            break;
        }
        while (true) {
            int recv_ret = avcodec_receive_frame(dec_ctx, frame);
            if (recv_ret == 0) {
                if (frame->width > 0 && frame->height > 0) {
                    return true;
                }
                av_frame_unref(frame);
            } else {
                break;
            }
        }
    }
    if (!thumb_interrupt_cb(ictx) && avcodec_send_packet(dec_ctx, NULL) >= 0) {
        while (avcodec_receive_frame(dec_ctx, frame) == 0) {
            if (frame->width > 0 && frame->height > 0) {
                return true;
            }
            av_frame_unref(frame);
        }
    }
    return false;
}

} // namespace

jni_func(jintArray, extractVideoThumbnail, jstring jurl, jint max_width, jint max_height, jfloat seek_fraction, jobject jcancel_flag) {
    (void)obj;
    if (!jurl || max_width <= 0 || max_height <= 0) return NULL;

    ThumbResources res = {};
    res.env = env;
    res.jurl = jurl;
    res.url_chars = env->GetStringUTFChars(jurl, NULL);
    if (!res.url_chars || !res.url_chars[0]) return NULL;

    jmethodID cancel_get_mid = NULL;
    if (jcancel_flag) {
        jclass cls = env->GetObjectClass(jcancel_flag);
        if (cls) {
            cancel_get_mid = env->GetMethodID(cls, "get", "()Z");
            env->DeleteLocalRef(cls);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cancel_get_mid = NULL;
        }
    }

    static std::once_flag g_av_net_once;
    std::call_once(g_av_net_once, [] { avformat_network_init(); });

    ThumbInterruptCtx ictx = {};
    ictx.env = env;
    ictx.cancel_flag = jcancel_flag;
    ictx.cancel_get_mid = cancel_get_mid;
    ictx.deadline_us = av_gettime_relative() + 12000000LL;

    if (thumb_interrupt_cb(&ictx)) return NULL;

    res.fmt_ctx = avformat_alloc_context();
    if (!res.fmt_ctx) return NULL;
    res.fmt_ctx->interrupt_callback.callback = thumb_interrupt_cb;
    res.fmt_ctx->interrupt_callback.opaque = &ictx;
    // Cap header probe sizes so network extracts only read the container index and keyframe range.
    res.fmt_ctx->probesize = 512 * 1024;
    res.fmt_ctx->max_analyze_duration = 1 * AV_TIME_BASE;
    res.fmt_ctx->flags |= AVFMT_FLAG_FAST_SEEK;

    av_dict_set(&res.opts, "seekable", "1", 0);
    av_dict_set(&res.opts, "multiple_requests", "1", 0);
    av_dict_set(&res.opts, "reconnect", "0", 0);
    av_dict_set(&res.opts, "rw_timeout", "8000000", 0);
    av_dict_set(&res.opts, "timeout", "8000000", 0);
    av_dict_set(&res.opts, "user_agent", "mpv-android-thumb/1.0", 0);

    int open_ret = avformat_open_input(&res.fmt_ctx, res.url_chars, NULL, &res.opts);
    if (open_ret < 0) {
        if (!ictx.cancelled) {
            char errbuf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(open_ret, errbuf, sizeof(errbuf));
            ALOGW("extractVideoThumbnail: open failed url=%s timed_out=%d err=%s", res.url_chars, ictx.timed_out ? 1 : 0, errbuf);
        }
        return NULL;
    }
    int info_ret = avformat_find_stream_info(res.fmt_ctx, NULL);
    if (info_ret < 0) {
        if (!ictx.cancelled) {
            char errbuf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(info_ret, errbuf, sizeof(errbuf));
            ALOGW("extractVideoThumbnail: stream_info failed url=%s timed_out=%d err=%s", res.url_chars, ictx.timed_out ? 1 : 0, errbuf);
        }
        return NULL;
    }

    int video_idx = -1;
    for (unsigned int i = 0; i < res.fmt_ctx->nb_streams; i++) {
        AVStream *st = res.fmt_ctx->streams[i];
        if (st->codecpar->codec_type != AVMEDIA_TYPE_VIDEO) continue;
        if (st->disposition & AV_DISPOSITION_ATTACHED_PIC) continue;
        if (video_idx < 0 || (st->disposition & AV_DISPOSITION_DEFAULT)) {
            video_idx = static_cast<int>(i);
            if (st->disposition & AV_DISPOSITION_DEFAULT) break;
        }
    }
    if (video_idx < 0) {
        if (!ictx.cancelled) ALOGW("extractVideoThumbnail: no video stream url=%s", res.url_chars);
        return NULL;
    }

    for (unsigned int i = 0; i < res.fmt_ctx->nb_streams; i++) {
        if (static_cast<int>(i) != video_idx) {
            res.fmt_ctx->streams[i]->discard = AVDISCARD_ALL;
        }
    }

    AVStream *video_stream = res.fmt_ctx->streams[video_idx];
    const AVCodec *codec = avcodec_find_decoder(video_stream->codecpar->codec_id);
    if (!codec) {
        if (!ictx.cancelled) ALOGW("extractVideoThumbnail: missing decoder codec_id=%d url=%s", video_stream->codecpar->codec_id, res.url_chars);
        return NULL;
    }

    res.dec_ctx = avcodec_alloc_context3(codec);
    if (!res.dec_ctx) return NULL;
    if (avcodec_parameters_to_context(res.dec_ctx, video_stream->codecpar) < 0) return NULL;

    res.dec_ctx->thread_count = 2;
    res.dec_ctx->thread_type = FF_THREAD_SLICE;
    res.dec_ctx->skip_loop_filter = AVDISCARD_ALL;
    res.dec_ctx->skip_frame = AVDISCARD_NONKEY;
    res.dec_ctx->flags2 |= AV_CODEC_FLAG2_FAST;

    int codec_ret = avcodec_open2(res.dec_ctx, codec, NULL);
    if (codec_ret < 0) {
        if (!ictx.cancelled) {
            char errbuf[AV_ERROR_MAX_STRING_SIZE];
            av_strerror(codec_ret, errbuf, sizeof(errbuf));
            ALOGW("extractVideoThumbnail: avcodec_open2 failed url=%s err=%s", res.url_chars, errbuf);
        }
        return NULL;
    }

    res.pkt = av_packet_alloc();
    res.frame = av_frame_alloc();
    if (!res.pkt || !res.frame) return NULL;

    double clamped_frac = std::max(0.0, std::min(0.9, static_cast<double>(seek_fraction)));
    int64_t duration_us = res.fmt_ctx->duration;
    if (duration_us <= 0 && video_stream->duration != AV_NOPTS_VALUE && video_stream->time_base.den > 0) {
        duration_us = av_rescale_q(video_stream->duration, video_stream->time_base, AV_TIME_BASE_Q);
    }
    int64_t base_start = (res.fmt_ctx->start_time != AV_NOPTS_VALUE) ? res.fmt_ctx->start_time : 0;

    bool did_seek = false;
    if (duration_us > 0) {
        int64_t target_ts = base_start + static_cast<int64_t>(static_cast<double>(duration_us) * clamped_frac);
        did_seek = av_seek_frame(res.fmt_ctx, -1, target_ts, AVSEEK_FLAG_BACKWARD) >= 0;
    } else if (res.fmt_ctx->pb != NULL) {
        int64_t fsize = avio_size(res.fmt_ctx->pb);
        if (fsize > 65536) {
            int64_t byte_pos = static_cast<int64_t>(static_cast<double>(fsize) * clamped_frac);
            did_seek = av_seek_frame(res.fmt_ctx, -1, byte_pos, AVSEEK_FLAG_BYTE) >= 0;
        }
    }
    avcodec_flush_buffers(res.dec_ctx);

    bool got_frame = decode_one_video_frame(
        res.fmt_ctx, res.dec_ctx, video_idx, res.pkt, res.frame, 48, &ictx);

    if (!got_frame && !ictx.aborted) {
        res.dec_ctx->skip_frame = AVDISCARD_DEFAULT;
        if (did_seek) {
            av_seek_frame(res.fmt_ctx, -1, base_start, AVSEEK_FLAG_BACKWARD);
        }
        avcodec_flush_buffers(res.dec_ctx);
        got_frame = decode_one_video_frame(
            res.fmt_ctx, res.dec_ctx, video_idx, res.pkt, res.frame, 48, &ictx);
    }
    if (!got_frame || res.frame->format < 0) {
        if (!ictx.cancelled) ALOGW("extractVideoThumbnail: decode failed url=%s timed_out=%d", res.url_chars, ictx.timed_out ? 1 : 0);
        return NULL;
    }

    double display_w = static_cast<double>(res.frame->width);
    double display_h = static_cast<double>(res.frame->height);
    if (res.frame->sample_aspect_ratio.num > 0 && res.frame->sample_aspect_ratio.den > 0) {
        display_w *= static_cast<double>(res.frame->sample_aspect_ratio.num) /
                     static_cast<double>(res.frame->sample_aspect_ratio.den);
    }
    if (display_w <= 0.0 || display_h <= 0.0) return NULL;

    double scale = std::min(
        1.0,
        std::min(static_cast<double>(max_width) / display_w, static_cast<double>(max_height) / display_h)
    );
    int out_w = std::min(static_cast<int>(max_width), std::max(1, static_cast<int>(std::lround(display_w * scale))));
    int out_h = std::min(static_cast<int>(max_height), std::max(1, static_cast<int>(std::lround(display_h * scale))));

    res.sws = sws_getContext(
        res.frame->width, res.frame->height, static_cast<AVPixelFormat>(res.frame->format),
        out_w, out_h, AV_PIX_FMT_RGB32,
        SWS_FAST_BILINEAR, NULL, NULL, NULL
    );
    if (!res.sws) return NULL;

    jint duration_sec = 0;
    if (duration_us > 0) {
        int64_t rounded = (duration_us + 500000LL) / 1000000LL;
        duration_sec = static_cast<jint>(std::min<int64_t>(INT32_MAX, std::max<int64_t>(0, rounded)));
    }

    std::vector<jint> out_buf(static_cast<size_t>(3 + out_w * out_h));
    out_buf[0] = out_w;
    out_buf[1] = out_h;
    uint8_t *dst_p[4] = { reinterpret_cast<uint8_t *>(out_buf.data() + 2), NULL, NULL, NULL };
    int dst_stride[4] = { static_cast<int>(sizeof(jint)) * out_w, 0, 0, 0 };
    if (sws_scale(res.sws, res.frame->data, res.frame->linesize, 0, res.frame->height, dst_p, dst_stride) <= 0) {
        return NULL;
    }
    out_buf[static_cast<size_t>(2 + out_w * out_h)] = duration_sec;

    jintArray result = env->NewIntArray(static_cast<jsize>(out_buf.size()));
    if (!result) return NULL;
    env->SetIntArrayRegion(result, 0, static_cast<jsize>(out_buf.size()), out_buf.data());
    return result;
}
