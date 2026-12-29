package dev.snapmaker.reloaded.touchscreen

import androidx.annotation.DrawableRes
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.res.painterResource

internal data object NoRipple : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = PassThrough()

    class PassThrough : Modifier.Node(), DrawModifierNode {
        override fun ContentDrawScope.draw() = drawContent()
    }
}

// Read only from draw callbacks so a press invalidates pixels without rebuilding the control.
@Composable
internal fun InteractionSource.pressState(): State<Boolean> = produceState(false, this) {
    val active = mutableSetOf<PressInteraction.Press>()
    interactions.collect {
        when (it) {
            is PressInteraction.Press -> active.add(it)
            is PressInteraction.Release -> active.remove(it.press)
            is PressInteraction.Cancel -> active.remove(it.press)
        }
        value = active.isNotEmpty()
    }
}

internal fun Modifier.pressBackground(pressed: State<Boolean>, shape: Shape, normal: Brush, down: Brush) =
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        onDrawBehind { drawOutline(outline, if (pressed.value) down else normal) }
    }

@Composable
internal fun InteractionSource.pressPainter(@DrawableRes normal: Int, @DrawableRes down: Int): Painter {
    val resting = painterResource(normal)
    val held = painterResource(down)
    val pressed = pressState()
    return remember(resting, held, pressed) {
        object : Painter() {
            override val intrinsicSize get() = resting.intrinsicSize
            override fun DrawScope.onDraw() {
                with(if (pressed.value) held else resting) { draw(size) }
            }
        }
    }
}
