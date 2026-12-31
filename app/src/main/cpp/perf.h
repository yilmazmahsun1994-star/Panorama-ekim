// İşlemciyi tam kullanmak için küçük altyapı: yüksek öncelikli iş parçacıkları + ADPF ipuçları.
#pragma once

#include <chrono>
#include <cstdint>
#include <functional>

namespace pano {

int cpuCount();

// En hızlı çekirdeğin en yavaşına oranı (1 = hepsi eş). Dimensity 8400 ~1.5, klasik big.LITTLE ~4.
double coreImbalance();

inline double nowMs() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

// 0..count-1 işlerini `threads` iş parçacığına dinamik olarak dağıtır (hızlı çekirdek daha çok iş alır).
// `tick(oran)` yalnızca çağıran iş parçacığında çalışır; istisna fırlatırsa işler durdurulur.
// İşlerden birinin fırlattığı ilk istisna çağırana iletilir.
void parallelRun(int threads, int count, const std::function<void(int)>& work,
                 const std::function<void(float)>& tick = {});

} // namespace pano
