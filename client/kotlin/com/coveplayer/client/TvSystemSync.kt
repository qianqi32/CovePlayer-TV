package com.coveplayer.client

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.net.Uri
import com.coveplayer.core.Account
import com.coveplayer.core.Video
import java.util.concurrent.Executors

/** 在后台同步系统条目，Provider 不可用时保留应用内首页和续播。 */
internal object TvSystemSync {
    private val worker = Executors.newSingleThreadExecutor()
    private val channels = Uri.parse("content://android.media.tv/channel")
    private val programs = Uri.parse("content://android.media.tv/preview_program")
    private val watch = Uri.parse("content://android.media.tv/watch_next_program")

    @androidx.annotation.ChecksSdkIntAtLeast(api = 26, lambda = 1)
    private fun serial(context: Context, action: (Context) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val app = context.applicationContext
        worker.execute {
            try { action(app) } catch (error: RuntimeException) {
                android.util.Log.d("TvSystemSync", "系统频道暂不可用 · ${error.javaClass.simpleName}")
            }
        }
    }

    private fun ready(app: Context) =
        app.packageManager.resolveContentProvider(TvContract.AUTHORITY, 0) != null

    private fun active(app: Context, account: Account) =
        AccountDatabase.get(app).current() == account.deviceId && !Accounts(app).hidden(account.deviceId)

    fun sync(context: Context, account: Account, videos: List<Video>, resume: List<Video>?) = serial(context) { app ->
        if (!ready(app) || !active(app, account)) return@serial
        val channel = channel(app, account)
        val recommended = videos.distinctBy { it.id }.take(30)
        val rows = rows(app, TvContract.buildPreviewProgramsUriForChannel(channel), arrayOf("content_id"))
        val owned = rows.groupBy { it.values[0] }
        for ((index, video) in recommended.withIndex()) {
            if (!active(app, account)) return@serial
            val id = scopedId(account, video)
            upsert(app, programs, owned[id].orEmpty(), values(app, account, video).apply {
                put("channel_id", channel)
                put("weight", recommended.size - index)
            })
        }
        val wanted = recommended.mapTo(hashSetOf()) { scopedId(account, it) }
        rows.filter { it.values[0] !in wanted }.forEach { delete(app, programs, it.id) }

        if (resume != null && active(app, account)) {
            val next = resume.filter { it.positionMs > 0 && (it.durationMs <= 0 || it.positionMs < it.durationMs) }.distinctBy { it.id }.take(20)
            val watchRows = ownerWatchRows(app, account.deviceId)
            val byId = watchRows.groupBy { it.values[0] }
            val nextIds = next.mapTo(hashSetOf()) { scopedId(account, it) }
            watchRows.filter { it.values[0] !in nextIds }.forEach { delete(app, watch, it.id) }
            next.forEach { video -> updateWatch(app, account, video, byId[scopedId(account, video)].orEmpty(), false) }
        }
    }

    fun playback(context: Context, account: Account, video: Video) = serial(context) { app ->
        if (!ready(app) || !active(app, account)) return@serial
        val id = scopedId(account, video)
        val existing = ownerWatchRows(app, account.deviceId)
        updateWatch(app, account, video, existing.filter { it.values[0] == id }, true)
        if (video.positionMs > 0) existing.filter { it.values[0] != id }
            .sortedByDescending { it.values[2]?.toLongOrNull() ?: 0 }.drop(19)
            .forEach { delete(app, watch, it.id) }
    }

    fun removeWatch(context: Context, account: Account, media: String) = serial(context) { app ->
        if (ready(app)) ownerWatchRows(app, account.deviceId).filter { it.values[0] == "${account.deviceId}:$media" }
            .forEach { delete(app, watch, it.id) }
    }

    private fun scopedId(account: Account, video: Video) = "${account.deviceId}:${video.id}"

