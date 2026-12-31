# Panorama uygulamaları

Bu depoda Android için iki ayrı panorama uygulaması var. Paket adları farklı olduğundan telefona yan yana kurulabilirler.

| | [Panorama 13MP](Panorama13MP/README.md) | [ProPano](ProPano/README.md) |
|---|---|---|
| **İndir** | **[Panorama13MP-1.0.apk](Panorama13MP/release/Panorama13MP-1.0.apk?raw=true)** | **[ProPano-v1.1.0.apk](ProPano/release/ProPano-v1.1.0.apk?raw=true)** |
| Sürüm | 1.0 | 1.1.0 |
| Kaynak kareler | 3072 × 4096, JPEG (%98) | 3072 × 4096'ya en yakın 4:3 boyut, JPEG (%98) |
| Panorama kaydı | JPEG veya HEIC | HEIC veya JPEG |
| Birleştirme motoru | C++ ve OpenCV | Kotlin |
| GPU | OpenGL ES 3 | OpenGL ES 3 |
| APK imzası | Kalıcı anahtar | Hata ayıklama anahtarı |
| Gereken | Android 10+, arm64 | Android 10+ |
| Klasör | `Panorama13MP/` | `ProPano/` |

## Kurulum

1. Telefonun tarayıcısında yukarıdaki APK bağlantısına dokunun.
2. İnen dosyayı açın. Android sorarsa tarayıcıya "bu kaynaktan yüklemeye izin ver" deyin.
3. Uygulamayı açıp kamera iznini verin.

## Geliştirme

Her klasör bağımsız bir Android projesidir. Android Studio'da deponun kökünü değil, `Panorama13MP` veya `ProPano` klasörünü açın. Derleme adımları her uygulamanın kendi README dosyasındadır.
