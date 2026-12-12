package com.lumpforge.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

object SoundFontFileManager {
    fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0) {
                    cursor.getString(column)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "SoundFont.sf2"
    }

    fun writeMidiToCache(context: Context, lumpName: String, lumpIndex: Int, midiBytes: ByteArray): File {
        require(midiBytes.size >= 14 &&
            midiBytes[0] == 'M'.code.toByte() &&
            midiBytes[1] == 'T'.code.toByte() &&
            midiBytes[2] == 'h'.code.toByte() &&
            midiBytes[3] == 'd'.code.toByte()
        ) {
            "La secuencia convertida no es un archivo MIDI válido."
        }

        val safeName = lumpName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32)
        val file = File(context.cacheDir, "lumpforge-$safeName-$lumpIndex.mid")
        file.writeBytes(midiBytes)
        return file
    }

}
