// Yumenode AI · (c) 2026 visitor257 · MIT License · github.com/visitor257/Yumenode AI
import java.util.Properties

plugins {
    id("com.android.application")
}

// Versión de la app.
//
// - `.github/workflows/release.yml` la inyecta desde el tag con las variables
//   ORG_GRADLE_PROJECT_appVersionName / appVersionCode, de modo que el tag
//   `v1.4.4` produce versionName "1.4.4" y versionCode 10404 (antes el
//   workflow calculaba la versión pero no la pasaba a Gradle y los APK salían
//   con la versión del fichero).
// - En local, sin properties, valen los defaults de aquí, así que
//   `./gradlew assembleFreeDebug` sigue funcionando sin argumentos.
val appVersionName: String = providers.gradleProperty("appVersionName").getOrElse("1.6.0")
val appVersionCode: Int = providers.gradleProperty("appVersionCode").map(String::toInt).getOrElse(10600)

// El sabor premium es otra aplicación en Play (applicationId propio); el
// desplazamiento 10xxx / 20xxx se mantiene para que las dos trazas de
// versionCode se distingan al inspeccionar los APK/AAB.

android {
    namespace = "com.yumenode.ai"
    compileSdk = 36
    // 自编 stable-diffusion.cpp 所用的 NDK（CMake 产出的 libomp.so 与 libc++_shared 同源）
    ndkVersion = "29.0.14206865"

    // Un solo sabor: la app es una y trae todas las funciones. Se conserva el nombre "free"
    // para no romper las tareas (`assembleFreeDebug`), los flujos de CI ni los scripts.
    flavorDimensions += "tier"
    productFlavors {
        create("free") {
            dimension = "tier"
            applicationId = "com.yumenode.ai"
            versionCode = appVersionCode
            versionName = appVersionName
        }
    }

    defaultConfig {
        applicationId = "com.yumenode.ai"
        // Builds de QA/prueba en paralelo: `-PqaAppIdSuffix=.qa` instala
        // `com.yumenode.ai.qa` sin desinstalar la app real ni perder sus datos.
        applicationIdSuffix = providers.gradleProperty("qaAppIdSuffix").getOrElse("")
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = appVersionCode
        versionName = appVersionName
        ndk {
            // LiteRT-LM 与 llama.cpp 的 native 都只跑 arm64 真机，去掉 x86_64 可减小 APK
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    // 签名：优先 keystore.properties（本地，gitignored），其次环境变量
    val keystoreProps = Properties()
    val keystorePropsFile = rootProject.file("keystore.properties")
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { input -> keystoreProps.load(input) }
    }
    val ksPathValue = keystoreProps.getProperty("storeFile")
        ?: System.getenv("KEYSTORE_PATH") ?: "~/Ponko/ponko-release.jks"
    val ksPasswordValue = keystoreProps.getProperty("storePassword")
        ?: System.getenv("KEYSTORE_PASSWORD") ?: ""
    val ksAliasValue = keystoreProps.getProperty("keyAlias")
        ?: System.getenv("KEY_ALIAS") ?: "ponko"
    val ksKeyPasswordValue = keystoreProps.getProperty("keyPassword")
        ?: System.getenv("KEY_PASSWORD") ?: ksPasswordValue

    signingConfigs {
        create("default") {
            // 相对路径按仓库根目录解析；~ 展开为 home
            storeFile = rootProject.file(ksPathValue.replace("~", System.getProperty("user.home")))
            storePassword = ksPasswordValue
            keyAlias = ksAliasValue
            keyPassword = ksKeyPasswordValue
        }
    }

    buildTypes {
        debug {
            // No se firma en modo debug (local verification)
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            // Quita drawables/layouts de librerías que nadie referencia (no hay getIdentifier en el código).
            isShrinkResources = true
            // ProGuard/R8 para APK final
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 有口令才签名；否则产出未签名 APK（本地验证 / 之后重签）
            signingConfig = if (ksPasswordValue.isNotBlank())
                signingConfigs.getByName("default") else null
        }
    }

    // 自编 stable-diffusion.cpp：源码在 src/main/cpp（含内联 ggml），
    // 每次 assembleRelease 由 NDK 现场编译，产物直接进 APK，不再手工往 jniLibs 拷贝。
    // ccache: lo activa src/main/cpp/CMakeLists.txt si el binario está en PATH
    // (recompilar sd.cpp es el paso lento del build nativo).
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // 自编的 libstable-diffusion.so（+ libponko_sd.so / libomp.so）依赖它
            pickFirsts += "**/libc++_shared.so"
        }
        resources {
            // pdfbox-android arrastra BouncyCastle completo; las tablas de los esquemas
            // post-cuánticos Picnic y SIKE (~8 MB sin comprimir, ~4 MB en el APK) no las
            // usa pdfbox ni la app. SIKE está además roto criptográficamente desde 2022.
            excludes += "org/bouncycastle/pqc/crypto/picnic/**"
            excludes += "org/bouncycastle/pqc/crypto/sike/**"
        }
    }

    lint {
        abortOnError = false
    }
}

