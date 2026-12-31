#include <jni.h>

#include <mutex>
#include <new>
#include <string>
#include <unordered_map>
#include <vector>

#include "jpeg_writer.h"
#include "pano_engine.h"
#include "perf.h"

namespace {

enum { kErrMemory = 6, kErrOther = 7 };

std::mutex gLock;
std::unordered_map<std::string, pano::AnalysisPtr> gAnalyses; // çekim sırasında hazırlanan kareler

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

void throwJava(JNIEnv* env, int code, const char* msg) {
    if (env->ExceptionCheck()) return; // dinleyicinin fırlattığı istisna önceliklidir
    jclass c = env->FindClass("app/panorama13mp/StitchException");
    jmethodID ctor = env->GetMethodID(c, "<init>", "(ILjava/lang/String;)V");
    env->Throw(static_cast<jthrowable>(env->NewObject(c, ctor, code, env->NewStringUTF(msg))));
}

// C++ istisnaları JNI sınırını geçemez; hepsi StitchException'a çevrilir.
template <class F> void guarded(JNIEnv* env, F f) {
    try {
        f();
    } catch (const pano::PanoError& e) {
        throwJava(env, e.code, e.what());
    } catch (const cv::Exception& e) {
        throwJava(env, e.code == cv::Error::StsNoMem ? kErrMemory : kErrOther, e.what());
    } catch (const std::bad_alloc&) {
        throwJava(env, kErrMemory, "out of memory");
    } catch (const std::exception& e) {
        throwJava(env, kErrOther, e.what());
    }
}

struct Listener {
    JNIEnv* env;
    jobject obj;
    jmethodID method = nullptr;
    Listener(JNIEnv* e, jobject o) : env(e), obj(o) {
        if (o) method = e->GetMethodID(e->GetObjectClass(o), "onProgress", "(IF)Z");
    }
    bool operator()(pano::Stage s, float p) const {
        if (!method) return true;
        const bool go = env->CallBooleanMethod(obj, method, jint(s), jfloat(p));
        return go && !env->ExceptionCheck();
    }
};

jintArray ints(JNIEnv* env, const std::vector<int>& v) {
    jintArray a = env->NewIntArray(jsize(v.size()));
    env->SetIntArrayRegion(a, 0, jsize(v.size()), v.data());
    return a;
}

jfloatArray floats(JNIEnv* env, const std::vector<float>& v) {
    jfloatArray a = env->NewFloatArray(jsize(v.size()));
    env->SetFloatArrayRegion(a, 0, jsize(v.size()), v.data());
    return a;
}

using Handle = std::shared_ptr<pano::Canvas>;
Handle& canvas(jlong h) { return *reinterpret_cast<Handle*>(h); }

} // namespace

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_app_panorama13mp_NativeEngine_##name

JNI(void, analyze)(JNIEnv* env, jobject, jstring jpath, jboolean keepFull) {
    guarded(env, [&] {
        const std::string path = str(env, jpath);
        auto a = pano::analyzeFrame(path, pano::Options(), keepFull);
        std::lock_guard<std::mutex> g(gLock);
        gAnalyses[path] = a;
    });
}

JNI(void, trimMemory)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gLock);
    for (auto& kv : gAnalyses) pano::dropFullImage(kv.second);
}

JNI(void, clearAnalyses)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> g(gLock);
    gAnalyses.clear();
}

