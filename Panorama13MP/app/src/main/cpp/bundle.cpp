#include "bundle.h"

#include <algorithm>
#include <cmath>
#include <numeric>

#include <opencv2/calib3d.hpp>

#include "geometry.h"

using namespace cv;

namespace pano {
namespace {

constexpr double kLongSide = 1033;  // sapmalar analiz ölçeğinde (0,8 MP) piksel olarak ölçülür
constexpr double kLensSigma = 0.02; // mercek bozulmasına ön bilgi: sıfıra yakın

struct State {
    std::vector<Matx33d> R;
    std::vector<double> focal; // log, kamera başına
    std::vector<double> lens;
    std::vector<double> own;   // log, kare başına sapma
};

struct Ray {
    Vec3d u, byFocal, byLens; // birim ışın ve türevleri, ortak eksende
};

class Problem {
public:
    // `focalScale`: denenecek başlangıç odağının tahmine oranı
    Problem(const std::vector<BundleFrame>& f, const std::vector<BundleLink>& l, const BundleOptions& o, double focalScale)
        : frames_(f), links_(l), opt_(o), n_(int(f.size())) {
        for (const auto& x : f) cams_ = std::max(cams_, x.camera + 1);
        prior_.assign(cams_, 0);
        s.lens.assign(cams_, 0);
        s.own.assign(n_, 0);
        for (const auto& x : f) {
            prior_[x.camera] = std::log(x.focal);
            s.lens[x.camera] = x.lens;
        }
        s.focal = prior_;
        for (double& v : s.focal) v += std::log(focalScale);
        dim_ = 3 * n_ + 2 * cams_ + (o.frameFocalSigma > 0 ? n_ : 0);
        chain();
    }

    // Levenberg-Marquardt; `sigma` px'ten büyük sapmaların ağırlığı düşer (Cauchy). Kalan maliyeti döndürür.
    double run(double sigma, int iterations) {
        double cost = evaluate(s, sigma, true), damping = 1e-4;
        for (int it = 0; it < iterations; ++it) {
            const Mat h = H_.clone(), g = g_.clone();
            bool better = false;
            for (int attempt = 0; attempt < 8 && !better; ++attempt) {
                Mat a = h.clone(), step;
                for (int i = 0; i < dim_; ++i) a.at<double>(i, i) *= 1 + damping;
                if (!solve(a, -g, step, DECOMP_CHOLESKY)) {
                    damping = std::max(damping * 10, 1e-6);
                    continue;
                }
                const State next = moved(step);
                const double c = evaluate(next, sigma, false);
                if (c < cost) {
                    better = true;
                    const double gain = (cost - c) / std::max(cost, 1e-12);
                    s = next;
                    cost = evaluate(s, sigma, true);
                    damping = std::max(damping * 0.1, 1e-9);
                    if (gain < 1e-7) return cost;
                } else {
                    damping *= 10;
                }
            }
            if (!better) break;
        }
        return cost;
    }

    double medianError() const { // px
        std::vector<double> e;
        for (const BundleLink& l : links_)
            for (const Vec4d& p : l.pts)
                e.push_back(norm(ray(s, l.a, p[0], p[1]).u - ray(s, l.b, p[2], p[3]).u) * pixelsPerRadian(s, l));
        if (e.empty()) return -1;
        std::nth_element(e.begin(), e.begin() + e.size() / 2, e.end());
        return e[e.size() / 2];
    }

    State s;

private:
    // Başlangıç yönleri: kareler en çok ortak noktalı çiftten başlayarak birbirine eklenir.
    void chain() {
        s.R.assign(n_, Matx33d::eye());
        std::vector<int> group(n_), order(links_.size());
        std::iota(group.begin(), group.end(), 0);
        std::iota(order.begin(), order.end(), 0);
        std::stable_sort(order.begin(), order.end(), [&](int x, int y) { return links_[x].pts.size() > links_[y].pts.size(); });
        for (int k : order) {
            const BundleLink& l = links_[k];
            const int ga = group[l.a], gb = group[l.b];
            if (ga == gb) continue;
            Matx33d sum = Matx33d::zeros(); // yönler henüz birim: ışınlar kendi kamerasının ekseninde
            for (const Vec4d& p : l.pts) sum += outer(cameraRay(l.b, p[2], p[3]), cameraRay(l.a, p[0], p[1]));
            const Matx33d G = s.R[l.a] * fitRotation(sum).t() * s.R[l.b].t();
            for (int i = 0; i < n_; ++i)
                if (group[i] == gb) s.R[i] = G * s.R[i], group[i] = ga;
        }
        // Her grubun ortak ekseni keyfidir: ilk karesi yerinde tutulur
        for (int i = 0; i < n_; ++i)
            if (std::find(group.begin(), group.begin() + i, group[i]) == group.begin() + i) fixed_.push_back(i);
    }

