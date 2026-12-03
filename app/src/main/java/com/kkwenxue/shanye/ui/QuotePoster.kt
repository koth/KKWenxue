package com.kkwenxue.shanye.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.kkwenxue.shanye.R
import java.io.File
import java.util.UUID

data class QuotePosterContent(
    val bookTitle: String,
    val author: String,
    val chapterTitle: String,
    val quote: String,
)

object QuotePoster {
    fun createFile(context: Context, content: QuotePosterContent): File {
        val directory = File(context.cacheDir, "quote-posters").apply { mkdirs() }
        val file = File(directory, "shan-ye-${UUID.randomUUID()}.png")
        val bitmap = createBitmap(context, content)
        try {
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "宣传画报生成失败" }
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    fun share(context: Context, file: File, quote: String) {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, quote)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享宣传画报"))
    }

    fun saveToGallery(context: Context, file: File): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "山页-${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/山页")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册文件")
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                } ?: error("无法写入相册")
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null)
                return uri
            } catch (error: Exception) {
                resolver.delete(uri, null, null)
                throw error
            }
        }
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "山页",
        ).apply { mkdirs() }
        val target = File(directory, "山页-${System.currentTimeMillis()}.png")
        file.copyTo(target, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("image/png"), null)
        return Uri.fromFile(target)
    }

    private fun createBitmap(context: Context, content: QuotePosterContent): Bitmap {
        val width = 1080
        val height = 1440
        val margin = 88f
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val ink = 0xff18312e.toInt()
        val paper = 0xfff4efe7.toInt()
        val muted = 0xff6f746c.toInt()
        val accentColor = 0xffb85d43.toInt()
        val background = Paint(Paint.ANTI_ALIAS_FLAG)
        background.shader = LinearGradient(
            0f,
            0f,
            width.toFloat(),
            height.toFloat(),
            paper,
            0xffe9e2d8.toInt(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), background)

        val serif = context.resources.getFont(R.font.reader_serif)
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        canvas.drawCircle(width - 122f, 188f, 190f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1ab85d43 })
        canvas.drawCircle(width - 122f, 188f, 136f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = 0x38b85d43
        })
        canvas.drawRoundRect(48f, 48f, width - 48f, height - 48f, 34f, 34f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = 0x3018312e
        })
        canvas.drawRect(margin, 160f, margin + 84f, 166f, accent)

        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            letterSpacing = .12f
        }
        canvas.drawText("山页  SHANYE", margin, 126f, label)

        val chapter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            textSize = 25f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        canvas.drawText(ellipsize(content.chapterTitle, chapter, width - margin * 2), margin, 244f, chapter)

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 35f
            typeface = Typeface.create(serif, Typeface.NORMAL)
        }
        canvas.drawText(ellipsize(content.bookTitle, title, width - margin * 2), margin, 300f, title)

        val quotePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            typeface = Typeface.create(serif, Typeface.NORMAL)
            textSize = 59f
            letterSpacing = .01f
        }
        val maxWidth = width - margin * 2 - 42f
        var lines = wrap(content.quote, quotePaint, maxWidth)
        while (lines.size > 7 && quotePaint.textSize > 40f) {
            quotePaint.textSize -= 2f
            lines = wrap(content.quote, quotePaint, maxWidth)
        }
        val quoteMark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            typeface = Typeface.create(serif, Typeface.BOLD)
            textSize = 118f
        }
        canvas.drawText("“", margin - 8f, 438f, quoteMark)
        val lineHeight = quotePaint.textSize * 1.58f
        var quoteY = 486f
        lines.take(7).forEach { line ->
            canvas.drawText(line, margin + 42f, quoteY, quotePaint)
            quoteY += lineHeight
        }
        if (lines.size > 7) {
            canvas.drawText("…", margin + 42f, quoteY, quotePaint)
        }

        val footer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = muted
            textSize = 23f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        canvas.drawRect(margin, height - 250f, width - margin, height - 248f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3518312e })
        canvas.drawText(ellipsize(content.author.ifBlank { "山页读者" }, footer, maxWidth), margin, height - 188f, footer)
        canvas.drawText(ellipsize(content.bookTitle, footer, maxWidth), margin, height - 142f, footer)
        footer.textAlign = Paint.Align.RIGHT
        canvas.drawText("读一段书，分享一页心事", width - margin, height - 142f, footer)
        canvas.drawText("SHANYE / ${content.chapterTitle.take(12)}", width - margin, height - 94f, footer)
        return bitmap
    }

    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        text.replace("\r", "").split('\n').forEach { paragraph ->
            paragraph.forEach { character ->
                val candidate = current.toString() + character
                if (current.isNotEmpty() && paint.measureText(candidate) > maxWidth) {
                    lines += current.toString()
                    current = StringBuilder()
                }
                current.append(character)
            }
            if (current.isNotEmpty()) {
                lines += current.toString()
                current = StringBuilder()
            }
        }
        return lines.ifEmpty { listOf(" ") }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        val value = text.ifBlank { "" }
        if (paint.measureText(value) <= maxWidth) return value
        var end = value.length
        while (end > 1 && paint.measureText(value.substring(0, end) + "…") > maxWidth) end--
        return value.substring(0, end) + "…"
    }
}
