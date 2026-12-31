// Motor testleri. Gerçek geometrisi bilinen 3072x4096 kareler üretir ve sonucu ona karşı ölçer.
//   pano_test synth <dizin> [--frames 12] [--step 30] [--wall | --facade] [--drift 3] [--lens 0]
//       test kareleri üret (drift: jiroskop kayması, derece/tur; lens: köşede fıçı bozulması, yüzde)
//   pano_test check <dizin> [seçenekler]                          birleştir + gerçekle karşılaştır
//       [--max-err px] [--min-psnr dB] [--expect-sensor kare-sayısı]
//   pano_test stitch <çıktı.jpg> [seçenekler] <foto...>           gerçek fotoğrafları birleştir
//   pano_test units                                               birim testleri (SIMD, GPU, JPEG)
//   pano_test fuzz <adet> [--seed N] [--verbose]                  bozuk ve ilgisiz karelerle dayanıklılık
// seçenekler: --threads N --budget MB --no-gpu --no-crop --no-pose --spill --reg MP --out dosya.jpg
#include <fcntl.h>
#include <sys/resource.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <map>
#include <mutex>
#include <sstream>

#include <opencv2/calib3d.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "gpu_warper.h"
#include "jpeg_writer.h"
#include "pano_engine.h"
#include "perf.h"
#include "warp.h"

using namespace cv;

namespace {

constexpr int kW = 3072, kH = 4096;
constexpr double kFocal = 3300.0;
constexpr int kTexW = 20736, kTexH = 5200; // 3300.2 px/radyan
const double kTexScale = kTexW / (2 * CV_PI);

struct Args {
    std::vector<std::string> pos;
    std::map<std::string, std::string> opt;
    bool has(const std::string& k) const { return opt.count(k) > 0; }
    double num(const std::string& k, double d) const { return has(k) ? std::stod(opt.at(k)) : d; }
};

void saveJpeg(const Mat& img, const std::string& path, int quality) {
    const int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) throw std::runtime_error("cannot write " + path);
    pano::writeJpegParallel(img, fd, quality, {}, pano::cpuCount());
    ::close(fd);
}

Matx33d rodrigues(Vec3d v) {
    Matx33d R;
    Rodrigues(v, R);
    return R;
}

// Kamera -> dünya (Z yukarı, azimut sağa doğru artar)
Matx33d cameraPose(double yaw, double pitch, double roll) {
    const Matx33d base(1, 0, 0, 0, 0, 1, 0, -1, 0); // kamera x->Doğu, z->Kuzey, y->aşağı
    return rodrigues({0, 0, -yaw}) * base * rodrigues({pitch, 0, 0}) * rodrigues({0, 0, roll});
}

// Zengin ayrıntılı silindirik sahne; --wall ile 60°-122° arası tamamen dokusuz: 90°'ye bakan karede
// hiç ayrıntı kalmaz ve iki yanındaki kareler birbirini görmez (zincir kopar).
Mat makeWorld(bool wall) {
    RNG rng(7);
    Mat world(kTexH, kTexW, CV_8UC3, Scalar(120, 120, 120));
    for (int oct = 0; oct < 5; ++oct) {
        const int cell = 512 >> oct;
        Mat noise(kTexH / cell + 1, kTexW / cell, CV_8UC3), big;
        rng.fill(noise, RNG::UNIFORM, 0, 256);
        resize(noise, big, world.size(), 0, 0, INTER_LINEAR);
        addWeighted(world, 0.68, big, 0.32, 0, world);
    }
    for (int i = 0; i < 9000; ++i) {
        const Scalar c(rng.uniform(0, 256), rng.uniform(0, 256), rng.uniform(0, 256));
        const Point p(rng.uniform(40, kTexW - 400), rng.uniform(40, kTexH - 40));
        const int s = rng.uniform(6, 120);
        switch (i % 4) {
            case 0: rectangle(world, Rect(p, Size(s, rng.uniform(6, 160))), c, i % 3 ? FILLED : 3, LINE_AA); break;
            case 1: ellipse(world, p, Size(s / 2 + 2, s / 3 + 2), rng.uniform(0, 180), 0, 360, c, i % 3 ? FILLED : 2, LINE_AA); break;
            case 2: line(world, p, p + Point(rng.uniform(-200, 200), rng.uniform(-200, 200)), c, rng.uniform(1, 5), LINE_AA); break;
            default: putText(world, "Panorama " + std::to_string(i), p, FONT_HERSHEY_SIMPLEX, rng.uniform(0.4, 2.0), c, rng.uniform(1, 4), LINE_AA);
        }
    }
    GaussianBlur(world, world, Size(5, 5), 0.6);
    if (wall) { // düz, hafif geçişli duvar
        const int x0 = int(60.0 / 360 * kTexW), w = int(62.0 / 360 * kTexW);
        for (int x = 0; x < w; ++x)
            world.col(x0 + x).setTo(Scalar(190 + 20.0 * x / w, 200 + 10.0 * x / w, 205));
    }
    return world;
}

