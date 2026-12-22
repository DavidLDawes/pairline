// SPDX-License-Identifier: MPL-2.0
// Android Gradle Plugin 9 compiles Kotlin itself ("built-in Kotlin"), so the
// org.jetbrains.kotlin.android plugin is not applied anywhere.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.aboutlibraries) apply false
}
