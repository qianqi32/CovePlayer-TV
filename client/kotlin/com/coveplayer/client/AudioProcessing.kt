package com.coveplayer.client

import android.media.audiofx.DynamicsProcessing

@android.annotation.TargetApi(28)
internal fun createDynamics(session: Int, night: Boolean): android.media.audiofx.AudioEffect {
    val config = DynamicsProcessing.Config.Builder(0, 2, true, 3, true, 1, false, 0, true).build()
    val effect = DynamicsProcessing(0, session, config)
    try {
        for ((i, frequency) in listOf(300f, 3800f, 20000f).withIndex()) {
            effect.setPreEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, frequency,
                if (i == 1 && !night) 4f else 0f))
        }
        effect.setMbcBandAllChannelsTo(0, DynamicsProcessing.MbcBand(true, 20000f, 8f, 180f,
            if (night) 5f else 2f, if (night) -24f else -14f, 4f, -80f, 1f, 0f, if (night) 7f else 2f))
        check(effect.setEnabled(true) == 0)
        return effect
    } catch (error: RuntimeException) {
        effect.release()
        throw error
    }
}
