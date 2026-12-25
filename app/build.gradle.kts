plugins { id("com.android.application") }
android {
    namespace = "com.pixelnest.pixelplayer"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.pixelnest.pixelplayer"
        minSdk = 29
        targetSdk = 34
        versionCode = 7
        versionName = "7.0"
    }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
