@file:Suppress("DEPRECATION_ERROR")

package com.coveplayer.client

import android.graphics.BitmapFactory
import android.widget.ImageView
import com.coveplayer.core.Server
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** 只加载当前媒体源的片名图和剧照，随播放窗口取消。 */
internal class PlayerArtwork(server: Server) {
    private val client = server.origin.resourceClient(server.headers)
    private val pending = mutableMapOf<ImageView, Call>()

    fun clear(view: ImageView) {
        pending.remove(view)?.cancel()
        view.setImageDrawable(null)
    }

    fun load(view: ImageView, url: String, size: Int, ready: () -> Unit = {}) {
        clear(view)
        if (url.isBlank()) return
        val call = client.newCall(Request.Builder().url(url).build())
        pending[view] = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                view.post { if (pending[view] === call) pending.remove(view) }
            }
            override fun onResponse(call: Call, response: Response) {
                val bitmap = try {
                    response.use {
                        if (!it.isSuccessful) return@use null
                        val source = it.body()?.source() ?: return@use null
                        if (source.request(6L * 1024 * 1024)) return@use null
                        val bytes = source.readByteArray()
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > size * 2) options.inSampleSize *= 2
                        options.inJustDecodeBounds = false
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    }
                } catch (e: IOException) {
                    return onFailure(call, e)
                }
                view.post {
                    if (pending[view] !== call) return@post
                    pending.remove(view)
                    if (bitmap != null) {
                        view.setImageBitmap(bitmap)
                        ready()
                    }
                }
            }
        })
    }

    fun close() {
        pending.values.forEach { it.cancel() }
        pending.clear()
    }
}
