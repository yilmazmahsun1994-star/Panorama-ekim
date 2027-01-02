#include "pano_engine.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <mutex>
#include <numeric>

#include <opencv2/calib3d.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/stitching/detail/blenders.hpp>
#include <opencv2/stitching/detail/exposure_compensate.hpp>
#include <opencv2/stitching/detail/matchers.hpp>
#include <opencv2/stitching/detail/motion_estimators.hpp>
#include <opencv2/stitching/detail/seam_finders.hpp>

#include "bundle.h"
#include "geometry.h"
#include "gpu_warper.h"
#include "matcher.h"
#include "perf.h"
#include "warp.h"

using namespace cv;

namespace pano {

struct FrameAnalysis {
    Size size;                      // tam boy
    Mat seamImage;                  // BGRA, küçük
    double workScale = 1;
    detail::ImageFeatures features; // workScale ölçeğinde
    std::mutex m;
    Mat full;                       // BGRA, tam boy; RAM bütçesi izin verirse
};

namespace {

constexpr double kTwoPi = 2 * CV_PI;
constexpr float kMatchConfidence = 1.0f;
constexpr double kMaxTanPitch = 1.8;        // silindirde ~61° üstü anlamsız uzar
constexpr double kSiftBytesPerPixel = 240;  // SIFT piramitlerinin piksel başına tepe belleği
constexpr double kBlendBytesPerPixel = 62;  // döşeme başına harmanlama tepe belleği

struct Frame {
    AnalysisPtr a;
    Size size;
    double focal = 0; // tam çözünürlük px
    double lens = 0;  // köşedeki mercek bozulması
    Matx33d R = Matx33d::eye();
    bool placed = false;
    double yaw = 0, halfLeft = 0, halfRight = 0; // merkeze göre açısal yayılım
    double vMin = 0, vMax = 0;                   // silindir yüksekliği (tan)

    // Tam çözünürlükte px^-2 cinsinden bozulma katsayısı (geometry.h'deki k)
    double lensK() const { return lens * 4 / (double(size.width) * size.width + double(size.height) * size.height); }
};

// Tuvale yerleştirilmiş kare; 360°'de aynı kare iki uçta birer kez görünebilir.
struct Instance {
    int frame = 0;
    Rect low;  // düşük çözünürlüklü tuvaldeki yeri
    Rect full; // tam çözünürlüklü tuvaldeki yeri
    double left = 0, right = 0;
    Mat gain;  // CV_32F blok kazançları
    Mat seam;  // CV_8U dikiş maskesi (low boyutunda)
};

struct TileUse {
    int instance;
    Rect roi;
};
struct Tile {
    Rect core, region;
    std::vector<TileUse> uses;
};

struct CvThreads { // OpenCV'nin iç paralelliğini geçici olarak ayarlar
    explicit CvThreads(int n) : old(getNumThreads()) { setNumThreads(n); }
    ~CvThreads() { setNumThreads(old); }
    int old;
};

Mat loadBgra(const std::string& path) {
    Mat bgr = imread(path, IMREAD_COLOR), out;
    if (bgr.empty()) throw PanoError(PanoError::ReadFailed, "cannot read " + path);
    cvtColor(bgr, out, COLOR_BGR2BGRA);
    return out;
}

Matx33d toMatx(const Mat& m) {
    Mat d;
    m.convertTo(d, CV_64F);
    return Matx33d(d.ptr<double>());
}

double wrapPi(double a) { return std::remainder(a, kTwoPi); }

double angleBetween(const Matx33d& a, const Matx33d& b) { // bakış yönleri arası
    const Vec3d f(0, 0, 1);
    return std::acos(std::max(-1.0, std::min(1.0, (a * f).dot(b * f))));
}

Matx33d orthonormalize(const Matx33d& m) {
    Matx33d u, vt;
    Vec3d w;
    SVD::compute(m, w, u, vt);
    Matx33d r = u * vt;
    if (determinant(r) < 0) r = u * Matx33d::diag(Vec3d(1, 1, -1)) * vt;
    return r;
}

// a'yı b'ye götüren en kısa dönüş
Matx33d rotationBetween(Vec3d a, Vec3d b) {
    a = normalize(a);
    b = normalize(b);
    const Vec3d axis = a.cross(b);
    const double s = norm(axis), c = a.dot(b);
    if (s < 1e-9) return c > 0 ? Matx33d::eye() : Matx33d(1, 0, 0, 0, -1, 0, 0, 0, -1);
    Matx33d R;
    Rodrigues(axis * (std::atan2(s, c) / s), R);
    return R;
}

void computeExtent(Frame& f) {
    const Vec3d fwd = f.R * Vec3d(0, 0, 1);
    f.yaw = std::atan2(fwd[0], fwd[2]);
    double l = 0, r = 0, lo = 1e9, hi = -1e9;
    auto visit = [&](double x, double y) {
        const Point2d p = undistort(x - f.size.width * 0.5, y - f.size.height * 0.5, f.lensK());
        const Vec3d d = f.R * Vec3d(p.x / f.focal, p.y / f.focal, 1);
        const double t = wrapPi(std::atan2(d[0], d[2]) - f.yaw), v = d[1] / std::hypot(d[0], d[2]);
        l = std::min(l, t);
        r = std::max(r, t);
        lo = std::min(lo, v);
        hi = std::max(hi, v);
    };
    const int n = 48;
    for (int i = 0; i <= n; ++i) {
        const double x = double(f.size.width) * i / n, y = double(f.size.height) * i / n;
        visit(x, 0);
        visit(x, f.size.height);
        visit(0, y);
        visit(f.size.width, y);
    }
    f.halfLeft = l;
    f.halfRight = r;
    f.vMin = std::max(lo, -kMaxTanPitch);
    f.vMax = std::min(hi, kMaxTanPitch);
}

// Düşük çözünürlüklü `map`i tam çözünürlüklü `roi` bölgesine büyütür.
// origin: haritanın sol üst sınırı, (lx, ly): bir harita hücresinin tam çözünürlükteki boyu.
Mat upsampleRegion(const Mat& map, const Point2d& origin, double lx, double ly, const Rect& roi) {
    const Matx23d m(1 / lx, 0, (roi.x + 0.5 - origin.x) / lx - 0.5, 0, 1 / ly, (roi.y + 0.5 - origin.y) / ly - 0.5);
    Mat out;
    warpAffine(map, out, m, roi.size(), INTER_LINEAR | WARP_INVERSE_MAP, BORDER_REPLICATE);
    return out;
}

// İkili maskede tamamı dolu en büyük dikdörtgen (histogram yığını yöntemi)
Rect largestFilledRect(const Mat& mask) {
    std::vector<int> h(mask.cols + 1, 0), st;
    Rect best;
    for (int y = 0; y < mask.rows; ++y) {
        const uchar* row = mask.ptr<uchar>(y);
        for (int x = 0; x < mask.cols; ++x) h[x] = row[x] ? h[x] + 1 : 0;
        st.clear();
        for (int x = 0; x <= mask.cols; ++x) {
            while (!st.empty() && h[st.back()] >= h[x]) {
                const int height = h[st.back()];
                st.pop_back();
                const int left = st.empty() ? 0 : st.back() + 1;
                if (height * (x - left) > best.area()) best = Rect(left, y - height + 1, x - left, height);
            }
            st.push_back(x);
        }
    }
    return best;
}

// Birleştirme sırasında tam boy kareleri yalnızca gerektiği sürece bellekte tutar.
class FrameStore {
public:
    struct Slot {
        std::mutex m;
        std::string path;
        AnalysisPtr a;
        Mat img;
        int remaining = 0;
    };
    explicit FrameStore(size_t n) : slots(n) {}
    Mat acquire(int k) {
        Slot& s = slots[k];
        std::lock_guard<std::mutex> g(s.m);
        if (s.img.empty()) {
            {
                std::lock_guard<std::mutex> ga(s.a->m);
                s.img = s.a->full;
            }
            if (s.img.empty()) s.img = loadBgra(s.path);
        }
        return s.img;
    }
    // Yalnızca ileride gerçekten kullanılacak kareyi yükler
    void prefetch(int k) {
        bool pending;
        {
            std::lock_guard<std::mutex> g(slots[k].m);
            pending = slots[k].img.empty() && slots[k].remaining > 0;
        }
        if (pending) acquire(k);
    }
    void release(int k) {
        Slot& s = slots[k];
        std::lock_guard<std::mutex> g(s.m);
        if (--s.remaining == 0) s.img.release();
    }
    std::vector<Slot> slots;
};

class Stitcher {
public:
    Stitcher(const std::vector<FrameInput>& in, const Options& opt, const Progress& progress)
        : in_(in), opt_(opt), progress_(progress), n_(int(in.size())),
          threads_(opt.threads > 0 ? opt.threads : cpuCount()) {}

