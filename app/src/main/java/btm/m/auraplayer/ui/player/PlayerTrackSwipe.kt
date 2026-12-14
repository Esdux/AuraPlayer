package btm.m.auraplayer.ui.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** 横向位移要压过纵向 1.5 倍才认作切歌；带角度的下滑留给下滑关闭手势。 */
private const val HORIZONTAL_DOMINANCE = 1.5f

@Composable
internal fun Modifier.playerTrackSwipe(enabled: Boolean, next: () -> Unit, previous: () -> Unit): Modifier {
    val onNext by rememberUpdatedState(next); val onPrevious by rememberUpdatedState(previous)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        val slop = viewConfiguration.touchSlop
        val trigger = 56.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var delta = 0f
            var horizontal = false
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                if (!horizontal) {
                    val dx = abs(change.position.x - down.position.x)
                    val dy = abs(change.position.y - down.position.y)
                    if (dx <= slop && dy <= slop) continue
                    // 方向未定时不消费：纵向占优就直接放手，让下滑关闭拿到这次手势
                    if (dx <= dy * HORIZONTAL_DOMINANCE) return@awaitEachGesture
                    horizontal = true
                }
                delta += change.position.x - change.previousPosition.x
                change.consume()
            }
            if (horizontal && abs(delta) >= trigger) { if (delta < 0f) onNext() else onPrevious() }
        }
    }
}
