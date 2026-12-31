// Tam çözünürlüklü panorama motoru.
//  * Kaynak kareler hiçbir aşamada küçültülerek panoramaya girmez; küçük kopyalar yalnızca
//    hizalama ve dikiş yolu ANALİZİ içindir.
//  * RAM bütçesi, çekirdek sayısı ve GPU'ya göre kendini ayarlar.
//  * Android'e bağımlı değildir; tools/host-test altında masaüstünde de derlenir.
#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include <opencv2/core.hpp>

namespace pano {

enum class Stage { Analyze = 0, Match, Align, Seams, Compose, Encode };
constexpr int kStageCount = 6;

struct FrameAnalysis; // özellikler + küçük kopya (+ RAM yeterse tam boy kare)
using AnalysisPtr = std::shared_ptr<FrameAnalysis>;

struct FrameInput {
    std::string path;            // JPEG (EXIF yönü uygulanarak okunur)
    double focalPerLongSide = 0; // odak(px) / uzun kenar(px); 0 = bilinmiyor
    bool hasPose = false;        // sensörden gelen yön var mı
    cv::Matx33d pose;            // kamera -> dünya (dünya: Z yukarı; kamera: x sağ, y aşağı, z ileri)
    AnalysisPtr analysis;        // çekim sırasında hazırlandıysa yeniden hesaplanmaz
};

struct Options {
    bool autoCrop = true;                 // siyah kenarları en büyük iç dikdörtgene kırp
    bool useGpu = true;
    int threads = 0;                      // 0 = tüm çekirdekler
    int64_t memoryBudget = 768LL << 20;   // kullanılabilecek yaklaşık RAM (bayt)
    std::string spillPath;                // RAM yetmezse tuvalin taşınacağı dosya
    double registrationMegapix = 0.8;     // yalnızca hizalama analizi
    double seamMegapix = 0.12;            // yalnızca dikiş yolu araması
    double maxOutputMegapix = 400;
    int blendBands = 5;
};

// Bitmiş panorama (BGR). RAM'de veya dosya destekli bellekte durur.
class Canvas {
public:
    static std::shared_ptr<Canvas> create(int width, int height, bool inRam, const std::string& spillPath);
    ~Canvas();
    Canvas(const Canvas&) = delete;
    Canvas& operator=(const Canvas&) = delete;
    cv::Mat mat;
    bool inRam() const { return map_ == nullptr; }

private:
    Canvas() = default;
    void* map_ = nullptr;
    size_t bytes_ = 0;
};

struct Stats {
    double stageMs[kStageCount] = {0};
    int cores = 0, workers = 0, tileSize = 0, tiles = 0;
    double gpuMegapix = 0, cpuMegapix = 0; // bükülen piksel miktarı
    double gpuMs = 0, cpuMs = 0;           // cpuMs tüm iş parçacıklarının toplamıdır
    std::string gpuName, gpuNote;
    bool canvasInRam = false;
};

struct Result {
    std::shared_ptr<Canvas> canvas;
    int width = 0, height = 0;
    double scale = 0;             // panorama ölçeği (px/radyan)
    double focal = 0;             // medyan odak (tam çözünürlük px); scale == focal => 1:1
    double spanDegrees = 0;
    bool full360 = false;
    double yawStart = 0, vStart = 0; // sol üst köşenin açısal konumu (test için)
    std::vector<cv::Size> frameSizes; // her kaynak karenin gerçekten okunan boyutu
    std::vector<int> placedByImage;   // görüntü eşleştirmesiyle yerleşenler
    std::vector<int> placedBySensor;  // dokusuz olduğu için sensör yönüyle yerleşenler
    std::vector<int> dropped;         // yerleştirilemeyenler
    double lens = 0;                  // karelerden ölçülen mercek bozulması (köşede oran; eksi = fıçı)
    double worstShift = 0;            // hizalamadan sonra en kötü ek yerinde kalan kayma (tam çözünürlük px)
    std::vector<cv::Matx33d> rotations;
    Stats stats;
};

struct PanoError : std::runtime_error {
    enum Code { Cancelled = 1, ReadFailed = 2, NotEnoughOverlap = 3, AlignFailed = 4, Storage = 5 };
    Code code;
    PanoError(Code c, const std::string& m) : std::runtime_error(m), code(c) {}
};

// Yalnızca çağıran iş parçacığında çalışır; false dönerse işlem iptal edilir.
using Progress = std::function<bool(Stage, float)>;

// Tek kareyi önceden çözümler (çekim sürerken arka planda çağrılabilir).
AnalysisPtr analyzeFrame(const std::string& path, const Options& opt, bool keepFullImage);
// Tam boy kareleri bırakır, özellikleri korur (sistem bellek istediğinde).
void dropFullImage(const AnalysisPtr& a);

Result stitch(const std::vector<FrameInput>& frames, const Options& opt, const Progress& progress);

// I420 (BT.601, sınırlı aralık). En/boy çift olmalı. HEIC kodlayıcı için.
void toI420(const cv::Mat& bgr, unsigned char* dst);

} // namespace pano