    Result run() {
        if (n_ < 2) throw PanoError(PanoError::NotEnoughOverlap, "at least 2 frames required");
        setRNGSeed(1994);
        res_.stats.cores = threads_;
        CvThreads cvThreads(threads_);
        timed(Stage::Analyze, [&] { analyze(); });
        timed(Stage::Match, [&] { match(); });
        timed(Stage::Align, [&] { align(); });
        timed(Stage::Seams, [&] { layout(); seams(); measureShift(); });
        timed(Stage::Compose, [&] { compose(); });
        return std::move(res_);
    }

private:
    template <class F> void timed(Stage s, F f) {
        report(s, 0);
        const double t0 = nowMs();
        f();
        res_.stats.stageMs[int(s)] = nowMs() - t0;
    }
    void report(Stage s, float p) {
        if (progress_ && !progress_(s, p)) throw PanoError(PanoError::Cancelled, "cancelled");
    }
    double longSide(int i) const { return std::max(frames_[i].size.width, frames_[i].size.height); }
    double priorFocal(int i) const { // tam çözünürlük px
        return (in_[i].focalPerLongSide > 0 ? in_[i].focalPerLongSide : 0.80) * longSide(i);
    }

    // 1) Her kareyi tam boyda oku; küçük kopyada özellik çıkar -------------------------------
    void analyze() {
        frames_.resize(n_);
        std::vector<int> todo;
        for (int i = 0; i < n_; ++i) {
            frames_[i].a = in_[i].analysis;
            if (!frames_[i].a) todo.push_back(i);
        }
        if (!todo.empty()) {
            const double frameBytes = 12.6e6 * 4;
            const double perWorker = frameBytes * 1.75 + opt_.registrationMegapix * 1e6 * kSiftBytesPerPixel;
            // Bütün kareler bütçenin yarısından azına sığıyorsa RAM'de tut: ikinci kez çözme maliyeti kalkar
            const bool keep = n_ * frameBytes < 0.45 * double(opt_.memoryBudget);
            const double room = double(opt_.memoryBudget) - (keep ? n_ * frameBytes : 0);
            const int workers = std::max(1, std::min({threads_, int(todo.size()), int(room / perWorker)}));
            CvThreads inner(std::max(1, threads_ / workers));
            parallelRun(workers, int(todo.size()),
                        [&](int k) { frames_[todo[k]].a = analyzeFrame(in_[todo[k]].path, opt_, keep); },
                        [&](float p) { report(Stage::Analyze, p); });
        }
        for (auto& f : frames_) {
            f.size = f.a->size;
            res_.frameSizes.push_back(f.size);
        }
    }

    // 2) Eşleştirme ----------------------------------------------------------------------------
    using Pairs = std::vector<std::pair<int, int>>;

    void match() {
        allPose_ = std::all_of(in_.begin(), in_.end(), [](const FrameInput& f) { return f.hasPose; });
        pairs_.assign(size_t(n_) * n_, PairMatch());
        for (int i = 0; i < n_; ++i) frames_[i].focal = priorFocal(i);
        const std::vector<MatchFrame> mf = prepareAll();

        std::vector<Matx33d> pose(n_, Matx33d::eye());
        Pairs rest;
        if (allPose_) {
            for (int i = 0; i < n_; ++i) pose[i] = in_[i].pose;
            Pairs near;
            splitByTime(mf, pose, near, rest);
            matchAround(mf, pose, near, true);
        } else if (matchChain(mf, pose)) {
            for (const auto& p : overlapping(mf, pose))
                if (p.second > p.first + 1) rest.push_back(p);
        } else {
            matchAnyOrder(mf);
        }
        groupFrames();
        if (!rest.empty()) matchClosures(mf, pose, rest);
        if (groups_[0].size() < 2 && !allPose_)
            throw PanoError(PanoError::NotEnoughOverlap, "frames do not overlap enough");
    }

    // Zincirin uzak halkalarını (tam turun başı ile sonu) bağlar. Oraya kadar jiroskop kayması ve odak
    // hatası birikmiştir; tekrar eden desende bu, bir pencere yana oturmaya yeter. O yüzden önce zincir
    // hizalanır, kapanış onun verdiği kesin yönlerle aranır.
    void matchClosures(const std::vector<MatchFrame>& mf, const std::vector<Matx33d>& pose, const Pairs& rest) {
        std::vector<int> group(n_, -1);
        if (solveCameras())
            for (int g = 0; g < int(groups_.size()); ++g)
                for (int i : groups_[g]) group[i] = g;
        std::vector<Matx33d> refined(n_);
        for (int i = 0; i < n_; ++i) refined[i] = frames_[i].R;
        Pairs inside, across;
        for (const auto& p : rest) (group[p.first] >= 0 && group[p.first] == group[p.second] ? inside : across).push_back(p);
        matchAround(prepareAll(), refined, inside, true);
        matchAround(mf, pose, across, false);
        groupFrames();
    }

