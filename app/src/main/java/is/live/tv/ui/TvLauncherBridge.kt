package `is`.live.tv.ui

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.net.Uri
import android.os.Build
import `is`.live.tv.data.model.Channel

/**
 * Publishes Favourite channels and Watch Next entries to the Android TV home launcher
 * using standard platform TvContract URIs (zero extra dependencies).
 * Safely no-ops on phones or devices without TV Provider support.
 */
object TvLauncherBridge {
    private const val PREF_NAME = "livetv_launcher_channel"
    private const val KEY_FAV_CHANNEL_ID = "fav_preview_channel_id"
    private const val DEEP_LINK_SCHEME = "livetv"
    private const val DEEP_LINK_HOST = "channel"
    private const val MAX_PREVIEW_ITEMS = 20
    private const val MAX_WATCH_NEXT_ITEMS = 12

    fun deepLinkUri(channel: Channel): Uri =
        Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(DEEP_LINK_HOST)
            .appendPath(channel.normalizedName)
            .build()

    fun parseChannelKey(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (!DEEP_LINK_SCHEME.equals(data.scheme, ignoreCase = true)) return null
        if (!DEEP_LINK_HOST.equals(data.host, ignoreCase = true)) return null
        return data.lastPathSegment?.takeIf { it.isNotBlank() }
    }

    fun syncFavouritesChannel(
        context: Context,
        isTvDevice: Boolean,
        channels: List<Channel>,
        favouriteKeys: Set<String>
    ) {
        if (!isTvDevice || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val resolver = context.contentResolver
            val favChannels = channels.filter { it.normalizedName in favouriteKeys }.take(MAX_PREVIEW_ITEMS)
            val channelId = getOrCreateFavouritesChannelId(context) ?: return
            val channelUri = TvContract.buildChannelUri(channelId)

            // Replace preview items cleanly so launcher always mirrors current favourites
            resolver.delete(TvContract.PreviewPrograms.CONTENT_URI, "${TvContract.PreviewPrograms.COLUMN_CHANNEL_ID}=?", arrayOf(channelId.toString()))
            if (favChannels.isEmpty()) return

            for ((idx, ch) in favChannels.withIndex()) {
                val values = ContentValues().apply {
                    put(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, channelId)
                    put(TvContract.PreviewPrograms.COLUMN_TYPE, TvContract.PreviewPrograms.TYPE_CHANNEL)
                    put(TvContract.PreviewPrograms.COLUMN_TITLE, "${ch.number}. ${ch.name}")
                    put(TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION, ch.category)
                    put(TvContract.PreviewPrograms.COLUMN_INTENT_URI, deepLinkUri(ch).toString())
                    put(TvContract.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID, ch.normalizedName)
                    put(TvContract.PreviewPrograms.COLUMN_WEIGHT, (MAX_PREVIEW_ITEMS - idx))
                    put(TvContract.PreviewPrograms.COLUMN_LIVE, 1)
                    if (ch.poster.startsWith("http")) {
                        put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI, ch.poster)
                        put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.PreviewPrograms.ASPECT_RATIO_16_9)
                    }
                }
                resolver.insert(TvContract.PreviewPrograms.CONTENT_URI, values)
            }
            // Ensure row stays visible on launcher
            resolver.update(channelUri, ContentValues().apply { put(TvContract.Channels.COLUMN_BROWSABLE, 1) }, null, null)
        } catch (_: Throwable) {
        }
    }

    fun pushWatchNext(
        context: Context,
        isTvDevice: Boolean,
        channel: Channel,
        currentProgramTitle: String = ""
    ) {
        if (!isTvDevice || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val resolver = context.contentResolver
            val providerId = "recent:${channel.normalizedName}"
            resolver.delete(
                TvContract.WatchNextPrograms.CONTENT_URI,
                "${TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID}=?",
                arrayOf(providerId)
            )
            val values = ContentValues().apply {
                put(TvContract.WatchNextPrograms.COLUMN_TYPE, TvContract.WatchNextPrograms.TYPE_CHANNEL)
                put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, System.currentTimeMillis())
                put(TvContract.WatchNextPrograms.COLUMN_TITLE, "${channel.number}. ${channel.name}")
                put(TvContract.WatchNextPrograms.COLUMN_SHORT_DESCRIPTION, currentProgramTitle.ifBlank { channel.category })
                put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, deepLinkUri(channel).toString())
                put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, providerId)
                put(TvContract.WatchNextPrograms.COLUMN_LIVE, 1)
                if (channel.poster.startsWith("http")) {
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, channel.poster)
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.WatchNextPrograms.ASPECT_RATIO_16_9)
                }
            }
            resolver.insert(TvContract.WatchNextPrograms.CONTENT_URI, values)

            // Trim old entries if launcher accumulates too many
            val cursor = resolver.query(
                TvContract.WatchNextPrograms.CONTENT_URI,
                arrayOf(TvContract.WatchNextPrograms._ID, TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS),
                null, null,
                "${TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS} DESC"
            )
            cursor?.use {
                var idx = 0
                while (it.moveToNext()) {
                    if (idx >= MAX_WATCH_NEXT_ITEMS) {
                        val id = it.getLong(0)
                        resolver.delete(ContentUris.withAppendedId(TvContract.WatchNextPrograms.CONTENT_URI, id), null, null)
                    }
                    idx++
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun getOrCreateFavouritesChannelId(context: Context): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getLong(KEY_FAV_CHANNEL_ID, -1L)
        if (saved > 0L) {
            val check = context.contentResolver.query(TvContract.buildChannelUri(saved), arrayOf(TvContract.Channels._ID), null, null, null)
            val exists = check?.use { it.moveToFirst() } == true
            if (exists) return saved
        }
        val values = ContentValues().apply {
            put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, "Live TV Favourites")
            put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI, Intent(Intent.ACTION_MAIN).apply {
                setPackage(context.packageName)
            }.toUri(Intent.URI_INTENT_SCHEME))
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, "livetv_favourites")
        }
        val uri = context.contentResolver.insert(TvContract.Channels.CONTENT_URI, values) ?: return null
        val id = ContentUris.parseId(uri)
        prefs.edit().putLong(KEY_FAV_CHANNEL_ID, id).apply()
        TvContract.requestChannelBrowsable(context, id)
        return id
    }
}
