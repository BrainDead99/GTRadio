package com.sc.gtradio.common

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.documentfile.provider.DocumentFile
import java.io.Closeable

object FileUtils {

    fun getBitmapFromUri(contentResolver: ContentResolver, fileUri: Uri?): Bitmap? {
        if (fileUri == null) {
            return null
        }

        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, fileUri))
    }

   // Util method to close a closeable
   private fun closeQuietly(closeable: Closeable?) {
       if (closeable != null) {
           try {
               closeable.close()
           } catch (re: RuntimeException) {
               throw re
           } catch (ignore: Exception) {
               // ignore exception
           }
       }
   }

    /**
     * Returns an array of the [SimpleFileInfo] contained in the directory represented by this file.
     * The [SimpleFileInfo] class is designed to provide properties (primarily .name) that are pre-retrieved for performance benefit.
     *
     * Most of the functionality here is based on TreeDocumentFile from the Android source
     */
    fun DocumentFile.listSimpleFiles(context: Context): Array<SimpleFileInfo> {
        if (this.uri.scheme == "file") {
            return runCatching {
                val file = java.io.File(this.uri.path ?: return emptyArray())
                val children = file.listFiles() ?: return emptyArray()
                children.map { f ->
                    SimpleFileInfo(Uri.fromFile(f), f.name, f.absolutePath, f.isDirectory, if (f.isFile) f.length() else -1L)
                }.toTypedArray()
            }.getOrElse { emptyArray() }
        }
        return runCatching {
            val resolver: ContentResolver = context.contentResolver
            val docId = DocumentsContract.getDocumentId(this.uri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                this.uri,
                docId
            )
            val results: ArrayList<SimpleFileInfo> = ArrayList()
            var c: Cursor? = null
            try {
                c = resolver.query(
                    childrenUri, arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ), null, null, null
                )
                while (c != null && c.moveToNext()) {
                    val documentId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    val size = if (!c.isNull(3)) c.getLong(3) else -1L
                    val documentUri = DocumentsContract.buildDocumentUriUsingTree(
                        this.uri,
                        documentId
                    )
                    results.add(
                        SimpleFileInfo(
                            documentUri,
                            name,
                            documentId,
                            mime == DocumentsContract.Document.MIME_TYPE_DIR,
                            size
                        )
                    )
                }
            } finally {
                closeQuietly(c)
            }
            results.toTypedArray()
        }.getOrElse { emptyArray() }
    }
}



/**
 * A class housing core and simplified file properties including uri, name, and document id
 */
class SimpleFileInfo(
    val uri: Uri,
    val name: String,
    val id: String,
    val isDirectory: Boolean,
    val size: Long = -1L
)