    private fun values(app: Context, account: Account, video: Video, resume: Boolean = false) = ContentValues().apply {
        val link = Uri.Builder().scheme("coveplayer").authority("media").appendPath(video.id)
            .appendQueryParameter("account", account.deviceId)
            .apply { if (resume) appendQueryParameter("resume", "1") }.build()
        put("intent_uri", Intent(Intent.ACTION_VIEW, link).setPackage(app.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).toUri(Intent.URI_INTENT_SCHEME))
        put("content_id", scopedId(account, video))
        put("internal_provider_id", account.deviceId)
        put("title", video.title)
        put("short_description", video.overview.take(512))
        put("type", when (video.kind) {
            "Movie" -> TvContract.PreviewPrograms.TYPE_MOVIE
            "Episode" -> TvContract.PreviewPrograms.TYPE_TV_EPISODE
            else -> TvContract.PreviewPrograms.TYPE_TV_SERIES
        })
        put("poster_art_uri", TvArtworkProvider.artwork(app, account, video.poster.ifBlank { video.background.orEmpty() }))
        put("duration_millis", video.durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()))
    }

    private fun updateWatch(app: Context, account: Account, video: Video, existing: List<Row>, engaged: Boolean) {
        if (video.positionMs <= 0L || video.durationMs > 0 && video.positionMs >= video.durationMs) {
            existing.forEach { delete(app, watch, it.id) }
            return
        }
        val position = video.positionMs.coerceAtMost(Int.MAX_VALUE.toLong())
        upsert(app, watch, existing, values(app, account, video, resume = true).apply {
            put("watch_next_type", 0)
            put("last_playback_position_millis", position)
            val old = existing.firstOrNull()?.values
            val previous = old?.get(2)?.toLongOrNull()
            put("last_engagement_time_utc_millis",
                if (engaged && old?.get(1)?.toLongOrNull() != position) System.currentTimeMillis()
                else previous ?: System.currentTimeMillis())
        })
    }

    private data class Row(val id: Long, val values: List<String?>)

    private fun rows(app: Context, uri: Uri, columns: Array<String>): List<Row> {
        return app.contentResolver.query(uri, arrayOf("_id", *columns), null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Row(cursor.getLong(0), columns.indices.map { cursor.getString(it + 1) }))
            }
        } ?: throw IllegalStateException("系统条目不可读")
    }

    private fun ownerWatchRows(app: Context, owner: String): List<Row> =
        rows(app, watch, arrayOf("content_id", "last_playback_position_millis",
            "last_engagement_time_utc_millis", "internal_provider_id")).filter { it.values[3] == owner }

    private fun ownerPreviewRows(app: Context, owner: String): List<Row> =
        rows(app, programs, arrayOf("content_id", "internal_provider_id")).filter { it.values[1] == owner }

    private fun upsert(app: Context, uri: Uri, existing: List<Row>, values: ContentValues) {
        val resolver = app.contentResolver
        val first = existing.firstOrNull()
        if (first == null) resolver.insert(uri, values)
        else {
            val target = ContentUris.withAppendedId(uri, first.id)
            val columns = values.keySet().toTypedArray()
            val current = rows(app, target, columns).firstOrNull()
            if (current == null) resolver.insert(uri, values)
            else if (columns.indices.any { current.values[it] != values.getAsString(columns[it]) }) {
                if (resolver.update(target, values, null, null) == 0) resolver.insert(uri, values)
            }
            existing.drop(1).forEach { delete(app, uri, it.id) }
        }
    }

    @androidx.annotation.RequiresApi(26)
    private fun channel(app: Context, account: Account): Long {
        val owner = account.deviceId
        rows(app, channels, arrayOf("internal_provider_id", "type", "package_name")).firstOrNull {
            it.values == listOf(owner, TvContract.Channels.TYPE_PREVIEW, app.packageName)
        }?.let { return it.id }
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
            ?: Intent(Intent.ACTION_MAIN).setClassName(app.packageName, "com.coveplayer.client.MainActivity")
        val uri = app.contentResolver.insert(channels, ContentValues().apply {
            put("type", TvContract.Channels.TYPE_PREVIEW)
            put("display_name", "CovePlayer · ${account.displayName}")
            put("internal_provider_id", owner)
            put("app_link_intent_uri", launch.toUri(Intent.URI_INTENT_SCHEME))
        }) ?: throw IllegalStateException("TV Provider 不可用")
        val id = ContentUris.parseId(uri)
        try {
            app.contentResolver.openOutputStream(TvContract.buildChannelLogoUri(id))?.use { output ->
                val icon = android.graphics.BitmapFactory.decodeResource(app.resources, app.applicationInfo.icon)
                if (icon != null) try { icon.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output) }
                finally { icon.recycle() }
            }
            TvContract.requestChannelBrowsable(app, id)
        } catch (_: Exception) {
            // 厂商桌面可能不支持频道标志或自动展示。
        }
        return id
    }

    private fun delete(app: Context, uri: Uri, id: Long) {
        app.contentResolver.delete(ContentUris.withAppendedId(uri, id), null, null)
    }

    fun clear(context: Context, accountKey: String) = serial(context) { app ->
        if (!ready(app)) return@serial
        ownerWatchRows(app, accountKey).forEach { delete(app, watch, it.id) }
        // 部分厂商 Provider 删除频道时不会级联删除 Preview Program，
        // 因此必须按账号显式清理，避免已删除服务器继续出现在系统推荐里。
        ownerPreviewRows(app, accountKey).forEach { delete(app, programs, it.id) }
        rows(app, channels, arrayOf("internal_provider_id", "type", "package_name")).filter {
            it.values == listOf(accountKey, TvContract.Channels.TYPE_PREVIEW, app.packageName)
        }.forEach { delete(app, channels, it.id) }
    }
}
