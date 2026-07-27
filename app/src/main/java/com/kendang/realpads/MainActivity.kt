package com.kendang.realpads

import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Palet warna sama persis dengan versi web (flat, no green)
val BgColor = Color(0xFF111113)
val PanelColor = Color(0xFF3C3C3F)
val PadColor = Color(0xFF4D4D50)
val PadLineColor = Color(0xFF232325)
val PadTextColor = Color(0xFFA9A9AD)
val CtrlPanelColor = Color(0xFF1C1C1E)
val TextDim = Color(0xFF8C8C90)
// Warna aksen (oren) sekarang custom & persist -> lihat ThemeState.kt

// Ukuran teks seragam buat hampir semua label di UI (tombol, angka pad, dsb) biar
// tampilan lebih rapi. Satu-satunya pengecualian: teks posisi/durasi lagu yang
// sedang diputar (tetap dibiarin kecil apa adanya, lihat MusicSidePanel).
val AppTextSize = 12.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Fullscreen immersive: sembunyiin status bar & nav bar biar pad benar-benar full-screen
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        AudioEngine.nativeInit()
        setContent {
            MaterialTheme {
                PadScreen()
            }
        }
    }

    // Lepas jalur audio exclusive begitu app ini gak lagi di depan (mis. user pindah
    // ke app kendang satunya, atau ke app lain apapun) -> supaya app itu bisa dapet
    // jalur exclusive juga, bukan kepaksa jatuh ke mode Shared yang kerasa lebih
    // keras & delay gara-gara app ini masih "nyekek" hardware audio di background.
    override fun onPause() {
        super.onPause()
        AudioEngine.nativePause()
    }

    // Ambil lagi jalur exclusive begitu balik ke depan. Aman dipanggil walau
    // onCreate baru aja jalan (start() di sisi native udah dibikin idempoten),
    // jadi gak bakal buka stream dobel pas pertama kali app dibuka.
    override fun onResume() {
        super.onResume()
        AudioEngine.nativeResume()
    }

    override fun onDestroy() {
        AudioEngine.nativeShutdown()
        super.onDestroy()
    }
}

