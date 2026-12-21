package com.pushengage.pushengage.notificationhandling

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.Builder
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PERedactor
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean

internal interface PENotificationImageLoaderType {
    /**
     * Set all type of notification images
     * @param payload FCM payload
     * @param notificationBuilder Object of notification builder
     * @param completion Callback for completion
     */
    fun setNotificationImages(payload: FCMPayloadModel,
                              notificationBuilder: Builder,
                              completion: () -> Unit)
}

internal class PENotificationImageLoader(private val context: Context) : PENotificationImageLoaderType {

    override fun setNotificationImages(payload: FCMPayloadModel, notificationBuilder: Builder, completion: () -> Unit) {
        // This launch and completion() run on a background coroutine, not the host's main
        // thread, so any exception they throw has no catch above it and reaches the thread's
        // uncaught handler, crashing the host. Image loading can fail on server-controlled
        // input (e.g. an oversized bitmap), and completion() calls notify(build()), which can
        // itself throw on such a bitmap. Contain both: a failed image load still posts the
        // notification without images, and a failed post is logged rather than fatal. The
        // handler is a final backstop for anything a child coroutine propagates.
        val errorHandler = CoroutineExceptionHandler { _, e ->
            PELog.wOnce(PESubsystem.NOTIFICATION, "image-pipeline", e) { "Unexpected error while loading a push's images; that notification may not be shown" }
        }
        CoroutineScope(Dispatchers.IO + errorHandler).launch {
            try {
                val commonImageDeferred = async { setCommonImage(payload.commonNotificationImage, payload.notificationId, notificationBuilder) }
                val largeIconDeferred = async { setLargeIcon(payload.largeIcon, payload.notificationId, notificationBuilder) }
                val bigPictureDeferred = async { setBigPicture(payload.bigPicture, payload.notificationId, notificationBuilder) }
                awaitAll(commonImageDeferred, largeIconDeferred, bigPictureDeferred)
            } catch (e: Throwable) {
                PELog.wOnce(PESubsystem.NOTIFICATION, "image-load", e) { "Could not load a push's images; the notification is posted without them" }
            }
            try {
                completion()
            } catch (e: Throwable) {
                PELog.wOnce(PESubsystem.NOTIFICATION, "image-post", e) { "Could not post a push after loading its images; that notification is not shown" }
            }
        }
    }

    private suspend fun setCommonImage(imageUrl: String?, id: Int?, notificationBuilder: Builder) {
        if (!imageUrl.isNullOrEmpty()) {
            val resource = loadImageAsync(imageUrl)
            resource?.let {
                withContext(Dispatchers.Main) {
                    notificationBuilder.setLargeIcon(it)
                    notificationBuilder.setStyle(
                            NotificationCompat.BigPictureStyle()
                                    .bigPicture(it)
                                    .bigLargeIcon(null))
                }
            }
        }
    }

    private suspend fun setLargeIcon(imageUrl: String?, id: Int?, notificationBuilder: Builder) {
        if (!imageUrl.isNullOrEmpty()) {
            val resource = loadImageAsync(imageUrl)
            resource?.let {
                withContext(Dispatchers.Main) {
                    notificationBuilder.setLargeIcon(resource)
                }
            }
        }
    }

    private suspend fun setBigPicture(imageUrl: String?, id: Int?, notificationBuilder: Builder) {
        if (!imageUrl.isNullOrEmpty()) {
            val resource = loadImageAsync(imageUrl)
            resource?.let {
                withContext(Dispatchers.Main) {
                    notificationBuilder.setStyle(NotificationCompat.BigPictureStyle()
                            .bigPicture(resource)
                            .bigLargeIcon(null))
                }
            }
        }
    }

    private suspend fun loadImageAsync(imageUrl: String): Bitmap? = suspendCancellableCoroutine { continuation ->
        val didResume = AtomicBoolean(false)

        fun resumeOnce(bitmap: Bitmap?) {
            if (didResume.compareAndSet(false, true)) {
                continuation.resume(bitmap)
            }
        }

        try {
            Glide.with(context)
                    .asBitmap()
                    .load(imageUrl)
                    .into(object : CustomTarget<Bitmap?>() {
                        override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap?>?) {
                            resumeOnce(resource)
                        }

                        override fun onLoadCleared(placeholder: Drawable?) {
                            resumeOnce(null)
                        }

                        override fun onLoadFailed(errorDrawable: Drawable?) {
                            // Query, fragment and userinfo are dropped: signed CDN URLs carry credentials there.
                            PELog.d(PESubsystem.NOTIFICATION) { "Notification image could not be loaded; posting without it: ${PERedactor.urlForLog(imageUrl, hostOnly = false)}" }
                            resumeOnce(null)
                        }
                    })
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.NOTIFICATION, "image-load-start", e) { "Could not start loading a push image; the notification is posted without it" }
            resumeOnce(null)
        }
    }

}