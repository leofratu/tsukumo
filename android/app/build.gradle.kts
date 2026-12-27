import groovy.json.JsonSlurper
import java.text.Normalizer
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("jacoco")
}

// Modelo de activación: -PwakeModel=<carpeta>. Sin la propiedad, «Hey Jarvis».
// jarvisWakeModel se acepta como nombre antiguo; si vienen las dos, falla.
// Una ruta indicada que no sirve detiene la compilación: nunca se cae al modelo por defecto.
val wakeModelNew = providers.gradleProperty("wakeModel")
val wakeModelOld = providers.gradleProperty("jarvisWakeModel")
if (wakeModelNew.isPresent && wakeModelOld.isPresent) {
    throw GradleException(
        "wakeModel: llegaron las propiedades wakeModel y jarvisWakeModel; usa solo wakeModel " +
            "y quita jarvisWakeModel de la línea de comandos o de gradle.properties",
    )
}
if (wakeModelOld.isPresent) {
    logger.warn("wakeModel: la propiedad jarvisWakeModel está obsoleta; usa wakeModel")
}
val wakeModelPath = when {
    wakeModelNew.isPresent -> wakeModelNew.get()
    wakeModelOld.isPresent -> wakeModelOld.get()
    else -> "wakewords/hey_jarvis"
}

fun wakeModelRequire(condition: Boolean, problem: () -> String) {
    if (!condition) throw GradleException("wakeModel: ${problem()}")
}

wakeModelRequire(wakeModelPath.isNotBlank()) { "la propiedad está vacía; indica la carpeta del modelo o quítala" }
val wakeModelDir = rootProject.file(wakeModelPath)
val wakeModelAssets = wakeModelDir.resolve("assets")
val wakeModelRes = wakeModelDir.resolve("res")

wakeModelRequire(wakeModelDir.isDirectory) { "no existe la carpeta del modelo: $wakeModelDir" }
wakeModelRequire(wakeModelRes.isDirectory) { "falta $wakeModelRes (textos con la palabra)" }
wakeModelRequire(!wakeModelRes.resolve("values-en/wake_word_strings.xml").isFile) {
    "el modelo usa la forma antigua de textos (res/values en español y res/values-en en inglés): " +
        "mueve res/values a res/values-es y res/values-en a res/values en $wakeModelRes"
}
wakeModelRequire(
    wakeModelRes.resolve("values/wake_word_strings.xml").isFile &&
        wakeModelRes.resolve("values-es/wake_word_strings.xml").isFile,
) {
    "faltan los textos del modelo en res/values/wake_word_strings.xml (inglés) y " +
        "res/values-es/wake_word_strings.xml (español) en $wakeModelRes"
}
val wakeManifests = wakeModelAssets.resolve("wakewords")
    .listFiles { file -> file.extension == "json" }.orEmpty()
wakeModelRequire(wakeManifests.size == 1) {
    "debe haber un solo manifiesto .json en ${wakeModelAssets.resolve("wakewords")}"
}
val wakeManifest = JsonSlurper().parse(wakeManifests.single()) as Map<*, *>
fun wakeModelValue(map: Map<*, *>, key: String): Any =
    map[key] ?: throw GradleException("wakeModel: falta «$key» en ${wakeManifests.single()}")
