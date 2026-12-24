import org.gradle.api.initialization.resolve.RepositoriesMode
import java.net.URI

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        maven { url = URI("https://www.jitpack.io") } // MPAndroidChart
        // The Android library of sherpa-onnx is published only as a file of a GitHub release.
        exclusiveContent {
            forRepository {
                ivy {
                    url = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download")
                    patternLayout { artifact("v[revision]/[module]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.k2fsa.sherpa.onnx", "sherpa-onnx") }
        }
    }
}
rootProject.name = "CoMaps"
include(":app")
include(":sdk")
include(":jndcrash")
project(":jndcrash").projectDir = file("../3party/jndcrash")
