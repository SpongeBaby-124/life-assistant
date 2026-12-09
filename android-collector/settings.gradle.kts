pluginManagement {
    val useChinaMirror = providers.gradleProperty("useChinaMirror").orNull == "true" ||
        providers.environmentVariable("USE_CHINA_MIRROR").orNull == "1"
    repositories {
        if (useChinaMirror) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
            maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    val useChinaMirror = providers.gradleProperty("useChinaMirror").orNull == "true" ||
        providers.environmentVariable("USE_CHINA_MIRROR").orNull == "1"
    repositories {
        if (useChinaMirror) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "life-assistant-collector"
include(":app")
