# Panorama 13MP

Android için tam çözünürlüklü panorama uygulaması. Panoramaya giren **her kare 3072 × 4096 piksel (13 MP)** olarak çekilir ve küçültülmeden birleştirilir.

Telefonların hazır panorama modu genellikle hareket sırasında küçük kareler toplar. Bu uygulama durup tam boy fotoğraf çeker:

| | Hazır panorama modu | Panorama 13MP |
|---|---|---|
| Kaynak kare | Fotoğraf modundan küçük | 3072 × 4096, fotoğraf moduyla aynı |
| Çekim | Telefon hareket ederken | Telefon durunca, otomatik |
| Boyut denetimi | Yok | Seçilen boyutta gelmeyen kare reddedilir |
| Birleştirme ölçeği | Üreticiye bağlı | 1:1 (kare merkezinde 1 kaynak pikseli = 1 panorama pikseli) |
| Birleştirme yeri | Telefonda | Telefonda; internet izni bile yok |

## Kurulum

Android 10 veya üstü ve 64 bit (arm64) işlemci gerekir.

1. Telefonun tarayıcısında **[Panorama13MP-1.0.apk](release/Panorama13MP-1.0.apk?raw=true)** bağlantısına dokunup dosyayı indirin (13 MB).
2. İnen dosyaya dokunun. Android sorarsa tarayıcıya "bu kaynaktan yüklemeye izin ver" deyin.
3. Uygulamayı açıp kamera iznini verin. Üstte **3072 × 4096** yazmalıdır.

Başka anahtarla imzalanmış bir derleme yüklüyse önce onu kaldırın. APK'nın SHA-256 özeti: `38568905cf6cf2ad84b4eab526e9f9decaead777bfdfe79a7241705d6203ae90`

## Ne kadar büyük panorama çıkar?

Yaklaşık 26 mm eşdeğeri ana kamera için hesaplanan değerler:

| Tutuş | Örtüşme | 360° için kare | 360° panorama |
|---|---|---|---|
| Dik | %25 | 10 | 19559 × 3896 (76 MP) |
| Dik | %35 (varsayılan) | 11 | 19559 × 3930 (77 MP) |
| Dik | %50 | 14 | 19559 × 3993 (78 MP) |
| Yan | %35 | 9 | 19559 × 2887 (56 MP) |

Tam tur şart değil. Dik tutuşta 3 kare yaklaşık 118° ve 26 MP, 6 kare yaklaşık 216° ve 48 MP eder (kırpmadan önce). Elde çekimde kareler biraz yukarı aşağı oynadığından siyah kenarların kırpılması yüksekliği bir miktar azaltır.

## Kullanım

1. Telefonu dik tutup ilk kareyi çekin. Netlik, pozlama ve beyaz ayarı bu karede kilitlenir; böylece kareler arasında ton farkı oluşmaz.
2. Sarı noktayı halkanın içine getirecek şekilde dönün. Hizalanıp durduğunuzda uygulama kareyi kendisi çeker. Sağa da sola da gidebilirsiniz.
3. İstediğiniz yerde **Birleştir**'e basın. Sonuç galeride `Pictures/Panorama 13MP` klasörüne kaydedilir.

En iyi sonuç için kolunuzu sallamak yerine **telefonu kendi ekseninde döndürün**. Yakın nesneler ancak bu şekilde çift kenarsız birleşir. Yakında eşya olan iç mekânlarda örtüşmeyi %50 yapmak da yardımcı olur.

Galeriden seçilen fotoğraflar da birleştirilebilir: HEIC ve JPEG tam boyda okunur, kareler çekildikleri sırayla dizilir. Fotoğraflar arasında en az %25 ortak alan olmalıdır.

## "Yüksek RAM, CPU ve GPU izni"

Android'de böyle izinler yoktur; bir uygulama bunları isteyemez, kullanıcı da veremez. Aynı etki şu yollarla sağlanır (Ayarlar → Turbo, varsayılan olarak açık):

