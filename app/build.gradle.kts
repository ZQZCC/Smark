import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
}

val androidBuildTools = "36.1.0"

android {
    namespace = "ka.smark"
    compileSdk = 36
    buildToolsVersion = androidBuildTools

    defaultConfig {
        applicationId = "ka.smark"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
            excludes += setOf(
                "/kotlin/**",
                "kotlin/**",
                "/META-INF/com/android/build/**",
                "META-INF/com/android/build/**",
                "/META-INF/version-control-info.textproto",
                "META-INF/version-control-info.textproto",
            )
        }
    }

    androidResources {
        additionalParameters += "--no-compile-sdk-metadata"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
}

tasks.register("stripReleaseApk") {
    dependsOn("packageRelease")
    notCompatibleWithConfigurationCache("Mutates and re-signs the release APK after packaging.")

    doLast {
        val releaseApk = layout.buildDirectory.file("outputs/apk/release/app-release.apk").get().asFile
        val unsignedApk = releaseApk.resolveSibling("app-release-stripped-unsigned.apk")
        val alignedApk = releaseApk.resolveSibling("app-release-stripped-aligned.apk")
        val signedApk = releaseApk.resolveSibling("app-release-stripped-signed.apk")

        stripApk(releaseApk, unsignedApk)
        runCommand(sdkBuildTool("zipalign"), "-f", "4", unsignedApk, alignedApk)
        runCommand(
            sdkBuildTool("apksigner"),
            "sign",
            "--ks",
            File(System.getProperty("user.home"), ".android/debug.keystore"),
            "--ks-key-alias",
            "androiddebugkey",
            "--ks-pass",
            "pass:android",
            "--key-pass",
            "pass:android",
            "--v1-signing-enabled",
            "false",
            "--out",
            signedApk,
            alignedApk,
        )

        signedApk.copyTo(releaseApk, overwrite = true)
        unsignedApk.delete()
        alignedApk.delete()
        signedApk.delete()
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy("stripReleaseApk")
}

fun sdkBuildTool(name: String): File {
    val suffix = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        if (name == "apksigner") ".bat" else ".exe"
    } else {
        ""
    }
    return File(androidSdkDirectory(), "build-tools/$androidBuildTools/$name$suffix")
}

fun runCommand(vararg args: Any) {
    val command = args.map { if (it is File) it.absolutePath else it.toString() }
    val exitCode = ProcessBuilder(command).inheritIO().start().waitFor()
    check(exitCode == 0) { "Command failed with exit code $exitCode: ${command.joinToString(" ")}" }
}

fun androidSdkDirectory(): File {
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!env.isNullOrBlank()) return File(env)

    val localProperties = rootProject.file("local.properties")
    if (localProperties.isFile) {
        val sdkDir = localProperties.readLines()
            .firstOrNull { it.startsWith("sdk.dir=") }
            ?.substringAfter("=")
            ?.replace("\\:", ":")
            ?.replace("\\\\", "\\")
        if (!sdkDir.isNullOrBlank()) return File(sdkDir)
    }

    error("ANDROID_HOME, ANDROID_SDK_ROOT, or local.properties sdk.dir is required to re-sign the stripped APK.")
}

fun stripApk(input: File, output: File) {
    output.parentFile.mkdirs()
    ZipFile(input).use { apk ->
        ZipOutputStream(output.outputStream().buffered()).use { out ->
            apk.entries().asSequence()
                .filterNot { it.name.startsWith("kotlin/") }
                .filterNot { it.name.startsWith("META-INF/com/android/build/") }
                .filterNot { it.name == "META-INF/version-control-info.textproto" }
                .forEach { entry ->
                    val bytes = apk.getInputStream(entry).use { it.readBytes() }
                    val stripped = when {
                        entry.name == "AndroidManifest.xml" -> bytes.stripManifestAttrs()
                        entry.name.matches(Regex("classes\\d*\\.dex")) -> bytes.stripDexDebugInfo()
                        else -> bytes
                    }
                    out.putNextEntry(entry.copyFor(stripped))
                    out.write(stripped)
                    out.closeEntry()
                }
        }
    }
}

fun ZipEntry.copyFor(bytes: ByteArray) = ZipEntry(name).also {
    it.time = time
    it.method = method
    if (method == ZipEntry.STORED) {
        val crc = CRC32().apply { update(bytes) }
        it.size = bytes.size.toLong()
        it.compressedSize = it.size
        it.crc = crc.value
    }
}

fun ByteArray.stripManifestAttrs(): ByteArray {
    val strings = readStringPool()
    val out = ByteArrayOutputStream(size)
    out.write(this, 0, 8)

    var offset = 8
    while (offset < size) {
        val type = u16(offset)
        val chunkSize = i32(offset + 4)
        if (type == RES_XML_START_ELEMENT_TYPE) {
            out.writeStrippedElement(this, offset, chunkSize, strings)
        } else {
            out.write(this, offset, chunkSize)
        }
        offset += chunkSize
    }

    return out.toByteArray().also { it.putI32(4, it.size) }
}

