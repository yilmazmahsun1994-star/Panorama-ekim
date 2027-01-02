import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- OpenCV -------------------------------------------------------------------------------------
// Maven'daki hazır paket `stitching` modülünü içermez; bu yüzden resmi Android SDK'sının statik
// kütüphaneleri indirilir (tek sefer, ~318 MB). Yalnızca kullanılan parçalar APK'ya girer.
val opencvVersion = "4.13.0"
val opencvSha256 = "edfda20fdf65d0bd45391d168ec5261dd30b600b00279c4d910d7f1c3e020f0f"
val opencvRoot = rootProject.layout.projectDirectory.dir(".opencv/$opencvVersion").asFile
// 2019'dan sonraki telefonların tamamına yakını 64 bittir; eski cihaz için: -Pabis=arm64-v8a,armeabi-v7a
val abis = (providers.gradleProperty("abis").orNull ?: "arm64-v8a").split(",")

val fetchOpenCv by tasks.registering {
    description = "OpenCV Android SDK'sını indirir, SHA-256 ile doğrular ve gereken dosyaları açar."
    val marker = File(opencvRoot, "ok-" + abis.sorted().joinToString("_"))
    val wanted = abis
    val root = opencvRoot
    val version = opencvVersion
    val sha = opencvSha256
    val localZip = providers.gradleProperty("opencvZip").orNull
    outputs.file(marker)
    doLast {
        root.mkdirs()
        val zip = if (localZip != null) File(localZip) else File(root, "sdk.zip").also { out ->
            URI("https://github.com/opencv/opencv/releases/download/$version/opencv-$version-android-sdk.zip")
                .toURL().openStream().use { input -> out.outputStream().use { input.copyTo(it, 1 shl 20) } }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        zip.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == sha) { "OpenCV paketi doğrulanamadı: $actual" }
        val prefix = "OpenCV-android-sdk/sdk/native/"
        ZipFile(zip).use { z ->
            z.entries().asSequence().filter { !it.isDirectory && it.name.startsWith(prefix) }.forEach { e ->
                val rel = e.name.removePrefix(prefix)
                // libs/ altındaki paylaşımlı kütüphane kullanılmaz; ama OpenCV'nin CMake dosyası orada olmasını şart koşar
                val keep = rel.startsWith("jni/") ||
                    wanted.any { abi -> listOf("staticlibs", "3rdparty/libs", "libs").any { rel.startsWith("$it/$abi/") } }
                if (keep) {
                    val f = File(root, "sdk/native/$rel") // OpenCV'nin CMake dosyaları bu düzeni bekler
                    check(f.canonicalPath.startsWith(root.canonicalPath)) { "geçersiz yol: $rel" }
                    f.parentFile.mkdirs()
                    z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
                }
            }
        }
        if (localZip == null) zip.delete()
        marker.writeText(version)
    }
}
tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(fetchOpenCv)
}

// ---- İmza ---------------------------------------------------------------------------------------
// keystore.properties varsa onunla, yoksa bu bilgisayarın hata ayıklama anahtarıyla imzalanır.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.panorama13mp"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.panorama13mp"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += abis }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DOPENCV_ROOT=${opencvRoot.invariantSeparatorsPath}/sdk/native")
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    signingConfigs {
        if (!keystoreProps.isEmpty) create("own") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("own") ?: signingConfigs.getByName("debug")
        }
        debug {
            // Görüntü işleme kodu hata ayıklama derlemesinde de tam hızda çalışsın
            externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
        }
    }
    buildFeatures { viewBinding = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    lint {
        abortOnError = true
        // Türkçede sayıdan sonra ad çoğul eki almaz; sürüm güncellemeleri bilerek elle yapılır; hedef telefon arm64
        disable += listOf("PluralsCandidate", "GradleDependency", "NewerVersionAvailable", "ChromeOsAbiSupport")
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    val camerax = "1.5.3"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.concurrent:concurrent-futures-ktx:1.3.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.heifwriter:heifwriter:1.1.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("com.google.android.flexbox:flexbox:3.0.0")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.davemorrissey.labs:subsampling-scale-image-view-androidx:3.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")
    androidTestImplementation("androidx.test.ext:junit-ktx:1.3.0")
}
