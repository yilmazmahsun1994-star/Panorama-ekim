// Çok çekirdekli JPEG kodlayıcı: görüntü yatay bantlara bölünür, bantlar paralel kodlanır ve
// yeniden başlatma işaretleriyle (RSTn) tek bir standart baseline JPEG'e birleştirilir.
#pragma once

#include <functional>
#include <vector>

#include <opencv2/core.hpp>

namespace pano {

// app1: dosyanın başına eklenecek hazır APP1 (EXIF) parçası; boş olabilir (0xFFE1 dahil).
// fd: yazmaya açık dosya tanıtıcısı; kapatılmaz.
void writeJpegParallel(const cv::Mat& bgr, int fd, int quality,
                       const std::vector<unsigned char>& app1, int threads,
                       const std::function<void(float)>& tick = {});

} // namespace pano