val wakeModelFile = wakeModelValue(wakeManifest, "model") as String
wakeModelRequire(wakeManifests.single().resolveSibling(wakeModelFile).isFile) {
    "falta $wakeModelFile junto a ${wakeManifests.single()}"
}
val wakeManifestFile = wakeManifests.single()
var wakeConfirmEnabled = false
var wakeConfirmMel = ""
var wakeConfirmEmbedding = ""
var wakeConfirmClassifier = ""
var wakeConfirmCutoff = 0.0
if (wakeManifest.containsKey("confirm")) {
    val confirm = wakeManifest["confirm"]
    wakeModelRequire(confirm is Map<*, *>) {
        "«confirm» debe ser un objeto en $wakeManifestFile"
    }
    val confirmMap = confirm as Map<*, *>
    fun confirmValue(key: String): Any =
        confirmMap[key] ?: throw GradleException(
            "wakeModel: falta «confirm.$key» en $wakeManifestFile",
        )
    fun confirmFile(key: String): String {
        val value = confirmValue(key)
        wakeModelRequire(value is String && value.isNotBlank()) {
            "«confirm.$key» debe ser un nombre de archivo .tflite en $wakeManifestFile"
        }
        val fileName = value as String
        wakeModelRequire(fileName.endsWith(".tflite")) {
            "«confirm.$key» debe ser un .tflite en $wakeManifestFile; es $fileName"
        }
        wakeModelRequire(wakeManifestFile.resolveSibling(fileName).isFile) {
            "falta $fileName (confirm.$key) junto a $wakeManifestFile"
        }
        return fileName
    }
    wakeConfirmMel = confirmFile("mel")
    wakeConfirmEmbedding = confirmFile("embedding")
    wakeConfirmClassifier = confirmFile("classifier")
    val cutoff = confirmValue("cutoff")
    wakeModelRequire(cutoff is Number) {
        "«confirm.cutoff» debe ser un número en $wakeManifestFile; es $cutoff"
    }
    wakeConfirmCutoff = (cutoff as Number).toDouble()
    wakeModelRequire(wakeConfirmCutoff > 0.0 && wakeConfirmCutoff < 1.0) {
        "«confirm.cutoff» debe estar entre 0 y 1 en $wakeManifestFile; es $cutoff"
    }
    wakeConfirmEnabled = true
}
val declaredWakeModels = buildList {
    add(wakeManifestFile.resolveSibling(wakeModelFile))
    if (wakeConfirmEnabled) {
        add(wakeManifestFile.resolveSibling(wakeConfirmMel))
        add(wakeManifestFile.resolveSibling(wakeConfirmEmbedding))
        add(wakeManifestFile.resolveSibling(wakeConfirmClassifier))
    }
}.toSet()
val foundWakeModels = wakeModelAssets.walk().filter { it.extension == "tflite" }.toList()
wakeModelRequire(foundWakeModels.size == declaredWakeModels.size && foundWakeModels.all { it in declaredWakeModels }) {
    "los .tflite de $wakeModelAssets deben ser exactamente los declarados por el manifiesto " +
        "(${declaredWakeModels.joinToString { it.name }}); hay: " +
        foundWakeModels.joinToString { it.name }
}
fun wakeWordToken(phrase: String): String? {
    val decomposed = Normalizer.normalize(phrase.lowercase(), Normalizer.Form.NFD)
    val withoutMarks = buildString {
        for (char in decomposed) {
            if (char.code < 0x300 || char.code > 0x36f) append(char)
        }
    }
    return withoutMarks.split(Regex("[^a-z0-9]+")).lastOrNull { it.isNotEmpty() }
}
val wakeWordRaw = wakeManifest["wake_word"]
wakeModelRequire(wakeWordRaw is String && wakeWordRaw.isNotBlank()) {
    "«wake_word» debe ser una frase no vacía en $wakeManifestFile; es $wakeWordRaw"
}
val wakeWordName = wakeWordRaw as String
val wakeWordControl = wakeWordName.firstOrNull { it.isISOControl() || it == '\u2028' || it == '\u2029' }
wakeModelRequire(wakeWordControl == null) {
    "«wake_word» en $wakeManifestFile no puede contener saltos de línea ni caracteres de control " +
        "(código U+${wakeWordControl!!.code.toString(16).uppercase().padStart(4, '0')}): " +
        wakeWordName.replace("\n", "\\n").replace("\r", "\\r")
}
wakeModelRequire(wakeWordToken(wakeWordName) != null) {
    "«wake_word» en $wakeManifestFile no trae una palabra utilizable: «$wakeWordName»"
}
val wakeWordEscaped = wakeWordName.replace("\\", "\\\\").replace("\"", "\\\"")
logger.lifecycle("wakeModel: empaqueta «$wakeWordName» de $wakeModelDir ($wakeModelFile)")
val wakeSettings = wakeModelValue(wakeManifest, "micro") as Map<*, *>
val wakeCutoff = wakeModelValue(wakeSettings, "probability_cutoff")
val wakeWindow = wakeModelValue(wakeSettings, "sliding_window_size")