fun ByteArray.stripDexDebugInfo(): ByteArray {
    val dex = copyOf()
    val removalRanges = dex.dexDebugRemovalRanges()
    val classDefsSize = dex.i32(96)
    val classDefsOff = dex.i32(100)

    repeat(classDefsSize) { index ->
        val classDef = classDefsOff + index * 32
        dex.putI32(classDef + 16, NO_INDEX)

        val classDataOff = dex.i32(classDef + 24)
        if (classDataOff != 0) {
            dex.stripClassDataDebugInfo(classDataOff)
        }
    }

    dex.removeDebugInfoMapItems(removalRanges)
    dex.rewriteDexOffsets(removalRanges)

    return dex.removeRanges(removalRanges)
        .alignDexMapList()
        .also { it.updateDexSignature() }
}

fun ByteArray.dexDebugRemovalRanges(): List<IntRange> {
    val mapOff = i32(52)
    val oldMapSize = i32(mapOff)
    val newMapSize = mapItems().count { it.type != TYPE_DEBUG_INFO_ITEM }
    val mapTailStart = mapOff + 4 + newMapSize * 12
    val mapTailEnd = mapOff + 4 + oldMapSize * 12
    val ranges = debugInfoSpans()
        .normalized()
        .map { it.first until align4(it.last + 1) }
        .toMutableList()
    if (mapTailStart < mapTailEnd) {
        ranges += mapTailStart until mapTailEnd
    }
    return ranges.normalized()
}

fun List<IntRange>.normalized(): List<IntRange> {
    if (isEmpty()) return emptyList()
    val sorted = sortedBy { it.first }
    val merged = mutableListOf<IntRange>()
    var start = sorted.first().first
    var end = sorted.first().last

    sorted.drop(1).forEach { range ->
        if (range.first <= end + 1) {
            end = maxOf(end, range.last)
        } else {
            merged += start..end
            start = range.first
            end = range.last
        }
    }

    merged += start..end
    return merged
}

fun ByteArray.removeRanges(ranges: List<IntRange>): ByteArray {
    if (ranges.isEmpty()) return this
    val out = ByteArrayOutputStream(size - ranges.sumOf { it.last - it.first + 1 })
    var cursor = 0
    ranges.forEach { range ->
        out.write(this, cursor, range.first - cursor)
        cursor = range.last + 1
    }
    out.write(this, cursor, size - cursor)
    return out.toByteArray()
}

fun ByteArray.alignDexMapList(): ByteArray {
    val mapOff = i32(52)
    val padding = (4 - mapOff % 4) % 4
    if (padding == 0) return this

    val out = ByteArray(size + padding)
    copyInto(out, endIndex = mapOff)
    copyInto(out, destinationOffset = mapOff + padding, startIndex = mapOff)

    val newMapOff = mapOff + padding
    out.putI32(32, out.size)
    out.putI32(52, newMapOff)
    out.putI32(104, out.size - out.i32(108))

    val mapSize = out.i32(newMapOff)
    repeat(mapSize) { index ->
        val item = newMapOff + 4 + index * 12
        if (out.u16(item) == TYPE_MAP_LIST) {
            out.putI32(item + 8, newMapOff)
        }
    }

    return out
}

fun ByteArray.rewriteDexOffsets(ranges: List<IntRange>) {
    val oldFileSize = i32(32)
    val stringIdsSize = i32(56)
    val stringIdsOff = i32(60)
    val protoIdsSize = i32(72)
    val protoIdsOff = i32(76)
    val classDefsSize = i32(96)
    val classDefsOff = i32(100)
    val dataOff = i32(108)
    val newFileSize = oldFileSize - ranges.sumOf { it.last - it.first + 1 }
    val newDataOff = dataOff.shiftedBy(ranges)

    listOf(52, 60, 68, 76, 84, 92, 100, 108).forEach { headerOffset ->
        val value = i32(headerOffset)
        if (value != 0) putI32(headerOffset, value.shiftedBy(ranges))
    }
    putI32(32, newFileSize)
    putI32(104, newFileSize - newDataOff)

    repeat(stringIdsSize) { index ->
        val offset = stringIdsOff + index * 4
        putI32(offset, i32(offset).shiftedBy(ranges))
    }

    repeat(protoIdsSize) { index ->
        val offset = protoIdsOff + index * 12 + 8
        val value = i32(offset)
        if (value != 0) putI32(offset, value.shiftedBy(ranges))
    }

    repeat(classDefsSize) { index ->
        val classDef = classDefsOff + index * 32
        listOf(12, 20, 24, 28).forEach { fieldOffset ->
            val offset = classDef + fieldOffset
            val value = i32(offset)
            if (value != 0) putI32(offset, value.shiftedBy(ranges))
        }
    }
}