    std::vector<MatchFrame> prepareAll() const {
        std::vector<MatchFrame> mf(n_);
        parallelRun(threads_, n_, [&](int i) {
            const Frame& f = frames_[i];
            mf[i] = prepareMatching(f.a->features, f.a->seamImage, f.focal / longSide(i), in_[i].focalPerLongSide > 0, f.lens);
        });
        return mf;
    }

    // Birbirine görüntüyle bağlanan kare grupları, büyükten küçüğe
    void groupFrames() {
        groups_.clear();
        std::vector<int> comp(n_);
        std::iota(comp.begin(), comp.end(), 0);
        for (bool changed = true; changed;) {
            changed = false;
            for (int i = 0; i < n_; ++i)
                for (int j = i + 1; j < n_; ++j)
                    if (linked(i, j) && comp[i] != comp[j]) {
                        comp[i] = comp[j] = std::min(comp[i], comp[j]);
                        changed = true;
                    }
        }
        for (int c = 0; c < n_; ++c) {
            std::vector<int> g;
            for (int i = 0; i < n_; ++i)
                if (comp[i] == c) g.push_back(i);
            if (!g.empty()) groups_.push_back(g);
        }
        std::stable_sort(groups_.begin(), groups_.end(),
                         [](const std::vector<int>& x, const std::vector<int>& y) { return x.size() > y.size(); });
    }

    // Düz duvar/gökyüzü karesinde özellik çıkmaz
    static bool usable(const MatchFrame& f) { return f.p.size() >= 12; }

    Pairs overlapping(const std::vector<MatchFrame>& mf, const std::vector<Matx33d>& pose) const {
        Pairs out;
        for (int i = 0; i < n_; ++i)
            for (int j = i + 1; j < n_; ++j)
                if (usable(mf[i]) && usable(mf[j]) && mayOverlap(i, j, pose[j].t() * pose[i])) out.emplace_back(i, j);
        return out;
    }

    // Jiroskop hatası zamanla birikir: kareleri birbirine en kısa zaman aralığıyla bağlayan çiftler
    // (`near`) sensöre güvenilerek aranır, kalanlar (`rest`: örneğin turun kapanışı) temkinli.
    void splitByTime(const std::vector<MatchFrame>& mf, const std::vector<Matx33d>& pose, Pairs& near, Pairs& rest) const {
        Pairs all = overlapping(mf, pose);
        std::stable_sort(all.begin(), all.end(), [](const std::pair<int, int>& x, const std::pair<int, int>& y) {
            return x.second - x.first < y.second - y.first;
        });
        std::vector<int> root(n_);
        std::iota(root.begin(), root.end(), 0);
        for (const auto& p : all) {
            const int a = root[p.first], b = root[p.second];
            (a != b || p.second - p.first <= 2 ? near : rest).push_back(p);
            if (a != b) std::replace(root.begin(), root.end(), b, a);
        }
    }

    // Noktalar, yönlerin söylediği konumun çevresinde aranır. `trust`: belirsizlikte yönlere en yakın aday
    // seçilsin mi, yoksa çift atlansın mı.
    void matchAround(const std::vector<MatchFrame>& mf, const std::vector<Matx33d>& pose, const Pairs& jobs, bool trust) {
        parallelRun(threads_, int(jobs.size()), [&](int k) {
            const int i = jobs[k].first, j = jobs[k].second;
            const Matx33d rel = pose[j].t() * pose[i];
            PairMatch m = matchGuided(mf[i], mf[j], rel, 0.087, trust); // 5°
            if (m.confidence < kMatchConfidence && !m.ambiguous) m = matchGuided(mf[i], mf[j], rel, 0.21, false); // 12°
            pairs_[i * n_ + j] = std::move(m);
        }, [&](float p) { report(Stage::Match, p); });
    }

    // Sensör yoksa (galeriden seçilen fotoğraflar): art arda kareler oylamayla zincirlenir ve yönler
    // zincirden çıkarılır. Zincir bir yerde koparsa false döner.
    bool matchChain(const std::vector<MatchFrame>& mf, std::vector<Matx33d>& pose) {
        next_.assign(n_ - 1, PairMatch());
        parallelRun(threads_, n_ - 1, [&](int i) { next_[i] = matchBlind(mf[i], mf[i + 1]); },
                    [&](float p) { report(Stage::Match, p); });
        resolveBySteps(mf, next_);
        bool chained = true;
        for (int i = 0; i + 1 < n_; ++i) {
            chained &= next_[i].confidence >= kMatchConfidence;
            pose[i + 1] = pose[i] * next_[i].rel.t();
            pairs_[i * n_ + i + 1] = next_[i];
        }
        return chained;
    }

    // Kareler sırayla çekilmemişse ya da zincir koptuysa bütün çiftler genel eşleştiriciyle denenir.
    void matchAnyOrder(const std::vector<MatchFrame>& mf) {
        Mat pairMask(n_, n_, CV_8U, Scalar(1));
        std::vector<detail::ImageFeatures> features(n_);
        for (int i = 0; i < n_; ++i) {
            features[i] = frames_[i].a->features;
            features[i].img_idx = i;
            if (!usable(mf[i])) { // genel eşleştirici en az 2 komşu ister ve hata verir
                pairMask.row(i).setTo(0);
                pairMask.col(i).setTo(0);
            }
            if (i + 1 < n_ && (next_[i].ambiguous || next_[i].confidence >= kMatchConfidence)) // karar verildi
                pairMask.at<uchar>(i, i + 1) = pairMask.at<uchar>(i + 1, i) = 0;
        }
        detail::BestOf2NearestMatcher matcher(false, 0.35f);
        if (n_ > 4) preselectPairs(features, matcher, pairMask);
        std::vector<detail::MatchesInfo> found;
        matcher(features, found, pairMask.getUMat(ACCESS_READ));
        matcher.collectGarbage();
        // Tekrar eden desende genel eşleştirici emin göründüğü hâlde yanılabilir
        parallelRun(threads_, n_ * n_, [&](int k) {
            const int i = k / n_, j = k % n_;
            const detail::MatchesInfo& p = found[k];
            if (i >= j || matchConfidence(p.num_inliers, p.matches.size()) < kMatchConfidence) return;
            if (!matchBlind(mf[i], mf[j]).ambiguous) pairs_[k] = matchFrom(mf[i], mf[j], p.matches);
        }, [&](float p) { report(Stage::Match, p); });
    }