| Kaynak | Nasıl kullanılıyor |
|---|---|
| RAM | Motor C++ tarafında çalışır, Java yığın sınırına takılmaz. Boş belleğin %75'ini (en çok 8 GB) bütçe alır. Döşeme boyu ve işçi sayısı bu bütçeye göre seçilir, çözülmüş kareler RAM'de tutulur. |
| CPU | Bütün çekirdekler, yükseltilmiş iş parçacığı önceliği, NEON ile elle yazılmış örnekleme. Android 13 ve sonrasında ADPF ile sisteme "daha yüksek saat hızı gerekiyor" bilgisi verilir. |
| GPU | Karelerin silindire bükülmesi OpenGL ES 3 ile yapılır. GPU doluyken aynı işi CPU çekirdekleri de yapar; ikisi birlikte çalışır. İlk sonuç CPU ile karşılaştırılır, uyuşmazsa GPU devre dışı kalır. |
| Zaman | Siz bir sonraki kareye dönerken önceki kare arka planda çözümlenir. Birleştirmeye basıldığında en uzun hazırlık bitmiş olur. |
| Kesintisizlik | Ön plan hizmeti ve uyanık tutma kilidi, birleştirme sırasında uygulamanın kısılmasını ve kapatılmasını önler. |

Bellek yetmezse uygulama çökmek yerine küçük bütçeyle yeniden dener. Çözünürlük hiçbir durumda düşürülmez, yalnızca süre uzar.

## Nasıl çalışıyor?

1. **İnceleme.** Her karenin 0,8 MP'lik kopyasında SIFT noktaları bulunur. Küçük kopyalar yalnızca hesap içindir, panoramaya girmez.
2. **Eşleştirme.** Jiroskop her noktanın komşu karede nerede olması gerektiğini birkaç derece hatayla söyler, kalan farkı noktaların oylaması bulur. Pencere dizisi gibi tekrar eden desenlerde adaylar görüntü üst üste konarak elenir.
3. **Hizalama.** Bütün karelerin yönü, ortak odak ve mercek bozulması birlikte çözülür. Mercek bozulması karelerin kendisinden ölçülür ve düzeltilir.
4. **Ek yerleri.** Pozlama dengelenir. Kesim yolu, karelerin en az farklı olduğu yerden geçer; böylece yakındaki eşyaların küçük kaymaları düz yüzeylerde gizlenir.
5. **Birleştirme.** Tam boy kareler 8×8 Lanczos ile silindire bükülür ve çok bantlı harmanlamayla birleştirilir.
6. **Kayıt.** Paralel JPEG (kalite 95) ya da istenirse HEIC. Çekim tarihi ve kamera bilgisi ilk kareden aktarılır; konum yazılmaz.

Dokusuz bir duvar ya da açık gökyüzü karesinde ortak nokta bulunamazsa kare sensör yönüyle yerleştirilir.

## Ölçümler

Gerçek konumu bilinen yapay sahnelerle, uygulamadaki OpenCV sürümüyle yapıldı. Her sahne 12 × 13 MP, 360°. "Hata", karelerin olması gereken yerden kaç piksel saptığıdır.

| Sahne | Ortalama hata | En kötü hata | PSNR |
|---|---|---|---|
| Ayrıntılı sahne, sensör var | 0,10 px | 0,17 px | 33,9 dB |
| Ayrıntılı sahne, sensör yok | 0,18 px | 0,29 px | 33,6 dB |
| Tekrar eden pencereler, sensör var | 0,13 px | 0,22 px | 35,1 dB |
| Tekrar eden pencereler, sensör yok | 0,19 px | 0,31 px | 34,9 dB |
| Mercek bozulması %1 | 0,13 px | 0,30 px | 33,9 dB |
| Mercek bozulması %1, **düzeltme kapalı** | 1,36 px | 2,81 px | 27,1 dB |
| Mercek bozulması %2 | 0,27 px | 0,39 px | 33,6 dB |
| Mercek bozulması %2, **düzeltme kapalı** | 222 px | 407 px | 15,3 dB |

Dokusuz duvar sahnesinde 6 karenin 3'ü görüntüyle, 3'ü sensörle yerleşti. Sensörle yerleşen karelerde hassasiyet jiroskop kadardır, ek yeri görülebilir (PSNR 20,3 dB).

Aynı 12 karenin (sonuç 20730 × 3716) çekirdek sayısına ve RAM bütçesine göre süresi:

| İş parçacığı | RAM bütçesi | Süre | Ölçülen en yüksek RAM |
|---|---|---|---|
| 1 | 4096 MB | 18,3 sn | 1016 MB |
| 2 | 4096 MB | 11,6 sn | 1189 MB |
| 4 | 4096 MB | **6,5 sn** | 1347 MB |
| 4 | 1024 MB | 9,0 sn | 569 MB |
| 4 | 400 MB | 12,7 sn | 422 MB |