// Birbirinin aynısı pencerelerden oluşan bina cephesi: ayrıntı bol ama ayırt edici ayrıntı çok az.
// Pencere aralığı 5,9° yatay, 7,3° düşeydir.
Mat makeFacade() {
    RNG rng(11);
    Mat world(kTexH, kTexW, CV_8UC3, Scalar(150, 170, 185));
    const int cols = 61, rows = 12, dx = kTexW / cols, dy = kTexH / rows;
    for (int r = 0; r < rows; ++r)
        for (int c = 0; c < cols; ++c) {
            const Rect w(c * dx + 90, r * dy + 90, 160, 250);
            rectangle(world, w, Scalar(60, 50, 45), FILLED);
            rectangle(world, w, Scalar(230, 235, 238), 10, LINE_AA);
            line(world, {w.x + 80, w.y}, {w.x + 80, w.y + 250}, Scalar(230, 235, 238), 8, LINE_AA);
            line(world, {w.x, w.y + 80}, {w.x + 160, w.y + 80}, Scalar(230, 235, 238), 8, LINE_AA);
            if (rng.uniform(0, 3) == 0) rectangle(world, Rect(w.x + 10, w.y + 90, 60, 150), Scalar(150, 160, 200), FILLED); // perde
        }
    for (int i = 0; i < 90; ++i) // seyrek, birbirinden farklı ayrıntılar
        putText(world, std::to_string(rng.uniform(100, 99999)), {rng.uniform(40, kTexW - 400), rng.uniform(40, kTexH - 40)},
                FONT_HERSHEY_SIMPLEX, rng.uniform(0.6, 1.6), Scalar(rng.uniform(0, 256), rng.uniform(0, 256), rng.uniform(0, 256)), 3, LINE_AA);
    Mat grain(world.size(), CV_8UC3);
    rng.fill(grain, RNG::UNIFORM, 0, 12);
    world += grain;
    GaussianBlur(world, world, Size(5, 5), 0.8);
    return world;
}

// `lens`: merceğin köşede içe çekme oranı (0.01 = %1). Bozuk nokta = düz nokta * (1 - lens * r²), r köşede 1.
Mat renderFrame(const Mat& world, const Matx33d& pose, double lens) {
    const double corner2 = (kW * kW + kH * kH) * 0.25;
    Mat out(kH, kW, CV_8UC3);
    parallel_for_(Range(0, kH / 64), [&](const Range& r) {
        for (int t = r.start; t < r.end; ++t) {
            Mat mx(64, kW, CV_32F), my(64, kW, CV_32F);
            for (int j = 0; j < 64; ++j)
                for (int x = 0; x < kW; ++x) {
                    double px = x + 0.5 - kW * 0.5, py = t * 64 + j + 0.5 - kH * 0.5;
                    if (lens != 0) { // bozuk konumdan düz konuma: sabit nokta yinelemesi
                        double ux = px, uy = py;
                        for (int k = 0; k < 6; ++k) {
                            const double g = 1 - lens * (ux * ux + uy * uy) / corner2;
                            ux = px / g, uy = py / g;
                        }
                        px = ux, py = uy;
                    }
                    const Vec3d d = pose * Vec3d(px / kFocal, py / kFocal, 1);
                    double az = std::atan2(d[0], d[1]);
                    if (az < 0) az += 2 * CV_PI;
                    mx.at<float>(j, x) = float(az * kTexScale - 0.5);
                    my.at<float>(j, x) = float(-d[2] / std::hypot(d[0], d[1]) * kTexScale + kTexH * 0.5 - 0.5);
                }
            Mat part = out.rowRange(t * 64, t * 64 + 64);
            remap(world, part, mx, my, INTER_CUBIC, BORDER_WRAP);
        }
    });
    return out;
}

