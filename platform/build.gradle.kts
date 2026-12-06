// 安卓适配层：把协议核心需要的「字节进出」接到安卓的 USB、网络、编解码、蓝牙、WiFi 上。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.gcbond.openhc.platform"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// NDK r21 支持 API16；直接编译小型 C JNI，避免要求本机额外安装 CMake。
val legacyUsbJni = layout.buildDirectory.dir("generated/legacyUsbJni")
val legacyUsbTargets = mapOf(
    "armeabi-v7a" to "armv7a-linux-androideabi16",
    "arm64-v8a" to "aarch64-linux-android21",
    "x86" to "i686-linux-android16",
    "x86_64" to "x86_64-linux-android21",
)
val legacyUsbTasks = legacyUsbTargets.map { (abi, target) ->
    tasks.register<Exec>("compileLegacyUsb${abi.replace("-", "").replace("_", "")}") {
        val source = file("src/main/c/legacy_usb.c")
        val output = legacyUsbJni.map { it.dir(abi).file("libopenhc_usb_legacy.so") }
        inputs.file(source)
        inputs.property("target", target)
        outputs.file(output)
        doFirst {
            val ndk = File(android.sdkDirectory, "ndk/21.4.7075529")
            val os = System.getProperty("os.name")
            val host = when {
                os.startsWith("Windows") -> "windows-x86_64"
                os.startsWith("Mac") -> "darwin-x86_64"
                else -> "linux-x86_64"
            }
            val llvm = File(ndk, "toolchains/llvm/prebuilt/$host")
            val compiler = File(llvm, "bin/clang" + if (host.startsWith("windows")) ".exe" else "")
            check(compiler.isFile) { "请安装 NDK 21.4.7075529（Android 4/API16 JNI）" }
            output.get().asFile.parentFile.mkdirs()
            commandLine(compiler.absolutePath, "--target=$target", "--sysroot=${File(llvm, "sysroot").absolutePath}",
                "-std=c99", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror", "-fvisibility=hidden",
                "-Wl,--no-undefined", "-Wl,--hash-style=sysv", "-Wl,-z,max-page-size=16384",
                source.absolutePath, "-o", output.get().asFile.absolutePath)
        }
    }
}
android.sourceSets.getByName("main").jniLibs.srcDir(legacyUsbJni)
tasks.matching { it.name == "mergeDebugJniLibFolders" || it.name == "mergeReleaseJniLibFolders" }
    .configureEach { dependsOn(legacyUsbTasks) }

dependencies {
    api(project(":core:common"))
    // media 包的对外接口直接用协议层的类型（解码器实现 AccessUnitSink，触控换算产出 HiSightInput），
    // 所以用 api 暴露给依赖方。
    api(project(":core:hisight"))
    // bluetooth 包的 GATT 服务端按 nearby 的布局挂服务、按它的规则回应请求（只在内部用，不出现在对外接口上）。
    implementation(project(":core:nearby"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
