package com.dlv.beammp3

import android.app.Application
import com.dlv.beammp3.playback.PlaybackController

class BeamMp3Application : Application() {

    val playbackController: PlaybackController by lazy {
        PlaybackController(applicationContext)
    }
}
