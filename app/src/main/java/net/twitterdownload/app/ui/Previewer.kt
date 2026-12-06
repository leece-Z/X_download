package net.twitterdownload.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView
import kotlin.concurrent.thread

/**
 * 全屏预览：只呈现媒体本身（图片 / 视频），不展示账号、推文文本等信息。
 */
object Previewer {

    private const val MAX_BITMAP_EDGE = 2048

    fun show(context: Context, uriString: String, mime: String) {
        if (uriString.isBlank()) return
        val uri = Uri.parse(uriString)
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val isVideo = mime.startsWith("video") ||
            uriString.contains(".mp4", true) || uriString.contains(".ts", true)

        if (isVideo) {
            val video = VideoView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ).apply { gravity = Gravity.CENTER }
                setVideoURI(uri)
                setOnPreparedListener { player ->
                    player.isLooping = true
                    start()
                }
                setOnErrorListener { _, _, _ ->
                    dialog.dismiss()
                    true
                }
            }
            val controller = MediaController(context).apply { setAnchorView(video) }
            video.setMediaController(controller)
            root.addView(video)
            video.start()
        } else {
            val image = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
            }
            val spinner = ProgressBar(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.CENTER }
            }
            root.addView(image)
            root.addView(spinner)

            val handler = Handler(Looper.getMainLooper())
            thread {
                val bitmap = decodeSampled(context, uri, MAX_BITMAP_EDGE)
                handler.post {
                    spinner.visibility = ProgressBar.GONE
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
            }
        }

        val close = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(dp(context, 44), dp(context, 44)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(context, 24)
                rightMargin = dp(context, 12)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(close)

        root.setOnClickListener { dialog.dismiss() }

        dialog.setContentView(root)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        dialog.show()
    }

    private fun decodeSampled(context: Context, uri: Uri, maxEdge: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                while (bounds.outWidth / (sample * 2) >= maxEdge ||
                    bounds.outHeight / (sample * 2) >= maxEdge
                ) {
                    sample *= 2
                }
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            }
        }.getOrNull()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
