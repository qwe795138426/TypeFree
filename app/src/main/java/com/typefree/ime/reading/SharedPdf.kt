package com.typefree.ime.reading

import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

internal fun Context.sharedPdf(share: Intent, signal: CancellationSignal): Snapshot {
    requirePdfApi(Build.VERSION.SDK_INT)
    val uri = if (Build.VERSION.SDK_INT >= 35) share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else null
    if (uri == null) throw IntakeError(SHARE_AGAIN)
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    requirePdfUri(uri.toString(), share.flags and read != 0 &&
        checkUriPermission(uri, Process.myPid(), Process.myUid(), read) == PackageManager.PERMISSION_GRANTED)
    if (uri.authority == "$packageName.documents" || uri.authority == "$packageName.fileprovider") throw IntakeError(SHARE_AGAIN)
    val handle = try {
        contentResolver.openFileDescriptor(uri, "r", signal) ?: throw IntakeError(SHARE_AGAIN)
    } catch (_: Exception) { throw IntakeError(SHARE_AGAIN) }
    return handle.use {
        val fd = it.fileDescriptor
        val length = try { Os.lseek(fd, 0, OsConstants.SEEK_END) } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ESPIPE) throw e
            null
        }
        if (length != null) {
            requireSize(length)
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            render(it, signal)
        } else {
            // Unlink before writing any bytes. Only the open descriptors retain the data.
            val file = File.createTempFile("reading-", ".tmp", cacheDir)
            try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { local ->
                    FileOutputStream(file).use { output ->
                        check(file.delete())
                        val poll = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                        val deadline = SystemClock.elapsedRealtime() + 15000
                        FileInputStream(fd).use { input ->
                            copyBounded(input, output) {
                                do {
                                    signal.throwIfCanceled()
                                    if (SystemClock.elapsedRealtime() > deadline) throw IntakeError(SHARE_AGAIN)
                                } while (Os.poll(arrayOf(poll), 200) == 0)
                            }
                        }
                    }
                    render(local, signal)
                }
            } finally { file.delete() }
        }
    }
}

@TargetApi(35)
private fun render(handle: ParcelFileDescriptor, signal: CancellationSignal): Snapshot {
    signal.throwIfCanceled()
    return try {
        PdfRenderer(handle).use { renderer ->
            extractPages(renderer.pageCount) { index, emit ->
                signal.throwIfCanceled()
                renderer.openPage(index).use { page -> page.textContents.forEach { emit(it.text) } }
            }
        }
    } catch (_: SecurityException) {
        throw IntakeError("PDF 可能已加密或受保护，请在阅读器解锁后分享选中文字。")
    }
}