    // Tekrar eden desende (pencere dizisi) bazı komşular için birden çok kayma aynı ölçüde uyar. Kareler
    // kabaca eşit adımlarla çekildiğinden, emin olunan komşuların adımı doğru adayı gösterir.
    void resolveBySteps(const std::vector<MatchFrame>& mf, std::vector<PairMatch>& next) const {
        std::vector<Matx33d> sure;
        for (const PairMatch& m : next)
            if (m.confidence >= kMatchConfidence) sure.push_back(m.rel);
        if (sure.size() < 2 || sure.size() == next.size()) return;
        Matx33d step;
        double best = 1e9;
        for (const Matx33d& a : sure) { // ortanca: ötekilere toplam uzaklığı en küçük olan
            double sum = 0;
            for (const Matx33d& b : sure) sum += norm(a - b);
            if (sum < best) best = sum, step = a;
        }
        if (best / double(sure.size()) > 0.17) return; // adımlar düzensiz (~7°): ipucu vermez
        parallelRun(threads_, int(next.size()), [&](int i) {
            if (next[i].confidence >= kMatchConfidence || !usable(mf[i]) || !usable(mf[i + 1])) return;
            PairMatch m = matchGuided(mf[i], mf[i + 1], step, 0.21, true);
            if (m.confidence >= kMatchConfidence && m.agreement > 0.2) next[i] = std::move(m);
        });
    }

    bool linked(int i, int j) const { return pairs_[i * n_ + j].confidence >= kMatchConfidence; } // i < j

    // Sensör verisi yoksa (galeriden seçilen fotoğraflar) her çifti ağır yöntemle denemek pahalıdır:
    // önce en güçlü 500 özellikle ön eleme yapılır, art arda çekilmiş kareler her zaman denenir.
    void preselectPairs(const std::vector<detail::ImageFeatures>& features, detail::BestOf2NearestMatcher& matcher,
                        Mat& pairMask) const {
        std::vector<detail::ImageFeatures> strong(n_);
        for (int i = 0; i < n_; ++i) {
            const auto& kp = features[i].keypoints;
            std::vector<int> id(kp.size());
            std::iota(id.begin(), id.end(), 0);
            std::stable_sort(id.begin(), id.end(), [&](int x, int y) { return kp[x].response > kp[y].response; });
            id.resize(std::min<size_t>(id.size(), 500));
            const Mat all = features[i].descriptors.getMat(ACCESS_READ);
            Mat d(0, all.cols, all.type());
            for (int k : id) {
                strong[i].keypoints.push_back(kp[k]);
                d.push_back(all.row(k));
            }
            d.copyTo(strong[i].descriptors);
            strong[i].img_idx = i;
            strong[i].img_size = features[i].img_size;
        }
        std::vector<detail::MatchesInfo> quick;
        matcher(strong, quick, pairMask.getUMat(ACCESS_READ));
        for (int i = 0; i < n_; ++i)
            for (int j = 0; j < n_; ++j)
                if (std::abs(i - j) != 1 && quick[i * n_ + j].num_inliers < 8 && quick[j * n_ + i].num_inliers < 8)
                    pairMask.at<uchar>(i, j) = 0;
    }

    // Verilen dönüşe göre j karesi i'nin alanına giriyor mu? (birkaç derecelik hataya paylı)
    bool mayOverlap(int i, int j, const Matx33d& rel) const {
        const Size a = frames_[i].size, b = frames_[j].size;
        const double fa = priorFocal(i), fb = priorFocal(j), slack = fb * 0.1;
        int hit = 0;
        for (int y = 0; y <= 10; ++y)
            for (int x = 0; x <= 10; ++x) {
                const Vec3d d = rel * Vec3d((x / 10.0 - 0.5) * a.width / fa, (y / 10.0 - 0.5) * a.height / fa, 1);
                hit += d[2] > 0.05 && std::abs(d[0] / d[2]) * fb < b.width * 0.5 + slack &&
                       std::abs(d[1] / d[2]) * fb < b.height * 0.5 + slack;
            }
        return hit >= 11; // en az ~%9 alan
    }

    // 3) Kamera yönleri, odak ve mercek --------------------------------------------------------
    void align() {
        // Her grup kendi içinde görüntüyle hizalanır; gruplar (arada dokusuz duvar/gökyüzü varsa)
        // birbirine sensörün bağıl dönüşüyle bağlanır.
        const bool solved = groups_[0].size() >= 2 && solveCameras();
        if (!solved && !allPose_) throw PanoError(PanoError::AlignFailed, "camera alignment failed");
        for (const auto& g : groups_) {
            if (solved && g.size() >= 2) {
                if (&g == &groups_[0]) {
                    place(g, Matx33d::eye(), res_.placedByImage);
                    continue;
                }
                if (attachBySensor(g)) continue;
            }
            for (int i : g) {
                if (!in_[i].hasPose) {
                    res_.dropped.push_back(i);
                    continue;
                }
                frames_[i].R = in_[i].pose;
                if (!attachBySensor({i})) place({i}, Matx33d::eye(), res_.placedBySensor);
            }
        }
        std::sort(res_.placedByImage.begin(), res_.placedByImage.end());
        std::sort(res_.placedBySensor.begin(), res_.placedBySensor.end());
        res_.lens = frames_[groups_[0][0]].lens;
        levelHorizon();
        for (auto& f : frames_) res_.rotations.push_back(f.R);
    }

    // Bütün karelerin yönünü (birbirine bağlı her grup kendi ekseninde), odağını ve merceğini çözer.
    bool solveCameras() {
        std::vector<BundleFrame> bf(n_);
        std::vector<std::array<double, 3>> cameras; // aynı boy ve odaktaki kareler aynı mercekten çıkmıştır
        BundleOptions opt;
        for (int i = 0; i < n_; ++i) {
            const double w = frames_[i].size.width, h = frames_[i].size.height, l = longSide(i);
            const std::array<double, 3> key{l, std::min(w, h), in_[i].focalPerLongSide};
            const auto at = std::find(cameras.begin(), cameras.end(), key);
            bf[i].camera = int(at - cameras.begin());
            if (at == cameras.end()) cameras.push_back(key);
            bf[i].focal = priorFocal(i) / l;
            bf[i].corner2 = (w * w + h * h) / (4 * l * l);
            opt.focalKnown &= in_[i].focalPerLongSide > 0;
        }
        opt.frameFocalSigma = allPose_ ? 0 : 0.01; // uygulama içi çekimde netlik kilitlidir
        std::vector<BundleLink> links;
        for (int i = 0; i < n_; ++i)
            for (int j = i + 1; j < n_; ++j)
                if (linked(i, j)) links.push_back({i, j, pairs_[i * n_ + j].pts});
        if (links.empty() || !solveBundle(bf, links, opt)) return false;
        for (int i = 0; i < n_; ++i) {
            frames_[i].R = bf[i].R;
            frames_[i].focal = bf[i].focal * longSide(i);
            frames_[i].lens = bf[i].lens;
        }
        return true;
    }

