package com.semya.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.google.firebase.database.*

class CallListenerService : Service() {

    companion object {
        const val CHANNEL_IDLE_ID = "semya_idle_channel"
        const val CHANNEL_RING_ID = "semya_incoming_call_channel"
        const val NOTIF_IDLE_ID = 1001
        const val NOTIF_CALL_ID = 1002

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_STOP_RING = "ACTION_STOP_RING"

        const val EXTRA_ROOM_CODE = "room_code"
        const val EXTRA_USER_NAME = "user_name"
        const val EXTRA_PEER_ID = "peer_id"
    }

    private var ringRef: DatabaseReference? = null
    private var ringListener: ValueEventListener? = null
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var myPeerId: String = ""
    private var roomCode: String = "semya_main"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRinging()
                detachListener()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_RING -> {
                stopRinging()
                cancelIncomingNotification()
                return START_STICKY
            }
        }

        roomCode = intent?.getStringExtra(EXTRA_ROOM_CODE) ?: "semya_main"
        val userName = intent?.getStringExtra(EXTRA_USER_NAME) ?: "Семья"
        myPeerId = intent?.getStringExtra(EXTRA_PEER_ID) ?: ""

        startForeground(NOTIF_IDLE_ID, buildIdleNotification(roomCode, userName))
        listenForIncomingCalls(roomCode)

        return START_STICKY
    }

    private fun listenForIncomingCalls(code: String) {
        detachListener()
        ringRef = FirebaseDatabase.getInstance().getReference("rooms").child(code).child("ring")
        ringListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val active = snapshot.child("active").getValue(Boolean::class.java) ?: false
                val callerId = snapshot.child("callerId").getValue(String::class.java) ?: ""
                val callerName = snapshot.child("callerName").getValue(String::class.java) ?: "Родственник"
                val isVideo = snapshot.child("isVideo").getValue(Boolean::class.java) ?: true
                val timestamp = snapshot.child("timestamp").getValue(Long::class.java) ?: 0L

                val isFresh = (System.currentTimeMillis() - timestamp) < 45_000L

                if (active && isFresh && callerId.isNotEmpty() && callerId != myPeerId) {
                    startRinging()
                    showIncomingCallNotification(callerName, code, isVideo)
                } else {
                    stopRinging()
                    cancelIncomingNotification()
                }
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        ringRef?.addValueEventListener(ringListener!!)
    }

    private fun startRinging() {
        try {
            if (ringtone == null) {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ringtone = RingtoneManager.getRingtone(applicationContext, uri)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone?.isLooping = true
                }
            }
            if (ringtone?.isPlaying == false) {
                ringtone?.play()
            }

            val pattern = longArrayOf(0, 800, 600, 800)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (_: Exception) {}
    }

    private fun stopRinging() {
        try {
            if (ringtone?.isPlaying == true) {
                ringtone?.stop()
            }
            vibrator?.cancel()
        } catch (_: Exception) {}
    }

    private fun showIncomingCallNotification(callerName: String, code: String, isVideo: Boolean) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("incoming_caller", callerName)
            putExtra("incoming_room", code)
            putExtra("incoming_video", isVideo)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val callType = if (isVideo) "Видеозвонок" else "Аудиозвонок"
        val notification = NotificationCompat.Builder(this, CHANNEL_RING_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("$callType: $callerName")
            .setContentText("Нажмите, чтобы открыть «Семья» и ответить")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_CALL_ID, notification)
    }

    private fun cancelIncomingNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_CALL_ID)
    }

    private fun buildIdleNotification(code: String, userName: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_IDLE_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Семья — на связи ($userName)")
            .setContentText("Ожидание звонков в комнате: $code")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val idleChannel = NotificationChannel(
                CHANNEL_IDLE_ID,
                "Фоновое ожидание звонков",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(idleChannel)

            val ringUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val audioAttr = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val ringChannel = NotificationChannel(
                CHANNEL_RING_ID,
                "Входящие семейные звонки",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                setSound(ringUri, audioAttr)
            }
            nm.createNotificationChannel(ringChannel)
        }
    }

    private fun detachListener() {
        ringListener?.let { ringRef?.removeEventListener(it) }
        ringListener = null
    }

    override fun onDestroy() {
        stopRinging()
        detachListener()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
