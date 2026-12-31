#include "perf.h"

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <exception>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#ifdef __ANDROID__
#include <dlfcn.h>
#include <sys/resource.h>
#include <unistd.h>
#endif

namespace pano {

int cpuCount() { return std::max(1u, std::thread::hardware_concurrency()); }

double coreImbalance() {
    int lo = 0, hi = 0;
    for (int i = 0; i < cpuCount(); ++i) {
        std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpu_capacity");
        int c = 0;
        if (!(f >> c) || c <= 0) {
#ifdef __ANDROID__
            return 3; // okunamıyorsa tipik telefon varsay
#else
            return 1;
#endif
        }
        lo = lo ? std::min(lo, c) : c;
        hi = std::max(hi, c);
    }
    return std::min(5.0, double(hi) / lo);
}

namespace {

// Android Dynamic Performance Framework: sisteme "bu iş parçacıkları hedefin gerisinde" bilgisini
// verir; sistem de saat hızını / çekirdek seçimini yükseltir. API 33+; yoksa sessizce atlanır.
class HintSession {
public:
    explicit HintSession(int expected) : expected_(expected) {}

    void join() {
#ifdef __ANDROID__
        ::setpriority(PRIO_PROCESS, gettid(), -4); // THREAD_PRIORITY_DISPLAY
        std::lock_guard<std::mutex> g(m_);
        tids_.push_back(gettid());
        if (int(tids_.size()) == expected_) open();
#endif
    }

    void report(double ms) {
#ifdef __ANDROID__
        std::lock_guard<std::mutex> g(m_);
        if (session_ && report_) report_(session_, std::max<int64_t>(1, int64_t(ms * 1e6)));
#else
        (void)ms;
#endif
    }

    ~HintSession() {
#ifdef __ANDROID__
        if (session_ && close_) close_(session_);
        if (lib_) ::dlclose(lib_);
#endif
    }

private:
#ifdef __ANDROID__
    void open() {
        lib_ = ::dlopen("libandroid.so", RTLD_NOW);
        if (!lib_) return;
        auto getManager = reinterpret_cast<void* (*)()>(::dlsym(lib_, "APerformanceHint_getManager"));
        auto create = reinterpret_cast<void* (*)(void*, const int32_t*, size_t, int64_t)>(
            ::dlsym(lib_, "APerformanceHint_createSession"));
        report_ = reinterpret_cast<int (*)(void*, int64_t)>(::dlsym(lib_, "APerformanceHint_reportActualWorkDuration"));
        close_ = reinterpret_cast<void (*)(void*)>(::dlsym(lib_, "APerformanceHint_closeSession"));
        void* manager = getManager && create && report_ && close_ ? getManager() : nullptr;
        if (manager) session_ = create(manager, tids_.data(), tids_.size(), kTargetNs);
    }
    static constexpr int64_t kTargetNs = 16'000'000; // iş başına hedef: olabildiğince kısa
    void* lib_ = nullptr;
    void* session_ = nullptr;
    int (*report_)(void*, int64_t) = nullptr;
    void (*close_)(void*) = nullptr;
    std::vector<int32_t> tids_;
#endif
    int expected_;
    std::mutex m_;
};

} // namespace

void parallelRun(int threads, int count, const std::function<void(int)>& work,
                 const std::function<void(float)>& tick) {
    if (count <= 0) return;
    threads = std::max(1, std::min(threads, count));
    std::atomic<int> next{0}, done{0};
    std::atomic<bool> stop{false};
    std::mutex m;
    std::condition_variable cv;
    std::exception_ptr error;
    int alive = threads;
    HintSession hint(threads);

    auto fail = [&](std::exception_ptr e) {
        std::lock_guard<std::mutex> g(m);
        if (!error) error = std::move(e);
        stop = true;
    };
    std::vector<std::thread> pool;
    pool.reserve(threads);
    for (int t = 0; t < threads; ++t)
        pool.emplace_back([&] {
            hint.join();
            while (!stop) {
                const int i = next++;
                if (i >= count) break;
                const double t0 = nowMs();
                try {
                    work(i);
                } catch (...) {
                    fail(std::current_exception());
                }
                hint.report(nowMs() - t0);
                ++done;
            }
            std::lock_guard<std::mutex> g(m);
            --alive;
            cv.notify_one();
        });

    {
        std::unique_lock<std::mutex> lk(m);
        while (alive > 0) {
            cv.wait_for(lk, std::chrono::milliseconds(80));
            if (!tick || stop) continue;
            lk.unlock();
            try {
                tick(float(done) / float(count));
            } catch (...) {
                fail(std::current_exception());
            }
            lk.lock();
        }
    }
    for (auto& t : pool) t.join();
    if (error) std::rethrow_exception(error);
}

} // namespace pano
