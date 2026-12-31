#include "jpeg_writer.h"

#include <unistd.h>

#include <cerrno>
#include <stdexcept>

#include <opencv2/imgcodecs.hpp>

#include "perf.h"

namespace pano {
namespace {

// İlk SOS başlığının bittiği konumu bulur; istenirse SOF0 içindeki yüksekliği değiştirir.
size_t scanHeader(std::vector<uchar>& j, int newHeight) {
    size_t p = 2; // SOI
    while (p + 4 <= j.size()) {
        if (j[p] != 0xFF) break;
        const uchar marker = j[p + 1];
        const size_t len = size_t(j[p + 2]) << 8 | j[p + 3];
        if (marker == 0xC0 && newHeight > 0) {
            j[p + 5] = uchar(newHeight >> 8);
            j[p + 6] = uchar(newHeight & 0xFF);
        }
        p += 2 + len;
        if (marker == 0xDA) return p;
    }
    throw std::runtime_error("unexpected jpeg layout");
}

} // namespace

void writeJpegParallel(const cv::Mat& bgr, int fd, int quality, const std::vector<uchar>& app1,
                       int threads, const std::function<void(float)>& tick) {
    if (bgr.cols > 65500 || bgr.rows > 65500) throw std::runtime_error("jpeg size limit");
    // Bant yüksekliği 8 MCU satırının (8*16 px) katı: her bant RST0'dan başlar, numaralama kesintisiz sürer.
    const int unit = 8 * 16;
    const int bandRows = std::max(1, bgr.rows / (unit * std::max(1, threads) * 2)) * unit;
    const int bands = (bgr.rows + bandRows - 1) / bandRows;
    const int mcusPerRow = (bgr.cols + 15) / 16;
    std::vector<std::vector<uchar>> part(bands);
    parallelRun(threads, bands, [&](int b) {
        const cv::Mat rows = bgr.rowRange(b * bandRows, std::min(bgr.rows, (b + 1) * bandRows));
        if (!cv::imencode(".jpg", rows, part[b],
                          {cv::IMWRITE_JPEG_QUALITY, quality, cv::IMWRITE_JPEG_RST_INTERVAL, mcusPerRow}))
            throw std::runtime_error("jpeg encode failed");
    }, tick);

    auto put = [&](const uchar* d, size_t n) {
        while (n > 0) {
            const ssize_t k = ::write(fd, d, n);
            if (k < 0 && errno == EINTR) continue;
            if (k <= 0) throw std::runtime_error("jpeg write failed");
            d += k;
            n -= size_t(k);
        }
    };
    for (int b = 0; b < bands; ++b) {
        std::vector<uchar>& j = part[b];
        const size_t data = scanHeader(j, b == 0 ? bgr.rows : 0);
        const size_t end = j.size() - 2;
        if (j[end] != 0xFF || j[end + 1] != 0xD9) throw std::runtime_error("unexpected jpeg layout");
        if (b == 0) {
            put(j.data(), 2);
            if (!app1.empty()) put(app1.data(), app1.size());
            put(j.data() + 2, data - 2);
        } else {
            const uchar rst[2] = {0xFF, 0xD7}; // önceki bandın son satırının sayacı her zaman 7'dir
            put(rst, 2);
        }
        put(j.data() + data, end - data);
        std::vector<uchar>().swap(j);
    }
    const uchar eoi[2] = {0xFF, 0xD9};
    put(eoi, 2);
}

} // namespace pano