    // Panoramada yan yana gelen karelerin eşleşen noktaları arasında kalan ortak kayma (çift başına ortanca).
    // Kareler aynı noktadan dönerek çekilmediyse ya da yanlış bir çift kabul edildiyse büyür.
    void measureShift() {
        for (int i = 0; i < n_; ++i)
            for (int j = i + 1; j < n_; ++j) {
                if (!linked(i, j) || !adjacent_[i * n_ + j]) continue;
                const Matx33d rel = frames_[j].R.t() * frames_[i].R;
                auto ray = [&](int k, double x, double y) {
                    const Point2d p = undistort(x * longSide(k), y * longSide(k), frames_[k].lensK());
                    return Vec3d(p.x, p.y, frames_[k].focal);
                };
                std::vector<double> dx, dy;
                for (const Vec4d& p : pairs_[i * n_ + j].pts) {
                    const Vec3d a = rel * ray(i, p[0], p[1]), b = ray(j, p[2], p[3]);
                    if (a[2] <= 0) continue;
                    dx.push_back(a[0] / a[2] * b[2] - b[0]);
                    dy.push_back(a[1] / a[2] * b[2] - b[1]);
                }
                if (dx.size() < 6) continue;
                std::nth_element(dx.begin(), dx.begin() + dx.size() / 2, dx.end());
                std::nth_element(dy.begin(), dy.begin() + dy.size() / 2, dy.end());
                res_.worstShift = std::max(res_.worstShift, std::hypot(dx[dx.size() / 2], dy[dy.size() / 2]));
            }
    }

    void place(const std::vector<int>& g, const Matx33d& G, std::vector<int>& list) {
        for (int i : g) {
            frames_[i].R = orthonormalize(G * frames_[i].R);
            frames_[i].placed = true;
            list.push_back(i);
        }
    }

    // Grubu, yerleşmiş karelerden açıca en yakın olanına sensörün bağıl dönüşüyle bağlar.
    bool attachBySensor(const std::vector<int>& g) {
        int ref = -1, mine = -1;
        double best = 1e9;
        for (int i : g)
            for (int j = 0; j < n_; ++j)
                if (frames_[j].placed && in_[i].hasPose && in_[j].hasPose) {
                    const double ang = angleBetween(in_[i].pose, in_[j].pose);
                    if (ang < best) best = ang, ref = j, mine = i;
                }
        if (ref < 0) return false;
        const Matx33d want = frames_[ref].R * in_[ref].pose.t() * in_[mine].pose;
        place(g, want * frames_[mine].R.t(), res_.placedBySensor);
        return true;
    }

    // Yerçekimi yönü biliniyorsa ufku ona göre, bilinmiyorsa dalga düzeltmesiyle düzelt
    void levelHorizon() {
        Vec3d up(0, 0, 0);
        int count = 0;
        for (int i = 0; i < n_; ++i)
            if (frames_[i].placed && in_[i].hasPose) {
                up += frames_[i].R * (in_[i].pose.t() * Vec3d(0, 0, 1));
                ++count;
            }
        if (count > 0 && norm(up) > 0.5 * count) {
            const Matx33d G = rotationBetween(up, Vec3d(0, -1, 0));
            for (auto& f : frames_) f.R = G * f.R;
            return;
        }
        std::vector<Mat> rm;
        for (auto& f : frames_)
            if (f.placed) rm.push_back(Mat(Matx33f(f.R)).clone());
        detail::waveCorrect(rm, detail::WAVE_CORRECT_HORIZ);
        size_t k = 0;
        for (auto& f : frames_)
            if (f.placed) f.R = orthonormalize(toMatx(rm[k++]));
    }

    // 4) Tuval geometrisi ----------------------------------------------------------------------
    void layout() {
        std::vector<double> focals;
        double vMax = -1e9;
        vMin_ = 1e9;
        for (int i = 0; i < n_; ++i) {
            if (!frames_[i].placed) continue;
            computeExtent(frames_[i]);
            order_.push_back(i);
            focals.push_back(frames_[i].focal);
            vMin_ = std::min(vMin_, frames_[i].vMin);
            vMax = std::max(vMax, frames_[i].vMax);
        }
        std::sort(order_.begin(), order_.end(), [&](int a, int b) { return frames_[a].yaw < frames_[b].yaw; });
        std::sort(focals.begin(), focals.end());
        res_.focal = focals[focals.size() / 2];

        // Çemberde kapsanmayan en geniş boşluk panoramanın iki ucudur; boşluk yoksa 360°.
        double gap = 0, reach = frames_[order_[0]].yaw + frames_[order_[0]].halfLeft;
        for (size_t k = 0; k <= order_.size(); ++k) {
            const Frame& f = frames_[order_[k % order_.size()]];
            const double off = k == order_.size() ? kTwoPi : 0;
            const double l = f.yaw + f.halfLeft + off;
            if (l - reach > gap) gap = l - reach, yawStart_ = l;
            reach = std::max(reach, f.yaw + f.halfRight + off);
        }
        res_.full360 = gap <= 1e-3;
        // 360°'yi bir karenin tam ortasından kes: iki uç aynı kareden gelir, ek yeri oluşmaz
        if (res_.full360) yawStart_ = frames_[order_.front()].yaw;
        const double span = res_.full360 ? kTwoPi : kTwoPi - gap;
        res_.spanDegrees = span * 180 / CV_PI;

        scale_ = res_.focal; // kare merkezinde 1 kaynak px = 1 panorama px
        scale_ = std::min(scale_, 64000.0 / span);
        scale_ = std::min(scale_, std::sqrt(opt_.maxOutputMegapix * 1e6 / (span * (vMax - vMin_))));
        if (res_.full360) scale_ = std::floor(span * scale_) / span;
        res_.scale = scale_;
        canvas_ = Size(cvRound(span * scale_), int((vMax - vMin_) * scale_));

        const Frame& f0 = frames_[order_[0]];
        ls_ = double(f0.a->seamImage.cols) / f0.size.width * std::min(1.0, scale_ / res_.focal);
        low_ = Size(std::max(1, int(std::ceil(canvas_.width * ls_))), std::max(1, int(std::ceil(canvas_.height * ls_))));

        for (int i : order_)
            for (int k = -2; k <= 2; ++k) {
                const Frame& f = frames_[i];
                Instance t;
                t.frame = i;
                t.left = (f.yaw + k * kTwoPi + f.halfLeft - yawStart_) * scale_;
                t.right = (f.yaw + k * kTwoPi + f.halfRight - yawStart_) * scale_;
                const double top = (f.vMin - vMin_) * scale_, bottom = (f.vMax - vMin_) * scale_;
                auto box = [&](double s, Size limit) {
                    const Point a(int(std::floor(t.left * s)), int(std::floor(top * s)));
                    const Point b(int(std::ceil(t.right * s)), int(std::ceil(bottom * s)));
                    return Rect(a, b) & Rect(Point(), limit);
                };
                t.low = box(ls_, low_);
                t.full = box(1, canvas_);
                if (t.low.width >= 2 && t.low.height >= 2 && t.full.area() > 0) inst_.push_back(t);
            }
    }

