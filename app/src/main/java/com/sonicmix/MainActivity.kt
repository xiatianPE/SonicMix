package com.sonicmix

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import com.sonicmix.audio.NativeAudio
import com.sonicmix.library.MusicScanner
import com.sonicmix.library.Track
import com.sonicmix.playback.MediaCodecDeck

class MainActivity : Activity() {
    private val tracks = mutableListOf<Track>()
    private lateinit var adapter: ArrayAdapter<Track>
    private lateinit var list: ListView
    private lateinit var status: TextView
    private var selected: Track? = null
    private lateinit var deckA: MediaCodecDeck
    private lateinit var deckB: MediaCodecDeck
    private var engineStarted = false
    private var paused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deckA = MediaCodecDeck(this, 0) { err -> runOnUiThread {
            if (err != null) status.text = "Deck A: $err"
        } }
        deckB = MediaCodecDeck(this, 1) { err -> runOnUiThread {
            if (err != null) status.text = "Deck B: $err"
        } }
        buildUi()
        requestAudioPermission()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 28, 22, 16)
            setBackgroundColor(0xFF101116.toInt())
        }
        val title = TextView(this).apply {
            text = "SonicMix"
            textSize = 30f
            setTextColor(0xFFFFFFFF.toInt())
        }
        status = TextView(this).apply {
            text = "Select a local track, then assign it to Deck A or B."
            textSize = 13f
            setTextColor(0xFFB8BBC7.toInt())
            setPadding(0, 8, 0, 12)
        }
        root.addView(title)
        root.addView(status)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String, action: () -> Unit) =
            Button(this).apply { text = label; setOnClickListener { action() } }
        row.addView(button("Load A") { loadDeck(0) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Load B") { loadDeck(1) }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(button("Play") { startEngineAndPlay() }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(button("Pause") {
            paused = !paused
            NativeAudio.nativeSetPaused(paused)
            status.text = if (paused) "Paused" else "Playing"
        }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(button("Stop") { stopAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(controls)

        list = ListView(this).apply {
            setBackgroundColor(0xFF191B23.toInt())
            dividerHeight = 1
            setOnItemClickListener { _, _, position, _ ->
                selected = tracks[position]
                status.text = "Selected: \${selected?.title}"
            }
        }
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, tracks)
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val refresh = button("Refresh local music") { scanMusic() }
        root.addView(refresh)
        setContentView(root)
    }

    private fun requestAudioPermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33)
            Manifest.permission.READ_MEDIA_AUDIO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE

        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            scanMusic()
        } else {
            requestPermissions(arrayOf(permission), 100)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            scanMusic()
        else status.text = "Storage permission denied."
    }

    private fun scanMusic() {
        Thread {
            try {
                val found = MusicScanner.scan(this)
                runOnUiThread {
                    tracks.clear()
                    tracks.addAll(found)
                    adapter.notifyDataSetChanged()
                    status.text = "Found \${found.size} local audio tracks."
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "Scan failed: \${t.message}" }
            }
        }.start()
    }

    private fun loadDeck(deck: Int) {
        val track = selected
        if (track == null) {
            status.text = "Select a track from the list first."
            return
        }
        if (!engineStarted) {
            engineStarted = NativeAudio.nativeStart()
            if (!engineStarted) {
                status.text = "Could not start Oboe audio output."
                return
            }
        }
        if (deck == 0) {
            deckA.start(track.uri)
            NativeAudio.nativeSetGain(0, 1f)
            status.text = "Deck A loading: \${track.title}"
        } else {
            deckB.start(track.uri)
            NativeAudio.nativeSetGain(1, 0f)
            status.text = "Deck B loading: \${track.title}"
        }
        paused = false
        NativeAudio.nativeSetPaused(false)
    }

    private fun startEngineAndPlay() {
        if (!engineStarted) {
            engineStarted = NativeAudio.nativeStart()
            if (!engineStarted) status.text = "Oboe start failed."
            else status.text = "Audio engine started. Load tracks into A/B."
        } else {
            paused = false
            NativeAudio.nativeSetPaused(false)
            status.text = "Playing"
        }
    }

    private fun stopAll() {
        deckA.stop()
        deckB.stop()
        if (engineStarted) NativeAudio.nativeStop()
        engineStarted = false
        status.text = "Stopped"
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }
}
