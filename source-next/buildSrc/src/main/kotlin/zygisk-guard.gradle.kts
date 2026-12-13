import java.util.Properties

val guardDir = rootProject.layout.projectDirectory.dir("zygisk-guard")
val moduleDir = guardDir.dir("module")
val outputDir = guardDir.dir("build")
val moduleProperties = moduleDir.file("module.prop")
val moduleVersion = providers.fileContents(moduleProperties).asText.map { metadata ->
    metadata.lineSequence().first { it.startsWith("version=") }.substringAfter('=')
}

val generateLocales = tasks.register<GenerateZygiskGuardLocales>("generateZygiskGuardLocales") {
    translations.from(fileTree("src/main/res") { include("values*/strings.xml") })
    template.set(moduleProperties)
    outputDirectory.set(outputDir.dir("generated"))
}

val guardLibraries = registerGuardLibraries(listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86"))

tasks.register<Zip>("packageZygiskGuard") {
    group = "build"
    description = "Build the standalone Zygisk Guard installer for all supported ABIs."
    archiveBaseName.set("databackup-zygisk-guard")
    archiveVersion.set(moduleVersion)
    destinationDirectory.set(outputDir)

    from(generateLocales)
    from(moduleDir) { include("customize.sh", "locale.sh") }
    from(moduleDir.file("service.sh")) { filePermissions { unix("755") } }
    into("zygisk") { from(guardLibraries) }
}

fun registerGuardLibraries(abis: List<String>): List<TaskProvider<Exec>> {
    val sourceDir = guardDir.dir("jni")
    val protocolHeader = rootProject.layout.projectDirectory.file("native/src/main/jni/nativelib/zygisk_guard_protocol.h")
    val catalog = the<VersionCatalogsExtension>().named("libs")
    val ndkVersion = catalog.findVersion("ndkVersion").get().requiredVersion
    val cmakeVersion = catalog.findVersion("cmakeVersion").get().requiredVersion

    val sdkPath = getAndroidSdkPath()
    val ndkPath = providers.environmentVariable("ANDROID_NDK_HOME").orElse(sdkPath.map { "$it/ndk/$ndkVersion" })
    val cmakeBinPath = sdkPath.map { "$it/cmake/$cmakeVersion/bin" }
    val executableSuffix = if (File.separatorChar == '\\') ".exe" else ""
    val cmake = cmakeBinPath.map { "$it/cmake$executableSuffix" }
    val ninja = cmakeBinPath.map { "$it/ninja$executableSuffix" }

    return abis.map { abi ->
        val abiDir = outputDir.dir(abi)
        val configure = tasks.register<Exec>("configureZygiskGuard_$abi") {
            inputs.file(sourceDir.file("CMakeLists.txt"))
            outputs.file(abiDir.file("build.ninja"))

            executable(cmake.get())
            args("-S", sourceDir.asFile, "-B", abiDir.asFile, "-G", "Ninja")
            args("-DCMAKE_MAKE_PROGRAM=${ninja.get()}")
            args("-DCMAKE_TOOLCHAIN_FILE=${ndkPath.get()}/build/cmake/android.toolchain.cmake")
            args("-DANDROID_ABI=$abi", "-DANDROID_PLATFORM=android-24")
            args("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=MinSizeRel")
        }

        tasks.register<Exec>("buildZygiskGuard_$abi") {
            inputs.files(configure)
            inputs.dir(sourceDir)
            inputs.file(protocolHeader)
            outputs.file(abiDir.file("$abi.so"))

            commandLine(cmake.get(), "--build", abiDir.asFile, "--target", "guard")
        }
    }
}

fun getAndroidSdkPath(): Provider<String> {
    val localProperties = rootProject.layout.projectDirectory.file("local.properties")
    val localSdkPath = providers.fileContents(localProperties).asText.map { content ->
        Properties().apply { load(content.reader()) }.getProperty("sdk.dir")
    }
    return providers.environmentVariable("ANDROID_HOME")
        .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
        .orElse(localSdkPath)
}