fun Int.shiftedBy(ranges: List<IntRange>): Int =
    this - ranges.sumOf { range -> if (this > range.last) range.last - range.first + 1 else 0 }

fun align4(value: Int) = (value + 3) and -4

fun ByteArray.debugInfoSpans(): List<IntRange> {
    val item = mapItems().firstOrNull { it.type == TYPE_DEBUG_INFO_ITEM } ?: return emptyList()
    val spans = mutableListOf<IntRange>()
    var cursor = item.offset

    repeat(item.size) {
        val start = cursor
        cursor = readUleb128(cursor).next
        val parameterNamesSize = readUleb128(cursor).also { cursor = it.next }.value
        repeat(parameterNamesSize) {
            cursor = readUleb128(cursor).next
        }

        var done = false
        while (!done) {
            when (this[cursor++].toInt() and 0xff) {
                DBG_END_SEQUENCE -> done = true
                DBG_ADVANCE_PC -> cursor = readUleb128(cursor).next
                DBG_ADVANCE_LINE -> cursor = readSleb128(cursor)
                DBG_START_LOCAL -> repeat(3) { cursor = readUleb128(cursor).next }
                DBG_START_LOCAL_EXTENDED -> repeat(4) { cursor = readUleb128(cursor).next }
                DBG_END_LOCAL, DBG_RESTART_LOCAL, DBG_SET_FILE -> cursor = readUleb128(cursor).next
                DBG_SET_PROLOGUE_END, DBG_SET_EPILOGUE_BEGIN -> Unit
                else -> Unit
            }
        }

        spans += start until cursor
    }

    return spans
}

fun ByteArray.stripClassDataDebugInfo(offset: Int) {
    var cursor = offset
    val staticFieldsSize = readUleb128(cursor).also { cursor = it.next }.value
    val instanceFieldsSize = readUleb128(cursor).also { cursor = it.next }.value
    val directMethodsSize = readUleb128(cursor).also { cursor = it.next }.value
    val virtualMethodsSize = readUleb128(cursor).also { cursor = it.next }.value

    repeat(staticFieldsSize + instanceFieldsSize) {
        cursor = readUleb128(cursor).next
        cursor = readUleb128(cursor).next
    }

    repeat(directMethodsSize + virtualMethodsSize) {
        cursor = readUleb128(cursor).next
        cursor = readUleb128(cursor).next
        val codeOff = readUleb128(cursor).also { cursor = it.next }.value
        if (codeOff != 0) putI32(codeOff + 8, 0)
    }
}

fun ByteArray.removeDebugInfoMapItems(ranges: List<IntRange>) {
    val mapOff = i32(52)
    val oldSize = i32(mapOff)
    val items = mapItems().filterNot { it.type == TYPE_DEBUG_INFO_ITEM }
    putI32(mapOff, items.size)

    var cursor = mapOff + 4
    items.forEach { item ->
        putU16(cursor, item.type)
        putU16(cursor + 2, 0)
        putI32(cursor + 4, item.size)
        putI32(cursor + 8, item.offset.shiftedBy(ranges))
        cursor += 12
    }

    fill(0, cursor, mapOff + 4 + oldSize * 12)
}

fun ByteArray.mapItems(): List<DexMapItem> {
    val mapOff = i32(52)
    val mapSize = i32(mapOff)
    return List(mapSize) { index ->
        val offset = mapOff + 4 + index * 12
        DexMapItem(
            type = u16(offset),
            size = i32(offset + 4),
            offset = i32(offset + 8),
        )
    }
}

data class DexMapItem(val type: Int, val size: Int, val offset: Int)

fun ByteArray.updateDexSignature() {
    val sha1 = MessageDigest.getInstance("SHA-1").digest(copyOfRange(32, size))
    sha1.copyInto(this, destinationOffset = 12)

    val adler32 = Adler32().apply { update(this@updateDexSignature, 12, size - 12) }
    putI32(8, adler32.value.toInt())
}

fun ByteArray.readUleb128(offset: Int): Uleb128 {
    var cursor = offset
    var result = 0
    var shift = 0
    var byte: Int
    do {
        byte = this[cursor++].toInt() and 0xff
        result = result or ((byte and 0x7f) shl shift)
        shift += 7
    } while ((byte and 0x80) != 0)
    return Uleb128(result, cursor)
}

data class Uleb128(val value: Int, val next: Int)

fun ByteArray.readSleb128(offset: Int): Int {
    var cursor = offset
    var byte: Int
    do {
        byte = this[cursor++].toInt() and 0xff
    } while ((byte and 0x80) != 0)
    return cursor
}

