package com.inkorigin.animationstudio

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class ImportedRenderPackage(
    val scenes: List<Scene>,
    val audioUri: Uri,
    val wordSrtText: String,
    val timelineSrtText: String,
    val settings: ExportSettings,
    val projectName: String
)

object RenderPackageImporter {
    private const val MAX_ENTRIES = 600
    private const val MAX_ENTRY_BYTES = 512L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L

    fun import(context: Context, source: Uri): ImportedRenderPackage {
        val root = File(context.filesDir, "render_imports/import_${System.currentTimeMillis()}")
        require(root.mkdirs()) { "Could not create an import workspace." }
        try {
            val entries = extractSafely(context, source, root)
            val manifestEntry = entries.keys.singleOrNull { it.endsWith("/manifest.json") || it == "manifest.json" }
                ?: error("ZIP must contain exactly one handoff manifest.")
            val packagePrefix = manifestEntry.removeSuffix("manifest.json")
            val manifest = JSONObject(File(root, manifestEntry).readText(Charsets.UTF_8))
            require(manifest.optInt("schema_version") == 1) { "Unsupported handoff manifest version." }
            require(manifest.optString("package_type") == "youtube_automation_android_handoff") { "This ZIP is not a YouTube Automation Studio handoff." }
            require(manifest.optString("package_status") == "prepared_for_manual_transfer") { "Handoff package is not marked as prepared." }

            val requestPath = packagePrefix + "render_request.json"
            require(entries.containsKey(requestPath)) { "render_request.json is missing from this ZIP." }
            val request = JSONObject(File(root, requestPath).readText(Charsets.UTF_8))
            require(request.optInt("schema_version") == 1 && request.optString("request_type") == "android_media3_video_render") { "Unsupported render request." }
            require(request.optString("request_status") == "ready_for_android_renderer_integration") { "Render request is not ready." }
            require(!request.optBoolean("execution_started", true)) { "This render request has already been marked as executed." }

            val target = request.getJSONObject("render_target")
            require(target.optString("container") == "mp4" && target.optString("video_codec") == "h264" && target.optString("audio_codec") == "aac") { "Only MP4/H.264/AAC render requests are supported." }
            val width = target.getInt("width")
            val height = target.getInt("height")
            val fps = target.getInt("frame_rate")
            require(width in 320..3840 && height in 320..3840 && width % 2 == 0 && height % 2 == 0) { "Render dimensions are outside supported bounds." }
            require(fps in 1..60) { "Unsupported frame rate." }
            val aspect = if (width > height) "16:9" else if (height > width) "9:16" else "1:1"
            val fit = target.optString("image_fit", "contain")
            require(fit == "contain" || fit == "cover") { "Unsupported image fit mode." }

            val timeline = request.getJSONObject("timeline")
            val sceneArray = timeline.getJSONArray("scenes")
            require(sceneArray.length() > 0 && sceneArray.length() <= 500) { "Render request has an invalid scene count." }
            require(manifest.optInt("scene_count") == sceneArray.length()) { "Manifest and render request scene counts differ." }
            val manifestImages = manifest.getJSONArray("images")
            require(manifestImages.length() == sceneArray.length()) { "Manifest image list is incomplete." }

            val importedScenes = ArrayList<Scene>(sceneArray.length())
            var expectedStart = 0L
            for (index in 0 until sceneArray.length()) {
                val scene = sceneArray.getJSONObject(index)
                val image = manifestImages.getJSONObject(index)
                val order = index + 1
                require(scene.optInt("order") == order && image.optInt("order") == order) { "Scene order is not continuous." }
                require(scene.optString("scene_id") == image.optString("scene_id")) { "Scene identity mismatch at position $order." }
                val start = scene.getLong("start_ms")
                val end = scene.getLong("end_ms")
                val duration = scene.getLong("duration_ms")
                require(start == expectedStart && end > start && duration == end - start && duration <= 300_000L) { "Scene timeline has a gap, overlap, or unsupported duration." }
                expectedStart = end
                val imagePath = safePackagePath(packagePrefix, scene.getString("image_file"))
                require(imagePath == safePackagePath(packagePrefix, image.getString("file"))) { "Scene image path mismatch." }
                val imageFile = File(root, imagePath)
                require(imageFile.isFile && sha256(imageFile) == image.optString("sha256")) { "Scene image $order is missing or failed its SHA-256 check." }
                require(validImage(imageFile)) { "Scene image $order has an unsupported or invalid image format." }
                importedScenes += Scene(Uri.fromFile(imageFile), imageFile.name, (duration / 1000f).coerceAtLeast(0.1f), "Static")
            }
            require(timeline.optLong("duration_ms") == expectedStart) { "Timeline duration does not match the scene list." }

            val audio = request.getJSONObject("audio")
            val manifestAudio = manifest.getJSONObject("audio")
            val audioPath = safePackagePath(packagePrefix, audio.getString("file"))
            require(audioPath == safePackagePath(packagePrefix, manifestAudio.getString("file"))) { "Audio path mismatch." }
            val audioFile = File(root, audioPath)
            val audioHash = audio.optString("sha256")
            require(audioHash == manifestAudio.optString("sha256") && audioFile.isFile && sha256(audioFile) == audioHash) { "Voiceover audio is missing or failed its SHA-256 check." }
            val format = audio.optString("format")
            require(format == "mp3" || format == "wav") { "Only MP3 and WAV voiceovers are supported." }
            require(validAudio(audioFile, format)) { "Voiceover file signature does not match its declared format." }

            val subtitles = request.getJSONObject("subtitles")
            val timelinePath = safePackagePath(packagePrefix, subtitles.getString("scene_timeline_file"))
            val manifestTimelinePath = safePackagePath(packagePrefix, manifest.getJSONObject("subtitles").getString("timeline_file"))
            require(timelinePath == manifestTimelinePath) { "Scene timeline subtitle path mismatch." }
            val timelineFile = File(root, timelinePath)
            val timelineSrt = timelineFile.readText(Charsets.UTF_8)
            val timelineCues = SubtitleEngine.parse(timelineSrt)
            require(timelineCues.size == sceneArray.length() && timelineCues.first().startMs == 0L &&
                timelineCues.zipWithNext().all { (first, second) -> first.endMs == second.startMs } &&
                timelineCues.last().endMs == expectedStart) { "Scene timeline subtitles do not match the render timeline." }
            val wordPath = safePackagePath(packagePrefix, subtitles.getString("word_level_file"))
            val manifestWordPath = safePackagePath(packagePrefix, manifest.getJSONObject("subtitles").getString("word_file"))
            require(wordPath == manifestWordPath) { "Word subtitle path mismatch." }
            val wordFile = File(root, wordPath)
            val wordSrt = wordFile.readText(Charsets.UTF_8)
            val wordCues = SubtitleEngine.parse(wordSrt)
            require(wordCues.isNotEmpty() && wordCues.all { it.endMs <= expectedStart }) { "Word subtitles are empty or extend beyond the visual timeline." }
            require(subtitles.optBoolean("speech_alignment_verified", true).not()) { "Package must disclose that speech alignment is unverified." }

            val resolution = when {
                width >= 3000 || height >= 3000 -> "4K"
                width >= 1900 || height >= 1900 -> "1080p"
                else -> "720p"
            }
            return ImportedRenderPackage(
                importedScenes,
                Uri.fromFile(audioFile),
                wordSrt,
                timelineSrt,
                ExportSettings(
                    resolution = resolution,
                    aspectRatio = aspect,
                    frameRate = fps,
                    imageFit = fit
                ),
                manifest.optString("project_id", "Automation Studio")
            )
        } catch (error: Exception) {
            root.deleteRecursively()
            throw error
        }
    }