android {
    namespace = "app.tsukumo.live"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tsukumo.live"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1"

        testInstrumentationRunner = "app.tsukumo.live.CoberturaTestRunner"

        buildConfigField("String", "WAKE_WORD", "\"$wakeWordEscaped\"")
        buildConfigField("String", "WAKE_MODEL", "\"${wakeModelFile.removeSuffix(".tflite")}\"")
        buildConfigField("float", "WAKE_CUTOFF", "${wakeCutoff}f")
        buildConfigField("int", "WAKE_WINDOW", "$wakeWindow")
        buildConfigField("boolean", "WAKE_CONFIRM", "$wakeConfirmEnabled")
        buildConfigField("String", "WAKE_CONFIRM_MEL", "\"$wakeConfirmMel\"")
        buildConfigField("String", "WAKE_CONFIRM_EMBEDDING", "\"$wakeConfirmEmbedding\"")
        buildConfigField("String", "WAKE_CONFIRM_CLASSIFIER", "\"$wakeConfirmClassifier\"")
        buildConfigField("float", "WAKE_CONFIRM_CUTOFF", "${wakeConfirmCutoff}f")

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_static"
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }

        ndk {
            // La tablet es arm64-v8a. minSdk 30 no comprime los .so, asi que
            // armeabi-v7a y x86_64 inflan debug y release sin usarse.
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = true
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        if (project.hasProperty("cobertura")) {
            create("cobertura") {
                initWith(getByName("debug"))
                applicationIdSuffix = ".cobertura"
                matchingFallbacks += listOf("debug")
                enableUnitTestCoverage = true
                enableAndroidTestCoverage = true
            }
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(wakeModelAssets)
            res.srcDir(wakeModelRes)
        }
    }

    if (project.hasProperty("cobertura")) {
        sourceSets {
            getByName("cobertura") {
                manifest.srcFile("src/debug/AndroidManifest.xml")
            }
        }
        testBuildType = "cobertura"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
        // Log y otras APIs de Android devuelven valores por defecto en la JVM.
        unitTests.isReturnDefaultValues = true
    }
}

// Ejemplos de mensajes que comparten las pruebas de Core, el puente y la app.
// Son entrada de las pruebas: si cambian, Gradle las vuelve a correr.
val contratos = rootProject.layout.projectDirectory.dir("../contratos")
// Documentación que leen las pruebas: si solo cambia ella, también se repiten.
val readme = rootProject.layout.projectDirectory.file("README.md")

tasks.withType<Test>().configureEach {
    inputs.dir(contratos).withPropertyName("contratos").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(readme).withPropertyName("readme").withPathSensitivity(PathSensitivity.RELATIVE)
    // LocaleConfigTest lee estos archivos: si cambian, vuelve a correr.
    inputs.files("src/main/AndroidManifest.xml", "src/main/res/xml/locales_config.xml")
        .withPropertyName("idiomas").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src/main/res") { include("values*/strings.xml") })
        .withPropertyName("textos").withPathSensitivity(PathSensitivity.RELATIVE)
    // AssistantSetupTest lee estos XML y el código Kotlin; ServiceWiringTest también lee código.
    // Un cambio de comentario no altera las clases, así que las fuentes se declaran aparte.
    inputs.files("src/main/res/xml/recognition_service.xml", "src/main/res/xml/voice_interaction_service.xml")
        .withPropertyName("asistente").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src/main/java") { include("**/*.kt") })
        .withPropertyName("fuentes").withPathSensitivity(PathSensitivity.RELATIVE)
    // WakeWordCutoffTest comprueba que main no empaquete un modelo.
    inputs.files(fileTree("src/main/assets"))
        .withPropertyName("assetsDeMain").withPathSensitivity(PathSensitivity.RELATIVE)
    // StringResourcesTest y WakeWordCutoffTest leen el modelo elegido, fuera de src/.
    inputs.files(fileTree(wakeModelRes) { include("values*/wake_word_strings.xml") })
        .withPropertyName("textosDelModelo").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree(wakeModelAssets) { include("wakewords/*.json") })
        .withPropertyName("manifiestoDelModelo").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("contratos.dir", contratos.asFile.absolutePath)
    systemProperty("wakeModel.dir", wakeModelDir.absolutePath)
    for (name in listOf("reminder.fuzz.sequences", "reminder.fuzz.seed", "reminder.fuzz.start")) {
        val value = System.getProperty(name)
        if (!value.isNullOrEmpty()) systemProperty(name, value)
    }
}

jacoco {
    toolVersion = "0.8.13"
}

if (project.hasProperty("cobertura")) {
    tasks.register<JacocoReport>("coberturaUnifiedReport") {
        reports {
            xml.required.set(true)
            html.required.set(true)
            csv.required.set(false)
        }
        classDirectories.setFrom(
            files(
                layout.buildDirectory.dir("tmp/kotlin-classes/cobertura"),
                layout.buildDirectory.dir("intermediates/javac/cobertura/classes"),
            ),
        )
        sourceDirectories.setFrom(files("src/main/java"))
        executionData.setFrom(
            fileTree(layout.buildDirectory.dir("cobertura/ec")) {
                include("*.ec")
                include("*.exec")
            },
        )
    }
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.12.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
