// JNI bridge for the PC bench only: Signalsmith Stretch (MIT, vendored in ClubCraft) behind
// echo.music.iad1tya.playback.mix.SignalsmithNative. Interleaved float I/O.
#include <jni.h>
#include "signalsmith-stretch/signalsmith-stretch.h"
#include <cstddef>

namespace {
struct Interleaved {
  float *data;
  int channels;
  struct Channel {
    float *data;
    int c, stride;
    float &operator[](size_t i) { return data[i * stride + c]; }
    const float &operator[](size_t i) const { return data[i * stride + c]; }
  };
  Channel operator[](size_t c) { return Channel{data, (int)c, channels}; }
};
struct H {
  signalsmith::stretch::SignalsmithStretch<float> s;
  int channels;
};
H *h(jlong p) { return reinterpret_cast<H *>(p); }
}

#define F(name) Java_echo_music_iad1tya_playback_mix_SignalsmithNative_##name

extern "C" {
JNIEXPORT jlong JNICALL F(create)(JNIEnv *, jclass, jint channels, jint block, jint interval, jboolean split) {
  auto p = new H;
  p->channels = channels;
  p->s.configure(channels, block, interval, split != 0);
  return reinterpret_cast<jlong>(p);
}
JNIEXPORT void JNICALL F(destroy)(JNIEnv *, jclass, jlong p) { delete h(p); }
JNIEXPORT jint JNICALL F(inputLatency)(JNIEnv *, jclass, jlong p) { return h(p)->s.inputLatency(); }
JNIEXPORT jint JNICALL F(outputLatency)(JNIEnv *, jclass, jlong p) { return h(p)->s.outputLatency(); }
JNIEXPORT void JNICALL F(seek)(JNIEnv *env, jclass, jlong p, jfloatArray in, jint offFrames, jint frames, jdouble rate) {
  float *a = static_cast<float *>(env->GetPrimitiveArrayCritical(in, nullptr));
  Interleaved x{a + (size_t)offFrames * h(p)->channels, h(p)->channels};
  h(p)->s.seek(x, frames, rate);
  env->ReleasePrimitiveArrayCritical(in, a, JNI_ABORT);
}
JNIEXPORT void JNICALL F(process)(JNIEnv *env, jclass, jlong p, jfloatArray in, jint offFrames, jint inFrames, jfloatArray out, jint outFrames) {
  float *a = static_cast<float *>(env->GetPrimitiveArrayCritical(in, nullptr));
  float *b = static_cast<float *>(env->GetPrimitiveArrayCritical(out, nullptr));
  Interleaved x{a + (size_t)offFrames * h(p)->channels, h(p)->channels};
  Interleaved y{b, h(p)->channels};
  h(p)->s.process(x, inFrames, y, outFrames);
  env->ReleasePrimitiveArrayCritical(out, b, 0);
  env->ReleasePrimitiveArrayCritical(in, a, JNI_ABORT);
}
}