    private fun extractSafely(context: Context, source: Uri, root: File): Map<String, File> {
        val extracted = linkedMapOf<String, File>()
        var totalBytes = 0L
        val buffer = ByteArray(64 * 1024)
        val input = context.contentResolver.openInputStream(source) ?: error("Cannot open the selected ZIP file.")
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                require(extracted.size < MAX_ENTRIES) { "ZIP contains too many files." }
                val name = entry.name.replace('\\', '/')
                require(name.isNotBlank() && !name.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(name)) { "ZIP contains an unsafe file path." }
                val parts = name.split('/')
                require(parts.none { it.isBlank() || it == "." || it == ".." }) { "ZIP contains a path traversal entry." }
                val target = File(root, name)
                require(target.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) { "ZIP entry escapes the import folder." }
                require(!target.exists()) { "ZIP contains duplicate file paths." }
                target.parentFile?.mkdirs()
                var entryBytes = 0L
                FileOutputStream(target).use { output ->
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        entryBytes += count
                        totalBytes += count
                        require(entryBytes <= MAX_ENTRY_BYTES && totalBytes <= MAX_TOTAL_BYTES) { "ZIP expands beyond the allowed import size." }
                        output.write(buffer, 0, count)
                    }
                }
                extracted[name] = target
                zip.closeEntry()
            }
        }
        require(extracted.isNotEmpty()) { "ZIP archive is empty." }
        return extracted
    }

    private fun safePackagePath(prefix: String, relative: String): String {
        require(relative.isNotBlank() && !relative.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(relative)) { "Package path is invalid." }
        val parts = relative.replace('\\', '/').split('/')
        require(parts.none { it.isBlank() || it == "." || it == ".." }) { "Package path contains traversal." }
        return prefix + parts.joinToString("/")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readHeader(file: File): ByteArray {
        return file.inputStream().use { input ->
            val buffer = ByteArray(16)
            var offset = 0
            while (offset < buffer.size) {
                val count = input.read(buffer, offset, buffer.size - offset)
                if (count < 0) break
                offset += count
            }
            buffer.copyOf(offset)
        }
    }

    private fun validImage(file: File): Boolean {
        val header = readHeader(file)
        return when (file.extension.lowercase()) {
            "png" -> header.size >= 8 && header.take(8).map { it.toInt() and 0xff } == listOf(137, 80, 78, 71, 13, 10, 26, 10)
            "jpg", "jpeg" -> header.size >= 3 && header[0] == 0xff.toByte() && header[1] == 0xd8.toByte() && header[2] == 0xff.toByte()
            "webp" -> header.size >= 12 && String(header, 0, 4, Charsets.US_ASCII) == "RIFF" && String(header, 8, 4, Charsets.US_ASCII) == "WEBP"
            else -> false
        }
    }

    private fun validAudio(file: File, format: String): Boolean {
        val header = readHeader(file)
        return if (format == "wav") {
            header.size >= 12 && String(header, 0, 4, Charsets.US_ASCII) == "RIFF" && String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
        } else {
            header.size >= 2 && (String(header, 0, 3, Charsets.US_ASCII) == "ID3" || (header[0].toInt() and 0xff) == 0xff && (header[1].toInt() and 0xe0) == 0xe0)
        }
    }
}
