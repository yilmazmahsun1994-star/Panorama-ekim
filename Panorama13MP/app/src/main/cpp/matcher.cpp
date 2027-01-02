#include "matcher.h"

#include <algorithm>
#include <cmath>
#include <map>
#include <numeric>

#include <opencv2/calib3d.hpp>
#include <opencv2/core/hal/hal.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgproc.hpp>

#include "geometry.h"

using namespace cv;

namespace pano {
namespace {

constexpr float kCell = 32;             // ızgara gözü (px)
constexpr float kVoteDistance = 400;    // SIFT tanımlayıcı uzaklığı: oylamaya katılma sınırı
constexpr float kMatchDistance = 330;   // ... ve eşleşme sayılma sınırı
constexpr double kInlierPx = 3;         // son elemede izin verilen sapma
constexpr double kFinalWindow = 0.0165; // son elemede arama yarıçapı (radyan, ~0,95°)
constexpr double kTie = 0.05;           // görüntü benzerliği farkı bundan azsa adaylar eşit sayılır

struct Vote {
    float x, y, w;
};
struct Peak {
    float x, y, w;
};

template <class F> void around(const MatchFrame& f, const Point2f& q, float radius, F visit) {
    const int x0 = std::max(0, int(std::floor((q.x - radius + f.half.width) / kCell)));
    const int x1 = std::min(f.gw - 1, int(std::floor((q.x + radius + f.half.width) / kCell)));
    const int y0 = std::max(0, int(std::floor((q.y - radius + f.half.height) / kCell)));
    const int y1 = std::min(f.gh - 1, int(std::floor((q.y + radius + f.half.height) / kCell)));
    for (int y = y0; y <= y1; ++y)
        for (int k = x0 <= x1 ? f.cellStart[y * f.gw + x0] : 0, e = x0 <= x1 ? f.cellStart[y * f.gw + x1 + 1] : 0; k < e; ++k) {
            const Point2f d = f.p[f.cellItems[k]] - q;
            if (d.dot(d) <= radius * radius) visit(f.cellItems[k]);
        }
}

// a'nın i. noktası, verilen dönüşle b karesinde nereye düşer?
bool project(const MatchFrame& a, const MatchFrame& b, const Matx33d& rel, int i, float margin, Point2f& q) {
    const Vec3d d = rel * a.ray[i];
    if (d[2] < 0.1) return false;
    q = Point2f(float(d[0] / d[2] * b.focal), float(d[1] / d[2] * b.focal));
    return std::abs(q.x) < b.half.width + margin && std::abs(q.y) < b.half.height + margin;
}

float distanceSq(const MatchFrame& a, int i, const MatchFrame& b, int j) {
    return hal::normL2Sqr_(a.desc.ptr<float>(i), b.desc.ptr<float>(j), a.desc.cols);
}

// Oyların en yoğun olduğu, birbirinden ayrık tepeler.
std::vector<Peak> findPeaks(const std::vector<Vote>& votes, double rangeX, double rangeY, double bin, int count, float weakest) {
    const int w = 2 * int(std::ceil(rangeX / bin)) + 1, h = 2 * int(std::ceil(rangeY / bin)) + 1;
    Mat hist(h, w, CV_32F, Scalar(0)), sum;
    for (const Vote& v : votes) {
        const int x = cvRound(v.x / bin) + w / 2, y = cvRound(v.y / bin) + h / 2;
        if (x >= 0 && y >= 0 && x < w && y < h) hist.at<float>(y, x) += v.w;
    }
    boxFilter(hist, sum, CV_32F, Size(5, 5), Point(-1, -1), false, BORDER_CONSTANT);
    std::vector<Peak> peaks;
    for (int k = 0; k < count; ++k) {
        double best;
        Point at;
        minMaxLoc(sum, nullptr, &best, nullptr, &at);
        if (best <= 0 || (!peaks.empty() && best < weakest * peaks[0].w)) break;
        // Tepenin ağırlık merkezi: göz genişliğinden ince konum
        const Rect win = Rect(at.x - 2, at.y - 2, 5, 5) & Rect(0, 0, w, h);
        double sx = 0, sy = 0, sw = 0;
        for (int y = win.y; y < win.br().y; ++y)
            for (int x = win.x; x < win.br().x; ++x) {
                const double v = hist.at<float>(y, x);
                sx += v * x, sy += v * y, sw += v;
            }
        if (sw > 0) peaks.push_back({float((sx / sw - w / 2) * bin), float((sy / sw - h / 2) * bin), float(best)});
        sum(Rect(at.x - 4, at.y - 4, 9, 9) & Rect(0, 0, w, h)).setTo(0);
    }
    return peaks;
}

// Tahmin edilen konumun çevresindeki en benzer nokta; her nokta en çok bir kez kullanılır.
std::vector<DMatch> collect(const MatchFrame& a, const MatchFrame& b, const Matx33d& rel, double radius) {
    const float r = float(radius * b.focal);
    std::vector<DMatch> all;
    for (int i = 0; i < int(a.p.size()); ++i) {
        Point2f q;
        if (!project(a, b, rel, i, r, q)) continue;
        DMatch m(i, -1, kMatchDistance * kMatchDistance);
        around(b, q, r, [&](int j) {
            const float d = distanceSq(a, i, b, j);
            if (d < m.distance) m.distance = d, m.trainIdx = j;
        });
        if (m.trainIdx >= 0) all.push_back(m);
    }
    std::stable_sort(all.begin(), all.end(), [](const DMatch& x, const DMatch& y) { return x.distance < y.distance; });
    std::vector<uchar> usedA(a.p.size(), 0), usedB(b.p.size(), 0);
    std::vector<DMatch> out;
    for (DMatch m : all) {
        uchar &ua = usedA[a.place[m.queryIdx]], &ub = usedB[b.place[m.trainIdx]];
        if (ua || ub) continue;
        ua = ub = 1;
        m.distance = std::sqrt(m.distance);
        out.push_back(m);
    }
    return out;
}

// Yalnız dönüş (3 serbestlik) arar: az sayıda doğru eşleşmede de homografiden çok daha kararlıdır.
int ransacRotation(const MatchFrame& a, const MatchFrame& b, const std::vector<DMatch>& m, double tolerance, Matx33d& rel) {
    const int n = int(m.size());
    const double t2 = tolerance * tolerance;
    auto count = [&](const Matx33d& r, Matx33d* sum) {
        int c = 0;
        for (const DMatch& k : m) {
            const Vec3d d = b.ray[k.trainIdx] - r * a.ray[k.queryIdx];
            if (d.dot(d) > t2) continue;
            ++c;
            if (sum) *sum += outer(b.ray[k.trainIdx], a.ray[k.queryIdx]);
        }
        return c;
    };
    Matx33d best = rel;
    int bestCount = count(rel, nullptr);
    RNG rng(1994);
    for (int it = 0, limit = 250; it < limit; ++it) {
        const DMatch &x = m[rng.uniform(0, n)], &y = m[rng.uniform(0, n)];
        const Vec3d &ax = a.ray[x.queryIdx], &ay = a.ray[y.queryIdx], &bx = b.ray[x.trainIdx], &by = b.ray[y.trainIdx];
        const double da = norm(ax - ay);
        if (da < 0.05 || std::abs(da - norm(bx - by)) > 2 * tolerance) continue; // çok yakın ya da uyumsuz çift
        const Matx33d r = fitRotation(outer(bx, ax) + outer(by, ay));
        const int c = count(r, nullptr);
        if (c > bestCount) {
            bestCount = c;
            best = r;
            const double in = double(c) / n; // yeterince denendiyse dur
            limit = std::min(limit, it + 1 + int(std::log(1e-4) / std::log(std::max(1e-9, 1 - in * in))));
        }
    }
    for (int k = 0; k < 3; ++k) { // uyan bütün noktalarla ince ayar
        Matx33d sum = Matx33d::zeros();
        if (count(best, &sum) < 3) break;
        const Matx33d r = fitRotation(sum);
        const int c = count(r, nullptr);
        if (c < bestCount) break;
        bestCount = c;
        best = r;
    }
    rel = best;
    return bestCount;
}

// Küçük kopyalar `rel` ile üst üste konduğunda ne kadar benziyor? (normalize çapraz korelasyon)
double agreement(const MatchFrame& a, const MatchFrame& b, const Matx33d& rel) {
    double sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
    int n = 0, total = 0;
    const float fb = float(b.textureFocal), cx = b.texture.cols * 0.5f - 0.5f, cy = b.texture.rows * 0.5f - 0.5f;
    for (int y = 1; y < a.texture.rows; y += 2) {
        const float* pa = a.texture.ptr<float>(y);
        for (int x = 1; x < a.texture.cols; x += 2) {
            ++total;
            const Vec3d d = rel * Vec3d((x + 0.5 - a.texture.cols * 0.5) / a.textureFocal, (y + 0.5 - a.texture.rows * 0.5) / a.textureFocal, 1);
            if (d[2] < 0.1) continue;
            const float u = float(d[0] / d[2]) * fb + cx, v = float(d[1] / d[2]) * fb + cy;
            const int iu = int(u), iv = int(v);
            if (u < 0 || v < 0 || iu + 1 >= b.texture.cols || iv + 1 >= b.texture.rows) continue;
            const float *p0 = b.texture.ptr<float>(iv) + iu, *p1 = b.texture.ptr<float>(iv + 1) + iu, fu = u - iu, fv = v - iv;
            const double q = (p0[0] * (1 - fu) + p0[1] * fu) * (1 - fv) + (p1[0] * (1 - fu) + p1[1] * fu) * fv, p = pa[x];
            sa += p, sb += q, saa += p * p, sbb += q * q, sab += p * q;
            ++n;
        }
    }
    if (n < total * 0.04) return 0; // bu kadar az ortak alan karar verdirmez
    const double va = saa - sa * sa / n, vb = sbb - sb * sb / n;
    return va <= 0 || vb <= 0 ? 0 : (sab - sa * sb / n) / std::sqrt(va * vb);
}

// Hizalamaya girecek noktaları seçer: tesadüfen yakına düşenler medyan sapmaya göre elenir, kalanların
// en benzerleri kareye yayılarak alınır (demet dengelemenin süresi nokta sayısıyla orantılıdır).
void keepBest(const std::vector<Point2f>& pa, const std::vector<Point2f>& pb, const Mat& h, const Size2f& half, std::vector<uchar>& mask) {
    constexpr int kLimit = 240, kGrid = 12, kPerCell = 5;
    std::vector<Point2f> moved;
    perspectiveTransform(pa, moved, h);
    std::vector<float> err, sorted;
    for (size_t k = 0; k < pa.size(); ++k) {
        err.push_back(float(norm(moved[k] - pb[k])));
        if (mask[k]) sorted.push_back(err[k]);
    }
    std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
    const float limit = std::min(float(kInlierPx), std::max(0.8f, 2.5f * sorted[sorted.size() / 2]));
    std::vector<int> cell(kGrid * kGrid, 0);
    int kept = 0;
    for (size_t k = 0; k < pa.size(); ++k) { // eşleşmeler benzerliğe göre sıralı gelir
        if (!mask[k]) continue;
        const int x = std::min(kGrid - 1, std::max(0, int((pa[k].x / half.width + 1) * 0.5f * kGrid)));
        const int y = std::min(kGrid - 1, std::max(0, int((pa[k].y / half.height + 1) * 0.5f * kGrid)));
        mask[k] = err[k] <= limit && kept < kLimit && cell[y * kGrid + x] < kPerCell;
        if (mask[k]) ++kept, ++cell[y * kGrid + x];
    }
}

// Benzerliğe göre sıralı eşleşmelerden son nokta kümesini çıkarır.
PairMatch finish(const MatchFrame& a, const MatchFrame& b, const std::vector<DMatch>& m, const Matx33d& rel) {
    PairMatch out;
    if (m.size() < 6) return out;
    std::vector<Point2f> pa, pb;
    for (const DMatch& k : m) {
        pa.push_back(a.p[k.queryIdx]);
        pb.push_back(b.p[k.trainIdx]);
    }
    std::vector<uchar> mask;
    const Mat h = findHomography(pa, pb, mask, RANSAC, kInlierPx);
    // OpenCV uyan noktaları ince ayardan sonra yeniden sayar: matris dolu olsa bile hiçbiri kalmayabilir
    const int inliers = h.empty() || !checkRange(h) ? 0 : countNonZero(mask);
    if (inliers < 4) return out;
    out.confidence = matchConfidence(inliers, m.size());
    keepBest(pa, pb, h, a.half, mask);
    for (size_t k = 0; k < m.size(); ++k) {
        const Point2d &x = a.photo[m[k].queryIdx], &y = b.photo[m[k].trainIdx];
        if (mask[k]) out.pts.push_back({x.x, x.y, y.x, y.y});
    }
    out.rel = rel;
    out.agreement = agreement(a, b, rel);
    return out;
}

// Odak bilinmiyorsa kenarlarda sapma büyür
double looseness(const MatchFrame& a, const MatchFrame& b) { return a.focalKnown && b.focalKnown ? 1 : 2.5; }

// Kaba dönüşü giderek daralan pencerelerle inceltir ve son eşleşme kümesini çıkarır.
PairMatch refine(const MatchFrame& a, const MatchFrame& b, Matx33d rel, double firstWindow) {
    const double loose = looseness(a, b);
    for (const double window : {firstWindow, 0.0125 * loose}) {
        const std::vector<DMatch> m = collect(a, b, rel, window);
        if (m.size() < 6) return PairMatch();
        ransacRotation(a, b, m, 0.007 * loose, rel);
    }
    return finish(a, b, collect(a, b, rel, kFinalWindow * loose), rel);
}

Matx33d turn(double yaw, double down) { // bakışı sağa `yaw`, aşağı `down` radyan çevirir
    Matx33d ry, rx;
    Rodrigues(Vec3d(0, yaw, 0), ry);
    Rodrigues(Vec3d(-down, 0, 0), rx);
    return rx * ry;
}

// `found[k]`: k. tepeden inceltilmiş aday, `offset[k]`: tahminden sapması (radyan).
PairMatch choose(std::vector<PairMatch>& found, const std::vector<double>& offset, bool trustPrior) {
    int best = -1;
    for (int k = 0; k < int(found.size()); ++k)
        if (found[k].confidence >= 1 && (best < 0 || found[k].agreement > found[best].agreement)) best = k;
    if (best < 0) return PairMatch();
    const int top = best;
    bool rival = false;
    for (int k = 0; k < int(found.size()); ++k) {
        if (found[k].confidence < 0.7 || found[k].agreement < found[top].agreement - kTie) continue;
        if (norm(found[k].rel - found[top].rel) < 0.03) continue; // aynı çözüm
        rival = true;
        if (trustPrior && found[k].confidence >= 1 && offset[k] < offset[best]) best = k;
    }
    if (rival && !trustPrior) {
        found[best].ambiguous = true;
        found[best].confidence = 0;
    }
    return found[best];
}

} // namespace

MatchFrame prepareMatching(const detail::ImageFeatures& f, const Mat& smallBgra, double focalRatio, bool focalKnown, double lens) {
    MatchFrame m;
    const double longSide = std::max(f.img_size.width, f.img_size.height), focal = focalRatio * longSide;
    m.focal = focal;
    m.textureFocal = focalRatio * std::max(smallBgra.cols, smallBgra.rows);
    Mat gray, blurred;
    cvtColor(smallBgra, gray, COLOR_BGRA2GRAY);
    gray.convertTo(gray, CV_32F);
    GaussianBlur(gray, blurred, Size(), 6); // pozlama ve köşe kararması farkı elenir
    m.texture = gray - blurred;
    m.focalKnown = focalKnown;
    m.half = Size2f(f.img_size.width * 0.5f, f.img_size.height * 0.5f);
    m.desc = f.descriptors.getMat(ACCESS_READ).clone();
    m.gw = int(f.img_size.width / kCell) + 1;
    m.gh = int(f.img_size.height / kCell) + 1;
    const int n = int(f.keypoints.size());
    const double k = lens / (m.half.width * m.half.width + m.half.height * m.half.height);
    std::vector<int> cell(n);
    std::map<std::pair<int, int>, int> seen;
    m.cellStart.assign(size_t(m.gw) * m.gh + 1, 0);
    for (int i = 0; i < n; ++i) {
        const Point2f pt = f.keypoints[i].pt, c = pt - Point2f(m.half.width, m.half.height);
        m.p.push_back(undistort(c.x, c.y, k));
        m.photo.push_back(Point2d(c) / longSide);
        m.ray.push_back(normalize(Vec3d(m.p[i].x, m.p[i].y, focal)));
        m.place.push_back(seen.emplace(std::make_pair(cvRound(pt.x), cvRound(pt.y)), i).first->second);
        const Point2f at = m.p[i] + Point2f(m.half.width, m.half.height);
        cell[i] = std::min(m.gh - 1, std::max(0, int(at.y / kCell))) * m.gw + std::min(m.gw - 1, std::max(0, int(at.x / kCell)));
        ++m.cellStart[cell[i] + 1];
    }
    std::partial_sum(m.cellStart.begin(), m.cellStart.end(), m.cellStart.begin());
    std::vector<int> at(m.cellStart.begin(), m.cellStart.end() - 1);
    m.cellItems.resize(n);
    for (int i = 0; i < n; ++i) m.cellItems[at[cell[i]]++] = i;
    return m;
}

PairMatch matchGuided(const MatchFrame& a, const MatchFrame& b, const Matx33d& rel, double maxError, bool trustPrior) {
    const float r = float(maxError * b.focal);
    std::vector<Vote> votes;
    for (int i = 0; i < int(a.p.size()); ++i) {
        Point2f q;
        if (!project(a, b, rel, i, r, q)) continue;
        // En benzer üç aday oy verir; oyun ağırlığı en iyiye yakınlığıdır
        constexpr float kFar = kVoteDistance * kVoteDistance;
        float d[3] = {kFar, kFar, kFar};
        int id[3] = {-1, -1, -1};
        around(b, q, r, [&](int j) {
            const float v = distanceSq(a, i, b, j);
            if (v >= d[2]) return;
            int k = 2;
            for (; k > 0 && v < d[k - 1]; --k) d[k] = d[k - 1], id[k] = id[k - 1];
            d[k] = v, id[k] = j;
        });
        for (int k = 0; k < 3 && id[k] >= 0; ++k) {
            const float w = (d[0] + 1) / (d[k] + 1);
            votes.push_back({b.p[id[k]].x - q.x, b.p[id[k]].y - q.y, w * w});
        }
    }
    std::vector<PairMatch> found;
    std::vector<double> offset;
    for (const Peak& p : findPeaks(votes, r, r, b.focal * 0.0048, maxError > 0.1 ? 16 : 5, 0.3f)) {
        found.push_back(refine(a, b, turn(p.x / b.focal, p.y / b.focal) * rel, 0.024));
        offset.push_back(std::hypot(p.x, p.y) / b.focal);
    }
    return choose(found, offset, trustPrior);
}

PairMatch matchFrom(const MatchFrame& a, const MatchFrame& b, std::vector<DMatch> m) {
    std::stable_sort(m.begin(), m.end(), [](const DMatch& x, const DMatch& y) { return x.distance < y.distance; });
    Matx33d rel = Matx33d::eye();
    if (m.size() >= 6) ransacRotation(a, b, m, 0.007 * looseness(a, b), rel);
    return finish(a, b, m, rel);
}

PairMatch matchBlind(const MatchFrame& a, const MatchFrame& b) {
    if (a.p.size() < 12 || b.p.size() < 12) return PairMatch();
    std::vector<std::vector<DMatch>> knn;
    BFMatcher(NORM_L2).knnMatch(a.desc, b.desc, knn, 4);
    auto lon = [](const Vec3d& d) { return std::atan2(d[0], d[2]); };
    auto lat = [](const Vec3d& d) { return std::atan2(d[1], std::hypot(d[0], d[2])); };
    std::vector<Vote> votes;
    for (const auto& c : knn)
        for (const DMatch& m : c) {
            if (m.distance > kVoteDistance) break;
            const Vec3d &x = a.ray[m.queryIdx], &y = b.ray[m.trainIdx];
            const float w = (c[0].distance + 1) / (m.distance + 1);
            votes.push_back({float(lon(y) - lon(x)), float(lat(y) - lat(x)), w * w * w * w});
        }
    std::vector<PairMatch> found;
    std::vector<double> offset;
    for (const Peak& p : findPeaks(votes, 2.0, 1.0, 0.0125, 60, 0.08f)) {
        found.push_back(refine(a, b, turn(p.x, p.y), 0.05));
        offset.push_back(std::hypot(p.x, p.y));
    }
    PairMatch m = choose(found, offset, false);
    if (m.agreement < 0.2) m.confidence = 0; // noktalar uyuyor ama görüntü uymuyor
    return m;
}

} // namespace pano