@Composable
fun PadScreen() {
    var currentPreset by remember { mutableIntStateOf(1) }
    var selectedPad by remember { mutableStateOf<Int?>(null) }
    // State "nyala"-nya pad ditulis LANGSUNG (synchronous, boolean per id) di
    // onPadDown, di baris yang sama dengan trigger suara -> gak lewat LaunchedEffect
    // dulu buat nyalain, karena tiap hop lewat coroutine/efek nambah 1 putaran
    // komposisi sebelum warnanya keupdate, dan itu yang bikin kedipan pad kerasa
    // telat dibanding bunyinya. Yang tetep lewat coroutine cuma bagian MATIIN-nya
    // (nunggu 90ms), karena itu emang harus nunggu.
    val flashingPads = remember { mutableStateMapOf<Int, Boolean>() }
    // Map biasa (bukan Compose state) buat nomor "generasi" tiap pad, dipakai biar
    // kalau pad yang sama dipukul beruntun cepat (roll), delayed-off dari pukulan
    // yang lama gak matiin kedipan dari pukulan yang baru.
    val flashGen = remember { mutableMapOf<Int, Int>() }
    var showColorPicker by remember { mutableStateOf(false) }
    // True kalau strip tombol bawah + panel musik lagi disembunyiin (gestur cubit),
    // biar area pad meluas penuh dan gak ada tombol yang ketutupan jari pas maen.
    var controlsHidden by remember { mutableStateOf(false) }

    var isRecording by remember { mutableStateOf(false) }
    var recordSeconds by remember { mutableIntStateOf(0) }
    var pendingRecordingPcm by remember { mutableStateOf<ShortArray?>(null) }
    // True selagi hasil rekaman lagi di-encode & ditulis ke file (proses ini bisa makan
    // waktu buat rekaman panjang) -> dipakai buat nampilin "MENYIMPAN..." di tombol REC
    // dan nyegah user nge-tap ulang di tengah proses simpan.
    var isSavingRecording by remember { mutableStateOf(false) }

    // Fitur play lagu (musik latar): posisi/duration di-poll dari native tiap 200ms
    // pas lagi play (lihat LaunchedEffect di bawah), bukan dihitung sendiri di
    // Kotlin, biar UI selalu sinkron ke posisi asli yang lagi dibaca audio thread.
    var songLoaded by remember { mutableStateOf(false) }
    var isLoadingMusic by remember { mutableStateOf(false) }
    var isMusicPlaying by remember { mutableStateOf(false) }
    var musicPositionSec by remember { mutableStateOf(0.0) }
    var musicDurationSec by remember { mutableStateOf(0.0) }
    var kendangVolume by remember { mutableFloatStateOf(1f) }
    var musicVolume by remember { mutableFloatStateOf(1f) }

    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    // Sekali pas layar pertama kali muncul: balikin warna tema custom + semua suara
    // yang udah pernah di-set sebelumnya, biar gak ilang walau apk sempet ditutup total.
    LaunchedEffect(Unit) {
        ThemeState.load(context)
        withContext(Dispatchers.IO) {
            PresetStorage.loadAllIntoEngine(context)
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && selectedPad != null) {
            val pad = selectedPad!!
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            val wav = bytes?.let { WavLoader.parse(it) }
            if (wav != null && bytes != null) {
                // simpen dulu ke disk supaya persist, baru load ke engine
                PresetStorage.saveSample(context, currentPreset, pad, bytes)
                AudioEngine.nativeLoadSample(currentPreset, pad, wav.pcm, wav.channels)
            } else {
                Toast.makeText(context, "File WAV gak valid", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            val count = context.contentResolver.openOutputStream(uri)?.use { out ->
                PresetStorage.exportPreset(context, currentPreset, out)
            } ?: 0
            val msg = if (count > 0) "Preset P$currentPreset di-export ($count pad)" else "Preset P$currentPreset masih kosong"
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val count = context.contentResolver.openInputStream(uri)?.use { input ->
                PresetStorage.importPreset(context, currentPreset, input)
            } ?: 0
            val msg = if (count > 0) "Preset P$currentPreset di-load ($count pad)" else "Gak ada pad valid di file ini"
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // Pilih file lagu (mp3/wav/aac/dll) -> decode+resample di IO thread (bisa makan
    // waktu buat file panjang), baru dikirim PCM-nya ke native lewat nativeLoadMusic.
    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            isLoadingMusic = true
            scope.launch {
                // Try/catch tambahan di sini (selain yang udah ada di MusicLoader) sebagai
                // jaring pengaman terakhir: apapun yang meleset pas decode gak boleh sampe
                // nutup paksa apk-nya, paling banter cuma toast gagal load.
                val loaded = try {
                    withContext(Dispatchers.IO) {
                        MusicLoader.decodeAndResample(context, uri)
                    }
                } catch (e: Throwable) {
                    null
                }
                isLoadingMusic = false
                if (loaded != null) {
                    val ok = try {
                        AudioEngine.nativeLoadMusic(loaded.pcm, loaded.channels)
                    } catch (e: Throwable) {
                        false
                    }
                    if (ok) {
                        musicDurationSec = loaded.durationSec
                        musicPositionSec = 0.0
                        isMusicPlaying = false
                        songLoaded = true
                    } else {
                        Toast.makeText(
                            context,
                            "Gagal muat lagu (kemungkinan file terlalu besar/panjang buat memori device ini)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    Toast.makeText(
                        context,
                        "Gagal load lagu (format gak didukung atau file kegedean buat memori device ini)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // Setelah rekaman di-stop, user pilih lokasi simpen lewat SAF -> baru di-encode ke
    // MP3 di background thread dan ditulis ke situ (persis pola exportLauncher di atas).
    val recordSaveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        val pcm = pendingRecordingPcm
        pendingRecordingPcm = null
        if (uri != null && pcm != null && pcm.isNotEmpty()) {
            isSavingRecording = true
            scope.launch {
                val ok = try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            Mp3Encoder.encodeToMp3(pcm, out)
                        }
                    }
                    true
                } catch (e: Throwable) {
                    // Throwable (bukan cuma Exception) sengaja dipakai di sini: rekaman yang
                    // panjang bisa bikin encoder kehabisan memori (OutOfMemoryError adalah
                    // Error, bukan Exception), dan itu sebelumnya nembus ke atas lalu nutup
                    // paksa aplikasi. Sekarang ketangkep juga, jadi paling banter cuma gagal
                    // simpan dengan pesan yang jelas.
                    false
                }
                isSavingRecording = false
                val secs = pcm.size / 2 / 48000
                val msg = if (ok) "Rekaman disimpan (${secs}s)" else "Gagal menyimpan rekaman (memori tidak cukup atau penyimpanan bermasalah)"
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    // Timer buat label tombol record ("0:12" dst) selama lagi rekam. Gak ada batas
    // durasi lagi -> jalan terus sampe user tap stop sendiri.
    LaunchedEffect(isRecording) {
        if (isRecording) {
            recordSeconds = 0
            while (true) {
                delay(1000)
                recordSeconds++
            }
        }
    }

    fun onRecordToggle() {
        if (isSavingRecording) return // lagi proses simpan -> jangan bisa mulai/stop rekaman baru dulu
        if (isRecording) {
            isRecording = false
            val pcm = try {
                AudioEngine.nativeStopRecording()
            } catch (e: Throwable) {
                // Rekaman yang sangat panjang bisa bikin alokasi array hasil rekaman gagal
                // di sisi JNI/native -> ditangkep di sini biar gak nutup paksa aplikasi.
                null
            }
            if (pcm == null || pcm.isEmpty()) {
                Toast.makeText(context, "Gak ada suara yang kerekam", Toast.LENGTH_SHORT).show()
            } else {
                pendingRecordingPcm = pcm
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                recordSaveLauncher.launch("kendang_$stamp.mp3")
            }
        } else {
            AudioEngine.nativeStartRecording()
            isRecording = true
        }
    }

    fun onMusicToggle() {
        if (!songLoaded) {
            musicPicker.launch(arrayOf("audio/*"))
            return
        }
        if (isMusicPlaying) {
            AudioEngine.nativeStopMusic() // "stop" = pause, posisi kesimpen buat di-lanjut lagi
            isMusicPlaying = false
        } else {
            AudioEngine.nativePlayMusic()
            isMusicPlaying = true
        }
    }

    fun onSeekMusic(seconds: Double) {
        musicPositionSec = seconds // update UI langsung biar responsif, gak nunggu poll berikutnya
        AudioEngine.nativeSeekMusic(seconds)
    }

    fun onKendangVolumeChange(v: Float) {
        kendangVolume = v
        AudioEngine.nativeSetKendangVolume(v)
    }

    fun onMusicVolumeChange(v: Float) {
        musicVolume = v
        AudioEngine.nativeSetMusicVolume(v)
    }

    // Poll posisi & status play lagu dari native tiap 200ms selama ada lagu ke-load.
    // Sumber kebenarannya di audio thread (native), bukan dihitung sendiri di Kotlin,
    // biar slider seek selalu nunjukin posisi asli walau ada jitter/underrun dsb.
    LaunchedEffect(songLoaded) {
        while (songLoaded) {
            delay(200)
            val playingNow = AudioEngine.nativeIsMusicPlaying()
            if (playingNow != isMusicPlaying) isMusicPlaying = playingNow
            if (playingNow) musicPositionSec = AudioEngine.nativeGetMusicPosition()
        }
    }

    fun onPadDown(id: Int) {
        // Trigger duluan sebelum apa-apa lagi -> ini yang bikin gak ada delay terasa
        AudioEngine.nativeTrigger(currentPreset, id)
        selectedPad = id
        // Nyalain kedipannya di sini juga, sinkron, bukan lewat efek terpisah -> biar
        // nempel pas sama momen suara dipicu, gak nunggu giliran frame berikutnya dulu.
        flashingPads[id] = true
        val myGen = (flashGen[id] ?: 0) + 1
        flashGen[id] = myGen
        scope.launch {
            delay(90)
            // Cuma matiin kalau ini generasi yang paling baru buat pad ini -> kalau
            // pad yang sama kepencet lagi di antara delay ini (roll cepat), delayed-off
            // yang lama dianulir biar kedipannya nyambung terus, gak putus-putus.
            if (flashGen[id] == myGen) {
                flashingPads[id] = false
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgColor)
            // Jaga-jaga kalau immersive hide gagal (banyak kejadian di Android lama /
            // custom ROM tertentu yang gak nurut BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            // atau pas user swipe buat munculin bar sementara): begitu status bar /
            // nav bar kebuka, konten otomatis digeser biar gak ketiban/ketutupan.
            // Kalau bar-nya beneran hilang (immersive sukses), inset ini bernilai 0
            // jadi gak makan tempat sama sekali -> tampilan tetap full-screen.
            .windowInsetsPadding(WindowInsets.safeDrawing)
            // Dulu di sini ada gestur "cubit 2 jari" buat sembunyi/tampilin strip aksi
            // bawah + panel musik kanan. DIHAPUS TOTAL, diganti tab kecil permanen di
            // tepi kanan layar (lihat HideToggleTab di bawah, dipasang sebagai kolom
            // paling kanan di Row).
            //
            // Alasannya: gestur berbasis "jarak antar 2 jari" itu SECARA DEFINISI gak
            // bisa dibedain dari gerakan tangan normal pas main pad drum - app ini
            // emang lazim dimainkan pakai 2 tangan/banyak jari sekaligus (roll, dua pad
            // ditekan bareng, dst), dan jarak antar jari pasti berubah-ubah terus
            // selama main. Seketat apapun threshold-nya diatur (udah dicoba dinaikin +
            // dilacak per pointer ID biar gak ketuker pasangan jari), tetap ada
            // kemungkinan 2 jari yang lagi mukul pad kebetulan jaraknya berubah cukup
            // jauh dalam waktu singkat -> kepicu gak sengaja, dan itu sangat ganggu pas
            // lagi asik main. Tab fisik yang HARUS di-tap di titik tetap yang jelas,
            // di LUAR area hit-test PadGrid sama sekali, gak punya masalah itu -
            // seberapapun rame/cepat permainannya, gak mungkin ke-trigger gak sengaja.
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            PadGrid(
                currentPreset = currentPreset,
                flashingPads = flashingPads,
                selectedPad = selectedPad,
                onPadDown = { onPadDown(it) },
                modifier = Modifier.weight(1f).fillMaxWidth()
            )

            // strip kontrol tipis di bawah, gak makan banyak ruang dari pad.
            // Semua tombol aksi dirapikan seragam (padding, shape, font size sama),
            // biar tetap muat 1 baris walau nambah tombol REC.
            // Disembunyiin total (bukan cuma dibikin transparan) pas controlsHidden,
            // supaya tingginya ke-reclaim dan PadGrid (weight 1f di Column yang sama)
            // otomatis melebar ngisi ruang yang kebebas, gak perlu logic ukuran manual.
            if (!controlsHidden) {
            val actionButtonPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
            val actionButtonShape = RoundedCornerShape(4.dp)
            val actionButtonFontSize = AppTextSize

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CtrlPanelColor)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PresetRow(currentPreset, Modifier.weight(1f)) { currentPreset = it }

                Button(
                    onClick = { onRecordToggle() },
                    enabled = !isSavingRecording,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRecording) Color(0xFFD32F2F) else PanelColor,
                        contentColor = if (isRecording) Color.White else PadTextColor,
                        disabledContainerColor = PanelColor,
                        disabledContentColor = PadTextColor
                    ),
                    shape = actionButtonShape,
                    contentPadding = actionButtonPadding,
                    modifier = Modifier.weight(0.85f)
                ) {
                    Text(
                        text = when {
                            isSavingRecording -> "MENYIMPAN..."
                            isRecording -> "■ %d:%02d".format(recordSeconds / 60, recordSeconds % 60)
                            else -> "● REC"
                        },
                        fontWeight = FontWeight.SemiBold,
                        fontSize = actionButtonFontSize,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = {
                        if (selectedPad != null) filePicker.launch(arrayOf("audio/wav", "audio/x-wav"))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ThemeState.accentColor, contentColor = ThemeState.accentTextColor),
                    shape = actionButtonShape,
                    contentPadding = actionButtonPadding,
                    modifier = Modifier.weight(1.3f)
                ) {
                    Text(
                        if (selectedPad != null) "SET SUARA - PAD $selectedPad" else "PILIH PAD DULU",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = actionButtonFontSize,
                        maxLines = 1
                    )
                }

                Button(
                    onClick = { showColorPicker = true },
                    colors = ButtonDefaults.buttonColors(containerColor = ThemeState.accentColor, contentColor = ThemeState.accentTextColor),
                    shape = actionButtonShape,
                    contentPadding = actionButtonPadding,
                    modifier = Modifier.weight(0.75f)
                ) {
                    Text("WARNA", fontWeight = FontWeight.SemiBold, fontSize = actionButtonFontSize, maxLines = 1)
                }

                Button(
                    onClick = { exportLauncher.launch("preset_p$currentPreset.zip") },
                    colors = ButtonDefaults.buttonColors(containerColor = PanelColor, contentColor = PadTextColor),
                    shape = actionButtonShape,
                    contentPadding = actionButtonPadding,
                    modifier = Modifier.weight(0.55f)
                ) {
                    Text("EXPORT", fontWeight = FontWeight.SemiBold, fontSize = actionButtonFontSize, maxLines = 1)
                }

                Button(
                    onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    colors = ButtonDefaults.buttonColors(containerColor = PanelColor, contentColor = PadTextColor),
                    shape = actionButtonShape,
                    contentPadding = actionButtonPadding,
                    modifier = Modifier.weight(0.55f)
                ) {
                    Text("LOAD", fontWeight = FontWeight.SemiBold, fontSize = actionButtonFontSize, maxLines = 1)
                }
            }
            } // end if (!controlsHidden) - strip tombol bawah
        }

        // Garis strip kontrol lagu, sama konsepnya kayak strip di bawah tapi vertikal
        // di sisi kanan: play/stop, seek ke posisi tertentu, volume kendang & musik.
        // Disembunyiin juga pas controlsHidden -> Column pad di sebelahnya (weight 1f,
        // satu-satunya elemen weighted yang tersisa di Row) otomatis melebar ngisi
        // seluruh lebar layar, area pad jadi maksimal buat main.
        if (!controlsHidden) {
        MusicSidePanel(
            songLoaded = songLoaded,
            isLoadingMusic = isLoadingMusic,
            isMusicPlaying = isMusicPlaying,
            positionSec = musicPositionSec,
            durationSec = musicDurationSec,
            kendangVolume = kendangVolume,
            musicVolume = musicVolume,
            onPickSong = { musicPicker.launch(arrayOf("audio/*")) },
            onToggle = { onMusicToggle() },
            onSeek = { onSeekMusic(it) },
            onKendangVolumeChange = { onKendangVolumeChange(it) },
            onMusicVolumeChange = { onMusicVolumeChange(it) },
            modifier = Modifier
                .width(76.dp)
                .fillMaxHeight()
        )
        }

        // Tab permanen buat sembunyi/tampilin strip aksi bawah + panel musik (gantiin
        // gestur cubit yang lama - lihat catatan panjang di Box paling luar). SELALU
        // ada (gak ikut disembunyiin oleh controlsHidden, karena ini justru
        // tombolnya sendiri), lebarnya sengaja tipis (22dp) supaya gak makan banyak
        // ruang dari pad, dan posisinya di LUAR PadGrid (kolom Row tersendiri) jadi
        // area sentuhnya sama sekali gak overlap/rebutan sama hit-test pad manapun -
        // tap di sini gak mungkin kepicu gak sengaja walau lagi mukul pad serame apapun.
        HideToggleTab(
            hidden = controlsHidden,
            onToggle = { controlsHidden = !controlsHidden },
            modifier = Modifier
                .width(22.dp)
                .fillMaxHeight()
        )
        }

        if (showColorPicker) {
            ColorPickerDialog(
                initial = ThemeState.accentColor,
                onDismiss = { showColorPicker = false },
                onConfirm = { color ->
                    ThemeState.set(context, color)
                    showColorPicker = false
                }
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PadGrid(
    currentPreset: Int,
    flashingPads: Map<Int, Boolean>,
    selectedPad: Int?,
    onPadDown: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    // 3 kolom x 4 baris: pipih, besar, besar, pipih -> sama seperti layout DTX-Multi 12
    // full-bleed: gak ada margin luar, cuma garis tipis (seam) antar pad
    val rowWeights = listOf(0.85f, 2f, 2f, 0.85f)

    // Posisi & ukuran tiap pad (koordinat window), dicatat lewat onGloballyPositioned di
    // masing-masing Pad. Dipakai buat hit-testing manual di pointerInput level GRID di
    // bawah -> ini yang bikin "geser dari 1 pad ke pad lain" kebaca dan ikut bunyi.
    //
    // Kenapa gak cukup pointerInput per-Pad (versi sebelumnya): begitu Compose nentuin
    // suatu pointer "dimiliki" oleh composable tempat dia pertama kali ACTION_DOWN,
    // event MOVE pointer itu SETERUSNYA cuma dikirim ke composable itu-itu aja, walau
    // posisi jarinya udah keluar dari area pad tsb dan masuk ke pad lain. Makanya dulu
    // geser jari dari pad A ke pad B gak micu bunyi pad B sama sekali - yang kepanggil
    // cuma pad A (tempat jari mulai nempel).
    //
    // Fix-nya: satu pointerInput di level GRID (bukan per-pad) yang, di SETIAP event
    // (down maupun move), hitung sendiri pad mana yang lagi ketiban posisi jari (pakai
    // koordinat window, biar gak kebingungan gara-gara padding/weight/gap tiap pad),
    // lalu panggil onDown() begitu jari itu masuk ke pad yang BEDA dari pad sebelumnya
    // (termasuk pas down pertama kali). Efeknya: geser jari melintasi beberapa pad tanpa
    // ngangkat, tiap pad yang dilewati ikut bunyi satu-satu - persis teknik "glide/roll"
    // di drum pad fisik atau app pad lain (FL Studio Mobile dsb), gak perlu ketuk² lagi.
    val padCoords = remember { mutableMapOf<Int, LayoutCoordinates>() }
    var gridCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // pointerId (ID mentah dari MotionEvent Android, BUKAN dari Compose) -> pad yang
    // lagi "ditempatin" pointer itu sekarang, biar onPadDown() cuma dipanggil pas
    // pointer itu BERPINDAH ke pad baru (bukan tiap sample gerakan di pad yang sama).
    val pointerPad = remember { mutableMapOf<Int, Int>() }

    // BUG LAMA yang baru ketauan akar masalahnya: pad-pad ditata full-bleed dengan celah
    // (seam) tipis 3dp di antaranya (garis pemisah visual doang, BUKAN dimaksudkan buat
    // area mati). Hit-test di bawah sebelumnya cuma ngecek "titik jari ada di DALAM
    // bounding box salah satu pad?" - kalau titik itu jatuh PERSIS di celah 3dp itu (gak
    // masuk bounding box pad manapun), hasilnya "gak ada pad yang kena" dan pukulan itu
    // DISKIP TOTAL, gak ada pad yang bunyi sama sekali. Ini jarang kejadian pas maen
    // pelan (jari lebih presisi nunjuk tengah pad), tapi pas maen CEPAT/rame gantian
    // pad (roll tempo tinggi), presisi jari alami turun dan makin sering nyenggol celah
    // ini persis di antara 2 pad -> itu yang kerasa sebagai "salah satu pad ga kepencet"
    // pas ketuk-ketuk cepat berurutan. Toleransi kecil di bawah ini nutup celah tsb.
    val seamTolerancePx = with(LocalDensity.current) { 10.dp.toPx() }

    // Hit-test 1 titik (koordinat window) -> id pad yang ketiban, atau -1 kalau gak
    // ada satupun (di luar toleransi seam juga).
    fun hitTestPad(gc: LayoutCoordinates, localX: Float, localY: Float): Int {
        val windowPos = gc.localToWindow(Offset(localX, localY))
        for ((padId, coords) in padCoords) {
            if (!coords.isAttached) continue
            val local = coords.windowToLocal(windowPos)
            val size = coords.size
            if (local.x >= 0f && local.y >= 0f &&
                local.x <= size.width.toFloat() && local.y <= size.height.toFloat()
            ) {
                return padId
            }
        }
        // Gak ada pad yang PERSIS ketiban -> kemungkinan besar jatuh di celah seam
        // antar pad, cari pad TERDEKAT (jarak ke tepi terluar bounding box-nya) yang
        // masih dalam radius toleransi kecil di atas.
        var bestPad = -1
        var bestDist = Float.MAX_VALUE
        for ((padId, coords) in padCoords) {
            if (!coords.isAttached) continue
            val local = coords.windowToLocal(windowPos)
            val size = coords.size
            val dx = when {
                local.x < 0f -> -local.x
                local.x > size.width -> local.x - size.width
                else -> 0f
            }
            val dy = when {
                local.y < 0f -> -local.y
                local.y > size.height -> local.y - size.height
                else -> 0f
            }
            if (dx <= seamTolerancePx && dy <= seamTolerancePx) {
                val dist = dx * dx + dy * dy
                if (dist < bestDist) {
                    bestDist = dist
                    bestPad = padId
                }
            }
        }
        return bestPad
    }

    // Proses 1 titik sentuh (dari pointer manapun, live ATAU sample histori dalam 1
    // ACTION_MOVE) -> hit-test, lalu panggil onPadDown() cuma kalau pointer ini baru
    // PINDAH ke pad yang beda dari terakhir kali dicatat buat pointer itu.
    fun handleTouchAt(pointerId: Int, localX: Float, localY: Float) {
        val gc = gridCoords ?: return
        val hitPad = hitTestPad(gc, localX, localY)
        if (hitPad >= 0 && pointerPad[pointerId] != hitPad) {
            pointerPad[pointerId] = hitPad
            onPadDown(hitPad)
        }
    }

    Column(
        modifier = modifier
            .onGloballyPositioned { gridCoords = it }
            .background(PadLineColor)
            .padding(3.dp)
            // BUG YANG SEBELUMNYA DIKIRA UDAH BERES (pointerInput + awaitEachGesture level
            // Compose) TERNYATA MASIH KERASA: auto-clicker mukul 1 pad kenceng BARENGAN
            // jari beneran mukul pad LAIN bikin sebagian ketukan si jari kelewat, dan
            // mencet tombol VOLUME pas auto-clicker jalan bikin pad-nya "berhenti
            // sebentar" (ngelag) sebelum lanjut lagi.
            //
            // Akar masalah SEBENARNYA bukan soal cancel-nya gak ketangkep (itu udah bener
            // ketangkep sama awaitEachGesture) - tapi soal LAPISAN Compose-nya sendiri:
            // pointerInput() level tinggi jalan di atas coroutine yang di-resume lewat
            // scheduler Compose (nunggu giliran dispatch/komposisi), jadi ada jeda ekstra
            // antara Android ngirim event sampe kode kita beneran proses -> pas beban
            // tinggi (auto-clicker super cepat + jari asli + native audio trigger +
            // recomposition kedip pad sekaligus), jeda kecil itu ketumpuk dan kerasa
            // sebagai "ngelag"/pad kelewat. Ditambah abis ACTION_CANCEL (volume dsb),
            // awaitEachGesture harus keluar-masuk beberapa lapis suspend function dulu
            // sebelum siap nunggu event berikutnya - sedikit tapi bukan nol.
            //
            // Fix: pakai pointerInteropFilter, yang ngasih MotionEvent MENTAH langsung
            // dari Android lewat 1 callback biasa (BUKAN suspend/coroutine), persis
            // seperti View.onTouchEvent klasik. Gak ada antrian coroutine, gak ada
            // nunggu giliran awaitPointerEvent -> tiap event (DOWN, POINTER_DOWN, MOVE,
            // UP, POINTER_UP, CANCEL) diproses SAAT ITU JUGA, sesegera Android
            // ngirimnya, jadi seresponsif mungkin baik pas banyak pointer sekaligus
            // (jari + auto-clicker) maupun abis kena CANCEL. Bonus: ACTION_MOVE di
            // Android bisa bawa beberapa sample "histori" (getHistoricalX/Y) yang
            // kejadian di antara 2 frame layar - itu ikut diproses juga di bawah, biar
            // geseran/roll SANGAT cepat antar pad gak ada yang kelompatan walau lebih
            // cepat dari refresh rate layar.
            //
            // ACTION_CANCEL sendiri (jari fisik gak keangkat tapi stream sentuhannya
            // "direbut" sistem, mis. panel volume) TETAP gak bisa 100% dihindari - itu
            // keputusan Android di level OS, app manapun bakal kehilangan event buat
            // pointer itu selama momen itu berlangsung. Yang bisa dijamin di sini cuma:
            // begitu Android ngirim event fisik APAPUN lagi (entah pointer lama nempel
            // ulang atau ketukan baru), app ini proses SECEPAT mungkin tanpa lapisan
            // penjadwalan tambahan.
            .pointerInteropFilter { event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        handleTouchAt(event.getPointerId(0), event.getX(0), event.getY(0))
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        val idx = event.actionIndex
                        handleTouchAt(event.getPointerId(idx), event.getX(idx), event.getY(idx))
                    }
                    MotionEvent.ACTION_MOVE -> {
                        for (i in 0 until event.pointerCount) {
                            val pid = event.getPointerId(i)
                            // Sample histori dulu (kejadian sebelum sample "sekarang" tapi
                            // belum sempet dikirim sebagai event terpisah), baru posisi
                            // terkini - biar urutan pad yang kena tetap sesuai urutan asli.
                            for (h in 0 until event.historySize) {
                                handleTouchAt(pid, event.getHistoricalX(i, h), event.getHistoricalY(i, h))
                            }
                            handleTouchAt(pid, event.getX(i), event.getY(i))
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        pointerPad.remove(event.getPointerId(0))
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        pointerPad.remove(event.getPointerId(event.actionIndex))
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        // Semua pointer yang lagi kecatat dianggap lepas -> begitu ada
                        // sentuhan baru lagi (ACTION_DOWN/POINTER_DOWN berikutnya, secepat
                        // apapun itu terjadi setelah cancel), langsung dihitung sebagai
                        // pointer baru & diproses normal, gak nyangkut ke state lama.
                        pointerPad.clear()
                    }
                }
                true
            },
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {

        var padId = 1
        rowWeights.forEach { weight ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(weight),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                repeat(3) {
                    val id = padId++
                    Pad(
                        id = id,
                        flashing = flashingPads[id] == true,
                        selected = selectedPad == id,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .onGloballyPositioned { coords -> padCoords[id] = coords }
                    )
                }
            }
        }
    }
}

@Composable
fun Pad(id: Int, flashing: Boolean, selected: Boolean, modifier: Modifier = Modifier) {
    // flashing dikontrol langsung dari state di PadScreen (flashingPads), ditulis
    // sinkron pas suara dipicu -> gak butuh LaunchedEffect/coroutine di sini lagi,
    // jadi warnanya keupdate secepat recomposition biasa, nempel sama momen dipukul.
    //
    // Deteksi sentuh/geser SEKARANG ditangani terpusat di PadGrid (lihat komentar di
    // sana) - Pad di sini murni tampilan, gak punya pointerInput sendiri lagi, biar gak
    // ada 2 sistem deteksi sentuh yang saling rebutan pointer.
    val bg = if (flashing) ThemeState.accentColor else PadColor
    val fg = if (flashing) ThemeState.accentTextColor else PadTextColor

    Box(
        modifier = modifier
            .background(bg, RoundedCornerShape(3.dp))
            .then(
                if (selected) Modifier.border(2.dp, ThemeState.accentColor, RoundedCornerShape(3.dp)) else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text = "$id", color = fg, fontWeight = FontWeight.SemiBold, fontSize = AppTextSize)
    }
}

// Tab tipis permanen buat sembunyi/tampilin strip aksi bawah + panel musik. Pengganti
// gestur "cubit 2 jari" yang lama - lihat catatan panjang di pemanggilnya (PadScreen).
// Sengaja composable TERPISAH dari PadGrid/Pad, dan dipasang sebagai kolom sendiri di
// Row (bukan overlay di atas pad) -> area sentuhnya gak pernah numpuk sama hit-test
// pad manapun, jadi gak mungkin ke-trigger gak sengaja pas main serame/secepat apapun.
@Composable
fun HideToggleTab(hidden: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(CtrlPanelColor)
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onToggle() })
            },
        contentAlignment = Alignment.Center
    ) {
        // "‹" pas panel lagi kebuka (tap buat nutup/perbesar area pad), "›" pas panel
        // lagi disembunyiin (tap buat balikin). Kecil tapi jelas fungsinya di sentuh.
        Text(
            text = if (hidden) "‹" else "›",
            color = PadTextColor,
            fontWeight = FontWeight.Bold,
            fontSize = AppTextSize
        )
    }
}

@Composable
fun PresetRow(current: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier) {
        (1..4).forEach { p ->
            val active = current == p
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(if (active) ThemeState.accentColor else CtrlPanelColor, RoundedCornerShape(4.dp))
                    .padding(vertical = 9.dp)
                    .pointerInput(p) {
                        detectTapGestures(onPress = { onSelect(p) })
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "P$p",
                    color = if (active) ThemeState.accentTextColor else TextDim,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    fontSize = AppTextSize
                )
            }
        }
    }
}