void saveMat(std::ostream& o, const Matx33d& m) {
    for (double v : m.val) o << ' ' << v;
}

int synth(const Args& a) {
    const std::string dir = a.pos.at(0);
    const int n = int(a.num("frames", 12));
    const double step = a.num("step", 30) * CV_PI / 180, deg = CV_PI / 180;
    const Mat world = a.has("facade") ? makeFacade() : makeWorld(a.has("wall"));
    // PNG yerine ham veri: 320 MB'ı sıkıştırmak dakikalar sürer
    std::ofstream bin(dir + "/world.bin", std::ios::binary);
    bin.write(reinterpret_cast<const char*>(world.data), std::streamsize(world.total() * 3));
    std::ofstream meta(dir + "/frames.txt");
    meta.precision(12);
    RNG rng(42);
    std::vector<Matx33d> truth(n), sensed(n);
    std::vector<double> gain(n);
    for (int i = 0; i < n; ++i) {
        truth[i] = cameraPose(i * step + rng.uniform(-1.5, 1.5) * deg, rng.uniform(-1.5, 1.5) * deg, rng.uniform(-1.2, 1.2) * deg);
        // Jiroskop hatası: ~0.5° rastgele + tur boyunca biriken kayma
        const Vec3d err(rng.gaussian(0.4) * deg, rng.gaussian(0.4) * deg, (rng.gaussian(0.5) + a.num("drift", 3) * i / n) * deg);
        sensed[i] = rodrigues(err) * truth[i];
        gain[i] = rng.uniform(0.96, 1.04);
    }
    for (int i = 0; i < n; ++i) {
        Mat img = renderFrame(world, truth[i], a.num("lens", 0) / 100);
        parallel_for_(Range(0, kH), [&](const Range& r) { // köşe kararması + pozlama farkı + gürültü
            for (int y = r.start; y < r.end; ++y) {
                RNG nr(uint64(i) * 100003 + y + 1);
                uchar* p = img.ptr<uchar>(y);
                for (int x = 0; x < kW; ++x) {
                    const double dx = (x - kW * 0.5) / (kH * 0.5), dy = (y - kH * 0.5) / (kH * 0.5);
                    const double g = gain[i] * (1 - 0.10 * (dx * dx + dy * dy));
                    const double noise = nr.gaussian(1.5);
                    for (int c = 0; c < 3; ++c) p[3 * x + c] = saturate_cast<uchar>(p[3 * x + c] * g + noise);
                }
            }
        });
        const std::string name = format("frame_%02d.jpg", i);
        saveJpeg(img, dir + "/" + name, 97);
        meta << name << ' ' << kFocal * 1.03 / kH; // kamera meta verisi %3 yanlış olsun
        saveMat(meta, truth[i]);
        saveMat(meta, sensed[i]);
        meta << '\n';
    }
    std::cout << n << " kare yazildi: " << dir << "\n";
    return 0;
}

pano::Options options(const Args& a) {
    pano::Options o;
    o.useGpu = !a.has("no-gpu");
    o.autoCrop = !a.has("no-crop");
    o.threads = int(a.num("threads", 0));
    o.memoryBudget = int64_t(a.num("budget", 4096)) << 20;
    o.registrationMegapix = a.num("reg", o.registrationMegapix);
    if (a.has("spill")) o.spillPath = a.opt.at("spill");
    return o;
}

