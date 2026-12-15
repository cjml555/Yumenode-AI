// Ponko · (c) 2026 visitor257 · MIT License · github.com/visitor257/Ponko
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
// Resolver de toolchains: permite que el build use **Java 17 para compilar**
// aunque la máquina tenga otro JDK. Si el 17 no está instalado, Gradle lo
// descarga una vez desde foojay.io (~180 MB) y lo cachea en ~/.gradle/jdks.
//
// Es distinto del criterio del daemon (`gradle/gradle-daemon-jvm.properties`),
// que sí fijaba el JDK **del daemon** en JetBrains 25 y rompía el CI con
// "400 Bad Request". Aquí el daemon corre con el JDK que haya, y solo la
// compilación y los tests usan el toolchain 17.
//
// El CI sigue instalando 17 con setup-java, así que allí no descarga nada.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // AAR local con el backend Vulkan de llama.cpp compilado dentro
        // (el oficial de Maven Central solo trae CPU).
        maven { url = uri("$rootDir/local-maven") }
    }
}
rootProject.name = "LiteRT-Chat"
include(":app")
