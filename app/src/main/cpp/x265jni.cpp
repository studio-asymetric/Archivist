// A thin bridge between Kotlin and the x265 encoder: frames go in, HEVC bytes come out.
#include <jni.h>
#include <cstdint>
#include <vector>
#include <memory>
#include "tone.h"
#include "x265.h"

struct Encoder {
    const x265_api *api; // the 8-bit or the 10-bit build of x265
    x265_param *param;
    x265_encoder *encoder;
    x265_picture *in, *out;
    int width, height, depth;
    std::vector<uint8_t> y, u, v;
    std::unique_ptr<ToneMap> tone; // set when HDR is turned into ordinary colours
    std::vector<uint16_t> hy, hu, hv;
    int64_t pts = 0;
    bool key = false;
};

// Copies one colour plane, shrinking it by averaging when the output is smaller.
// 10-bit frames arrive with each value in the upper bits of two bytes (P010), so they are shifted down.
template <typename T>
static void plane(const uint8_t *src, int rowStride, int pixelStride, int sw, int sh, T *dst, int dw, int dh) {
    const int shift = sizeof(T) == 2 ? 6 : 0;
    for (int y = 0; y < dh; y++) {
        int y0 = (int64_t) y * sh / dh, y1 = (int64_t) (y + 1) * sh / dh;
        if (y1 <= y0) y1 = y0 + 1;
        T *row = dst + (size_t) y * dw;
        if (sw == dw && sh == dh) {
            const uint8_t *s = src + (size_t) y * rowStride;
            for (int x = 0; x < dw; x++) row[x] = (T) (*(const T *) (s + (size_t) x * pixelStride) >> shift);
            continue;
        }
        for (int x = 0; x < dw; x++) {
            int x0 = (int64_t) x * sw / dw, x1 = (int64_t) (x + 1) * sw / dw;
            if (x1 <= x0) x1 = x0 + 1;
            uint32_t sum = 0;
            for (int j = y0; j < y1; j++)
                for (int i = x0; i < x1; i++)
                    sum += *(const T *) (src + (size_t) j * rowStride + (size_t) i * pixelStride) >> shift;
            row[x] = (T) (sum / ((x1 - x0) * (y1 - y0)));
        }
    }
}

static jbyteArray join(JNIEnv *env, x265_nal *nals, uint32_t count) {
    size_t total = 0;
    for (uint32_t i = 0; i < count; i++) total += nals[i].sizeBytes;
    jbyteArray result = env->NewByteArray((jsize) total);
    size_t at = 0;
    for (uint32_t i = 0; i < count; i++) {
        env->SetByteArrayRegion(result, (jsize) at, (jsize) nals[i].sizeBytes, (const jbyte *) nals[i].payload);
        at += nals[i].sizeBytes;
    }
    return result;
}

