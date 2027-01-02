// Silindirik bükme: panorama pikselinden kaynak karedeki konuma geçiş ve 8x8 Lanczos örnekleme.
// CPU (NEON/SSE) ve GPU (gpu_warper) aynı ağırlık tablosunu kullanır; sonuçları eşdeğerdir.
#pragma once

#include <cstdint>

#include <opencv2/core.hpp>

namespace pano {

struct WarpGeometry {
    cv::Matx33d Rt;      // panorama -> kamera dönüşü
    double focal = 0;    // kaynak px
    double yawStart = 0; // tuvalin x=0 sınırındaki açı (radyan)
    double vStart = 0;   // tuvalin y=0 sınırındaki yükseklik (tan)
    double scale = 0;    // tuval px/radyan
    double lens = 0;     // mercek bozulması (geometry.h'deki k, kaynak px^-2)
};

// Bozulma modeli karenin dışında geçerli değildir (yeterince uzakta geri katlanır): r² bundan öteye büyütülmez.
inline double lensLimit(const cv::Size& source) { return 0.5 * (double(source.width) * source.width + double(source.height) * source.height); }

struct LanczosTable {
    static constexpr int kPhases = 256; // 1/256 px konum duyarlılığı
    static constexpr int kBits = 14;
    alignas(16) int16_t fixed[kPhases + 1][8]; // satır toplamı tam 1<<kBits
    float real[kPhases + 1][8];
    static const LanczosTable& get();

private:
    LanczosTable();
};

// `bgra` (CV_8UC4) karesini tuvalin `roi` bölgesine örnekler. Çıktının alfa kanalı:
// 255 = piksel karenin içinde, 0 = dışında (renk kenardan uzatılır). Tek iş parçacığı.
void warpCpu(const cv::Mat& bgra, const WarpGeometry& g, const cv::Rect& roi, cv::Mat& dst,
             bool forceScalar = false);

} // namespace pano
