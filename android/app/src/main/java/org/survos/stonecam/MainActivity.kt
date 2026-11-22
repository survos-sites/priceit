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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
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

    private fun hasPermissions() = required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        gps = GpsTracker(this)
        pose = PoseTracker(this)
        pairedUser.value = if (prefs.paired) prefs.user else null
        handlePairing(intent)

        setContent {
            var granted by remember { mutableStateOf(hasPermissions()) }
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                granted = hasPermissions()
                if (granted) startTrackers()
            }
            LaunchedEffect(Unit) { if (!granted) launcher.launch(required) }

            if (granted) CameraScreen()
            else Box(Modifier.fillMaxSize().background(Bg).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Stone Camera needs the camera and precise location.", color = Ink, fontSize = 18.sp)
                    TextButton(onClick = { launcher.launch(required) }) { Text("Grant permissions", color = Leaf) }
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
        UploadWorker.enqueue(this)
    }

    override fun onPause() {
        super.onPause()
        if (trackersRunning) { gps.stop(); pose.stop(); trackersRunning = false }
    }

    private fun startTrackers() {
        if (trackersRunning) return
        gps.start(); pose.start(); trackersRunning = true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) shutter?.invoke()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** stonecam://pair?server=https://…&token=sc1.…&user=… from /stones/pair */
    private fun handlePairing(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "stonecam" || data.host != "pair") return
        val server = data.getQueryParameter("server")
        val token = data.getQueryParameter("token")
        if (server.isNullOrBlank() || token.isNullOrBlank() || !server.startsWith("https://")) {
            Toast.makeText(this, "Pairing link is incomplete.", Toast.LENGTH_LONG).show(); return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { UploadWorker.whoAmI(server, token) } }
            result.onSuccess { user ->
                prefs.server = server; prefs.token = token; prefs.user = user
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
        val counts by CaptureQueue.counts.collectAsStateWithLifecycle()
        val user by pairedUser
        var newEachShot by remember { mutableStateOf(prefs.newStoneEachShot) }
        var stoneNumber by remember { mutableIntStateOf(prefs.stoneNumber) }
        var photosOfStone by remember { mutableIntStateOf(prefs.photosOfStone) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Ready.") }
        var tick by remember { mutableLongStateOf(0L) }
        val flash = remember { Animatable(0f) }
        val scope = rememberCoroutineScope()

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

        val capture: () -> Unit = capture@{
            if (busy) return@capture
            val gpsJson = gps.snapshotJson()
            val fix = gps.state.value.fix
            if (gpsJson == null || fix == null) {
                status = "No photo: waiting for a fresh GPS fix."
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                return@capture
            }
            busy = true
            // Freeze grouping at the shutter, before the asynchronous save.
            val newStone = newEachShot || prefs.stoneId == null
            val stoneId = if (newStone) UUID.randomUUID().toString() else prefs.stoneId!!
            val number = if (newStone) prefs.stoneNumber + 1 else prefs.stoneNumber
            val captureId = UUID.randomUUID().toString()
            val capturedAt = Instant.now().toString()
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
                        .put("cemeteryId", "")
                        .put("cemeteryName", "")
                        .put("capturedAt", capturedAt)
                        .put("gps", gpsJson)
                        .put("pose", poseJson.put("app", "stonecam-android/" + BuildConfigLite.VERSION))
                    CaptureQueue.add(this@MainActivity, captureId, uri.toString(), metadata)
                    prefs.stoneId = stoneId; prefs.stoneNumber = number
                    prefs.photosOfStone = if (newStone) 1 else prefs.photosOfStone + 1
                    stoneNumber = number; photosOfStone = prefs.photosOfStone
                    status = "Saved · stone #$number · ±${"%.1f".format(gpsJson.getDouble("accuracy"))} m"
                    busy = false
                    UploadWorker.enqueue(this@MainActivity)
                }
                override fun onError(e: ImageCaptureException) {
                    status = "Photo NOT saved: ${e.message}"
                    busy = false
                }
            })
        }
        DisposableEffect(Unit) { shutter = capture; onDispose { shutter = null } }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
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
                            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                        }, ContextCompat.getMainExecutor(ctx))
                    }
                },
            )
            Box(Modifier.fillMaxSize().alpha(flash.value).background(Color.White))

            // Top: GPS, pairing, queue
            Column(Modifier.fillMaxWidth().background(Panel).statusBarsPadding().padding(12.dp)) {
                tick.let { } // recompose with the ticker
                GpsPill(gpsState)
                Spacer(Modifier.height(6.dp))
                val queue = buildString {
                    append("${counts.uploaded} uploaded · ${counts.waiting} waiting")
                    if (counts.failed > 0) append(" · ${counts.failed} rejected")
                }
                Text(queue, color = Ink, fontSize = 14.sp)
                if (counts.waiting > 0 && counts.lastError != null) Text(counts.lastError!!, color = Fair, fontSize = 12.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (user != null) "Signed in: $user" else "Not paired. Photos are kept; open /stones/pair on this phone.",
                        color = if (user != null) Muted else Fair, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    if (counts.failed > 0) TextButton(onClick = { CaptureQueue.resetRejected(this@MainActivity); UploadWorker.enqueue(this@MainActivity) }) {
                        Text("Retry rejected", color = Leaf, fontSize = 12.sp)
                    }
                }
            }

            // Bottom: grouping + shutter
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Panel).navigationBarsPadding().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(status, color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = newEachShot,
                                onCheckedChange = { newEachShot = it; prefs.newStoneEachShot = it },
                                colors = SwitchDefaults.colors(checkedTrackColor = Leaf, checkedThumbColor = Bg),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(if (newEachShot) "New stone\neach shot" else "Same stone", color = Ink, fontSize = 13.sp)
                        }
                        Text(
                            if (stoneNumber == 0) "No stones yet" else "Stone #$stoneNumber · $photosOfStone photo${if (photosOfStone == 1) "" else "s"}",
                            color = Muted, fontSize = 12.sp,
                        )
                    }
                    val ready = gpsState.isFresh() && !busy
                    Box(
                        Modifier.size(84.dp).clip(CircleShape)
                            .background(if (ready) Leaf else Leaf.copy(alpha = 0.35f))
                            .border(4.dp, Color(0xFF607950), CircleShape)
                            .clickable { capture() },
                        contentAlignment = Alignment.Center,
                    ) { Text(if (busy) "…" else "SHOOT", color = Bg, fontWeight = FontWeight.Bold) }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        if (!newEachShot) TextButton(onClick = { prefs.stoneId = null; status = "Next shot starts a new stone." }) {
                            Text("Next stone →", color = Leaf)
                        }
                    }
                }
            }
        }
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
                Text("${s.satellitesUsed}/${s.satellitesVisible} sats · ${"%.1f".format((age ?: 0) / 1000.0)}s",
                    color = Muted, fontSize = 13.sp)
            }
        }
    }
}

private object BuildConfigLite { const val VERSION = "0.1" }