extern "C" {

JNIEXPORT jlong JNICALL Java_app_archivist_X265_open(JNIEnv *env, jobject, jint width, jint height, jint fps,
        jstring preset, jfloat crf, jint fullRange, jint primaries, jint transfer, jint matrix, jint depth, jint tone,
        jstring display, jstring light) {
    const x265_api *api = x265_api_get(depth);
    if (!api) return 0;
    x265_param *p = api->param_alloc();
    const char *name = env->GetStringUTFChars(preset, nullptr);
    int bad = api->param_default_preset(p, name, nullptr);
    env->ReleaseStringUTFChars(preset, name);
    if (bad) { api->param_free(p); return 0; }
    p->sourceWidth = width;
    p->sourceHeight = height;
    p->fpsNum = fps;
    p->fpsDenom = 1;
    p->internalCsp = X265_CSP_I420;
    p->rc.rateControlMode = X265_RC_CRF;
    p->rc.rfConstant = crf;
    p->bRepeatHeaders = 1;
    p->bAnnexB = 1;
    p->logLevel = X265_LOG_WARNING;
    p->vui.bEnableVideoSignalTypePresentFlag = 1;
    p->vui.bEnableVideoFullRangeFlag = tone ? 0 : fullRange;
    p->vui.bEnableColorDescriptionPresentFlag = 1;
    p->vui.colorPrimaries = primaries;
    p->vui.transferCharacteristics = transfer;
    p->vui.matrixCoeffs = matrix;
    // HDR10 files also say what kind of screen they were made on; players need that to look right.
    const std::pair<const char *, jstring> extras[] = {{"master-display", display}, {"max-cll", light}};
    for (const auto &extra : extras) {
        const char *value = env->GetStringUTFChars(extra.second, nullptr);
        if (value[0]) {
            api->param_parse(p, extra.first, value);
            api->param_parse(p, "hdr10", "1");
        }
        env->ReleaseStringUTFChars(extra.second, value);
    }
    x265_encoder *encoder = api->encoder_open(p);
    if (!encoder) { api->param_free(p); return 0; }
    Encoder *e = new Encoder();
    e->api = api;
    e->depth = depth;
    e->param = p;
    e->encoder = encoder;
    e->width = width;
    e->height = height;
    e->in = api->picture_alloc();
    e->out = api->picture_alloc();
    api->picture_init(p, e->in);
    api->picture_init(p, e->out);
    size_t bytes = depth > 8 ? 2 : 1;
    e->y.resize((size_t) width * height * bytes);
    e->u.resize((size_t) width * height / 4 * bytes);
    e->v.resize((size_t) width * height / 4 * bytes);
    if (tone) {
        e->tone = std::make_unique<ToneMap>(fullRange != 0);
        e->hy.resize((size_t) width * height);
        e->hu.resize((size_t) width * height / 4);
        e->hv.resize((size_t) width * height / 4);
    }
    return (jlong) e;
}

JNIEXPORT jbyteArray JNICALL Java_app_archivist_X265_headers(JNIEnv *env, jobject, jlong handle) {
    Encoder *e = (Encoder *) handle;
    x265_nal *nals;
    uint32_t count = 0;
    e->api->encoder_headers(e->encoder, &nals, &count);
    return join(env, nals, count);
}

static jbyteArray run(JNIEnv *env, Encoder *e, x265_picture *in) {
    x265_nal *nals;
    uint32_t count = 0;
    int got = e->api->encoder_encode(e->encoder, &nals, &count, in, e->out);
    if (got < 0) {
        env->ThrowNew(env->FindClass("java/io/IOException"), "x265 failed to encode");
        return nullptr;
    }
    if (got == 0 || count == 0) return nullptr;
    e->pts = e->out->pts;
    e->key = IS_X265_TYPE_I(e->out->sliceType);
    return join(env, nals, count);
}

JNIEXPORT jbyteArray JNICALL Java_app_archivist_X265_encode(JNIEnv *env, jobject, jlong handle,
        jobject yb, jint yRow, jint yPixel, jobject ub, jint uRow, jint uPixel, jobject vb, jint vRow, jint vPixel,
        jint left, jint top, jint sw, jint sh, jlong pts) {
    Encoder *e = (Encoder *) handle;
    auto *y = (const uint8_t *) env->GetDirectBufferAddress(yb) + (size_t) top * yRow + (size_t) left * yPixel;
    auto *u = (const uint8_t *) env->GetDirectBufferAddress(ub) + (size_t) (top / 2) * uRow + (size_t) (left / 2) * uPixel;
    auto *v = (const uint8_t *) env->GetDirectBufferAddress(vb) + (size_t) (top / 2) * vRow + (size_t) (left / 2) * vPixel;
    int w = e->width, h = e->height;
    if (e->tone) {
        plane(y, yRow, yPixel, sw, sh, e->hy.data(), w, h);
        plane(u, uRow, uPixel, sw / 2, sh / 2, e->hu.data(), w / 2, h / 2);
        plane(v, vRow, vPixel, sw / 2, sh / 2, e->hv.data(), w / 2, h / 2);
        e->tone->frame(e->hy.data(), e->hu.data(), e->hv.data(), e->y.data(), e->u.data(), e->v.data(), w, h);
    } else if (e->depth > 8) {
        plane(y, yRow, yPixel, sw, sh, (uint16_t *) e->y.data(), w, h);
        plane(u, uRow, uPixel, sw / 2, sh / 2, (uint16_t *) e->u.data(), w / 2, h / 2);
        plane(v, vRow, vPixel, sw / 2, sh / 2, (uint16_t *) e->v.data(), w / 2, h / 2);
    } else {
        plane(y, yRow, yPixel, sw, sh, e->y.data(), w, h);
        plane(u, uRow, uPixel, sw / 2, sh / 2, e->u.data(), w / 2, h / 2);
        plane(v, vRow, vPixel, sw / 2, sh / 2, e->v.data(), w / 2, h / 2);
    }
    e->in->planes[0] = e->y.data();
    e->in->planes[1] = e->u.data();
    e->in->planes[2] = e->v.data();
    int bytes = e->depth > 8 ? 2 : 1;
    e->in->stride[0] = w * bytes;
    e->in->stride[1] = e->in->stride[2] = w / 2 * bytes;
    e->in->pts = pts;
    return run(env, e, e->in);
}

/** Returns the frames x265 is still holding, one per call, then null. */
JNIEXPORT jbyteArray JNICALL Java_app_archivist_X265_flush(JNIEnv *env, jobject, jlong handle) {
    return run(env, (Encoder *) handle, nullptr);
}

JNIEXPORT jlong JNICALL Java_app_archivist_X265_pts(JNIEnv *, jobject, jlong handle) { return ((Encoder *) handle)->pts; }
JNIEXPORT jboolean JNICALL Java_app_archivist_X265_key(JNIEnv *, jobject, jlong handle) { return ((Encoder *) handle)->key; }

JNIEXPORT void JNICALL Java_app_archivist_X265_close(JNIEnv *, jobject, jlong handle) {
    Encoder *e = (Encoder *) handle;
    e->api->encoder_close(e->encoder);
    e->api->picture_free(e->in);
    e->api->picture_free(e->out);
    e->api->param_free(e->param);
    delete e;
}
}
