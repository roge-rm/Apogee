// The calls Kotlin makes into the sound engine (com.rm.apogee.audio.Synth), the same on Android and
// desktop. Each platform's engine file opens the device.
#include <jni.h>

#include <algorithm>
#include <mutex>
#include <utility>
#include <vector>

#include "engine.h"
#include "synth/music_thread.h"
#include "synth/synth.h"

namespace {

/** Decodes the music. Made with the synth the first time it's wanted and kept as long, by the game thread. */
apogee::MusicThread* music(bool make) {
    static std::mutex mutex;
    static apogee::MusicThread* thread = nullptr;
    std::lock_guard<std::mutex> lock(mutex);
    apogee::Synth* synth = apogee::engineSynth();
    if (!thread && make && synth) thread = new apogee::MusicThread(synth->music);
    return thread;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_rm_apogee_audio_Synth_nativeStart(JNIEnv*, jobject, jint voiceBudget) {
    const bool started = apogee::engineStart(voiceBudget);
    if (apogee::MusicThread* thread = music(false)) thread->pause(false);
    return started ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeStop(JNIEnv*, jobject) {
    apogee::engineStop();
    if (apogee::MusicThread* thread = music(false)) {
        thread->play(0, 0, 0.0f);
        thread->pause(true);
    }
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativePause(JNIEnv*, jobject, jboolean paused) {
    apogee::enginePause(paused == JNI_TRUE);
    if (apogee::MusicThread* thread = music(false)) thread->pause(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeScene(JNIEnv* env, jobject, jint count, jintArray keys, jintArray recipes,
                                                 jintArray flags, jfloatArray params) {
    apogee::Synth* synth = apogee::engineSynth();
    if (!synth) return;
    apogee::Scene scene;
    scene.count = std::min(static_cast<int>(count), apogee::kMaxSceneEntries);
    // Copy only the entries in use onto the stack, not the whole arrays.
    jint k[apogee::kMaxSceneEntries];
    jint r[apogee::kMaxSceneEntries];
    jint f[apogee::kMaxSceneEntries];
    jfloat p[apogee::kMaxSceneEntries * apogee::kParams];
    if (scene.count > 0) {
        env->GetIntArrayRegion(keys, 0, scene.count, k);
        env->GetIntArrayRegion(recipes, 0, scene.count, r);
        env->GetIntArrayRegion(flags, 0, scene.count, f);
        env->GetFloatArrayRegion(params, 0, scene.count * apogee::kParams, p);
    }
    for (int i = 0; i < scene.count; ++i) {
        scene.entries[i].key = k[i];
        scene.entries[i].recipe = r[i];
        scene.entries[i].flags = f[i];
        for (int j = 0; j < apogee::kParams; ++j) scene.entries[i].p[j] = p[i * apogee::kParams + j];
    }
    synth->publishScene(scene);
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeEvent(JNIEnv* env, jobject, jint recipe, jint flags, jint seed, jfloat delay,
                                                 jfloatArray params) {
    apogee::Synth* synth = apogee::engineSynth();
    if (!synth) return;
    apogee::Event event;
    event.recipe = recipe;
    event.flags = flags;
    event.seed = static_cast<uint32_t>(seed);
    event.delay = delay;
    jfloat* p = env->GetFloatArrayElements(params, nullptr);
    for (int j = 0; j < apogee::kParams; ++j) event.p[j] = p[j];
    env->ReleaseFloatArrayElements(params, p, JNI_ABORT);
    synth->pushEvent(event);
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeBusGains(JNIEnv* env, jobject, jfloatArray gains) {
    apogee::Synth* synth = apogee::engineSynth();
    if (!synth) return;
    jfloat* g = env->GetFloatArrayElements(gains, nullptr);
    float copy[apogee::bus::COUNT];
    for (int b = 0; b < apogee::bus::COUNT; ++b) copy[b] = g[b];
    env->ReleaseFloatArrayElements(gains, g, JNI_ABORT);
    synth->setBusGains(copy);
}

JNIEXPORT jint JNICALL
Java_com_rm_apogee_audio_Synth_nativeActiveVoices(JNIEnv*, jobject) {
    apogee::Synth* synth = apogee::engineSynth();
    return synth ? synth->activeVoices() : 0;
}

JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeRoom(JNIEnv*, jobject, jfloat amount) {
    if (apogee::Synth* synth = apogee::engineSynth()) synth->setRoom(amount);
}

/** Fades to a piece of music, or out with 0. See MusicPlayer::play. */
JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeMusic(JNIEnv*, jobject, jint piece, jint start, jfloat fadeSeconds) {
    if (apogee::MusicThread* thread = music(piece != 0)) thread->play(piece, start, fadeSeconds);
}

/** A piece's file. Null or empty if there isn't one. */
JNIEXPORT void JNICALL
Java_com_rm_apogee_audio_Synth_nativeMusicLoad(JNIEnv* env, jobject, jint piece, jbyteArray file) {
    apogee::MusicThread* thread = music(true);
    if (!thread) return;
    std::vector<uint8_t> bytes(file ? static_cast<size_t>(env->GetArrayLength(file)) : 0);
    if (!bytes.empty()) env->GetByteArrayRegion(file, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
    thread->load(piece, std::move(bytes));
}

}  // extern "C"