    WarpGeometry geometry(int frame, double sourceScale, double canvasScale) const {
        const Frame& f = frames_[frame];
        return {f.R.t(), f.focal * sourceScale, yawStart_, vMin_, scale_ * canvasScale, f.lensK() / (sourceScale * sourceScale)};
    }

    // 5) Pozlama dengesi, dikiş yolları ve kırpma: küçük tuvalde -------------------------------
    void seams() {
        const int k = int(inst_.size());
        std::vector<Point> corners(k);
        std::vector<Mat> img(k), mask(k);
        parallelRun(threads_, k, [&](int i) {
            const Instance& t = inst_[i];
            const Frame& f = frames_[t.frame];
            Mat bgra;
            warpCpu(f.a->seamImage, geometry(t.frame, double(f.a->seamImage.cols) / f.size.width, ls_), t.low, bgra);
            extractChannel(bgra, mask[i], 3);
            cvtColor(bgra, img[i], COLOR_BGRA2BGR);
            corners[i] = t.low.tl();
        });
        coverage_ = Mat(low_, CV_8U, Scalar(0));
        std::vector<UMat> uimg(k), umask(k), fimg(k);
        for (int i = 0; i < k; ++i) {
            Mat cov = coverage_(inst_[i].low);
            bitwise_or(cov, mask[i], cov);
            img[i].copyTo(uimg[i]);
            mask[i].copyTo(umask[i]);
        }
        report(Stage::Seams, 0.1f);
        detail::BlocksGainCompensator comp(64, 64);
        static_cast<detail::ExposureCompensator&>(comp).feed(corners, uimg, umask);
        std::vector<Mat> gains;
        comp.getMatGains(gains);
        for (int i = 0; i < k; ++i) {
            comp.apply(i, corners[i], uimg[i], umask[i]);
            inst_[i].gain = gains[i].clone();
            uimg[i].convertTo(fimg[i], CV_32F);
        }
        report(Stage::Seams, 0.4f);
        findSeams(fimg, corners, umask);
        for (int i = 0; i < k; ++i) {
            Mat m = umask[i].getMat(ACCESS_READ).clone();
            dilate(m, inst_[i].seam, Mat());
        }
        // Genişletilen maskeler yalnızca kesim yolunda çakışır: orada uzunca yan yana gelen kareler komşudur
        adjacent_.assign(size_t(n_) * n_, 0);
        for (int i = 0; i < k; ++i)
            for (int j = i + 1; j < k; ++j) {
                const Rect o = inst_[i].low & inst_[j].low;
                if (o.area() == 0) continue;
                Mat both;
                bitwise_and(inst_[i].seam(o - inst_[i].low.tl()), inst_[j].seam(o - inst_[j].low.tl()), both);
                const int a = inst_[i].frame, b = inst_[j].frame;
                if (countNonZero(both) > low_.height / 5) adjacent_[a * n_ + b] = adjacent_[b * n_ + a] = 1;
            }
    }

    // Graf kesme çift çift çalışır ve yalnızca o iki karenin maskesini değiştirir. Ortak karesi olmayan
    // çiftler aynı turda paralel çözülür (yan yana dizilmiş karelerde iki tur yeter).
    void findSeams(const std::vector<UMat>& img, const std::vector<Point>& corners, std::vector<UMat>& mask) {
        std::vector<std::vector<std::pair<int, int>>> rounds;
        std::vector<std::vector<char>> busy;
        const int k = int(inst_.size());
        int total = 0, done = 0;
        for (int i = 0; i < k; ++i)
            for (int j = i + 1; j < k; ++j) {
                if ((inst_[i].low & inst_[j].low).area() == 0) continue;
                size_t r = 0;
                while (r < rounds.size() && (busy[r][i] || busy[r][j])) ++r;
                if (r == rounds.size()) rounds.emplace_back(), busy.emplace_back(k, 0);
                rounds[r].push_back({i, j});
                busy[r][i] = busy[r][j] = 1;
                ++total;
            }
        for (auto& round : rounds) {
            CvThreads inner(int(round.size()) >= threads_ ? 1 : threads_);
            parallelRun(threads_, int(round.size()), [&](int p) {
                const int i = round[p].first, j = round[p].second;
                std::vector<UMat> pairImg{img[i], img[j]}, pairMask{mask[i], mask[j]};
                // COST_COLOR_GRAD eki güçlü kenarlara çeker; elde çekimdeki paralaksta kayma tam orada görünür
                detail::GraphCutSeamFinder(detail::GraphCutSeamFinderBase::COST_COLOR)
                    .find(pairImg, {corners[i], corners[j]}, pairMask);
            }, [&](float p) { report(Stage::Seams, 0.4f + 0.6f * (done + p * round.size()) / total); });
            done += int(round.size());
        }
    }

    Rect outputWindow() const {
        Rect crop(Point(), canvas_);
        if (opt_.autoCrop) {
            Mat safe;
            erode(coverage_, safe, Mat(), Point(-1, -1), 1, BORDER_CONSTANT, Scalar(255));
            const Rect r = largestFilledRect(safe);
            if (r.area() > 0) {
                const int x0 = int(std::ceil(r.x / ls_)), y0 = int(std::ceil(r.y / ls_));
                const int x1 = r.br().x >= low_.width ? canvas_.width : int(r.br().x / ls_);
                const int y1 = r.br().y >= low_.height ? canvas_.height : int(r.br().y / ls_);
                crop = Rect(x0, y0, x1 - x0, y1 - y0) & Rect(Point(), canvas_);
            }
        }
        crop.width &= ~1; // I420/HEIC için çift boyut
        crop.height &= ~1;
        if (crop.width < 2 || crop.height < 2) throw PanoError(PanoError::AlignFailed, "empty panorama");
        return crop;
    }