fun ByteArrayOutputStream.writeStrippedElement(
    xml: ByteArray,
    offset: Int,
    chunkSize: Int,
    strings: List<String>,
) {
    val element = strings.getOrNull(xml.i32(offset + 20)).orEmpty()
    val attrStart = offset + 16 + xml.u16(offset + 24)
    val attrSize = xml.u16(offset + 26)
    val attrCount = xml.u16(offset + 28)
    val kept = ByteArrayOutputStream(attrCount * attrSize)
    var keptCount = 0

    repeat(attrCount) { index ->
        val attrOffset = attrStart + index * attrSize
        val attr = strings.getOrNull(xml.i32(attrOffset + 4)).orEmpty()
        val remove = element == "application" && attr == "extractNativeLibs"
        if (!remove) {
            kept.write(xml, attrOffset, attrSize)
            keptCount++
        }
    }

    if (keptCount == attrCount) {
        write(xml, offset, chunkSize)
        return
    }

    val header = xml.copyOfRange(offset, attrStart)
    val strippedSize = chunkSize - (attrCount - keptCount) * attrSize
    header.putI32(4, strippedSize)
    header.putU16(28, keptCount)
    write(header)
    write(kept.toByteArray())

    val attrsEnd = attrStart + attrCount * attrSize
    write(xml, attrsEnd, offset + chunkSize - attrsEnd)
}

fun ByteArray.readStringPool(): List<String> {
    var offset = 8
    while (offset < size) {
        val type = u16(offset)
        val chunkSize = i32(offset + 4)
        if (type == RES_STRING_POOL_TYPE) {
            val count = i32(offset + 8)
            val flags = i32(offset + 16)
            val stringsStart = offset + i32(offset + 20)
            val offsetsStart = offset + u16(offset + 2)
            return List(count) { index ->
                val stringOffset = stringsStart + i32(offsetsStart + index * 4)
                if ((flags and UTF8_FLAG) != 0) readUtf8String(stringOffset) else readUtf16String(stringOffset)
            }
        }
        offset += chunkSize
    }
    return emptyList()
}

fun ByteArray.readUtf8String(offset: Int): String {
    val first = utf8LengthSize(offset)
    val second = utf8LengthSize(offset + first)
    val data = offset + first + second
    val length = utf8Length(data - second)
    return String(this, data, length, Charsets.UTF_8)
}

fun ByteArray.readUtf16String(offset: Int): String {
    val first = u16(offset)
    val wideLength = (first and 0x8000) != 0
    val length = if (wideLength) ((first and 0x7fff) shl 16) or u16(offset + 2) else first
    val data = offset + if (wideLength) 4 else 2
    return String(this, data, length * 2, Charsets.UTF_16LE)
}

fun ByteArray.utf8LengthSize(offset: Int) = if ((this[offset].toInt() and 0x80) == 0) 1 else 2

fun ByteArray.utf8Length(offset: Int): Int {
    val first = this[offset].toInt() and 0xff
    return if ((first and 0x80) == 0) first else ((first and 0x7f) shl 8) or (this[offset + 1].toInt() and 0xff)
}

fun ByteArray.u16(offset: Int) = (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

fun ByteArray.i32(offset: Int) =
    (this[offset].toInt() and 0xff) or
        ((this[offset + 1].toInt() and 0xff) shl 8) or
        ((this[offset + 2].toInt() and 0xff) shl 16) or
        ((this[offset + 3].toInt() and 0xff) shl 24)

fun ByteArray.putU16(offset: Int, value: Int) {
    this[offset] = value.toByte()
    this[offset + 1] = (value shr 8).toByte()
}

fun ByteArray.putI32(offset: Int, value: Int) {
    this[offset] = value.toByte()
    this[offset + 1] = (value shr 8).toByte()
    this[offset + 2] = (value shr 16).toByte()
    this[offset + 3] = (value shr 24).toByte()
}

val RES_STRING_POOL_TYPE = 0x0001
val RES_XML_START_ELEMENT_TYPE = 0x0102
val UTF8_FLAG = 0x00000100
val NO_INDEX = -1
val TYPE_MAP_LIST = 0x1000
val TYPE_DEBUG_INFO_ITEM = 0x2003
val DBG_END_SEQUENCE = 0x00
val DBG_ADVANCE_PC = 0x01
val DBG_ADVANCE_LINE = 0x02
val DBG_START_LOCAL = 0x03
val DBG_START_LOCAL_EXTENDED = 0x04
val DBG_END_LOCAL = 0x05
val DBG_RESTART_LOCAL = 0x06
val DBG_SET_PROLOGUE_END = 0x07
val DBG_SET_EPILOGUE_BEGIN = 0x08
val DBG_SET_FILE = 0x09
