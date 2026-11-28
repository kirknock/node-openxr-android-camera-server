plugins {
    alias(libs.plugins.android.application) apply false
    // Only to put this Kotlin version on the build classpath for AGP's built-in Kotlin.
    alias(libs.plugins.kotlin.jvm) apply false
}
