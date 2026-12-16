beforeSettings {
    if (gradle.gradleUserHomeDir.resolve("mirror-on").isFile) {
        val mirrors = listOf("google", "central", "gradle-plugin")
        for (name in mirrors.reversed()) {
            val pluginRepo = pluginManagement.repositories.maven {
                url = uri("https://maven.aliyun.com/repository/$name")
            }
            pluginManagement.repositories.remove(pluginRepo)
            pluginManagement.repositories.addFirst(pluginRepo)
            val dependencyRepo = dependencyResolutionManagement.repositories.maven {
                url = uri("https://maven.aliyun.com/repository/$name")
            }
            dependencyResolutionManagement.repositories.remove(dependencyRepo)
            dependencyResolutionManagement.repositories.addFirst(dependencyRepo)
        }
    }
}
