package com.footballmodel.app

import android.app.Notification
import android.app.NotificationChannel
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build

/** Shared sound configuration for every app notification channel. */
internal object NotificationSound {
    private fun soundUri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/${R.raw.notification_sound}")

    private fun audioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    fun configureChannel(channel: NotificationChannel, context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            channel.setSound(soundUri(context), audioAttributes())
        }
    }

    fun apply(builder: Notification.Builder, context: Context): Notification.Builder {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(soundUri(context))
        }
        return builder
    }
}
