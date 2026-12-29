plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.whuandyx.nissan360gate"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.whuandyx.nissan360gate"
        minSdk = 19
        targetSdk = 19
        versionCode = 1
        versionName = "0.1.0-preview"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    compileOnly(project(":xposed-api-stub"))
    testImplementation("junit:junit:4.13.2")
}
