plugins {
    alias(mihonx.plugins.android.library)
}

android {
    namespace = "eu.davidea.flexibleadapter"

    buildFeatures.buildConfig = true
    defaultConfig {
        buildConfigField("String", "VERSION_NAME", "\"c8013533\"")
    }
}

dependencies {
    api(libs.androidx.recyclerView)
}
