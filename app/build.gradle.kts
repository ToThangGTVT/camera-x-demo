plugins {
    id("com.android.application")
}

android {
    namespace = "vn.cameratools.rgb"
    compileSdk = 36

    defaultConfig {
        applicationId = "vn.cameratools.rgb"
        minSdk = 28
        targetSdk = 36
        versionCode = 7
        versionName = "1.6"
    }
}

dependencies {
    val cameraX = "1.6.2"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("androidx.activity:activity:1.11.0")
}
