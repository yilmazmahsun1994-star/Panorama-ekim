#include "gpu_warper.h"

#include <EGL/egl.h>
#include <GLES3/gl3.h>

#include <condition_variable>
#include <deque>
#include <list>
#include <mutex>
#include <thread>
#include <vector>

namespace pano {
namespace {

const char* kVertex = R"(#version 300 es
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
})";

// Trigonometri dokudan okunur: GLSL ES'te sin/cos hatası ~5e-4 rad olabilir, bu 3300 px odakta 1.6 px eder.
const char* kFragment = R"(#version 300 es
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D uSrc;
uniform sampler2D uRay;      // sütun başına (x, y, z) bileşenleri
uniform sampler2D uLanczos;  // 2 x 257 RGBA32F
uniform vec3 uRowBase;       // satıra bağlı bileşen: base + y * step
uniform vec3 uRowStep;
uniform vec2 uCenter;
uniform vec2 uLens;          // mercek bozulması: katsayı, r² sınırı
uniform ivec2 uSize;
out vec4 color;
vec3 row(int x0, int x1, int x2, int x3, int x4, int x5, int x6, int x7, int y, vec4 a, vec4 b) {
    y = clamp(y, 0, uSize.y - 1);
    return a.x * texelFetch(uSrc, ivec2(x0, y), 0).rgb + a.y * texelFetch(uSrc, ivec2(x1, y), 0).rgb
         + a.z * texelFetch(uSrc, ivec2(x2, y), 0).rgb + a.w * texelFetch(uSrc, ivec2(x3, y), 0).rgb
         + b.x * texelFetch(uSrc, ivec2(x4, y), 0).rgb + b.y * texelFetch(uSrc, ivec2(x5, y), 0).rgb
         + b.z * texelFetch(uSrc, ivec2(x6, y), 0).rgb + b.w * texelFetch(uSrc, ivec2(x7, y), 0).rgb;
}
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 d = texelFetch(uRay, ivec2(p.x, 0), 0).xyz + uRowBase + float(p.y) * uRowStep;
    vec2 s = d.xy / d.z;
    s = d.z > 1e-6 ? s * (1.0 + uLens.x * min(dot(s, s), uLens.y)) + uCenter : vec2(-1e4);
    vec2 hi = vec2(uSize - 1);
    bool inside = s.x >= 0.0 && s.y >= 0.0 && s.x <= hi.x && s.y <= hi.y;
    s = clamp(s, vec2(-8.0), hi + 8.0);
    vec2 f = floor(s);
    ivec2 ph = ivec2((s - f) * 256.0 + 0.5);
    ivec2 b = ivec2(f) - 3;
    vec4 xa = texelFetch(uLanczos, ivec2(0, ph.x), 0), xb = texelFetch(uLanczos, ivec2(1, ph.x), 0);
    vec4 ya = texelFetch(uLanczos, ivec2(0, ph.y), 0), yb = texelFetch(uLanczos, ivec2(1, ph.y), 0);
    int m = uSize.x - 1;
    int x0 = clamp(b.x, 0, m), x1 = clamp(b.x + 1, 0, m), x2 = clamp(b.x + 2, 0, m), x3 = clamp(b.x + 3, 0, m);
    int x4 = clamp(b.x + 4, 0, m), x5 = clamp(b.x + 5, 0, m), x6 = clamp(b.x + 6, 0, m), x7 = clamp(b.x + 7, 0, m);
    vec3 c = ya.x * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y, xa, xb)
           + ya.y * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 1, xa, xb)
           + ya.z * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 2, xa, xb)
           + ya.w * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 3, xa, xb)
           + yb.x * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 4, xa, xb)
           + yb.y * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 5, xa, xb)
           + yb.z * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 6, xa, xb)
           + yb.w * row(x0, x1, x2, x3, x4, x5, x6, x7, b.y + 7, xa, xb);
    color = vec4(c, inside ? 1.0 : 0.0);
})";

struct Job {
    int key;
    const cv::Mat* src;
    const WarpGeometry* geom;
    cv::Rect roi;
    cv::Mat* dst;
    bool done = false, ok = false;
};