    // 6) Tam çözünürlük: döşemeler paralel, bükme GPU+CPU --------------------------------------
    void compose() {
        const Rect crop = outputWindow();
        res_.width = crop.width;
        res_.height = crop.height;
        res_.yawStart = yawStart_ + crop.x / scale_;
        res_.vStart = vMin_ + crop.y / scale_;
        const int align = 1 << opt_.blendBands;
        const int margin = align * 4; // bant piramidinin etki yarıçapı (2*(2^n-1)*2)

        double maxFrame = 0;
        int maxSide = 0;
        for (int i : order_) {
            maxFrame = std::max(maxFrame, double(frames_[i].size.area()) * 4);
            maxSide = std::max(maxSide, int(longSide(i)));
        }
        const double canvasBytes = double(crop.area()) * 3;
        double heldFrames = 0;
        for (int i : order_) heldFrames += frames_[i].a->full.empty() ? 0 : maxFrame;

        // RAM bütçesine sığan en hızlı döşeme boyu + işçi sayısı. Süre modeli: toplam iş / işçi + kuyruk.
        // Kuyruk terimi, son döşemenin yavaş bir çekirdeğe düşüp diğerlerini bekletmesini hesaba katar.
        const int wanted = threads_ + (opt_.useGpu ? 2 : 0); // GPU'yu bekleyen işçiler çekirdek harcamaz
        const double tail = 0.5 * coreImbalance() + 0.5;
        const double fixedBytes = (opt_.useGpu ? 3 * maxFrame : 0) + 1.5 * maxFrame; // dokular + kare çözme payı
        int tileSize = 512, workers = 1;
        double bestTime = 1e18, planned = 0;
        for (int size : {512, 768, 1024, 1536, 2048}) {
            const double area = std::pow(size + 2.0 * margin, 2);
            const int rows = (crop.height + size - 1) / size, cols = (crop.width + size - 1) / size;
            for (int w = 1; w <= std::min(wanted, rows * cols); ++w) {
                const double alive = heldFrames > 0 ? heldFrames : std::min(double(inst_.size()), 4 + double(w) / rows) * maxFrame;
                const double need = fixedBytes + alive + w * area * kBlendBytesPerPixel;
                if ((w > 1 || size > 512) && need > double(opt_.memoryBudget)) break;
                const double time = rows * cols * area / w + tail * area;
                if (time < bestTime) bestTime = time, tileSize = size, workers = w, planned = need;
            }
        }
        res_.stats.canvasInRam = opt_.spillPath.empty() || planned + canvasBytes < double(opt_.memoryBudget);
        res_.canvas = Canvas::create(crop.width, crop.height, res_.stats.canvasInRam, opt_.spillPath);

        std::vector<Tile> tiles = planTiles(crop, tileSize, margin);
        FrameStore store(inst_.size());
        for (size_t i = 0; i < inst_.size(); ++i) {
            store.slots[i].path = in_[inst_[i].frame].path;
            store.slots[i].a = frames_[inst_[i].frame].a;
        }
        for (auto& t : tiles)
            for (auto& u : t.uses) ++store.slots[u.instance].remaining;

        std::unique_ptr<GpuWarper> gpu;
        if (opt_.useGpu) gpu.reset(new GpuWarper(maxSide, tileSize + 2 * margin));
        res_.stats.workers = workers;
        res_.stats.tileSize = tileSize;
        res_.stats.tiles = int(tiles.size());

        CvThreads inner(workers > 1 ? 1 : threads_);
        parallelRun(workers, int(tiles.size()), [&](int i) {
            composeTile(tiles[i], crop, store, gpu.get());
            // Sıradaki kareleri şimdiden çöz ki diğer çekirdekler beklemesin
            const size_t ahead = size_t(i) + size_t(workers);
            if (ahead < tiles.size())
                for (auto& u : tiles[ahead].uses) store.prefetch(u.instance);
        }, [&](float p) { report(Stage::Compose, p); });

        if (gpu) {
            res_.stats.gpuName = gpu->renderer();
            res_.stats.gpuNote = gpu->note();
        }
        res_.stats.gpuMs = gpuMs_;
        res_.stats.cpuMs = cpuMs_;
        res_.stats.gpuMegapix = gpuMp_;
        res_.stats.cpuMegapix = cpuMp_;
    }

    std::vector<Tile> planTiles(const Rect& crop, int size, int margin) const {
        std::vector<Tile> tiles;
        for (int x = crop.x; x < crop.br().x; x += size) // sütun sırası: aynı anda az kare gerekir
            for (int y = crop.y; y < crop.br().y; y += size) {
                Tile t;
                t.core = Rect(x, y, size, size) & crop;
                t.region = Rect(x - margin, y - margin, t.core.width + 2 * margin, t.core.height + 2 * margin);
                for (size_t i = 0; i < inst_.size(); ++i) {
                    const Instance& in = inst_[i];
                    const Rect visible = in.full & t.region;
                    if (visible.width < 2 || visible.height < 2) continue;
                    // Bu bölgede dikiş maskesi dolu mu? Doluysa yalnızca onun çevresini bük.
                    const Point a(int(std::floor(visible.x * ls_)) - in.low.x - 2, int(std::floor(visible.y * ls_)) - in.low.y - 2);
                    const Point b(int(std::ceil(visible.br().x * ls_)) - in.low.x + 2, int(std::ceil(visible.br().y * ls_)) - in.low.y + 2);
                    const Rect lr = Rect(a, b) & Rect(Point(), in.low.size());
                    if (lr.area() == 0) continue;
                    const Rect nz = boundingRect(in.seam(lr));
                    if (nz.area() == 0) continue;
                    const Point2d o(in.low.x + lr.x, in.low.y + lr.y);
                    const Point fa(int((o.x + nz.x - 2) / ls_) - margin, int((o.y + nz.y - 2) / ls_) - margin);
                    const Point fb(int((o.x + nz.br().x + 2) / ls_) + margin, int((o.y + nz.br().y + 2) / ls_) + margin);
                    const Rect roi = Rect(fa, fb) & visible;
                    if (roi.width >= 2 && roi.height >= 2) t.uses.push_back({int(i), roi});
                }
                tiles.push_back(t);
            }
        return tiles;
    }

