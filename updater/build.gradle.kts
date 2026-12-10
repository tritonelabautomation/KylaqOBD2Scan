fun envOrFallback(key: String, fallback: String): String =
    System.getenv(key)?.takeUnless { it.isBlank() } ?: fallback

val sideloadStoreFile: File =
    System.getenv("SIDELOAD_KEYSTORE_PATH")?.takeUnless { it.isBlank() }?.let { file(it) }
        ?: file("${rootDir}/keystore/sideload.p12")
val sideloadStorePassword: String = envOrFallback("SIDELOAD_STORE_PASSWORD", "kylaq.sideload.public")
val sideloadKeyPassword: String = envOrFallback("SIDELOAD_KEY_PASSWORD", "kylaq.sideload.public")
val sideloadKeyAlias: String = envOrFallback("SIDELOAD_KEY_ALIAS", "sideload")

val githubRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val computedVersionCode = if (githubRunNumber > 0) 10000 + githubRunNumber else 101
val computedVersionName = if (githubRunNumber > 0) "1.0.$githubRunNumber" else "1.0.0-local"

plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.aistudio.obdlogger.updater"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.aistudio.obdlogger.updater"
    minSdk = 24
    targetSdk = 36
    versionCode = computedVersionCode
    versionName = computedVersionName
  }

  signingConfigs {
    create("sideload") {
      storeFile = sideloadStoreFile
      storePassword = sideloadStorePassword
      keyAlias = sideloadKeyAlias
      keyPassword = sideloadKeyPassword
    }
  }

  buildTypes {
    debug {
      if (sideloadStoreFile.exists()) {
        signingConfig = signingConfigs.getByName("sideload")
      }
    }
    release {
      isMinifyEnabled = false
      if (sideloadStoreFile.exists()) {
        signingConfig = signingConfigs.getByName("sideload")
      }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

dependencies {
  // Zero external dependencies (~40 KB pure Android SDK bootstrapper APK).
}