void printStats(const pano::Result& r) {
    static const char* names[] = {"analiz", "eslestirme", "hizalama", "dikis", "birlestirme", "jpeg"};
    printf("panorama : %d x %d = %.1f MP, %.0f derece%s, olcek/odak = %.4f\n", r.width, r.height,
           r.width * double(r.height) / 1e6, r.spanDegrees, r.full360 ? " (tam tur)" : "", r.scale / r.focal);
    printf("kareler  : %zu adet, ilk boyut %dx%d | goruntuyle %zu, sensorle %zu, disarida %zu\n", r.frameSizes.size(),
           r.frameSizes[0].width, r.frameSizes[0].height, r.placedByImage.size(), r.placedBySensor.size(), r.dropped.size());
    printf("kayma    : en kotu ek yerinde %.2f px | mercek %%%.2f\n", r.worstShift, r.lens * 100);
    double total = 0;
    printf("sure (ms):");
    for (int i = 0; i < pano::kStageCount; ++i) {
        printf(" %s %.0f", names[i], r.stats.stageMs[i]);
        total += r.stats.stageMs[i];
    }
    printf(" | toplam %.0f\n", total);
    printf("kaynak   : %d cekirdek, %d isci, doseme %d (%d adet), tuval %s\n", r.stats.cores, r.stats.workers,
           r.stats.tileSize, r.stats.tiles, r.stats.canvasInRam ? "RAM" : "dosya");
    printf("bukme    : GPU %.0f MP / %.0f ms, CPU %.0f MP / %.0f ms(toplam) [%s] %s\n", r.stats.gpuMegapix,
           r.stats.gpuMs, r.stats.cpuMegapix, r.stats.cpuMs, r.stats.gpuName.c_str(), r.stats.gpuNote.c_str());
    rusage u;
    getrusage(RUSAGE_SELF, &u);
    printf("tepe RAM : %.0f MB\n", u.ru_maxrss / 1024.0);
}

pano::Result runAndSave(const std::vector<pano::FrameInput>& in, const Args& a, const std::string& out) {
    pano::Result r = pano::stitch(in, options(a), [](pano::Stage, float) { return true; });
    if (!out.empty()) {
        const double t0 = pano::nowMs();
        saveJpeg(r.canvas->mat, out, 95);
        r.stats.stageMs[int(pano::Stage::Encode)] = pano::nowMs() - t0;
    }
    printStats(r);
    return r;
}

