import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * The TLS certificate the TV serves the browser client with is generated at build time, never
 * committed: a fresh throwaway key per checkout. It authenticates nothing (it is self-signed and
 * ships inside the APK) — it exists because browsers only give the camera to a secure context, and
 * the pairing code is what proves you are talking to your own TV.
 */
val lanCertDir = layout.buildDirectory.dir("generated/lanCert")

/**
 * MediaPipe's runtime and pose model, fetched once at build time instead of being vendored: 15 MB
 * of third-party binaries do not belong in the history. They are served to the phone by the TV, so
 * the browser client keeps working with no internet at play time. If the download fails the app
 * still builds — the browser path is simply unavailable and the native app is unaffected.
 */
val webAssetsDir = layout.buildDirectory.dir("generated/webAssets")

val mediaPipeFiles = mapOf(
    "vision_bundle.mjs" to "https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@0.10.14/vision_bundle.mjs",
    "vision_wasm_internal.js" to "https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@0.10.14/wasm/vision_wasm_internal.js",
    "vision_wasm_internal.wasm" to "https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@0.10.14/wasm/vision_wasm_internal.wasm",
    "pose_landmarker_lite.task" to
        "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task",
)

val fetchMediaPipe by tasks.registering {
    val outputDir = webAssetsDir
    outputs.dir(outputDir)
    doLast {
        val target = File(outputDir.get().asFile, "web/mp").apply { mkdirs() }
        for ((name, url) in mediaPipeFiles) {
            val file = File(target, name)
            if (file.exists() && file.length() > 1024) continue
            logger.lifecycle("bajando $name…")
            try {
                URI(url).toURL().openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
            } catch (e: Exception) {
                file.delete()
                logger.warn("no pude bajar $name (${e.message}): el cliente del navegador queda deshabilitado")
            }
        }
    }
}

val generateLanCert by tasks.registering {
    val outputDir = lanCertDir
    outputs.dir(outputDir)
    doLast {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        val cert = File(dir, "salto-lan.p12")
        if (cert.exists()) return@doLast
        val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "salto", "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "7300", "-dname", "CN=Salto TV, OU=LAN, O=Salto",
            "-ext", "SAN=DNS:salto.local,DNS:localhost",
            "-keystore", cert.absolutePath, "-storetype", "PKCS12",
            "-storepass", "saltolan", "-keypass", "saltolan",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0) {
            cert.delete()
            logger.warn("no pude generar el certificado de la LAN, el cliente web queda deshabilitado:\n$output")
        }
    }
}

android {
    namespace = "com.salto.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.salto.tv"
        minSdk = 23
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets["main"].assets.srcDirs(lanCertDir, webAssetsDir)

    androidResources {
        // Served straight to the browser: keeping them uncompressed in the APK means the TV does
        // not have to inflate 9 MB of wasm on every page load.
        noCompress += listOf("wasm", "task")
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/INDEX.LIST")
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.contains("Assets") }.configureEach {
    dependsOn(generateLanCert, fetchMediaPipe)
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.java-websocket:Java-WebSocket:1.5.7")

    // Hosts the browser client (HTTPS + WSS) straight off the TV
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")

    // QR on screen, so the phone only has to point its camera at the TV
    implementation("com.google.zxing:core:3.5.3")
}