Beş satırda da çıktı boyutu ve PSNR aynıdır. Bunlar 4 çekirdekli bir sunucuda (Xeon 2,1 GHz, GPU yok) alındı, **telefon süresi değildir**. Telefondaki gerçek değerler sonuç ekranında **Ayrıntılar**'a basınca görünür: her adımın süresi, GPU ve CPU'nun işlediği piksel, RAM bütçesi, ek yerinde kalan kayma.

Dayanıklılık: düz renk, gürültü, damalı desen, ilgisiz kareler ve yanlış sensör verisiyle yapılan 600 denemenin 439'u birleşti, 161'i anlaşılır bir hatayla reddedildi, hiçbiri motoru çökertmedi.

## Neler sınandı, neler sınanmadı?

| Konu | Durum |
|---|---|
| Hizalama, ek yeri, dayanıklılık | Yapay sahneler ve gerçek fotoğraflarla |
| Otomatik deklanşörle çekim turu | Android 11 emülatörü |
| Birleştirme, galeriye kayıt, HEIC okuma | Android 11 ve 15 emülatörü |
| HEIC yazma | Android 15 emülatörü (yazılım kodlayıcı) |
| 3072 × 4096 çekim, gerçek GPU, gerçek süreler | **Gerçek telefonda henüz sınanmadı** |

## Sınırlar

- Kareler telefondan **JPEG (kalite 98)** olarak alınır, HEIC olarak değil: kullanılan kamera kitaplığı (CameraX) HEIC çekim sunmuyor. Çözünürlük aynıdır, 13 MP. Panorama ise HEIC olarak kaydedilebilir.
- Telefon 3072 × 4096'yı üçüncü taraf uygulamalara sunmuyorsa ona en yakın 4:3 boyut kullanılır ve ekranın üstünde yazar.
- Hareketli nesneler (yürüyen insanlar, dalgalar) ek yerinde kesilebilir.
- HEIC kodlayıcı çok geniş görüntüyü yazamazsa dosya JPEG olarak kaydedilir.
- Tek sıra çekim yapılır; tavan ve zemini de kapsayan küresel panorama desteklenmez.

## Derleme

Komutlar `Panorama13MP` klasöründe çalıştırılır. Gerekenler: JDK 17 veya 21, Android SDK 36, NDK 28.2.13676358, CMake 3.22.1. İlk derleme OpenCV 4.13.0'ı indirir (~318 MB) ve SHA-256 ile doğrular.

```bash
./gradlew :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest    # birim testleri
./gradlew :app:connectedAndroidTest # bağlı telefonda uçtan uca test
```

Android bir uygulamayı ancak aynı anahtarla imzalanmış sürümle günceller. Yayımlanan APK kalıcı bir anahtarla imzalıdır; anahtar depoda bulunmaz. Kendi derlemenizi yayımlanan sürümün üstüne kurmak için `panorama13mp.keystore` ve `keystore.properties` dosyalarını bu klasöre koyun (ikisi de `.gitignore` içindedir). `keystore.properties` yoksa APK, derleyen bilgisayarın hata ayıklama anahtarıyla imzalanır ve kurmadan önce eski sürümün kaldırılması gerekir.

Motor Android'e bağımlı değildir, Linux'ta tek başına sınanabilir (OpenCV 4 ve EGL gerekir):

```bash
cmake -S tools/host-test -B build/host && cmake --build build/host -j
build/host/pano_test units
build/host/pano_test synth /tmp/t360 && build/host/pano_test check /tmp/t360
build/host/pano_test fuzz 500       # bozuk, desensiz ve ilgisiz karelerle dayanıklılık
```

## Dizinler

| Yol | İçerik |
|---|---|
| `app/src/main/java` | Kotlin: kamera, yönlendirme, arayüz, kayıt |
| `app/src/main/cpp/matcher.*` | Ortak nokta arama |
| `app/src/main/cpp/bundle.*` | Yön, odak ve mercek çözümü |
| `app/src/main/cpp/pano_engine.*` | Birleştirme akışı, bellek planı |
| `app/src/main/cpp/warp.*`, `gpu_warper.*` | Silindire bükme: CPU ve GPU |
| `tools/host-test` | Gerçek geometrisi bilinen sahnelerle ve bozuk karelerle motor testi |
| `release` | Kuruluma hazır, imzalı APK |

## Üçüncü taraf bileşenler

OpenCV, AndroidX ve diğer açık kaynak bileşenlerin listesi ile lisans metinleri [THIRD_PARTY_LICENSES.txt](app/src/main/assets/THIRD_PARTY_LICENSES.txt) dosyasındadır; aynı dosya APK'nın içinde de bulunur.