    void composeTile(const Tile& t, const Rect& crop, FrameStore& store, GpuWarper* gpu) {
        detail::MultiBandBlender blender(false, opt_.blendBands, CV_32F);
        blender.prepare(t.region);
        for (const TileUse& u : t.uses) {
            const Instance& in = inst_[u.instance];
            const Mat src = store.acquire(u.instance);
            Mat bgra;
            warp(in.frame, src, u.roi, bgra, gpu);
            store.release(u.instance);

            const Point2d origin(in.low.x / ls_, in.low.y / ls_);
            Mat seam = upsampleRegion(in.seam, origin, 1 / ls_, 1 / ls_, u.roi);
            const Mat gain = upsampleRegion(in.gain, origin, in.low.width / ls_ / in.gain.cols,
                                            in.low.height / ls_ / in.gain.rows, u.roi);
            Mat img16(u.roi.size(), CV_16SC3);
            for (int y = 0; y < u.roi.height; ++y) {
                const uchar* s = bgra.ptr<uchar>(y);
                const float* g = gain.ptr<float>(y);
                short* d = img16.ptr<short>(y);
                uchar* m = seam.ptr<uchar>(y);
                for (int x = 0; x < u.roi.width; ++x) {
                    const float gx = g[x];
                    d[3 * x] = short(s[4 * x] * gx + 0.5f);
                    d[3 * x + 1] = short(s[4 * x + 1] * gx + 0.5f);
                    d[3 * x + 2] = short(s[4 * x + 2] * gx + 0.5f);
                    m[x] &= s[4 * x + 3];
                }
            }
            bgra.release();
            blender.feed(img16, seam, u.roi.tl());
        }
        Mat blended, mask;
        blender.blend(blended, mask);
        Mat dst = res_.canvas->mat(t.core - crop.tl());
        blended(Rect(t.core.tl() - t.region.tl(), t.core.size())).convertTo(dst, CV_8U);
    }

    // GPU boşsa GPU'da, doluysa bu çekirdekte: ikisi aynı anda tam yükte çalışır.
    void warp(int frame, const Mat& src, const Rect& roi, Mat& out, GpuWarper* gpu) {
        const WarpGeometry g = geometry(frame, 1, 1);
        const double mp = roi.area() / 1e6, t0 = nowMs();
        if (gpu && gpu->tryWarp(frame, src, g, roi, out)) {
            const double ms = nowMs() - t0;
            std::lock_guard<std::mutex> lk(statM_);
            gpuMs_ += ms;
            gpuMp_ += mp;
            // Çok zayıf bir GPU tek CPU çekirdeğinin yarısından yavaşsa işi geciktirmesin
            if (gpuMp_ > 4 && cpuMp_ > 4 && gpuMp_ / gpuMs_ < 0.5 * cpuMp_ / cpuMs_)
                gpu->disable("GPU bu işte CPU'dan yavaş, devre dışı bırakıldı");
            return;
        }
        const double t1 = nowMs();
        warpCpu(src, g, roi, out);
        std::lock_guard<std::mutex> lk(statM_);
        cpuMs_ += nowMs() - t1;
        cpuMp_ += mp;
    }

    const std::vector<FrameInput>& in_;
    const Options& opt_;
    const Progress& progress_;
    const int n_, threads_;
    Result res_;
    std::vector<Frame> frames_;
    std::vector<PairMatch> pairs_; // [i * n_ + j], i < j
    std::vector<PairMatch> next_; // sensörsüz: art arda karelerin eşleşmesi
    std::vector<std::vector<int>> groups_; // görüntüyle birbirine bağlı kareler, en büyüğü başta
    std::vector<int> order_;
    std::vector<Instance> inst_;
    std::vector<char> adjacent_;   // [i * n_ + j]: panoramada yan yana gelen kareler
    Mat coverage_;
    bool allPose_ = false;
    double yawStart_ = 0, vMin_ = 0, scale_ = 0, ls_ = 0;
    Size canvas_, low_;
    std::mutex statM_;
    double gpuMs_ = 0, cpuMs_ = 0, gpuMp_ = 0, cpuMp_ = 0;
};

} // namespace

std::shared_ptr<Canvas> Canvas::create(int w, int h, bool inRam, const std::string& spillPath) {
    std::shared_ptr<Canvas> c(new Canvas);
    if (inRam) {
        c->mat.create(h, w, CV_8UC3);
        return c;
    }
    c->bytes_ = size_t(w) * size_t(h) * 3;
    const int fd = ::open(spillPath.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) throw PanoError(PanoError::Storage, "canvas open failed");
    // Yer yoksa mmap'e yazarken SIGBUS almak yerine burada hata ver.
    const bool room = ::posix_fallocate(fd, 0, off_t(c->bytes_)) == 0;
    void* p = room ? ::mmap(nullptr, c->bytes_, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) : MAP_FAILED;
    ::close(fd);
    ::unlink(spillPath.c_str()); // eşleme yaşadıkça veri durur, çökmede dosya kalmaz
    if (p == MAP_FAILED) throw PanoError(PanoError::Storage, "not enough storage");
    c->map_ = p;
    c->mat = Mat(h, w, CV_8UC3, p);
    return c;
}

Canvas::~Canvas() {
    if (map_) ::munmap(map_, bytes_);
}

AnalysisPtr analyzeFrame(const std::string& path, const Options& opt, bool keepFullImage) {
    auto a = std::make_shared<FrameAnalysis>();
    Mat full = loadBgra(path);
    a->size = full.size();
    const double area = double(full.total());
    a->workScale = std::min(1.0, std::sqrt(opt.registrationMegapix * 1e6 / area));
    const double ss = std::min(1.0, std::sqrt(opt.seamMegapix * 1e6 / area));
    Mat work;
    resize(full, work, Size(), a->workScale, a->workScale, INTER_AREA);
    resize(full, a->seamImage, Size(), ss, ss, INTER_AREA);
    if (keepFullImage) a->full = full;
    full.release();
    cvtColor(work, work, COLOR_BGRA2GRAY);
    // Düşük eşik: düz duvar gibi az desenli yüzeylerde de nokta bulunur (zengin sahnede üst sınır belirler)
    detail::computeImageFeatures(SIFT::create(2500, 3, 0.01), work, a->features);
    return a;
}

void dropFullImage(const AnalysisPtr& a) {
    std::lock_guard<std::mutex> g(a->m);
    a->full.release();
}

Result stitch(const std::vector<FrameInput>& frames, const Options& opt, const Progress& progress) {
    return Stitcher(frames, opt, progress).run();
}

void toI420(const Mat& bgr, unsigned char* dst) {
    cvtColor(bgr, Mat(bgr.rows * 3 / 2, bgr.cols, CV_8UC1, dst), COLOR_BGR2YUV_I420);
}

} // namespace pano
