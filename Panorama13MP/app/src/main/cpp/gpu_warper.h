// OpenGL ES 3.0 ile bükme. Kendi iş parçacığında çalışır; CPU çekirdekleri bu sırada boş kalmaz.
#pragma once

#include <memory>
#include <string>

#include <opencv2/core.hpp>

#include "warp.h"

namespace pano {

class GpuWarper {
public:
    // maxSource: kaynak karenin uzun kenarı, maxRegion: tek seferde istenecek en büyük bölge kenarı.
    // GPU kullanılamıyorsa warper yine oluşur ama ready() false döner; note() nedeni söyler.
    GpuWarper(int maxSource, int maxRegion);
    ~GpuWarper();

    bool ready() const;
    std::string renderer() const;
    std::string note() const;

    // GPU'da yer varsa işi yapar ve true döner. Meşgul/hatalıysa hemen false döner: çağıran CPU'da yapar.
    // `key` aynı kaynak görüntü için aynı olmalıdır; doku tekrar yüklenmez.
    // `wait` true ise GPU meşgul olsa da sıraya girer (test için).
    bool tryWarp(int key, const cv::Mat& bgra, const WarpGeometry& g, const cv::Rect& roi, cv::Mat& dst,
                 bool wait = false);

    // Ölçülen hız CPU'ya göre anlamsız derecede düşükse çağıran devre dışı bırakır.
    void disable(const std::string& why);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace pano
