// Kareler arasında ortak nokta arama.
//
// Alışılmış yöntem "en iyi aday ikinciden belirgin iyi olsun" kuralıyla çalışır; birbirine benzeyen
// ayrıntılarda (pencere dizisi, fayans, kitaplık) neredeyse her nokta bu kurala takılır. Burada:
//  * Sensör varsa her noktanın diğer karede nerede olması gerektiği birkaç derece hatayla bilinir.
//    Adaylar o çevreyle sınırlanır, kalan hata adayların oylamasıyla bulunur.
//  * Sensör yoksa aynı oylama, iki kare arasındaki kaymanın tamamı için yapılır.
// Birden çok kayma akla yatkınsa (tekrar eden desen) küçük kopyalar o kaymayla üst üste konur ve
// gerçekten çakışan seçilir; ikisi de aynı ölçüde çakışıyorsa sonuç "belirsiz" sayılır.
#pragma once

#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/stitching/detail/matchers.hpp>

namespace pano {

// Bir karenin eşleştirmeye hazırlanmış özellikleri; bütün çiftlerde ortak kullanılır.
struct MatchFrame {
    std::vector<cv::Point2f> p;     // görüntü merkezine göre, analiz ölçeğinde px (mercek bozulması giderilmiş)
    std::vector<cv::Point2d> photo; // fotoğraftaki yeri: merkeze göre, uzun kenar = 1
    std::vector<cv::Vec3d> ray;     // birim bakış ışını
    std::vector<int> place;         // aynı noktadaki (farklı yönlü) özellikler aynı numarayı alır
    cv::Mat desc;                   // CV_32F
    cv::Size2f half;
    double focal = 0;               // analiz ölçeğinde px
    bool focalKnown = false;

    cv::Mat texture;                // küçük kopyanın yerel kontrastı (CV_32F)
    double textureFocal = 0;        // ... ölçeğinde odak

    // Yakındaki özellikleri hızlı bulmak için ızgara
    int gw = 0, gh = 0;
    std::vector<int> cellStart, cellItems;
};

// `focalRatio`: odak / uzun kenar, `lens`: köşedeki mercek bozulması (bilinmiyorsa 0)
MatchFrame prepareMatching(const cv::detail::ImageFeatures& f, const cv::Mat& smallBgra, double focalRatio, bool focalKnown,
                           double lens);

struct PairMatch {
    double confidence = 0;                // 1 ve üstü: bu iki kare gerçekten örtüşüyor (Brown & Lowe)
    std::vector<cv::Vec4d> pts;           // uyuşan noktalar (ax, ay, bx, by), MatchFrame::photo biriminde
    cv::Matx33d rel = cv::Matx33d::eye(); // a kamerası -> b kamerası
    double agreement = 0;                 // üst üste konduğunda görüntü benzerliği (-1..1)
    bool ambiguous = false;               // birden çok dönüş aynı ölçüde uyuyor
};

// `rel`: tahmini a -> b dönüşü, `maxError`: beklenen en büyük hatası (radyan).
// Belirsizlikte `trustPrior` ise tahmine en yakın aday seçilir, değilse çift reddedilir.
PairMatch matchGuided(const MatchFrame& a, const MatchFrame& b, const cv::Matx33d& rel, double maxError, bool trustPrior);

// Yön bilgisi olmadan; iki karenin de kabaca düz tutulduğunu varsayar.
PairMatch matchBlind(const MatchFrame& a, const MatchFrame& b);

// Başka bir eşleştiricinin bulduğu çiftleri aynı elemeden geçirir.
PairMatch matchFrom(const MatchFrame& a, const MatchFrame& b, std::vector<cv::DMatch> matches);

inline double matchConfidence(int inliers, size_t matches) {
    return inliers < 6 ? 0 : std::min(3.0, inliers / (8 + 0.3 * double(matches)));
}

} // namespace pano
