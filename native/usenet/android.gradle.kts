import groovy.json.JsonSlurper
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// Spec 163 U1: puts the pinned Usenet engine into the APK. Applied by app/build.gradle.kts, which adds
// build/generated/usenet/jniLibs as a jniLibs directory. The engine is a PIE executable named lib*.so only so
// PackageManager extracts it to nativeLibraryDir (useLegacyPackaging); the app execs it, never loads it.
// NuvioMedia publishes the binaries; native/usenet/engine.json pins the release and each ABI's SHA-256 (one home,
// also read by scripts/gpl-source-archive.py). Verified copies are cached per checksum in the Gradle user home, so
// every worktree shares them and an offline build works once fetched. KE never builds the engine from source.

val pin = JsonSlurper().parse(rootProject.file("native/usenet/engine.json")) as Map<*, *>
val pinRepository = pin["repository"] as String
val pinRelease = pin["release"] as String
@Suppress("UNCHECKED_CAST")
val pinnedSha256 = pin["binarySha256"] as Map<String, String>
check(pinRepository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Invalid Usenet engine repository" }
check(pinRelease.matches(Regex("[A-Za-z0-9_.-]+"))) { "Invalid Usenet engine release" }
pinnedSha256.forEach { (abi, sha) -> check(sha.matches(Regex("[0-9a-f]{64}"))) { "Invalid Usenet checksum for $abi" } }

// The APK's ABI split, kept in step with app/build.gradle.kts `splits.abi` (a script plugin can't read AGP's DSL):
// -Pnuvio.genAbi narrows it; an ABI without a pinned engine (the
// x86_64 baseline-profile emulator) ships without one and Usenet reports the engine missing there.
val splitAbis = findProperty("nuvio.genAbi")?.toString()?.let(::listOf) ?: listOf("armeabi-v7a", "arm64-v8a")
val cacheDir = File(gradle.gradleUserHomeDir, "caches/nuvio-usenet")
val offline = gradle.startParameter.isOffline

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val engineTasks = splitAbis.filter { it in pinnedSha256 }.map { abi ->
    // usenetEngineArmeabiV7a, usenetEngineArm64V8a
    tasks.register("usenetEngine" + abi.split('-', '_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }) {
        val expected = pinnedSha256.getValue(abi)
        val output = layout.buildDirectory.file("generated/usenet/jniLibs/$abi/libnuvio_usenet.so")
        inputs.property("sha256", expected)
        outputs.file(output)
        doLast {
            val cached = File(cacheDir, "$expected.so")
            if (!cached.isFile || sha256Of(cached) != expected) {
                check(!offline) { "Usenet engine for $abi is not cached. Build once online to download it." }
                cacheDir.mkdirs()
                val part = File.createTempFile("usenet-", ".part", cacheDir)
                try {
                    logger.lifecycle("Downloading the pinned Usenet engine for $abi")
                    val url = URI("https://github.com/$pinRepository/releases/download/$pinRelease/libnuvio_usenet-$abi.so")
                    val connection = url.toURL().openConnection() as HttpURLConnection
                    connection.connectTimeout = 30_000
                    connection.readTimeout = 120_000
                    try {
                        check(connection.responseCode == 200) { "Usenet engine download for $abi answered ${connection.responseCode}" }
                        connection.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
                    } finally {
                        connection.disconnect()
                    }
                    check(sha256Of(part) == expected) { "Usenet engine download for $abi failed SHA-256 verification" }
                    Files.move(part.toPath(), cached.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    part.delete()
                }
            }
            val target = output.get().asFile
            target.parentFile.mkdirs()
            cached.copyTo(target, overwrite = true)
            check(sha256Of(target) == expected) { "Usenet engine copy for $abi does not match its pin" }
        }
    }
}
tasks.named("preBuild") { dependsOn(engineTasks) }
