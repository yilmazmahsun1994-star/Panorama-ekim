// Birkaç dosyanın ortak kullandığı küçük geometri işlevleri.
#pragma once

#include <opencv2/core.hpp>

namespace pano {

// Mercek modeli: bozuk = düz * (1 + k * r²); konumlar görüntü merkezine göredir, r düz konumun uzaklığıdır.
// Buradaki işlev tersini alır: fotoğraftaki (bozuk) konumdan düz konuma.
inline cv::Point2d undistort(double x, double y, double k) {
    double ux = x, uy = y;
    if (k != 0)
        for (int i = 0; i < 8; ++i) {
            const double g = 1 + k * (ux * ux + uy * uy);
            ux = x / g;
            uy = y / g;
        }
    return {ux, uy};
}

inline cv::Matx33d outer(const cv::Vec3d& b, const cv::Vec3d& a) {
    return cv::Matx33d(b[0] * a[0], b[0] * a[1], b[0] * a[2], b[1] * a[0], b[1] * a[1], b[1] * a[2], b[2] * a[0], b[2] * a[1],
                       b[2] * a[2]);
}

// `sum` = toplam(outer(b, a)): a ışınlarını b ışınlarına en iyi çeviren dönüş (Kabsch)
inline cv::Matx33d fitRotation(const cv::Matx33d& sum) {
    cv::Matx33d u, vt;
    cv::Vec3d w;
    cv::SVD::compute(sum, w, u, vt);
    return u * cv::Matx33d::diag(cv::Vec3d(1, 1, determinant(u) * determinant(vt) < 0 ? -1 : 1)) * vt;
}

} // namespace pano
