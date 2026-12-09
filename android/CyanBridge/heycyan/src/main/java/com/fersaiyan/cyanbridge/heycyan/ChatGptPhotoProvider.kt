package com.fersaiyan.cyanbridge.heycyan

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** Device-local, read-only handoff to the explicit ChatGPT package after user confirmation. */
class ChatGptPhotoProvider : ContentProvider() {
    override fun onCreate() = true

    private fun entry(uri: Uri): Photo? =
        photo?.takeIf { uri == it.uri && SystemClock.elapsedRealtime() < it.expiresAt }

    override fun getType(uri: Uri): String? = entry(uri)?.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor? {
        val selected = entry(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> "cyanbridge-photo.${selected.file.extension}"
                    OpenableColumns.SIZE -> selected.file.length()
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val selected = entry(uri)?.takeIf { mode == "r" } ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(selected.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()

    private data class Photo(val uri: Uri, val file: File, val mime: String, val expiresAt: Long)

    companion object {
        @Volatile private var photo: Photo? = null

        internal fun share(context: Context, file: File) {
            val store = LocalMediaStore(File(context.noBackupFilesDir, "glasses-media"))
            val mime = DeviceMcpCatalogue.mediaMime(file)
            require(store.owns(file) && mime in setOf("image/jpeg", "image/png"))
            val uri = Uri.Builder().scheme("content").authority("${context.packageName}.chatgpt-photo")
                .appendPath(UUID.randomUUID().toString()).build()
            revoke(context)
            photo = Photo(uri, file, checkNotNull(mime), SystemClock.elapsedRealtime() + 300_000)
            try {
                context.startActivity(Intent(Intent.ACTION_SEND).apply {
                    setPackage("com.openai.chatgpt")
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("CyanBridge photo", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (error: RuntimeException) {
                revoke(context)
                throw error
            }
        }

        internal fun revoke(context: Context) {
            photo?.let { context.revokeUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            photo = null
        }
    }
}