    Vec3d cameraRay(int i, double x, double y) const {
        const BundleFrame& f = frames_[i];
        const Point2d p = undistort(x, y, s.lens[f.camera] / f.corner2);
        return normalize(Vec3d(p.x, p.y, std::exp(s.focal[f.camera])));
    }

    double logFocal(const State& st, int i) const { return st.focal[frames_[i].camera] + st.own[i]; }

    // Sapma açı olarak ölçülseydi odağı büyütmek her hatayı küçültür, açık uçlu panoramada odak sonsuza kaçardı.
    double pixelsPerRadian(const State& st, const BundleLink& l) const {
        return kLongSide * std::exp(0.5 * (logFocal(st, l.a) + logFocal(st, l.b)));
    }

    Ray ray(const State& st, int i, double x, double y) const {
        const BundleFrame& f = frames_[i];
        const double lens = st.lens[f.camera], focal = std::exp(logFocal(st, i));
        const Point2d p = undistort(x, y, lens / f.corner2);
        const double r2 = (p.x * p.x + p.y * p.y) / f.corner2, d = -r2 / (1 + 3 * lens * r2);
        const Vec3d v(p.x, p.y, focal);
        const double inv = 1 / norm(v);
        const Vec3d u = v * inv;
        auto tangent = [&](const Vec3d& dv) { return (dv - u * u.dot(dv)) * inv; };
        const Matx33d& R = st.R[i];
        return {R * u, R * tangent({0, 0, focal}), R * tangent({p.x * d, p.y * d, 0})};
    }

    double evaluate(const State& st, double sigma, bool derivatives) {
        if (derivatives) {
            H_ = Mat::zeros(dim_, dim_, CV_64F);
            g_ = Mat::zeros(dim_, 1, CV_64F);
        }
        const double s2 = sigma * sigma;
        double cost = 0;
        for (const BundleLink& l : links_) {
            const double unit = pixelsPerRadian(st, l);
            for (const Vec4d& p : l.pts) {
                const Ray a = ray(st, l.a, p[0], p[1]), b = ray(st, l.b, p[2], p[3]);
                const Vec3d e = (a.u - b.u) * unit;
                const double q = e.dot(e) / s2;
                cost += s2 * std::log1p(q);
                if (!derivatives) continue;
                Vec3d col[12];
                int idx[12], k = 0;
                auto add = [&](int at, const Vec3d& v) { idx[k] = at, col[k++] = v; };
                for (int c = 0; c < 3; ++c) { // d(w x u)/dw
                    Vec3d axis(0, 0, 0);
                    axis[c] = 1;
                    add(3 * l.a + c, axis.cross(a.u) * unit);
                    add(3 * l.b + c, axis.cross(b.u) * -unit);
                }
                const int ca = 3 * n_ + 2 * frames_[l.a].camera, cb = 3 * n_ + 2 * frames_[l.b].camera;
                // Odak hem ışınları hem de radyan başına pikseli (`unit`) değiştirir
                const Vec3d fa = a.byFocal * unit + e * 0.5, fb = b.byFocal * -unit + e * 0.5;
                if (ca == cb) {
                    add(ca, fa + fb);
                    add(ca + 1, (a.byLens - b.byLens) * unit);
                } else {
                    add(ca, fa), add(ca + 1, a.byLens * unit);
                    add(cb, fb), add(cb + 1, b.byLens * -unit);
                }
                if (opt_.frameFocalSigma > 0) {
                    add(3 * n_ + 2 * cams_ + l.a, fa);
                    add(3 * n_ + 2 * cams_ + l.b, fb);
                }
                const double w = 1 / (1 + q);
                for (int i = 0; i < k; ++i) {
                    const Vec3d wc = col[i] * w;
                    g_.at<double>(idx[i]) += wc.dot(e);
                    double* row = H_.ptr<double>(idx[i]);
                    for (int j = 0; j < k; ++j) row[idx[j]] += wc.dot(col[j]);
                }
            }
        }
        // Ön bilgiler zayıftır: yalnızca noktaların belirleyemediği yönde söz sahibi olurlar
        auto prior = [&](int at, double value, double width) {
            const double v = value / width;
            cost += v * v;
            if (derivatives) {
                H_.at<double>(at, at) += 1 / (width * width);
                g_.at<double>(at) += v / width;
            }
        };
        for (int c = 0; c < cams_; ++c) {
            prior(3 * n_ + 2 * c, st.focal[c] - prior_[c], opt_.focalKnown ? 0.03 : 0.4);
            prior(3 * n_ + 2 * c + 1, st.lens[c], kLensSigma);
        }
        if (opt_.frameFocalSigma > 0)
            for (int i = 0; i < n_; ++i) prior(3 * n_ + 2 * cams_ + i, st.own[i], opt_.frameFocalSigma);
        if (derivatives)
            for (int i : fixed_)
                for (int c = 0; c < 3; ++c) H_.at<double>(3 * i + c, 3 * i + c) += 1e12;
        return cost;
    }

