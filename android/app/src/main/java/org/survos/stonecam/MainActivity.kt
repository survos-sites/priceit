package org.survos.stonecam

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.camera.core.ImageAnalysis
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private val Bg = Color(0xFF101914)
private val Panel = Color(0xE6101914)
private val Leaf = Color(0xFFD7F2B4)
private val Ink = Color(0xFFEEF3E9)
private val Muted = Color(0xFFB6C9AA)
private val Good = Color(0xFF7BD88F)
private val Fair = Color(0xFFF2C14E)
private val Bad = Color(0xFFF06B5B)

class MainActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var gps: GpsTracker
    private lateinit var pose: PoseTracker
    private lateinit var externalGnss: ExternalGnss
    private lateinit var readyDetector: ReadyDetector
    private lateinit var sounds: Sounds
    private var trackersRunning = false

    /** Set by the camera screen; the volume keys fire it too (easier with gloves). */
    private var shutter: (() -> Unit)? = null
    private val pairedUser = mutableStateOf<String?>(null)

    private val required = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }.toTypedArray()

    /** Asked for alongside [required] but never blocks the camera: only the external receiver needs it. */
    private val optional = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    private fun hasPermissions() = required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        gps = GpsTracker(this)
        pose = PoseTracker(this)
        readyDetector = ReadyDetector(this)
        sounds = Sounds(prefs.beepVolume)
        externalGnss = ExternalGnss(this, gps, prefs) { connected -> runOnUiThread { linkAlert(connected) } }
        pairedUser.value = if (prefs.paired) prefs.user else null
        handlePairing(intent)

        setContent {
            var granted by remember { mutableStateOf(hasPermissions()) }
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                granted = hasPermissions()
                if (granted) startTrackers()
            }
            LaunchedEffect(Unit) { if (!granted) launcher.launch(required + optional) }

            if (granted) CameraScreen()
            else Box(Modifier.fillMaxSize().background(Bg).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Stone Camera needs the camera and precise location.", color = Ink, fontSize = 18.sp)
                    TextButton(onClick = { launcher.launch(required + optional) }) { Text("Grant permissions", color = Leaf) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairing(intent)
    }

    override fun onResume() {
        super.onResume()
        if (hasPermissions()) startTrackers()
        CaptureQueue.refresh(this)
        UploadWorker.enqueue(this, now = true)
    }

    override fun onPause() {
        super.onPause()
        if (trackersRunning) { gps.stop(); pose.stop(); externalGnss.stop(); readyDetector.stop(); trackersRunning = false }
    }

    /** Loud warning + vibration when the GNSS receiver drops; a short chirp when it is back. */
    private fun linkAlert(connected: Boolean) {
        runCatching {
            val tone = android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100)
            tone.startTone(if (connected) android.media.ToneGenerator.TONE_PROP_ACK else android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, if (connected) 300 else 1200)
            window.decorView.postDelayed({ tone.release() }, 1500)
        }
        if (!connected) runCatching {
            getSystemService(android.os.Vibrator::class.java)?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 400), -1))
        }
        Toast.makeText(this, if (connected) "GNSS receiver connected" else "GNSS receiver DISCONNECTED — using phone GPS", Toast.LENGTH_LONG).show()
    }

    /** Small preview of a saved photo for the last-shot thumbnail; null if it is gone. */
    private fun thumbnail(uri: String): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
        contentResolver.loadThumbnail(android.net.Uri.parse(uri), android.util.Size(192, 192), null).asImageBitmap()
    }.getOrNull()

    private fun startTrackers() {
        if (trackersRunning) return
        gps.start(); pose.start(); externalGnss.start(); readyDetector.start(); trackersRunning = true
    }

    private var lastShutterKeyAt = 0L

    /**
     * Bluetooth camera remotes send different keys: most send volume up/down, others the
     * camera key, Enter, D-pad centre or a media play/pause/headset key. Catch them all before
     * Compose or the system (volume, media apps) does, fire once per press, and debounce,
     * since some remotes send two keycodes, or both down and up, for one press.
     * Dialogs have their own windows, so typing Enter in a text field never reaches this.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in SHUTTER_KEYS) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                android.util.Log.i("StoneCamKeys", "shutter key ${KeyEvent.keyCodeToString(event.keyCode)}")
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastShutterKeyAt > 300) { lastShutterKeyAt = now; shutter?.invoke() }
            }
            return true // swallow down and up: no volume change, no media app
        }
        if (event.action == KeyEvent.ACTION_DOWN) android.util.Log.i("StoneCamKeys", "other key ${KeyEvent.keyCodeToString(event.keyCode)}")
        return super.dispatchKeyEvent(event)
    }

    /** stonecam://pair?server=https://…&api=/api/…&token=…&user=… from /capture/pair (ScanStation) or /stones/pair (priceit) */
    private fun handlePairing(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "stonecam" || data.host != "pair") return
        val server = data.getQueryParameter("server")
        val token = data.getQueryParameter("token")
        val api = data.getQueryParameter("api")?.takeIf { it.matches(Regex("^/[A-Za-z0-9/_-]{1,64}$")) } ?: "/api/stones"
        if (server.isNullOrBlank() || token.isNullOrBlank() || !server.startsWith("https://")) {
            Toast.makeText(this, "Pairing link is incomplete.", Toast.LENGTH_LONG).show(); return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { UploadWorker.whoAmI(server, api, token) } }
            result.onSuccess { user ->
                prefs.server = server; prefs.api = api; prefs.token = token; prefs.user = user
                pairedUser.value = user
                Toast.makeText(this@MainActivity, "Paired as $user", Toast.LENGTH_LONG).show()
                UploadWorker.enqueue(this@MainActivity)
            }.onFailure {
                Toast.makeText(this@MainActivity, "Pairing failed: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Composable
    private fun CameraScreen() {
        val lifecycleOwner = LocalLifecycleOwner.current
        val view = LocalView.current
        val gpsState by gps.state.collectAsStateWithLifecycle()
        val readyState by readyDetector.state.collectAsStateWithLifecycle()
        var autoOn by remember { mutableStateOf(prefs.autoCapture) }
        var volume by remember { mutableIntStateOf(prefs.beepVolume) }
        var holdProgress by remember { mutableStateOf(0f) }
        var armed by remember { mutableStateOf(true) }
        val counts by CaptureQueue.counts.collectAsStateWithLifecycle()
        val user by pairedUser
        var showSettings by remember { mutableStateOf(false) }
        var showCemeteries by remember { mutableStateOf(false) }
        var showSheet by remember { mutableStateOf(false) }
        var lastThumb by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
        LaunchedEffect(Unit) {
            lastThumb = withContext(Dispatchers.IO) {
                CaptureQueue.all(this@MainActivity).maxByOrNull { it.second.getJSONObject("metadata").optString("capturedAt") }
                    ?.let { thumbnail(it.second.getString("uri")) }
            }
        }
        var cemetery by remember {
            mutableStateOf(KnownCemeteries.firstOrNull { it.name == prefs.cemeteryName } ?: Cemetery(prefs.cemeteryName, prefs.cemeteryId))
        }
        var stoneNumber by remember { mutableIntStateOf(prefs.stoneNumber) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Ready.") }
        var tick by remember { mutableLongStateOf(0L) }
        val flash = remember { Animatable(0f) }
        val scope = rememberCoroutineScope()

        // Nearest known cemetery wins over a stale choice: switch when we are within
        // NEARBY_METERS of one and the current choice is elsewhere, or was a by-hand pick
        // (e.g. a typed "test") made more than 30 minutes ago.
        val fixForCemetery = gpsState.fix
        LaunchedEffect(fixForCemetery?.latitude?.let { (it * 1000).toInt() }, fixForCemetery?.longitude?.let { (it * 1000).toInt() }) {
            val fix = fixForCemetery ?: return@LaunchedEffect
            val near = nearestCemetery(fix) ?: return@LaunchedEffect
            if (near.name == cemetery.name) return@LaunchedEffect
            val currentDistance = cemetery.metersFrom(fix)
            val stale = if (currentDistance != null) currentDistance > NEARBY_METERS
                else cemetery.name.isBlank() || System.currentTimeMillis() - prefs.cemeteryPickedAt > 30 * 60_000L
            if (stale) {
                cemetery = near
                prefs.cemeteryName = near.name; prefs.cemeteryId = near.id
                status = "Cemetery set to ${near.name} (nearby)"
            }
        }

        // Re-evaluate fix age every 500 ms even when no new fix arrives.
        LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(500); tick++ } }

        val imageCapture = remember {
            ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(95)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                ).build()
        }
        val analysis = remember {
            ImageAnalysis.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build().also { it.setAnalyzer(java.util.concurrent.Executors.newSingleThreadExecutor(), readyDetector) }
        }
        // Saved photos come out upright however the phone is held: rotation comes from gravity,
        // not the portrait-locked display. Upside down on a monopod = ROTATION_180.
        LaunchedEffect(readyState.rotation) { imageCapture.targetRotation = readyState.rotation }

        val capture: (String) -> Unit = capture@{ trigger ->
            if (busy) return@capture
            val gpsJson = gps.snapshotJson()
            val fix = gps.state.value.fix
            if (gpsJson == null || fix == null) {
                status = "No photo: waiting for a fresh GPS fix."
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                sounds.failed()
                return@capture
            }
            busy = true
            // Freeze grouping at the shutter, before the asynchronous save.
            // One provisional stone per photo. Which photos show the same stone is decided
            // later on the server (Jev), not by the photographer in the field.
            val stoneId = UUID.randomUUID().toString()
            val number = prefs.stoneNumber + 1
            val captureId = UUID.randomUUID().toString()
            val capturedAt = Instant.now().toString()
            val shotCemetery = cemetery // frozen at the shutter
            val size = imageCapture.resolutionInfo?.resolution
            val poseJson = pose.snapshotJson(size?.width ?: 0, size?.height ?: 0)

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "stone_${"%04d".format(number)}_${captureId.take(8)}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/StoneCam")
            }
            val output = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                .setMetadata(ImageCapture.Metadata().apply { location = fix }) // GPS into EXIF too
                .build()
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (trigger == "auto") sounds.autoShot() else sounds.manualShot()
            poseJson.put("trigger", trigger).put("deviceRotationDegrees", when (readyState.rotation) {
                android.view.Surface.ROTATION_90 -> 90; android.view.Surface.ROTATION_180 -> 180; android.view.Surface.ROTATION_270 -> 270; else -> 0 })
                .put("sharpness", readyState.sharpness.toDouble()).put("motionRadPerSec", readyState.motion.toDouble())
            scope.launch { flash.snapTo(0.7f); flash.animateTo(0f, tween(250)) }

            imageCapture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    val uri = result.savedUri
                    if (uri == null) { status = "Photo NOT saved (no file). Try again."; busy = false; return }
                    val metadata = JSONObject()
                        .put("captureId", captureId)
                        .put("batchId", prefs.batchId(LocalDate.now().toString()))
                        .put("stoneId", stoneId)
                        .put("stoneNumber", number)
                        .put("cemeteryId", shotCemetery.id)
                        .put("cemeteryName", shotCemetery.name)
                        .put("capturedAt", capturedAt)
                        .put("gps", gpsJson)
                        .put("pose", poseJson.put("app", "stonecam-android/" + BuildConfigLite.VERSION))
                    CaptureQueue.add(this@MainActivity, captureId, uri.toString(), metadata)
                    prefs.stoneNumber = number
                    stoneNumber = number
                    status = "Saved · stone #$number · ±${"%.1f".format(gpsJson.getDouble("accuracy"))} m"
                    sounds.saved()
                    busy = false
                    UploadWorker.enqueue(this@MainActivity)
                    scope.launch { lastThumb = withContext(Dispatchers.IO) { thumbnail(uri.toString()) } }
                }
                override fun onError(e: ImageCaptureException) {
                    status = "Photo NOT saved: ${e.message}"
                    sounds.failed()
                    busy = false
                }
            })
        }
        DisposableEffect(Unit) { shutter = { capture("remote") }; onDispose { shutter = null } }

        // Hands-free loop (20 Hz). Silent while moving; a parking-sensor tick that speeds up as
        // the phone settles; auto capture after 0.5 s of still + sharp + exposed + fresh GPS.
        // After a shot it re-arms only once the phone has moved, so holding on one stone
        // doesn't take duplicates (the remote still shoots any time).
        LaunchedEffect(Unit) {
            var readySince = 0L; var lastTick = 0L; var lastGpsWarn = 0L
            while (true) {
                kotlinx.coroutines.delay(50)
                val r = readyDetector.state.value
                val now = android.os.SystemClock.elapsedRealtime()
                val gpsOk = gps.state.value.isFresh()
                if (!armed && r.motion > ReadyState.REARM_RAD_S) armed = true
                if (autoOn && armed && !busy && gpsOk && r.ready) {
                    if (readySince == 0L) readySince = now
                    holdProgress = ((now - readySince) / 500f).coerceAtMost(1f)
                    if (now - readySince >= 500) { capture("auto"); armed = false; readySince = 0L; holdProgress = 0f }
                } else { readySince = 0L; holdProgress = 0f }
                if (autoOn && armed && !busy && r.motion < ReadyState.SETTLING_RAD_S && !r.ready) {
                    val f = ((r.motion - ReadyState.STILL_RAD_S) / (ReadyState.SETTLING_RAD_S - ReadyState.STILL_RAD_S)).coerceIn(0f, 1f)
                    val interval = 150 + (f * 550).toLong()
                    if (now - lastTick > interval) { sounds.tick(); lastTick = now }
                }
                if (!gpsOk && now - lastGpsWarn > 10_000) { sounds.gpsLost(); lastGpsWarn = now }
            }
        }

        // Transient status line: shown for a few seconds after each change, then fades.
        var statusVisible by remember { mutableStateOf(false) }
        LaunchedEffect(status) { statusVisible = true; kotlinx.coroutines.delay(3500); statusVisible = false }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // FIT_CENTER shows exactly the 4:3 frame that is saved. On a tall phone that leaves
            // black bands above and below; every control lives in those bands, never on the photo.
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PreviewView(ctx).also { previewView ->
                        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
                        val providerFuture = ProcessCameraProvider.getInstance(ctx)
                        providerFuture.addListener({
                            val provider = providerFuture.get()
                            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                            provider.unbindAll()
                            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis)
                        }, ContextCompat.getMainExecutor(ctx))
                    }
                },
            )
            Box(Modifier.fillMaxSize().alpha(flash.value).background(Color.White))

            // Ready ring in the middle of the photo: grey moving, amber settling, green ready;
            // the arc fills during the 0.5 s hold before an auto capture.
            if (autoOn) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val ringColor = when {
                    !armed -> Color(0x66FFFFFF)
                    readyState.ready && gpsState.isFresh() -> Good
                    readyState.motion < ReadyState.SETTLING_RAD_S -> Fair
                    else -> Color(0x66FFFFFF)
                }
                androidx.compose.foundation.Canvas(Modifier.size(110.dp)) {
                    val stroke = 4.dp.toPx()
                    drawCircle(ringColor, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                    if (holdProgress > 0f) drawArc(Good, -90f, 360f * holdProgress, false,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(stroke * 2.5f))
                }
            }

            // When the phone is upside down (monopod), turn the controls round so they read
            // the right way up for anyone who does look. The preview itself is already right.
            Box(Modifier.fillMaxSize().graphicsLayer { rotationZ = if (readyState.rotation == android.view.Surface.ROTATION_180) 180f else 0f }) {
            // Top band: compact chips. Problems get their own line; a healthy screen stays quiet.
            Column(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp)) {
                tick.let { } // recompose with the ticker so fix age stays current
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GpsChip(gpsState)
                    Chip(
                        if (cemetery.name.isBlank()) "Cemetery?" else cemetery.name.removeSuffix(" Cemetery"),
                        warn = cemetery.name.isBlank(), modifier = Modifier.weight(1f, fill = false),
                    ) { showCemeteries = true }
                    val upload = when {
                        user == null -> "Not paired"
                        counts.waiting > 0 -> "↑ ${counts.waiting}"
                        else -> "✓ ${counts.uploaded}"
                    }
                    Chip(upload, warn = user == null || counts.failed > 0 || (counts.waiting > 0 && counts.lastError != null)) { showSheet = true }
                }
                val warning = when {
                    !gpsState.providerEnabled -> "Location is off"
                    // Only once the receiver has delivered fixes: a never-working one stays quiet here.
                    gpsState.externalStatus != null && gpsState.external != null && gpsState.source != "external" -> gpsState.externalStatus
                    counts.failed > 0 -> "${counts.failed} photo(s) rejected by the server: open the panel to retry"
                    counts.waiting > 0 && counts.lastError != null -> "Upload: ${counts.lastError}"
                    else -> null
                }
                if (warning != null) Text(warning, color = Fair, fontSize = 12.sp, maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 3.dp))
            }

            // Bottom band: last shot · shutter · counter. Swipe up (or tap ⌃) for everything else.
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                    .pointerInput(Unit) { detectVerticalDragGestures { _, drag -> if (drag < -12) showSheet = true } }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                androidx.compose.animation.AnimatedVisibility(statusVisible) {
                    Text(status, color = Ink, fontSize = 13.sp,
                        modifier = Modifier.padding(bottom = 8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 4.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        val thumb = lastThumb
                        Box(
                            Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF243328))
                                .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(10.dp)).clickable { showSheet = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (thumb != null) androidx.compose.foundation.Image(thumb, "Last photo", Modifier.fillMaxSize(),
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        }
                    }
                    val ready = gpsState.isFresh() && !busy
                    Box(
                        Modifier.size(76.dp).clip(CircleShape)
                            .background(if (ready) Leaf else Leaf.copy(alpha = 0.35f))
                            .border(4.dp, Color(0xFF607950), CircleShape)
                            .clickable { capture("button") },
                        contentAlignment = Alignment.Center,
                    ) { if (busy) Text("…", color = Bg, fontWeight = FontWeight.Bold) }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        Column(horizontalAlignment = Alignment.End) {
                            Text(if (stoneNumber == 0) "—" else "#$stoneNumber", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("⌃ more", color = Muted, fontSize = 12.sp, modifier = Modifier.clickable { showSheet = true })
                        }
                    }
                }
            }

            } // end of rotatable controls

            if (showSheet) MoreSheet(cemetery, counts, user, gpsState, autoOn, volume,
                onAuto = { autoOn = it; prefs.autoCapture = it },
                onVolume = { volume = it; prefs.beepVolume = it; sounds.setVolume(it) },
                onTestBeep = { sounds.autoShot() },
                onDismiss = { showSheet = false },
                onCemetery = { showSheet = false; showCemeteries = true },
                onServer = { showSheet = false; showSettings = true })
            if (showSettings) ServerDialog(onDismiss = { showSettings = false })
            if (showCemeteries) CemeteryDialog(current = cemetery, onDismiss = { showCemeteries = false }) { chosen ->
                cemetery = chosen
                prefs.cemeteryName = chosen.name; prefs.cemeteryId = chosen.id
                prefs.cemeteryPickedAt = System.currentTimeMillis()
                status = if (chosen.name.isBlank()) "No cemetery set." else "Cemetery: ${chosen.name}"
                showCemeteries = false
            }
        }
    }

    /** Small translucent pill for the top band. */
    @Composable
    private fun Chip(text: String, warn: Boolean = false, modifier: Modifier = Modifier, dot: Color? = null, onClick: (() -> Unit)? = null) {
        Row(
            modifier.clip(RoundedCornerShape(16.dp)).background(if (warn) Color(0xCC5A4510) else Color(0x99000000))
                .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dot != null) { Box(Modifier.size(9.dp).clip(CircleShape).background(dot)); Spacer(Modifier.width(6.dp)) }
            Text(text, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }

    @Composable
    private fun GpsChip(s: GpsState) {
        val acc = s.fix?.accuracy
        val (color, label) = when {
            !s.providerEnabled -> Bad to "GPS off"
            s.fix == null -> Bad to "GPS…"
            !s.isFresh() -> Bad to "GPS stale"
            acc!! <= 5f -> Good to "±${"%.1f".format(acc)} m"
            acc <= 15f -> Fair to "±${"%.0f".format(acc)} m"
            else -> Bad to "±${"%.0f".format(acc)} m"
        }
        val src = if (s.source == "external") " · P-7" else ""
        Chip(label + src, dot = color)
    }

    /** Everything that is not needed shot-to-shot: cemetery, uploads, server, receiver, GPS detail. */
    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Composable
    private fun MoreSheet(cemetery: Cemetery, counts: QueueCounts, user: String?, s: GpsState, autoOn: Boolean, volume: Int,
                          onAuto: (Boolean) -> Unit, onVolume: (Int) -> Unit, onTestBeep: () -> Unit,
                          onDismiss: () -> Unit, onCemetery: () -> Unit, onServer: () -> Unit) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color(0xFF16211A)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hands-free", color = Muted, fontSize = 12.sp)
                        Text(if (autoOn) "Shoots by itself when held still and sharp" else "Off: shutter, remote or volume key only", color = Ink, fontSize = 15.sp)
                    }
                    androidx.compose.material3.Switch(checked = autoOn, onCheckedChange = onAuto)
                }
                Column {
                    Text("Beep volume $volume%", color = Muted, fontSize = 12.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Slider(value = volume.toFloat(), onValueChange = { onVolume(it.toInt()) },
                            valueRange = 0f..100f, modifier = Modifier.weight(1f))
                        TextButton(onClick = onTestBeep) { Text("Test", color = Leaf) }
                    }
                }
                SheetRow("Cemetery", cemetery.name.ifBlank { "Not set" }, "Change", onCemetery)
                val uploads = buildString {
                    append("${counts.uploaded} uploaded · ${counts.waiting} waiting")
                    if (counts.failed > 0) append(" · ${counts.failed} rejected")
                    if (counts.waiting > 0 && counts.lastError != null) append("\n${counts.lastError}")
                }
                SheetRow("Uploads", uploads, "Upload now") { UploadWorker.enqueue(this@MainActivity, now = true) }
                if (counts.failed > 0) SheetRow("Rejected", "${counts.failed} photo(s) the server refused", "Retry") {
                    CaptureQueue.resetRejected(this@MainActivity); UploadWorker.enqueue(this@MainActivity, now = true)
                }
                SheetRow("Account", if (user != null) "$user\n${prefs.server}" else "Not paired. Photos are kept until you pair.", "Server", onServer)
                val ext = s.external
                val gpsLine = buildString {
                    append(if (s.source == "external") "Receiver" else "Phone GPS")
                    s.fix?.let { append(" · ±${"%.1f".format(it.accuracy)} m") }
                    if (s.source == "external" && ext != null) append(" · ${ext.qualityLabel} · ${ext.satellites} sats")
                    else append(" · ${s.satellitesUsed}/${s.satellitesVisible} sats")
                    s.externalStatus?.let { append("\nReceiver: $it") }
                }
                SheetRow("GPS", gpsLine, null, null)
            }
        }
    }

    @Composable
    private fun SheetRow(title: String, body: String, action: String?, onAction: (() -> Unit)?) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Muted, fontSize = 12.sp)
                Text(body, color = Ink, fontSize = 15.sp)
            }
            if (action != null && onAction != null) TextButton(onClick = onAction) { Text(action, color = Leaf) }
        }
    }

    /**
     * The upload server is configurable: type its base URL, then "Pair" opens
     * {server}/stones/pair in the browser, whose link hands the token back to the app.
     */
    /** Quick pick: known cemeteries, any typed earlier, or "Other…" to type a new one. */
    @Composable
    private fun CemeteryDialog(current: Cemetery, onDismiss: () -> Unit, onPick: (Cemetery) -> Unit) {
        var typing by remember { mutableStateOf(false) }
        var typed by remember { mutableStateOf("") }
        val options = KnownCemeteries + prefs.customCemeteries.sorted()
            .filter { n -> KnownCemeteries.none { it.name.equals(n, ignoreCase = true) } }.map { Cemetery(it) }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Cemetery") },
            text = {
                Column {
                    options.forEach { c ->
                        Text(
                            (if (c.name == current.name) "● " else "○ ") + c.name,
                            fontSize = 17.sp,
                            modifier = Modifier.fillMaxWidth().clickable { onPick(c) }.padding(vertical = 10.dp),
                        )
                    }
                    if (typing) {
                        OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true, label = { Text("Cemetery name") })
                    } else {
                        Text("Other…", fontSize = 17.sp, color = Color(0xFF4C7A2F),
                            modifier = Modifier.fillMaxWidth().clickable { typing = true }.padding(vertical = 10.dp))
                    }
                }
            },
            confirmButton = {
                if (typing) TextButton(onClick = {
                    val name = typed.trim()
                    if (name.isNotEmpty()) {
                        prefs.customCemeteries = prefs.customCemeteries + name
                        onPick(Cemetery(name))
                    }
                }) { Text("Use") }
            },
            dismissButton = { TextButton(onClick = { onPick(Cemetery("")) }) { Text("Clear") } },
        )
    }

    @Composable
    private fun ServerDialog(onDismiss: () -> Unit) {
        var url by remember { mutableStateOf(prefs.server ?: "https://") }
        var receiver by remember { mutableStateOf(prefs.gnssDevice) }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Upload server") },
            text = {
                Column {
                    OutlinedTextField(value = url, onValueChange = { url = it.trim() }, singleLine = true, label = { Text("Base URL") })
                    Spacer(Modifier.height(8.dp))
                    Text(if (prefs.paired) "Paired as ${prefs.user} on ${prefs.server}" else "Not paired.", fontSize = 12.sp)
                    Text("Changing the server unpairs; queued photos stay and upload after you pair again.", fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(value = receiver, onValueChange = { receiver = it }, singleLine = true,
                        label = { Text("GNSS receiver (Bluetooth name)") }, placeholder = { Text(ExternalGnss.DEFAULT_NAME) })
                    Text("Pair it in Android Bluetooth settings first. Blank = use a paired device whose name contains P-7 or GNSS.", fontSize = 12.sp)
                    TextButton(onClick = {
                        prefs.gnssDevice = receiver.trim(); externalGnss.restart()
                        Toast.makeText(this@MainActivity, "Receiver saved.", Toast.LENGTH_SHORT).show()
                    }) { Text("Save receiver") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val base = url.trimEnd('/')
                    if (!base.startsWith("https://") || base.length <= 8) {
                        Toast.makeText(this@MainActivity, "Enter an https:// URL.", Toast.LENGTH_LONG).show(); return@TextButton
                    }
                    if (base != prefs.server) { prefs.unpair(); prefs.server = base; pairedUser.value = null }
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("$base/stones/pair")))
                    onDismiss()
                }) { Text("Pair in browser") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        )
    }

    @Composable
    private fun GpsPill(s: GpsState) {
        val age = s.ageMs()
        val acc = s.fix?.accuracy
        val (color, label) = when {
            !s.providerEnabled -> Bad to "GPS is off. Turn on Location."
            s.fix == null -> Bad to "Acquiring GPS… ${s.satellitesUsed}/${s.satellitesVisible} sats"
            !s.isFresh() -> Bad to "GPS stale (${(age ?: 0) / 1000}s) · ${s.satellitesUsed}/${s.satellitesVisible} sats"
            acc!! <= 5f -> Good to "±${"%.1f".format(acc)} m"
            acc <= 15f -> Fair to "±${"%.1f".format(acc)} m"
            else -> Bad to "±${"%.0f".format(acc)} m"
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(8.dp))
            Text(label, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (s.fix != null && s.isFresh()) {
                Spacer(Modifier.width(10.dp))
                val ext = s.external
                val detail = if (s.source == "external" && ext != null)
                    "${s.externalStatus ?: "GNSS"} · ${ext.qualityLabel} · ${ext.satellites} sats" + (ext.hdop?.let { " · HDOP ${"%.1f".format(it)}" } ?: "")
                else "Phone · ${s.satellitesUsed}/${s.satellitesVisible} sats"
                Text("$detail · ${"%.1f".format((age ?: 0) / 1000.0)}s", color = Muted, fontSize = 13.sp)
            }
        }
        // Receiver trouble (connecting, not paired, no fix) while the phone's GPS carries on.
        if (s.externalStatus != null && s.source != "external") Text(s.externalStatus, color = Fair, fontSize = 12.sp)
    }
}

private val SHUTTER_KEYS = setOf(
    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
    KeyEvent.KEYCODE_SPACE,
)

private object BuildConfigLite { const val VERSION = "0.1" }

