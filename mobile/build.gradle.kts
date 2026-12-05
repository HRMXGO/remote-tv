// Root build: plugin versions for every module in mobile/ (shared, androidApp).
// Modules apply these plugins WITHOUT a version.
plugins {
    kotlin("multiplatform") version "2.2.0" apply false
    kotlin("android") version "2.2.0" apply false
    kotlin("plugin.serialization") version "2.2.0" apply false
    kotlin("plugin.compose") version "2.2.0" apply false
    id("com.android.library") version "8.11.1" apply false
    id("com.android.application") version "8.11.1" apply false
}
