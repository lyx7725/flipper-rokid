pluginManagement {
    repositories {
        // gradlePluginPortal 经代理时 TLS 会失败,优先阿里云镜像
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        // CXR-L(client-l)只在 Rokid 自己的仓库里,按 CxrlSample 的写法单独限定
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

rootProject.name = "rokidflipper-phone"
include(":app")
