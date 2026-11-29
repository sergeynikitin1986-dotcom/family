package com.semya.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.firebase.database.*
import org.webrtc.*
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var etUserName: EditText
    private lateinit var etRoomCode: EditText
    private lateinit var btnJoinVideo: Button
    private lateinit var btnJoinAudio: Button
    private lateinit var btnToggleBackground: Button
    private lateinit var btnLeave: Button
    private lateinit var tvStatus: TextView

    private lateinit var incomingCallBanner: LinearLayout
    private lateinit var tvIncomingCaller: TextView
    private lateinit var btnAcceptCall: Button
    private lateinit var btnDeclineCall: Button

    private lateinit var localVideoView: SurfaceViewRenderer
    private lateinit var remoteViews: List<SurfaceViewRenderer>

    private lateinit var eglBase: EglBase
    private lateinit var peerConnectionFactory: PeerConnectionFactory
    private var localAudioTrack: AudioTrack? = null
    private var localVideoTrack: VideoTrack? = null
    private var videoCapturer: VideoCapturer? = null

    private val myPeerId = UUID.randomUUID().toString().take(8)
    private val peerConnections = mutableMapOf<String, PeerConnection>()
    private val assignedViews = mutableMapOf<String, SurfaceViewRenderer>()

    private var roomRef: DatabaseReference? = null
    private var ringWatcherRef: DatabaseReference? = null
    private var ringWatcherListener: ValueEventListener? = null

    private var isVideoEnabled = true
    private var isInCall = false
    private var isBackgroundServiceRunning = false
    private var pendingIncomingIsVideo = true

    // Звук гудков при ожидании ответа и рингтон при входящем звонке
    private var toneGenerator: ToneGenerator? = null
    private var incomingRingtone: Ringtone? = null
    private val ringHandler = Handler(Looper.getMainLooper())
    private var isDialTonePlaying = false

    private val dialToneRunnable = object : Runnable {
        override fun run() {
            if (isDialTonePlaying && peerConnections.isEmpty()) {
                toneGenerator?.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1000)
                ringHandler.postDelayed(this, 3500)
            }
        }
    }

    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etUserName = findViewById(R.id.etUserName)
        etRoomCode = findViewById(R.id.etRoomCode)
        btnJoinVideo = findViewById(R.id.btnJoinVideo)
        btnJoinAudio = findViewById(R.id.btnJoinAudio)
        btnToggleBackground = findViewById(R.id.btnToggleBackground)
        btnLeave = findViewById(R.id.btnLeave)
        tvStatus = findViewById(R.id.tvStatus)

        incomingCallBanner = findViewById(R.id.incomingCallBanner)
        tvIncomingCaller = findViewById(R.id.tvIncomingCaller)
        btnAcceptCall = findViewById(R.id.btnAcceptCall)
        btnDeclineCall = findViewById(R.id.btnDeclineCall)

        localVideoView = findViewById(R.id.localVideoView)
        remoteViews = listOf(
            findViewById(R.id.remoteVideoView1),
            findViewById(R.id.remoteVideoView2),
            findViewById(R.id.remoteVideoView3)
        )

        toneGenerator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 75)

        checkPermissions()
        initWebRTC()
        startForegroundRingListener()

        btnJoinVideo.setOnClickListener {
            isVideoEnabled = true
            joinFamilyRoom(sendRingSignal = true)
        }

        btnJoinAudio.setOnClickListener {
            isVideoEnabled = false
            joinFamilyRoom(sendRingSignal = true)
        }

        btnAcceptCall.setOnClickListener {
            stopIncomingCallAlert()
            isVideoEnabled = pendingIncomingIsVideo
            joinFamilyRoom(sendRingSignal = false)
        }

        btnDeclineCall.setOnClickListener {
            stopIncomingCallAlert()
            val roomCode = etRoomCode.text.toString().trim().ifEmpty { "semya_main" }
            FirebaseDatabase.getInstance().getReference("rooms").child(roomCode)
                .child("ring").child("active").setValue(false)
        }

        btnToggleBackground.setOnClickListener {
            toggleBackgroundService()
        }

        btnLeave.setOnClickListener {
            leaveFamilyRoom()
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val caller = intent?.getStringExtra("incoming_caller") ?: return
        val room = intent.getStringExtra("incoming_room") ?: "semya_main"
        val isVideo = intent.getBooleanExtra("incoming_video", true)
        etRoomCode.setText(room)
        showIncomingCallAlert(caller, isVideo)
    }

    private fun checkPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }
    }

    private fun toggleBackgroundService() {
        val roomCode = etRoomCode.text.toString().trim().ifEmpty { "semya_main" }
        val userName = etUserName.text.toString().trim().ifEmpty { "Участник-$myPeerId" }

        if (!isBackgroundServiceRunning) {
            val serviceIntent = Intent(this, CallListenerService::class.java).apply {
                action = CallListenerService.ACTION_START
                putExtra(CallListenerService.EXTRA_ROOM_CODE, roomCode)
                putExtra(CallListenerService.EXTRA_USER_NAME, userName)
                putExtra(CallListenerService.EXTRA_PEER_ID, myPeerId)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            isBackgroundServiceRunning = true
            btnToggleBackground.text = "Ожидание звонков в фоне: ВКЛ"
            Toast.makeText(this, "Уведомления о звонках включены", Toast.LENGTH_SHORT).show()
        } else {
            val serviceIntent = Intent(this, CallListenerService::class.java).apply {
                action = CallListenerService.ACTION_STOP
            }
            startService(serviceIntent)
            isBackgroundServiceRunning = false
            btnToggleBackground.text = "Включить ожидание звонков в фоне"
        }
    }

    private fun startForegroundRingListener() {
        val roomCode = etRoomCode.text.toString().trim().ifEmpty { "semya_main" }
        ringWatcherRef = FirebaseDatabase.getInstance().getReference("rooms").child(roomCode).child("ring")
        ringWatcherListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val active = snapshot.child("active").getValue(Boolean::class.java) ?: false
                val callerId = snapshot.child("callerId").getValue(String::class.java) ?: ""
                val callerName = snapshot.child("callerName").getValue(String::class.java) ?: "Семья"
                val isVideo = snapshot.child("isVideo").getValue(Boolean::class.java) ?: true
                val timestamp = snapshot.child("timestamp").getValue(Long::class.java) ?: 0L

                val isFresh = (System.currentTimeMillis() - timestamp) < 45_000L

                if (active && isFresh && callerId.isNotEmpty() && callerId != myPeerId && !isInCall) {
                    showIncomingCallAlert(callerName, isVideo)
                } else if (!active) {
                    stopIncomingCallAlert()
                }
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        ringWatcherRef?.addValueEventListener(ringWatcherListener!!)
    }

    private fun showIncomingCallAlert(callerName: String, isVideo: Boolean) {
        pendingIncomingIsVideo = isVideo
        val typeText = if (isVideo) "Видеозвонок" else "Аудиозвонок"
        tvIncomingCaller.text = "$typeText от: $callerName"
        incomingCallBanner.visibility = View.VISIBLE

        try {
            if (incomingRingtone == null) {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                incomingRingtone = RingtoneManager.getRingtone(applicationContext, uri)
            }
            if (incomingRingtone?.isPlaying == false) {
                incomingRingtone?.play()
            }
        } catch (_: Exception) {}
    }

    private fun stopIncomingCallAlert() {
        incomingCallBanner.visibility = View.GONE
        try {
            if (incomingRingtone?.isPlaying == true) {
                incomingRingtone?.stop()
            }
        } catch (_: Exception) {}

        if (isBackgroundServiceRunning) {
            val stopRingIntent = Intent(this, CallListenerService::class.java).apply {
                action = CallListenerService.ACTION_STOP_RING
            }
            startService(stopRingIntent)
        }
    }

    private fun startDialTone() {
        if (!isDialTonePlaying) {
            isDialTonePlaying = true
            ringHandler.post(dialToneRunnable)
        }
    }

    private fun stopDialTone() {
        isDialTonePlaying = false
        ringHandler.removeCallbacks(dialToneRunnable)
    }

    private fun initWebRTC() {
        eglBase = EglBase.create()

        localVideoView.init(eglBase.eglBaseContext, null)
        localVideoView.setMirror(true)
        remoteViews.forEach { it.init(eglBase.eglBaseContext, null) }

        val options = PeerConnectionFactory.InitializationOptions.builder(this)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    private fun startLocalMedia() {
        val audioSource = peerConnectionFactory.createAudioSource(MediaConstraints())
        localAudioTrack = peerConnectionFactory.createAudioTrack("ARDAMSa0", audioSource)

        if (isVideoEnabled) {
            videoCapturer = createCameraCapturer()
            val surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
            val videoSource = peerConnectionFactory.createVideoSource(videoCapturer!!.isScreencast)
            videoCapturer?.initialize(surfaceTextureHelper, this, videoSource.capturerObserver)
            videoCapturer?.startCapture(640, 480, 24)

            localVideoTrack = peerConnectionFactory.createVideoTrack("ARDAMSv0", videoSource)
            localVideoTrack?.addSink(localVideoView)
        }
    }

    private fun createCameraCapturer(): VideoCapturer? {
        val enumerator = Camera2Enumerator(this)
        for (deviceName in enumerator.deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                return enumerator.createCapturer(deviceName, null)
            }
        }
        return enumerator.deviceNames.firstOrNull()?.let { enumerator.createCapturer(it, null) }
    }

    private fun joinFamilyRoom(sendRingSignal: Boolean) {
        val roomCode = etRoomCode.text.toString().trim().ifEmpty { "semya_main" }
        val userName = etUserName.text.toString().trim().ifEmpty { "Участник-$myPeerId" }

        isInCall = true
        stopIncomingCallAlert()
        startLocalMedia()

        btnJoinVideo.isEnabled = false
        btnJoinAudio.isEnabled = false
        btnLeave.visibility = View.VISIBLE
        tvStatus.text = "Вызов в комнату: $roomCode ($userName)..."

        val db = FirebaseDatabase.getInstance()
        roomRef = db.getReference("rooms").child(roomCode)

        // Отправляем сигнал вызова всем остальным участникам комнаты
        if (sendRingSignal) {
            val ringData = mapOf(
                "active" to true,
                "callerId" to myPeerId,
                "callerName" to userName,
                "isVideo" to isVideoEnabled,
                "timestamp" to ServerValue.TIMESTAMP
            )
            roomRef!!.child("ring").setValue(ringData)
            roomRef!!.child("ring").onDisconnect().removeValue()
            startDialTone()
        } else {
            roomRef!!.child("ring").child("active").setValue(false)
        }

        val myParticipantRef = roomRef!!.child("participants").child(myPeerId)
        myParticipantRef.setValue(mapOf("name" to userName, "online" to true))
        myParticipantRef.onDisconnect().removeValue()

        roomRef!!.child("participants").addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, prevChildKey: String?) {
                val remotePeerId = snapshot.key ?: return
                if (remotePeerId == myPeerId) return

                stopDialTone()
                roomRef?.child("ring")?.child("active")?.setValue(false)
                tvStatus.text = "На связи в комнате: $roomCode"

                if (myPeerId < remotePeerId) {
                    createOfferForPeer(remotePeerId)
                }
            }

            override fun onChildRemoved(snapshot: DataSnapshot) {
                val remotePeerId = snapshot.key ?: return
                closePeerConnection(remotePeerId)
            }

            override fun onChildChanged(snapshot: DataSnapshot, prevChildKey: String?) {}
            override fun onChildMoved(snapshot: DataSnapshot, prevChildKey: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })

        roomRef!!.child("signals").child(myPeerId).addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, prevChildKey: String?) {
                val senderId = snapshot.child("from").getValue(String::class.java) ?: return
                val type = snapshot.child("type").getValue(String::class.java) ?: return

                when (type) {
                    "offer" -> {
                        val sdp = snapshot.child("sdp").getValue(String::class.java) ?: return
                        handleRemoteOffer(senderId, sdp)
                    }
                    "answer" -> {
                        val sdp = snapshot.child("sdp").getValue(String::class.java) ?: return
                        peerConnections[senderId]?.setRemoteDescription(
                            SimpleSdpObserver(),
                            SessionDescription(SessionDescription.Type.ANSWER, sdp)
                        )
                    }
                    "ice" -> {
                        val sdpMid = snapshot.child("sdpMid").getValue(String::class.java) ?: return
                        val sdpMLineIndex = snapshot.child("sdpMLineIndex").getValue(Int::class.java) ?: return
                        val candidate = snapshot.child("candidate").getValue(String::class.java) ?: return
                        peerConnections[senderId]?.addIceCandidate(
                            IceCandidate(sdpMid, sdpMLineIndex, candidate)
                        )
                    }
                }
                snapshot.ref.removeValue()
            }

            override fun onChildChanged(snapshot: DataSnapshot, prevChildKey: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, prevChildKey: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun getOrCreatePeerConnection(remotePeerId: String): PeerConnection {
        peerConnections[remotePeerId]?.let { return it }

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)
        val pc = peerConnectionFactory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                sendSignal(remotePeerId, mapOf(
                    "from" to myPeerId,
                    "type" to "ice",
                    "sdpMid" to candidate.sdpMid,
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                ))
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack) {
                    runOnUiThread {
                        val view = assignedViews.getOrPut(remotePeerId) {
                            remoteViews.firstOrNull { it !in assignedViews.values } ?: remoteViews.first()
                        }
                        track.addSink(view)
                    }
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        })!!

        localAudioTrack?.let { pc.addTrack(it, listOf("ARDAMS")) }
        localVideoTrack?.let { pc.addTrack(it, listOf("ARDAMS")) }

        peerConnections[remotePeerId] = pc
        return pc
    }

    private fun createOfferForPeer(remotePeerId: String) {
        val pc = getOrCreatePeerConnection(remotePeerId)
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(SimpleSdpObserver(), desc)
                sendSignal(remotePeerId, mapOf(
                    "from" to myPeerId,
                    "type" to "offer",
                    "sdp" to desc.description
                ))
            }
        }, MediaConstraints())
    }

    private fun handleRemoteOffer(remotePeerId: String, sdp: String) {
        val pc = getOrCreatePeerConnection(remotePeerId)
        pc.setRemoteDescription(SimpleSdpObserver(), SessionDescription(SessionDescription.Type.OFFER, sdp))
        pc.createAnswer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(SimpleSdpObserver(), desc)
                sendSignal(remotePeerId, mapOf(
                    "from" to myPeerId,
                    "type" to "answer",
                    "sdp" to desc.description
                ))
            }
        }, MediaConstraints())
    }

    private fun sendSignal(targetPeerId: String, payload: Map<String, Any>) {
        roomRef?.child("signals")?.child(targetPeerId)?.push()?.setValue(payload)
    }

    private fun closePeerConnection(remotePeerId: String) {
        peerConnections.remove(remotePeerId)?.close()
        assignedViews.remove(remotePeerId)
    }

    private fun leaveFamilyRoom() {
        isInCall = false
        stopDialTone()
        stopIncomingCallAlert()

        roomRef?.child("ring")?.child("active")?.setValue(false)
        roomRef?.child("participants")?.child(myPeerId)?.removeValue()
        peerConnections.values.forEach { it.close() }
        peerConnections.clear()
        assignedViews.clear()

        videoCapturer?.stopCapture()
        videoCapturer?.dispose()
        videoCapturer = null

        localVideoTrack?.removeSink(localVideoView)
        localVideoTrack = null
        localAudioTrack = null

        btnJoinVideo.isEnabled = true
        btnJoinAudio.isEnabled = true
        btnLeave.visibility = View.GONE
        tvStatus.text = "Статус: Звонок завершён"
    }

    override fun onDestroy() {
        leaveFamilyRoom()
        ringWatcherListener?.let { ringWatcherRef?.removeEventListener(it) }
        toneGenerator?.release()
        localVideoView.release()
        remoteViews.forEach { it.release() }
        super.onDestroy()
    }

    open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
