package com.hinnka.mycamera.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.hinnka.mycamera.R
import com.hinnka.mycamera.video.VideoAudioMeterState

@Composable
internal fun VideoAudioMeterBar(state: VideoAudioMeterState) {
    val description = stringResource(
        if (state.isClipping) R.string.video_audio_meter_clipping else R.string.video_audio_meter,
    )
    Canvas(Modifier.size(76.dp, 10.dp).semantics { contentDescription = description }) {
        val trackWidth = size.width - 8.dp.toPx()
        val trackHeight = (if (state.isStereo) 3.dp else 5.dp).toPx()
        fun position(dbfs: Float): Float = trackWidth * ((dbfs + 60f) / 60f).coerceIn(0f, 1f)
        fun channel(y: Float, rms: Float, peak: Float) {
            drawRect(Color.White.copy(alpha = 0.18f), Offset(0f, y), Size(trackWidth, trackHeight))
            val fill = position(rms)
            fun band(start: Float, end: Float, color: Color) {
                val left = position(start)
                val width = minOf(fill, position(end)) - left
                if (width > 0f) drawRect(color, Offset(left, y), Size(width, trackHeight))
            }
            band(-60f, -12f, Color(0xFF34C759))
            band(-12f, -3f, Color(0xFFFFCC00))
            band(-3f, 0f, Color(0xFFFF3B30))
            if (peak > VideoAudioMeterState.MIN_DBFS) {
                val width = 1.5.dp.toPx()
                val x = position(peak).coerceAtMost(trackWidth - width)
                drawRect(Color.White, Offset(x, y), Size(width, trackHeight))
            }
        }
        if (state.isStereo) {
            channel(0f, state.leftRmsDbfs, state.leftPeakDbfs)
            channel(size.height - trackHeight, state.rightRmsDbfs, state.rightPeakDbfs)
        } else {
            channel((size.height - trackHeight) * 0.5f, state.leftRmsDbfs, state.leftPeakDbfs)
        }
        drawCircle(
            Color(0xFFFF3B30).copy(alpha = if (state.isClipping) 1f else 0.2f),
            radius = 2.dp.toPx(),
            center = Offset(size.width - 2.dp.toPx(), size.height * 0.5f),
        )
    }
}