constexpr int kTextureCache = 3;
constexpr int kRowsPerDraw = 128; // uzun çizimler mobil sürücülerin zaman aşımına takılmasın
constexpr size_t kQueueDepth = 2;

} // namespace

struct GpuWarper::Impl {
    int maxSource, maxRegion;
    mutable std::mutex m;
    std::condition_variable wake, finished;
    std::deque<Job*> queue;
    size_t inFlight = 0;
    bool stop = false, initialized = false, usable = false, verified = false;
    std::string renderer, note;
    std::thread thread;

    // Yalnızca GL iş parçacığında kullanılır
    EGLDisplay dpy = EGL_NO_DISPLAY;
    EGLContext ctx = EGL_NO_CONTEXT;
    EGLSurface surf = EGL_NO_SURFACE;
    GLuint program = 0, fbo = 0, target = 0, rayTex = 0, lutTex = 0;
    GLint uRowBase = -1, uRowStep = -1, uCenter = -1, uSize = -1, uLens = -1;
    struct Texture { int key; GLuint id; cv::Size size; };
    std::list<Texture> textures;

    static GLuint compile(GLenum type, const char* src, std::string& err) {
        GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &src, nullptr);
        glCompileShader(s);
        GLint ok = 0;
        glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char log[512] = {0};
            glGetShaderInfoLog(s, sizeof log, nullptr, log);
            err = std::string("shader: ") + log;
            glDeleteShader(s);
            return 0;
        }
        return s;
    }

    static GLuint makeTexture() {
        GLuint t = 0;
        glGenTextures(1, &t);
        glBindTexture(GL_TEXTURE_2D, t);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return t;
    }

    std::string init() {
        dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (dpy == EGL_NO_DISPLAY || !eglInitialize(dpy, nullptr, nullptr)) return "EGL yok";
        eglBindAPI(EGL_OPENGL_ES_API);
        const EGLint cfgAttr[] = {EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                                  EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLConfig cfg;
        EGLint count = 0;
        if (!eglChooseConfig(dpy, cfgAttr, &cfg, 1, &count) || count < 1) return "OpenGL ES 3 yok";
        const EGLint ctxAttr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctxAttr);
        if (ctx == EGL_NO_CONTEXT) return "OpenGL ES 3 bağlamı açılamadı";
        const EGLint pb[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        surf = eglCreatePbufferSurface(dpy, cfg, pb);
        if (surf == EGL_NO_SURFACE || !eglMakeCurrent(dpy, surf, surf, ctx)) return "EGL yüzeyi açılamadı";

        const char* name = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
        {
            std::lock_guard<std::mutex> g(m);
            renderer = name ? name : "?";
        }
        GLint maxTex = 0;
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTex);
        if (maxTex < maxSource || maxTex < maxRegion)
            return "GPU doku sınırı " + std::to_string(maxTex) + " px, kare için yetersiz";

        std::string err;
        GLuint vs = compile(GL_VERTEX_SHADER, kVertex, err);
        GLuint fs = vs ? compile(GL_FRAGMENT_SHADER, kFragment, err) : 0;
        if (!fs) return err;
        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs);
        glDeleteShader(fs);
        GLint ok = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (!ok) return "shader bağlanamadı";
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "uSrc"), 0);
        glUniform1i(glGetUniformLocation(program, "uRay"), 1);
        glUniform1i(glGetUniformLocation(program, "uLanczos"), 2);
        uRowBase = glGetUniformLocation(program, "uRowBase");
        uRowStep = glGetUniformLocation(program, "uRowStep");
        uCenter = glGetUniformLocation(program, "uCenter");
        uSize = glGetUniformLocation(program, "uSize");
        uLens = glGetUniformLocation(program, "uLens");

        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glPixelStorei(GL_PACK_ALIGNMENT, 4);
        glActiveTexture(GL_TEXTURE2);
        lutTex = makeTexture();
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, 2, LanczosTable::kPhases + 1, 0, GL_RGBA, GL_FLOAT,
                     LanczosTable::get().real);
        glActiveTexture(GL_TEXTURE1);
        rayTex = makeTexture();
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, maxRegion, 1);
        glActiveTexture(GL_TEXTURE0);
        target = makeTexture();
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, maxRegion, maxRegion);
        glGenFramebuffers(1, &fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
        glBindTexture(GL_TEXTURE_2D, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return "framebuffer eksik";
        glDisable(GL_BLEND);
        glDisable(GL_DITHER);
        glDisable(GL_DEPTH_TEST);
        glEnable(GL_SCISSOR_TEST);
        if (glGetError() != GL_NO_ERROR) return "GL kurulum hatası";
        return "";
    }

    void bindSource(int key, const cv::Mat& src) {
        glActiveTexture(GL_TEXTURE0);
        for (auto it = textures.begin(); it != textures.end(); ++it)
            if (it->key == key) {
                textures.splice(textures.begin(), textures, it);
                glBindTexture(GL_TEXTURE_2D, textures.front().id);
                return;
            }
        GLuint id = 0;
        if (textures.size() >= size_t(kTextureCache)) {
            Texture old = textures.back();
            textures.pop_back();
            if (old.size == src.size()) id = old.id; // aynı boy: belleği yeniden kullan
            else glDeleteTextures(1, &old.id);
        }
        if (id) {
            glBindTexture(GL_TEXTURE_2D, id);
        } else {
            id = makeTexture();
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, src.cols, src.rows);
        }
        CV_Assert(src.isContinuous());
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, src.cols, src.rows, GL_RGBA, GL_UNSIGNED_BYTE, src.data);
        textures.push_front({key, id, src.size()});
    }

    bool process(Job& j) {
        while (glGetError() != GL_NO_ERROR) {}
        const WarpGeometry& g = *j.geom;
        const cv::Rect& r = j.roi;
        bindSource(j.key, *j.src);

        std::vector<float> ray(size_t(r.width) * 4);
        for (int x = 0; x < r.width; ++x) {
            const double t = g.yawStart + (r.x + x + 0.5) / g.scale;
            const double s = std::sin(t), c = std::cos(t);
            ray[4 * x] = float(g.focal * (g.Rt(0, 0) * s + g.Rt(0, 2) * c));
            ray[4 * x + 1] = float(g.focal * (g.Rt(1, 0) * s + g.Rt(1, 2) * c));
            ray[4 * x + 2] = float(g.Rt(2, 0) * s + g.Rt(2, 2) * c);
        }
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, rayTex);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, r.width, 1, GL_RGBA, GL_FLOAT, ray.data());

        const double v0 = g.vStart + (r.y + 0.5) / g.scale, dv = 1 / g.scale;
        const double kx = g.focal * g.Rt(0, 1), ky = g.focal * g.Rt(1, 1), kz = g.Rt(2, 1);
        glUniform3f(uRowBase, float(kx * v0), float(ky * v0), float(kz * v0));
        glUniform3f(uRowStep, float(kx * dv), float(ky * dv), float(kz * dv));
        glUniform2f(uCenter, float(j.src->cols * 0.5 - 0.5), float(j.src->rows * 0.5 - 0.5));
        glUniform2i(uSize, j.src->cols, j.src->rows);
        glUniform2f(uLens, float(g.lens), float(lensLimit(j.src->size())));
        glViewport(0, 0, r.width, r.height);
        for (int y = 0; y < r.height; y += kRowsPerDraw) {
            glScissor(0, y, r.width, std::min(kRowsPerDraw, r.height - y));
            glDrawArrays(GL_TRIANGLES, 0, 3);
            glFlush();
        }
        cv::Mat out(r.size(), CV_8UC4);
        glReadPixels(0, 0, r.width, r.height, GL_RGBA, GL_UNSIGNED_BYTE, out.data);
        if (glGetError() != GL_NO_ERROR) {
            setBroken("GL işlem hatası");
            return false;
        }
        if (!verified && !selfTest(j, out)) return false;
        *j.dst = out;
        return true;
    }

    // Test edilmemiş bir sürücüye körü körüne güvenme: ilk işte sonucu CPU ile karşılaştır.
    bool selfTest(const Job& j, const cv::Mat& out) {
        const int w = std::min(256, j.roi.width), h = std::min(256, j.roi.height);
        const cv::Rect part((j.roi.width - w) / 2, (j.roi.height - h) / 2, w, h);
        cv::Mat ref, diff;
        warpCpu(*j.src, *j.geom, part + j.roi.tl(), ref);
        cv::absdiff(ref, out(part), diff);
        const double mean = cv::norm(diff, cv::NORM_L1) / double(diff.total() * 4);
        if (mean > 0.75) {
            setBroken("GPU sonucu CPU ile uyuşmadı (fark " + std::to_string(mean) + ")");
            return false;
        }
        verified = true;
        return true;
    }

    void setBroken(const std::string& why) {
        std::lock_guard<std::mutex> g(m);
        usable = false;
        if (note.empty()) note = why;
    }

    void run() {
        const std::string err = init();
        {
            std::lock_guard<std::mutex> g(m);
            initialized = true;
            usable = err.empty();
            note = err;
        }
        finished.notify_all();
        std::unique_lock<std::mutex> lk(m);
        while (true) {
            wake.wait(lk, [&] { return stop || !queue.empty(); });
            if (queue.empty()) break;
            Job* j = queue.front();
            queue.pop_front();
            const bool go = usable;
            lk.unlock();
            bool ok = false;
            if (go) {
                try {
                    ok = process(*j);
                } catch (const std::exception& e) {
                    setBroken(e.what());
                }
            }
            lk.lock();
            j->ok = ok;
            j->done = true;
            --inFlight;
            finished.notify_all();
        }
        lk.unlock();
        if (dpy != EGL_NO_DISPLAY) {
            // eglTerminate çağrılmaz: Android'de aynı ekran nesnesini arayüz de kullanır.
            eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (ctx != EGL_NO_CONTEXT) eglDestroyContext(dpy, ctx); // dokular bağlamla birlikte silinir
            if (surf != EGL_NO_SURFACE) eglDestroySurface(dpy, surf);
            eglReleaseThread();
        }
    }
};

