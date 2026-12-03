package app.drop.local

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.Locale
import java.util.UUID

internal class FileAccess(private val context: Context) {
    private val resolver: ContentResolver get() = context.contentResolver

    fun outgoing(uri: Uri, cancelled: () -> Boolean, run: (Outgoing) -> Unit) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Недопустимый источник файла" }
        val info = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)?.use {
            if (!it.moveToFirst()) null else {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                Pair(if (nameIndex >= 0) it.getString(nameIndex) else null,
                    if (sizeIndex >= 0 && !it.isNull(sizeIndex)) it.getLong(sizeIndex) else -1L)
            }
        }
        val name = safeName(info?.first ?: "Файл Drop")
        val knownSize = info?.second ?: -1L
        val open = { resolver.openInputStream(uri) ?: error("Не удалось открыть файл") }
        if (knownSize >= 0L) {
            run(Outgoing(name, knownSize, open))
            return
        }
        val partial = File.createTempFile("drop-source-", ".partial", context.cacheDir)
        try {
            val maxSpace = minOf(MAX_FILE, context.cacheDir.usableSpace)
            var written = 0L
            open().use { input ->
                partial.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) error("Передача отменена")
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        require(written <= maxSpace) { "Недостаточно места для подготовки файла" }
                        output.write(buffer, 0, read)
                    }
                }
            }
            run(Outgoing(name, partial.length()) { partial.inputStream() })
        } finally {
            partial.delete()
        }
    }

    fun save(data: Incoming, staged: File, folder: Uri?, cancelled: () -> Boolean) {
        if (folder == null) saveDownload(data, staged, cancelled)
        else saveDocument(data, staged, folder, cancelled)
    }

    private fun saveDownload(data: Incoming, staged: File, cancelled: () -> Boolean) {
        val extension = data.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, data.name)
            put(MediaStore.MediaColumns.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Не удалось открыть «Загрузки»")
        try {
            copy(staged, uri, cancelled)
            require(resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) > 0) { "Не удалось показать сохранённый файл" }
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }

    private fun saveDocument(data: Incoming, staged: File, folder: Uri, cancelled: () -> Boolean) {
        require(isLocalFolder(folder)) { "Нужна локальная папка" }
        val tree = DocumentFile.fromTreeUri(context, folder) ?: error("Папка недоступна")
        require(tree.canWrite()) { "Нет разрешения на запись в выбранную папку" }
        val (stem, extension) = if (data.name.lastIndexOf('.') > 0) {
            data.name.substringBeforeLast('.') to ".${data.name.substringAfterLast('.')}"
        } else data.name to ""
        var finalName = data.name
        var suffix = 2
        while (tree.findFile(finalName) != null) {
            require(suffix < 10_000) { "Слишком много файлов с одинаковым именем" }
            finalName = "$stem (${suffix++})$extension"
        }
        val created = tree.createFile("application/octet-stream", ".drop-${UUID.randomUUID()}.partial")
            ?: error("Не удалось создать временный файл")
        try {
            copy(staged, created.uri, cancelled)
            require(created.renameTo(finalName)) { "Папка не поддерживает сохранение готового файла" }
        } catch (failure: Exception) {
            runCatching { created.delete() }
            throw failure
        }
    }

    private fun copy(staged: File, target: Uri, cancelled: () -> Boolean) {
        val sink = resolver.openOutputStream(target, "w") ?: error("Не удалось записать файл")
        sink.use { out ->
            staged.inputStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled()) error("Передача отменена")
                    val n = input.read(bytes)
                    if (n < 0) break
                    out.write(bytes, 0, n)
                }
            }
        }
        if (cancelled()) error("Передача отменена")
    }

    companion object {
        fun isLocalFolder(uri: Uri) = uri.scheme == ContentResolver.SCHEME_CONTENT &&
            uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents")
    }
}
