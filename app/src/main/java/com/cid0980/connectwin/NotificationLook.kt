package com.cid0980.connectwin

import android.content.Context
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat

// Android supplies the card surface, font contrast and lock-screen redaction.
internal fun NotificationCompat.Builder.mahiruLook(context: Context, accent: Int = 0xFF467BA3.toInt()): NotificationCompat.Builder =
    setSmallIcon(R.drawable.ic_mahiru)
        .setLargeIcon(BitmapFactory.decodeResource(context.resources, R.drawable.ribbon_mark))
        .setColor(accent)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setShowWhen(false)