GpuWarper::GpuWarper(int maxSource, int maxRegion) : impl_(new Impl) {
    impl_->maxSource = maxSource;
    impl_->maxRegion = maxRegion;
    impl_->thread = std::thread([this] { impl_->run(); });
}

GpuWarper::~GpuWarper() {
    {
        std::lock_guard<std::mutex> g(impl_->m);
        impl_->stop = true;
    }
    impl_->wake.notify_all();
    impl_->thread.join();
}

bool GpuWarper::ready() const {
    std::unique_lock<std::mutex> lk(impl_->m);
    impl_->finished.wait(lk, [&] { return impl_->initialized; });
    return impl_->usable;
}

std::string GpuWarper::renderer() const {
    std::lock_guard<std::mutex> g(impl_->m);
    return impl_->renderer;
}

std::string GpuWarper::note() const {
    std::lock_guard<std::mutex> g(impl_->m);
    return impl_->note;
}

void GpuWarper::disable(const std::string& why) { impl_->setBroken(why); }

bool GpuWarper::tryWarp(int key, const cv::Mat& bgra, const WarpGeometry& g, const cv::Rect& roi, cv::Mat& dst,
                        bool wait) {
    if (roi.width > impl_->maxRegion || roi.height > impl_->maxRegion) return false;
    Job j{key, &bgra, &g, roi, &dst};
    std::unique_lock<std::mutex> lk(impl_->m);
    if (wait) impl_->finished.wait(lk, [&] { return impl_->initialized && impl_->inFlight < kQueueDepth; });
    if (!impl_->initialized || !impl_->usable || impl_->inFlight >= kQueueDepth) return false;
    ++impl_->inFlight;
    impl_->queue.push_back(&j);
    impl_->wake.notify_one();
    impl_->finished.wait(lk, [&] { return j.done; });
    return j.ok;
}

} // namespace pano