int check(const Args& a) {
    const std::string dir = a.pos.at(0);
    std::ifstream meta(dir + "/frames.txt");
    std::vector<pano::FrameInput> in;
    std::vector<Matx33d> truth;
    for (std::string line; std::getline(meta, line);) {
        std::istringstream s(line);
        pano::FrameInput f;
        Matx33d t;
        std::string name;
        s >> name >> f.focalPerLongSide;
        for (double& v : t.val) s >> v;
        for (double& v : f.pose.val) s >> v;
        f.path = dir + "/" + name;
        f.hasPose = !a.has("no-pose");
        in.push_back(f);
        truth.push_back(t);
    }
    pano::Result r = runAndSave(in, a, a.has("out") ? a.opt.at("out") : "");

    // Tahmini dönüşleri gerçekle hizala (panorama ekseni keyfidir) ve kalan hatayı ölç
    Matx33d acc = Matx33d::zeros();
    for (int i : r.placedByImage) acc = acc + r.rotations[i] * truth[i].t();
    Mat w, u, vt;
    SVD::compute(Mat(acc), w, u, vt);
    const Matx33d G(Mat(u * vt).ptr<double>()); // dünya -> panorama
    double worst = 0, sum = 0;
    for (int i : r.placedByImage) {
        Vec3d v;
        Rodrigues(G.t() * r.rotations[i] * truth[i].t(), v);
        const double px = norm(v) * kFocal;
        worst = std::max(worst, px);
        sum += px;
    }
    printf("hizalama : ortalama %.2f px, en kotu %.2f px (tam cozunurlukte)\n", sum / r.placedByImage.size(), worst);
    // Odak hatası bütün dönüşleri aynı oranda ölçekler (görüntüde fark edilmez), yanlış eşleşme ise tek bir
    // adımı bozar: ikisini ayırt etmek için adımların gerçeğe oranı
    printf("adimlar  :");
    for (size_t k = 1; k < r.placedByImage.size(); ++k) {
        const int i = r.placedByImage[k - 1], j = r.placedByImage[k];
        Vec3d e, t;
        Rodrigues(r.rotations[i].t() * r.rotations[j], e);
        Rodrigues(truth[i].t() * truth[j], t);
        printf(" %.4f", norm(e) / norm(t));
    }
    printf(" (gercege orani)\n");
    if (!r.placedBySensor.empty()) {
        double off = 0, rel = 0;
        for (size_t k = 0; k < r.placedBySensor.size(); ++k) {
            const int i = r.placedBySensor[k];
            Vec3d v;
            Rodrigues(G.t() * r.rotations[i] * truth[i].t(), v);
            off = std::max(off, norm(v) * 180 / CV_PI);
            if (k == 0 || r.placedBySensor[k - 1] != i - 1) continue;
            Rodrigues((r.rotations[i - 1].t() * r.rotations[i]) * (truth[i - 1].t() * truth[i]).t(), v);
            printf("  sensor : kare %d-%d arasi bagil hata %.2f px\n", i - 1, i, norm(v) * kFocal);
            rel = std::max(rel, norm(v) * kFocal);
        }
        printf("  sensor : en buyuk mutlak hata %.2f derece (jiroskop hatasi duzeyinde olmali)\n", off);
    }
    const Vec3d up = G * Vec3d(0, 0, 1);
    printf("ufuk     : %.2f derece egik\n", std::acos(std::min(1.0, -up[1])) * 180 / CV_PI);

    // İdeal panorama ile karşılaştırma (3x3 pencerede parlaklık farkı ayrıca gösterilir)
    Mat world(kTexH, kTexW, CV_8UC3);
    std::ifstream(dir + "/world.bin", std::ios::binary).read(reinterpret_cast<char*>(world.data), std::streamsize(world.total() * 3));
    const Mat& pano = r.canvas->mat;
    double sse = 0, black = 0, cnt = 0;
    std::mutex m;
    pano::parallelRun(pano::cpuCount(), pano.rows / 64, [&](int t) {
        if (t % 4) return; // dörtte bir örnek yeterli
        Mat mx(64, pano.cols, CV_32F), my(64, pano.cols, CV_32F), ref, mask(64, pano.cols, CV_8U, Scalar(255));
        for (int j = 0; j < 64; ++j)
            for (int x = 0; x < pano.cols; ++x) {
                const double th = r.yawStart + (x + 0.5) / r.scale, v = r.vStart + (t * 64 + j + 0.5) / r.scale;
                const Vec3d d = G.t() * Vec3d(std::sin(th), v, std::cos(th));
                double az = std::atan2(d[0], d[1]);
                if (az < 0) az += 2 * CV_PI;
                mx.at<float>(j, x) = float(az * kTexScale - 0.5);
                my.at<float>(j, x) = float(-d[2] / std::hypot(d[0], d[1]) * kTexScale + kTexH * 0.5 - 0.5);
            }
        remap(world, ref, mx, my, INTER_CUBIC, BORDER_WRAP);
        const Mat part = pano.rowRange(t * 64, t * 64 + 64);
        Mat dark, d1, d2;
        inRange(part, Scalar::all(0), Scalar::all(0), dark);
        part.convertTo(d1, CV_32F);
        ref.convertTo(d2, CV_32F);
        const Scalar g = mean(d2) / 1.0, h = mean(d1); // genel pozlama farkını çıkar
        Mat diff = d1 - d2 * ((h[0] + h[1] + h[2]) / (g[0] + g[1] + g[2]));
        std::lock_guard<std::mutex> lk(m);
        sse += diff.dot(diff);
        cnt += double(diff.total()) * 3;
        black += countNonZero(dark);
    });
    const double psnr = 10 * std::log10(255 * 255 / (sse / cnt));
    printf("benzerlik: PSNR %.1f dB, siyah piksel orani %.5f\n", psnr, black / (cnt / 3));

    bool ok = r.dropped.empty() && worst < a.num("max-err", 1.5) && std::abs(r.scale / r.focal - 1) < 0.001;
    for (auto& s : r.frameSizes) ok &= s == Size(kW, kH);
    ok &= psnr > a.num("min-psnr", 24);
    if (a.has("expect-sensor")) ok &= int(r.placedBySensor.size()) == int(a.num("expect-sensor", 0));
    if (!a.has("no-crop")) ok &= black / (cnt / 3) < 1e-3;
    puts(ok ? "SONUC: GECTI" : "SONUC: KALDI");
    return ok ? 0 : 1;
}