// Toolchain de compilación: 17, el mismo que usa el CI, sea cual sea el JDK
// instalado en la máquina. Junto con el resolver de settings.gradle.kts, un
// equipo con Java 21 o 25 no necesita downgrade: Gradle provisiona el 17 y lo
// cachea en ~/.gradle/jdks. `compileOptions` sigue fijando el bytecode en 17.
java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

dependencies {
    // Google LiteRT-LM Android API (loads & runs .litertlm models)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.0")
    // Coroutines (the streaming sendMessageAsync returns a Flow)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // GGUF (llama.cpp) local model runtime — full llama.cpp API incl. KV-cache reuse
    //
    // AAR local (local-maven/) con el MISMO API de Kotlin que el oficial,
    // pero con la libreria nativa recompilada con el backend Vulkan dentro
    // (GGML_VULKAN=ON, script reproducible en tools/build-llama-vulkan.sh
    // con los parches 0001/0002 de ggml-vulkan/JNI). Va en el APK por
    // defecto; el toggle experimental (Ajustes > Dispositivo) decide si se
    // usa, y el auto-apagado tras crash (GpuTrial) vuelve a CPU.
    // OJO: en Adreno el driver puede morir con SIGSEGV; eso NO se promete
    // arreglar, solo se contiene con el toggle + trial.
    implementation("net.ladenthin:llama-android:6.0.0")
    // Markdown rendering for AI replies (bold/lists/headings/code/tables/links)
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:linkify:4.6.2")
    implementation("androidx.viewpager:viewpager:1.1.0")
    // Descargas de modelos en segundo plano: WorkManager relanza el trabajo si
    // Android mata el proceso y el downloader reanuda desde el `.parts`.
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    // 打标（Tagger）：ONNX Runtime，运行用户导入的 WD14 类 .onnx 模型（arm64-v8a）
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    // PDF 文本抽取（对话发送 PDF）：Tom Roush 的 PDFBox Android 移植
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // 绘图（文生图）：自编的 stable-diffusion.cpp（arm64-v8a），源码在 src/main/cpp，
    // 由 NDK/CMake 现场编译出 libstable-diffusion.so + libponko_sd.so（JNI 桥）。
    // 相比现成 AAR，这里能直接控制线程数 / 采样器 / 调度器 / LoRA / 量化类型 / 取消。
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.6.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.1.5")
    testImplementation("androidx.test:runner:1.6.1")
    // org.json real para los tests JVM: el stub de android.jar lanza
    // "Method put in org.json.JSONObject not mocked" y la persistencia de
    // los model sets (JSON) no se puede probar sin esto.
    testImplementation("org.json:json:20240303")
    // runTest para probar handlers con corrutinas en JVM.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