    State moved(const Mat& step) const {
        State o = s;
        for (int i = 0; i < n_; ++i) {
            Matx33d d;
            Rodrigues(Vec3d(step.at<double>(3 * i), step.at<double>(3 * i + 1), step.at<double>(3 * i + 2)), d);
            o.R[i] = d * o.R[i];
        }
        for (int c = 0; c < cams_; ++c) {
            o.focal[c] += step.at<double>(3 * n_ + 2 * c);
            o.lens[c] = std::max(-0.12, std::min(0.12, o.lens[c] + step.at<double>(3 * n_ + 2 * c + 1)));
        }
        if (opt_.frameFocalSigma > 0)
            for (int i = 0; i < n_; ++i) o.own[i] += step.at<double>(3 * n_ + 2 * cams_ + i);
        return o;
    }

    const std::vector<BundleFrame>& frames_;
    const std::vector<BundleLink>& links_;
    const BundleOptions& opt_;
    const int n_;
    int cams_ = 1, dim_ = 0;
    std::vector<double> prior_;
    std::vector<int> fixed_;
    Mat H_, g_;
};

} // namespace

bool solveBundle(std::vector<BundleFrame>& frames, const std::vector<BundleLink>& links, const BundleOptions& opt) {
    // Odak bilinmiyorsa geniş açıdan teleye birkaç başlangıç denenir, en iyi uyan sürdürülür
    const std::vector<double> starts = opt.focalKnown ? std::vector<double>{1} : std::vector<double>{1, 0.65, 0.8, 1.25, 1.6, 2.2, 3.5};
    std::vector<Problem> tries;
    int best = 0;
    double least = 0;
    for (double scale : starts) {
        tries.emplace_back(frames, links, opt, scale);
        const double cost = tries.back().run(8, opt.focalKnown ? 12 : 8); // önce kaba uyum
        if (tries.size() == 1 || cost < least) least = cost, best = int(tries.size()) - 1;
    }
    Problem& p = tries[best];
    p.run(1.5, 30); // sonra yanlış noktalar dışarıda
    const double error = p.medianError();
    if (error < 0 || error > 15) return false;
    const double limit = opt.focalKnown ? 1.7 : 8;
    std::vector<BundleFrame> out = frames;
    for (size_t i = 0; i < out.size(); ++i) {
        out[i].R = p.s.R[i];
        out[i].focal = std::exp(p.s.focal[out[i].camera] + p.s.own[i]);
        out[i].lens = p.s.lens[out[i].camera];
        const double ratio = out[i].focal / frames[i].focal;
        if (!checkRange(out[i].R) || !(ratio > 1 / limit && ratio < limit) || std::abs(out[i].lens) > 0.1) return false;
    }
    frames = out;
    return true;
}

} // namespace pano