int stitchFiles(const Args& a) {
    std::vector<pano::FrameInput> in;
    for (size_t i = 1; i < a.pos.size(); ++i) {
        pano::FrameInput f;
        f.path = a.pos[i];
        f.focalPerLongSide = a.num("focal", 0);
        in.push_back(f);
    }
    runAndSave(in, a, a.pos.at(0));
    return 0;
}

// Desensiz, gürültülü, tekrar eden ya da ilgisiz karelerle motor "olmuyor" diyebilir; ama çökmemeli, iç hata
// vermemeli ve kare kaybetmemeli. Her deneme kendi tohumuyla yinelenebilir: fuzz 1 --seed <tohum> --verbose
int fuzz(int count, int seed, bool verbose) {
    Mat coarse(100, 460, CV_8UC3), fine(1000, 4600, CV_8UC3), world;
    theRNG().state = 11;
    randu(coarse, 0, 256);
    randu(fine, 0, 256);
    GaussianBlur(fine, fine, Size(), 1.5);
    normalize(fine, fine, 0, 255, NORM_MINMAX);
    resize(coarse, world, fine.size(), 0, 0, INTER_CUBIC);
    addWeighted(world, 0.5, fine, 0.5, 0, world);

    const std::string base = format("/tmp/pano_fuzz_%d_", int(::getpid()));
    int merged = 0, refused = 0, bad = 0;
    for (int t = 0; t < count; ++t) {
        RNG rng(uint64(seed + t) * 7919 + 1);
        const int n = rng.uniform(2, 7), poses = rng.uniform(0, 3), common = rng.uniform(-3, 7);
        const Size s(rng.uniform(160, 420), rng.uniform(160, 420));
        const double focal = rng.uniform(0.5, 1.6), step = s.width * rng.uniform(0.0, 1.2), longSide = std::max(s.width, s.height);
        const bool focalKnown = rng.uniform(0, 3) > 0;
        std::vector<pano::FrameInput> in(n);
        for (int i = 0; i < n; ++i) {
            Mat f = world(Rect(int(i * step) % (world.cols - s.width), 180 + rng.uniform(-30, 30), s.width, s.height)).clone();
            const int cell = rng.uniform(6, 60);
            switch (common >= 0 ? common : rng.uniform(0, 7)) {
                case 1: f.setTo(Scalar::all(rng.uniform(0, 256))); break;               // düz renk
                case 2: rng.fill(f, RNG::UNIFORM, 0, 256); break;                       // gürültü
                case 3: f.convertTo(f, -1, rng.uniform(0.01, 0.1), 120); break;         // neredeyse düz
                case 4:                                                                 // damalı
                    for (int y = 0; y < f.rows; ++y)
                        for (int x = 0; x < f.cols; ++x) f.at<Vec3b>(y, x) = Vec3b::all((x / cell + y / cell) % 2 ? 230 : 20);
                    break;
                case 5: f(Rect(0, 0, s.width, s.height * 9 / 10)).setTo(Scalar::all(90)); break; // yalnız altta ayrıntı
                case 6:                                                                 // birkaç köşe
                    f.setTo(Scalar::all(60));
                    for (int k = 0; k < 4; ++k) rectangle(f, Rect(rng.uniform(0, s.width), rng.uniform(0, s.height), cell, cell), Scalar::all(200), -1);
                    break;
                default: break;                                                         // gerçekten örtüşen kare
            }
            in[i].path = base + std::to_string(i) + ".jpg";
            imwrite(in[i].path, f);
            in[i].focalPerLongSide = focalKnown ? focal : 0;
            in[i].hasPose = poses > 0;
            const double yaw = i * step / (focal * longSide), off = poses == 1 ? 0.1 : 1.5; // 2: sensör tümüyle yanlış
            in[i].pose = cameraPose(yaw + rng.uniform(-off, off), rng.uniform(-off, off) / 2, rng.uniform(-off, off) / 2);
        }
        pano::Options o;
        o.useGpu = false;
        o.autoCrop = rng.uniform(0, 2) > 0;
        o.maxOutputMegapix = 5;
        o.memoryBudget = int64_t(rng.uniform(32, 512)) << 20;
        o.spillPath = base + "spill";
        std::string outcome;
        const double t0 = pano::nowMs();
        try {
            const pano::Result r = pano::stitch(in, o, nullptr);
            const bool whole = r.canvas && r.width > 1 && r.height > 1 && r.canvas->mat.cols == r.width &&
                               int(r.placedByImage.size() + r.placedBySensor.size() + r.dropped.size()) == n;
            ++(whole ? merged : bad);
            outcome = whole ? format("birlesti %dx%d", r.width, r.height) : "SONUC TUTARSIZ";
        } catch (const pano::PanoError& e) {
            ++refused;
            outcome = std::string("reddedildi: ") + e.what();
        } catch (const std::exception& e) {
            ++bad;
            outcome = std::string("IC HATA: ") + e.what();
        }
        if (verbose || outcome[0] == 'I' || outcome[0] == 'S') {
            printf("  tohum %d: %d kare %dx%d, %.0f ms, %s\n", seed + t, n, s.width, s.height, pano::nowMs() - t0, outcome.c_str());
            std::fflush(stdout);
        }
        for (const auto& f : in) std::remove(f.path.c_str());
    }
    std::remove((base + "spill").c_str());
    printf("zorlama  : %d deneme, %d birlesti, %d anlasilir hatayla reddedildi, %d ic hata\n", count, merged, refused, bad);
    return bad;
}

