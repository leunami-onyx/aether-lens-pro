// Android Studio Rabbit 3 (2026.2.3) mendukung AGP 7.1 sampai 9.5.
// AGP 9.5.3 adalah rilis stabil terakhir di jalur 9.5 saat project ini
// dimatangkan, dan Kotlin sudah built-in di AGP 9, jadi plugin
// org.jetbrains.kotlin.android tidak dideklarasikan lagi.
plugins {
    id("com.android.application") version "9.5.3" apply false
}
