plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// workerd 代码随包走 assets（App 侧释放后 bind 进 rootfs）。源只在仓库 workerd/，
// 构建期同步进 assets 防两处漂移；VERSION 从 server.cjs 解析，App 按它增量释放。
val workerdAssets = layout.buildDirectory.dir("generated/workerdAssets")

// 自举种子源码（selfhost-design §3.4）：git archive HEAD 进 assets，保证「手上这个
// App 的源码」离线也拿得到（开源后同时是源码随附义务）。无 git 时跳过不 fail 构建
val selfhostAssets = layout.buildDirectory.dir("generated/selfhostAssets")
val selfhostSource by tasks.registering {
    doLast {
        val dst = selfhostAssets.get().dir("selfhost").asFile
        dst.deleteRecursively()
        fun git(vararg args: String): Pair<Int, String> {
            val p = ProcessBuilder("git", *args)
                .directory(rootProject.projectDir)
                .redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().decodeToString().trim()
            return p.waitFor() to out
        }
        // 纯 tar 不带 .gz 后缀：AGP 的 MergeAssets 会把 .gz 结尾的资产 gunzip 并去掉
        // 扩展名（APK 里变成 letoy-src.tar），zip 层压 tar 与压 tar.gz 几乎等价，
        // 干脆出纯 tar，guest 侧 tar xf 自动嗅探格式
        val (rc, err) = git("archive", "--format=tar", "-o",
            File(dst, "letoy-src.tar").apply { parentFile.mkdirs() }.absolutePath, "HEAD")
        if (rc != 0) {
            println("selfhostSource: git archive 不可用（$err），APK 不带种子源码")
            return@doLast
        }
        File(dst, "SOURCE_COMMIT").writeText(git("rev-parse", "HEAD").second + "\n")
    }
}
val syncWorkerd by tasks.registering {
    doLast {
        val dst = workerdAssets.get().dir("workerd").asFile
        dst.deleteRecursively()
        dst.mkdirs()
        val srcRoot = rootProject.file("workerd")
        srcRoot.walkTopDown()
            .filter { it.isFile && !it.path.contains("${File.separator}tests${File.separator}") && it.name != "README.md" }
            .forEach { f ->
                val out = File(dst, f.relativeTo(srcRoot).path)
                out.parentFile.mkdirs()
                f.copyTo(out, overwrite = true)
            }
        val version = Regex("VERSION = '([^']+)'")
            .find(File(dst, "server.cjs").readText())?.groupValues?.get(1)
            ?: error("server.cjs 里没解析到 VERSION")
        File(dst, "VERSION").writeText(version)
    }
}
// 开源许可文本随包走 assets（设置 → 关于 → 开源许可页离线展示）
val licensesAssets = layout.buildDirectory.dir("generated/licensesAssets")
val syncLicenses by tasks.registering {
    doLast {
        val dst = licensesAssets.get().dir("licenses").asFile
        dst.deleteRecursively()
        dst.mkdirs()
        listOf("LICENSE", "NOTICE").forEach { name ->
            val f = rootProject.file(name)
            if (f.isFile) f.copyTo(File(dst, name), overwrite = true)
        }
        val licDir = rootProject.file("docs/licenses")
        if (licDir.isDirectory) {
            licDir.listFiles()
                ?.filter { it.isFile && (it.name.endsWith(".txt") || it.name.endsWith(".md")) }
                ?.forEach { it.copyTo(File(dst, it.name), overwrite = true) }
        }
    }
}
tasks.named("preBuild") { dependsOn(syncWorkerd, selfhostSource, syncLicenses) }

android {
    namespace = "com.letoy.agent.android"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    // 只装主用户：不带 --user 时三星双开会连 user 95 一起装，桌面多出分身
    installation {
        installOptions += listOf("--user", "0")
    }

    defaultConfig {
        applicationId = "com.letoy.agent.android"
        minSdk = 26
        targetSdk = 36
        // AGP 9.4.1 默认要 build-tools 36.0.0，不钉版本 tc 工具链装 37.0.0 也拦不住
        // AGP 联网自装（设备自举要离线可控，selfhost-design §2.3）
        buildToolsVersion = "36.0.0"
        // versionName 的最后一段与持续递增的 versionCode 保持一致。
        versionCode = providers.gradleProperty("letoyVersionCode").orNull?.toIntOrNull() ?: 189
        // 两个属性都可能被自举脚本传入：新属性优先，旧的 selfhost 兜底，避免后一行把前者覆盖成 null
        val idSuffix = providers.gradleProperty("letoyAppIdSuffix").orNull
            ?: providers.gradleProperty("letoySelfhostSuffix").orNull?.ifEmpty { null }
        applicationIdSuffix = idSuffix
        // 0.46.136：版本号不再拼 -self.<commit> 后缀——抽屉里显示「v0.46.136-self.xxxx」
        // 对用户没有意义，自举构建的标识留在 buildId / APK 文件名里即可。
        // 仍接受 -PletoyVersionNameSuffix（自举脚本会传），但只用作构建标识、不再进 versionName。
        versionName = "1.50.189"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    buildFeatures {
        // provider authority 跟 applicationId 走（.dev 测试包不能和主包撞）
        buildConfig = true
    }
    sourceSets {
        getByName("main") {
            // AGP 不收 Provider：转 File；生成顺序由 preBuild → syncWorkerd/selfhostSource/syncLicenses 保证
            assets.srcDir(workerdAssets.get().asFile)
            assets.srcDir(selfhostAssets.get().asFile)
            assets.srcDir(licensesAssets.get().asFile)
        }
    }
    // proot 要作为独立进程 exec：so 必须解压落盘（nativeLibraryDir），
    // 不能留在 APK 内 mmap 加载
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        baseline = file("lint-baseline.xml")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Jetpack Compose (Material 3)
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
}