int units() {
    int failed = 0;
    auto expect = [&](bool ok, const std::string& what) {
        std::cout << (ok ? "  gecti  " : "  KALDI  ") << what << "\n";
        failed += !ok;
    };
    RNG rng(3);
    Mat bgr(kH, kW, CV_8UC3), src;
    rng.fill(bgr, RNG::UNIFORM, 0, 256);
    GaussianBlur(bgr, bgr, Size(5, 5), 1.0);
    normalize(bgr, bgr, 0, 255, NORM_MINMAX);
    cvtColor(bgr, src, COLOR_BGR2BGRA);
    const Matx33d R = rodrigues({0.03, 0.4, -0.02});
    const pano::WarpGeometry g{R.t(), kFocal, -0.2, -0.75, kFocal, -0.02 * 4 / (kW * kW + kH * kH)};
    const Rect inside(1200, 1400, 1100, 900), border(200, 0, 1200, 700);

    Mat a, b;
    pano::warpCpu(src, g, inside, a, true);
    pano::warpCpu(src, g, inside, b, false);
    expect(norm(a, b, NORM_INF) == 0, "SIMD bukme, sade C++ surumuyle bit bit ayni");
    pano::warpCpu(src, g, border, a, true);
    pano::warpCpu(src, g, border, b, false);
    expect(norm(a, b, NORM_INF) == 0, "kenar bolgesinde de ayni");
    double t0 = pano::nowMs();
    pano::warpCpu(src, g, inside, b, false);
    const double simd = inside.area() / 1e3 / (pano::nowMs() - t0);
    t0 = pano::nowMs();
    pano::warpCpu(src, g, inside, b, true);
    printf("         hiz: SIMD %.0f MP/s, sade %.0f MP/s (tek cekirdek)\n", simd, inside.area() / 1e3 / (pano::nowMs() - t0));

    // Kimlik dönüşümünde tam piksel konumları kaynağı aynen vermeli
    Mat flat(200, 200, CV_8UC4, Scalar(10, 100, 250, 255)), fo;
    pano::warpCpu(flat, {Matx33d::eye(), 3000, -0.01, -0.01, 3000, 0}, Rect(0, 0, 60, 60), fo);
    expect(norm(fo, Mat(fo.size(), CV_8UC4, Scalar(10, 100, 250, 255)), NORM_INF) == 0, "duz renk degismiyor (agirlik toplami = 1)");

    pano::GpuWarper gpu(4096, 2304);
    if (gpu.ready()) {
        Mat c;
        for (const Rect& roi : {inside, border}) {
            pano::warpCpu(src, g, roi, a);
            const bool ran = gpu.tryWarp(1, src, g, roi, c, true);
            Mat d, ch[4];
            if (ran) {
                absdiff(a, c, d);
                split(d, ch);
            }
            double maxDiff = 255;
            if (ran) minMaxLoc(d.reshape(1), nullptr, &maxDiff);
            const double meanDiff = ran ? norm(d, NORM_L1) / double(d.total() * 4) : 255;
            expect(ran && meanDiff < 0.2, format("GPU sonucu CPU ile esdeger (ort. fark %.3f, en cok %.0f) [%s]", meanDiff, maxDiff, gpu.renderer().c_str()));
        }
    } else {
        std::cout << "  atlandi  GPU yok: " << gpu.note() << "\n";
    }

    const std::string jpeg = format("/tmp/pano_unit_%d.jpg", int(::getpid()));
    for (Size s : {Size(3001, 1777), Size(640, 100), Size(2048, 2048)}) {
        Mat img = bgr(Rect(Point(), s)).clone();
        saveJpeg(img, jpeg, 95);
        std::vector<uchar> buf;
        imencode(".jpg", img, buf, {IMWRITE_JPEG_QUALITY, 95});
        const Mat p = imread(jpeg), q = imdecode(buf, IMREAD_COLOR);
        expect(p.size() == s && norm(p, q, NORM_INF) == 0, format("paralel JPEG = tek parca JPEG (%dx%d)", s.width, s.height));
    }
    std::remove(jpeg.c_str());
    expect(fuzz(40, 1, false) == 0, "bozuk ve ilgisiz kareler motoru cokertmiyor");
    std::cout << (failed ? "SONUC: KALDI\n" : "SONUC: GECTI\n");
    return failed ? 1 : 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "kullanim: synth | check | stitch | units | fuzz\n";
        return 2;
    }
    Args a;
    for (int i = 2; i < argc; ++i) {
        const std::string s = argv[i];
        if (s.rfind("--", 0) != 0) {
            a.pos.push_back(s);
            continue;
        }
        const std::string k = s.substr(2);
        const bool flag = k == "verbose" || k == "no-gpu" || k == "no-crop" || k == "no-pose" || k == "wall" || k == "facade";
        a.opt[k] = flag || i + 1 >= argc ? "1" : argv[++i];
    }
    const std::string cmd = argv[1];
    try {
        if (cmd == "synth") return synth(a);
        if (cmd == "check") return check(a);
        if (cmd == "stitch") return stitchFiles(a);
        if (cmd == "units") return units();
        if (cmd == "fuzz") return fuzz(a.pos.empty() ? 200 : std::stoi(a.pos[0]), int(a.num("seed", 1)), a.has("verbose"));
    } catch (const std::exception& e) {
        std::cerr << "hata: " << e.what() << "\n";
        return 1;
    }
    return 2;
}
