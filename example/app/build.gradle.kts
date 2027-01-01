plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // Reads google-services.json. The build fails with a clear message if it is missing —
    // see example/README.md.
    id("com.google.gms.google-services")
}

android {
    namespace = "com.appsonair.pushexample"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.appsonair.pushexample"
        // Matches the SDK's minSdk.
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.8-beta"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    // In-app message links set to open "in app" use a Custom Tab; without this they open the browser.
    implementation("androidx.browser:browser:1.8.0")
    implementation(project(":push"))
}
