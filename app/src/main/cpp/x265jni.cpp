// A thin bridge between Kotlin and the x265 encoder: frames go in, HEVC bytes come out.
#include <jni.h>
#include <cstdint>
#include <vector>
#include "x265.h"

struct Encoder {
    x265_param *param;
    x265_encoder *encoder;
    x265_picture *in, *out;
    int width, height;
    std::vector<uint8_t> y, u, v;
    int64_t pts = 0;
    bool key = false;
};

// Copies one colour plane, shrinking it by averaging when the output is smaller.
static void plane(const uint8_t *src, int rowStride, int pixelStride, int sw, int sh, uint8_t *dst, int dw, int dh) {
    for (int y = 0; y < dh; y++) {
        int y0 = (int64_t) y * sh / dh, y1 = (int64_t) (y + 1) * sh / dh;
        if (y1 <= y0) y1 = y0 + 1;
        uint8_t *row = dst + (size_t) y * dw;
        if (sw == dw && sh == dh) {
            const uint8_t *s = src + (size_t) y * rowStride;
            for (int x = 0; x < dw; x++) row[x] = s[(size_t) x * pixelStride];
            continue;
        }
        for (int x = 0; x < dw; x++) {
            int x0 = (int64_t) x * sw / dw, x1 = (int64_t) (x + 1) * sw / dw;
            if (x1 <= x0) x1 = x0 + 1;
            uint32_t sum = 0;
            for (int j = y0; j < y1; j++)
                for (int i = x0; i < x1; i++) sum += src[(size_t) j * rowStride + (size_t) i * pixelStride];
            row[x] = (uint8_t) (sum / ((x1 - x0) * (y1 - y0)));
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
        jstring preset, jint crf, jint fullRange, jint primaries, jint transfer, jint matrix) {
    x265_param *p = x265_param_alloc();
    const char *name = env->GetStringUTFChars(preset, nullptr);
    int bad = x265_param_default_preset(p, name, nullptr);
    env->ReleaseStringUTFChars(preset, name);
    if (bad) { x265_param_free(p); return 0; }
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
    p->vui.bEnableVideoFullRangeFlag = fullRange;
    p->vui.bEnableColorDescriptionPresentFlag = 1;
    p->vui.colorPrimaries = primaries;
    p->vui.transferCharacteristics = transfer;
    p->vui.matrixCoeffs = matrix;
    x265_encoder *encoder = x265_encoder_open(p);
    if (!encoder) { x265_param_free(p); return 0; }
    Encoder *e = new Encoder();
    e->param = p;
    e->encoder = encoder;
    e->width = width;
    e->height = height;
    e->in = x265_picture_alloc();
    e->out = x265_picture_alloc();
    x265_picture_init(p, e->in);
    x265_picture_init(p, e->out);
    e->y.resize((size_t) width * height);
    e->u.resize((size_t) width * height / 4);
    e->v.resize((size_t) width * height / 4);
    return (jlong) e;
}

JNIEXPORT jbyteArray JNICALL Java_app_archivist_X265_headers(JNIEnv *env, jobject, jlong handle) {
    Encoder *e = (Encoder *) handle;
    x265_nal *nals;
    uint32_t count = 0;
    x265_encoder_headers(e->encoder, &nals, &count);
    return join(env, nals, count);
}

static jbyteArray run(JNIEnv *env, Encoder *e, x265_picture *in) {
    x265_nal *nals;
    uint32_t count = 0;
    int got = x265_encoder_encode(e->encoder, &nals, &count, in, e->out);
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
    plane(y, yRow, yPixel, sw, sh, e->y.data(), e->width, e->height);
    plane(u, uRow, uPixel, sw / 2, sh / 2, e->u.data(), e->width / 2, e->height / 2);
    plane(v, vRow, vPixel, sw / 2, sh / 2, e->v.data(), e->width / 2, e->height / 2);
    e->in->planes[0] = e->y.data();
    e->in->planes[1] = e->u.data();
    e->in->planes[2] = e->v.data();
    e->in->stride[0] = e->width;
    e->in->stride[1] = e->in->stride[2] = e->width / 2;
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
    x265_encoder_close(e->encoder);
    x265_picture_free(e->in);
    x265_picture_free(e->out);
    x265_param_free(e->param);
    delete e;
}
}