JNI(jobject, stitch)(JNIEnv* env, jobject, jobjectArray jpaths, jfloatArray jfocals, jfloatArray jposes,
                     jbooleanArray jhasPose, jboolean autoCrop, jboolean useGpu, jlong budget, jstring spill,
                     jobject listener) {
    jobject out = nullptr;
    guarded(env, [&] {
        const jsize n = env->GetArrayLength(jpaths);
        std::vector<float> focals(n), poses(size_t(n) * 9);
        std::vector<jboolean> has(n);
        env->GetFloatArrayRegion(jfocals, 0, n, focals.data());
        env->GetFloatArrayRegion(jposes, 0, n * 9, poses.data());
        env->GetBooleanArrayRegion(jhasPose, 0, n, has.data());
        std::vector<pano::FrameInput> in(n);
        for (jsize i = 0; i < n; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jpaths, i));
            in[i].path = str(env, s);
            env->DeleteLocalRef(s);
            in[i].focalPerLongSide = focals[i];
            in[i].hasPose = has[i];
            for (int k = 0; k < 9; ++k) in[i].pose.val[k] = poses[size_t(i) * 9 + k];
            std::lock_guard<std::mutex> g(gLock);
            auto it = gAnalyses.find(in[i].path);
            if (it != gAnalyses.end()) in[i].analysis = it->second;
        }
        pano::Options opt;
        opt.autoCrop = autoCrop;
        opt.useGpu = useGpu;
        opt.memoryBudget = budget;
        opt.spillPath = str(env, spill);
        const pano::Result r = pano::stitch(in, opt, Listener(env, listener));

        std::vector<int> sizes;
        for (auto& s : r.frameSizes) sizes.push_back(s.width), sizes.push_back(s.height);
        const pano::Stats& st = r.stats;
        std::vector<float> ms(st.stageMs, st.stageMs + pano::kStageCount);
        const std::vector<float> perf = {float(st.cores), float(st.workers), float(st.gpuMegapix), float(st.gpuMs),
                                         float(st.cpuMegapix), float(st.cpuMs), st.canvasInRam ? 1.f : 0.f,
                                         float(r.worstShift), float(r.lens)};
        jclass c = env->FindClass("app/panorama13mp/StitchOutput");
        jmethodID ctor = env->GetMethodID(c, "<init>", "(JIIFZF[I[I[I[I[F[FLjava/lang/String;Ljava/lang/String;)V");
        Handle* h = new Handle(r.canvas);
        out = env->NewObject(c, ctor, reinterpret_cast<jlong>(h), jint(r.width), jint(r.height),
                             jfloat(r.spanDegrees), jboolean(r.full360), jfloat(r.scale / r.focal), ints(env, sizes),
                             ints(env, r.placedByImage), ints(env, r.placedBySensor), ints(env, r.dropped),
                             floats(env, ms), floats(env, perf), env->NewStringUTF(st.gpuName.c_str()),
                             env->NewStringUTF(st.gpuNote.c_str()));
        if (!out) delete h;
    });
    return out;
}

JNI(void, writeJpeg)(JNIEnv* env, jobject, jlong h, jint fd, jint quality, jbyteArray japp1, jobject listener) {
    guarded(env, [&] {
        std::vector<unsigned char> app1(japp1 ? env->GetArrayLength(japp1) : 0);
        if (japp1) env->GetByteArrayRegion(japp1, 0, jsize(app1.size()), reinterpret_cast<jbyte*>(app1.data()));
        Listener l(env, listener);
        pano::writeJpegParallel(canvas(h)->mat, fd, quality, app1, pano::cpuCount(), [&](float p) {
            if (!l(pano::Stage::Encode, p)) throw pano::PanoError(pano::PanoError::Cancelled, "cancelled");
        });
    });
}

JNI(void, fillI420)(JNIEnv* env, jobject, jlong h, jbyteArray jout) {
    guarded(env, [&] {
        const cv::Mat& m = canvas(h)->mat;
        if (size_t(env->GetArrayLength(jout)) < m.total() * 3 / 2) throw std::runtime_error("buffer too small");
        // Yalnızca renk dönüşümü süresince kilitlenir; içeride JNI çağrısı yapılmaz.
        void* p = env->GetPrimitiveArrayCritical(jout, nullptr);
        if (!p) throw std::bad_alloc();
        try {
            pano::toI420(m, static_cast<unsigned char*>(p));
        } catch (...) {
            env->ReleasePrimitiveArrayCritical(jout, p, 0);
            throw;
        }
        env->ReleasePrimitiveArrayCritical(jout, p, 0);
    });
}

JNI(void, release)(JNIEnv*, jobject, jlong h) { delete reinterpret_cast<Handle*>(h); }
