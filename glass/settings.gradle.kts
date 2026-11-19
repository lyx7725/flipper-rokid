pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://maven.rokid.com/repository/maven-public/") }
        // 照 CxrlSample 的 settings.gradle.kts 写法:
        // 只有 com.rokid.cxr 这个 group 从这个仓库解析,使用 external 地址。
        exclusiveContent {
            forRepository {
                maven("https://maven.rokid.com/repository/maven-public/")
            }
            filter {
                includeGroup("com.rokid.cxr")
            }
        }
    }
}

rootProject.name = "rokid-flipper-glass"
include(":app")
