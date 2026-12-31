// Demet dengeleme: bütün karelerin yönü, odak ve mercek bozulması tek seferde, eşleşen noktaların
// bakış ışınları en iyi çakışacak biçimde çözülür. Uyumsuz noktaların ağırlığı kendiliğinden düşer.
//
// Merceğin köşede %0,5'lik bozulması bile tam çözünürlükte ~13 px kaymadır; düzeltilmezse ek
// yerlerinde çift kenar oluşur. Bozulma da bu yüzden karelerin kendisinden ölçülür.
#pragma once

#include <vector>

#include <opencv2/core.hpp>

namespace pano {

// Konumlar ve odak, görüntünün uzun kenarı 1 olacak biçimde ölçeklidir.
struct BundleFrame {
    double focal = 0.8;
    double lens = 0;       // köşedeki bozulma oranı (geometry.h'deki k = lens / corner2)
    double corner2 = 0.39; // merkezden köşeye uzaklığın karesi
    int camera = 0;        // aynı numaralı kareler aynı odağı ve merceği paylaşır
    cv::Matx33d R = cv::Matx33d::eye(); // sonuç: kamera -> ortak eksen (bağlantısız her grubun ekseni ayrıdır)
};

struct BundleLink {
    int a = 0, b = 0;
    std::vector<cv::Vec4d> pts; // (ax, ay, bx, by): merkeze göre, fotoğraftaki konumlar
};

struct BundleOptions {
    bool focalKnown = true;     // false: başlangıç odağı yalnızca bir tahmin
    double frameFocalSigma = 0; // > 0: netlik kilitli değilse karelerin odağı ortak değerden bu kadar sapabilir
};

// Başlangıç odağından yönleri, odağı ve merceği çözer. Akla yatkın bir çözüm yoksa false döner ve
// `frames` değişmez.
bool solveBundle(std::vector<BundleFrame>& frames, const std::vector<BundleLink>& links, const BundleOptions& opt);

} // namespace pano