// Strip kontrol lagu, vertikal, nempel di sisi kanan layar (mirror dari strip
// horizontal di bawah pad). Isinya: pilih/ganti lagu, play/stop, seek ke posisi
// tertentu, dan 2 slider volume terpisah (kendang vs musik).
@Composable
fun MusicSidePanel(
    songLoaded: Boolean,
    isLoadingMusic: Boolean,
    isMusicPlaying: Boolean,
    positionSec: Double,
    durationSec: Double,
    kendangVolume: Float,
    musicVolume: Float,
    onPickSong: () -> Unit,
    onToggle: () -> Unit,
    onSeek: (Double) -> Unit,
    onKendangVolumeChange: (Float) -> Unit,
    onMusicVolumeChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    fun fmt(sec: Double): String {
        val s = sec.toInt().coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    // Garis pemisah tipis antar-grup kontrol, biar tiap bagian (transport / seek /
    // mixer) kebaca sebagai unit yang beda, bukan tumpukan elemen yang dipaksa muat.
    @Composable
    fun GroupDivider() {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .height(1.dp)
                .background(Color.White.copy(alpha = 0.08f))
        )
    }

    Column(
        modifier = modifier
            .background(CtrlPanelColor)
            .padding(vertical = 10.dp, horizontal = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // --- Grup 1: transport (pilih lagu, play/stop) ---
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(ThemeState.accentColor, RoundedCornerShape(5.dp))
                .pointerInput(Unit) { detectTapGestures(onPress = { onPickSong() }) }
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when {
                    isLoadingMusic -> "MUAT.."
                    songLoaded -> "GANTI"
                    else -> "LAGU"
                },
                color = ThemeState.accentTextColor,
                fontWeight = FontWeight.SemiBold,
                fontSize = AppTextSize,
                maxLines = 1
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isMusicPlaying) Color(0xFFD32F2F) else PanelColor, RoundedCornerShape(5.dp))
                .pointerInput(songLoaded) {
                    detectTapGestures(onPress = { onToggle() })
                }
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isMusicPlaying) "■" else "▶",
                color = if (isMusicPlaying) Color.White else PadTextColor,
                fontWeight = FontWeight.Bold,
                fontSize = AppTextSize
            )
        }

        GroupDivider()

        // --- Grup 2: seek posisi lagu ---
        // Seeker vertikal -> geser buat pindah posisi lagu. Atas = akhir lagu,
        // bawah = awal, biar konsisten sama volume (atas = lebih tinggi/jauh).
        VerticalSlider(
            value = positionSec.toFloat().coerceIn(0f, durationSec.toFloat().coerceAtLeast(0.01f)),
            onValueChange = { onSeek(it.toDouble()) },
            valueRange = 0f..durationSec.toFloat().coerceAtLeast(0.01f),
            modifier = Modifier
                .weight(1.5f)
                .fillMaxWidth()
        )

        // Posisi & durasi digabung 1 baris (bukan 2 baris terpisah) biar gak makan
        // ruang vertikal ekstra yang bikin sisa slider di bawahnya kesempitan.
        Text(
            "${fmt(positionSec)}/${fmt(durationSec)}",
            color = TextDim,
            fontSize = 9.sp,
            maxLines = 1
        )

        GroupDivider()

        // --- Grup 3: mixer volume (pad & musik) ---
        Text("PAD", color = TextDim, fontSize = AppTextSize, fontWeight = FontWeight.SemiBold, maxLines = 1)
        VerticalSlider(
            value = kendangVolume,
            onValueChange = onKendangVolumeChange,
            valueRange = 0f..1.5f,
            modifier = Modifier.weight(1f).fillMaxWidth()
        )

        Text("MUSIK", color = TextDim, fontSize = AppTextSize, fontWeight = FontWeight.SemiBold, maxLines = 1)
        VerticalSlider(
            value = musicVolume,
            onValueChange = onMusicVolumeChange,
            valueRange = 0f..1.5f,
            modifier = Modifier.weight(1f).fillMaxWidth()
        )
    }
}

// Compose gak nyediain Slider vertikal bawaan -> ini trik umum: ukur si Slider
// biasa (horizontal) dengan constraint width/height ketuker, terus diputer 90°.
// Hasilnya slider yang keliatan & bisa disentuh secara vertikal, tanpa nulis
// custom drag-detector sendiri (behavior/animasi thumb dsb tetap bawaan Slider).
@Composable
fun VerticalSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        colors = SliderDefaults.colors(
            thumbColor = ThemeState.accentColor,
            activeTrackColor = ThemeState.accentColor,
            inactiveTrackColor = PanelColor
        ),
        modifier = modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    Constraints(
                        minWidth = constraints.minHeight,
                        maxWidth = constraints.maxHeight,
                        minHeight = constraints.minWidth,
                        maxHeight = constraints.maxWidth
                    )
                )
                layout(placeable.height, placeable.width) {
                    placeable.place(
                        x = -(placeable.width / 2 - placeable.height / 2),
                        y = -(placeable.height / 2 - placeable.width / 2)
                    )
                }
            }
            // -90 derajat: ujung "atas" slider = value max, ujung "bawah" = value min,
            // konsisten sama ekspektasi umum kontrol volume (geser ke atas = lebih besar).
            .rotate(-90f)
    )
}
