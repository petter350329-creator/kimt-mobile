plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "kr.re.kimt.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "kr.re.kimt.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // OpenCV 가 커서 요즘 폰(64비트)·옛 폰(32비트) 것만 넣는다
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // 고정 서명키: 새 버전을 받아도 기존 앱 위에 그대로 업데이트 설치되게
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/kimt.jks")
            storePassword = "kimtmobile"
            keyAlias = "kimt"
            keyPassword = "kimtmobile"
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // QR 찍기 — 구글 플레이 서비스의 스캐너 화면을 빌려 쓴다 (카메라 권한 필요 없음)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // 서류 스캔 — 테두리 자동 인식·보정 (구글 플레이 서비스 문서 스캐너, 카메라 권한 필요 없음)
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
    // 정방향 세우기(2026-12-01) — 한국어 글자 인식으로 위아래 판단 (플레이 서비스가 모델을 받음, 앱 크기 거의 안 늘어남)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-korean:16.0.1")
    // CT 화면 녹화(2026-12-16) — 와이파이일 때만 자동 올리기(WorkManager), 카메라에 파일 넘기기(FileProvider)
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.core:core-ktx:1.13.1")
    // CT 화면 녹화 카메라 — 미리보기·녹화·실시간 분석(CameraX) + 모니터 테두리 찾기(OpenCV, PC 와 같은 규칙)
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-video:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("org.opencv:opencv:4.10.0")
}
