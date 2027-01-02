package dev.ide.core.backend

import dev.ide.android.support.preview.AnimatedValue
import dev.ide.android.support.preview.AnimatorSpec
import dev.ide.android.support.preview.DrawablePreview
import dev.ide.android.support.preview.InterpolatorSpec
import dev.ide.android.support.preview.FillRule
import dev.ide.android.support.preview.GradientSpec
import dev.ide.android.support.preview.Layer
import dev.ide.android.support.preview.StateLayer
import dev.ide.android.support.preview.VectorGradient
import dev.ide.android.support.preview.VectorGroup
import dev.ide.android.support.preview.VectorNode
import dev.ide.android.support.preview.VectorPath
import dev.ide.ui.backend.UiAnimatedValue
import dev.ide.ui.backend.UiAnimationTarget
import dev.ide.ui.backend.UiAnimator
import dev.ide.ui.backend.UiDrawable
import dev.ide.ui.backend.UiFrame
import dev.ide.ui.backend.UiInterpolator
import dev.ide.ui.backend.UiKeyframe
import dev.ide.ui.backend.UiGradient
import dev.ide.ui.backend.UiLayer
import dev.ide.ui.backend.UiStateLayer
import dev.ide.ui.backend.UiVectorGradient
import dev.ide.ui.backend.UiVectorGroup
import dev.ide.ui.backend.UiVectorNode
import dev.ide.ui.backend.UiVectorPath

/** Maps the engine's [DrawablePreview] model onto the neutral [UiDrawable] DTO the Compose canvas renders.
 *  Public so the launcher's Compose-preview resource resolver can turn a `res/drawable` XML into a `Painter`
 *  (see :ide-android `AndroidPreviewResources` + `UiDrawablePainter`), not just the resource-preview pane. */
object DrawableMapping {

    fun toUi(d: DrawablePreview): UiDrawable = when (d) {
        is DrawablePreview.SolidColor -> UiDrawable.SolidColor(d.color)
        is DrawablePreview.Shape -> d.spec.let { s ->
            UiDrawable.Shape(
                shape = s.shape.name.lowercase(),
                solidColor = s.solidColor,
                gradient = s.gradient?.let(::toUiGradient),
                strokeColor = s.strokeColor,
                strokeWidthDp = s.strokeWidthDp,
                dashWidthDp = s.dashWidthDp,
                dashGapDp = s.dashGapDp,
                cornerTopLeftDp = s.cornerTopLeftDp,
                cornerTopRightDp = s.cornerTopRightDp,
                cornerBottomRightDp = s.cornerBottomRightDp,
                cornerBottomLeftDp = s.cornerBottomLeftDp,
                intrinsicWidthDp = s.intrinsicWidthDp,
                intrinsicHeightDp = s.intrinsicHeightDp,
                innerRadiusFraction = s.innerRadiusFraction,
                thicknessFraction = s.thicknessFraction,
            )
        }

        is DrawablePreview.Vector -> d.spec.let { v ->
            UiDrawable.Vector(
                widthDp = v.widthDp, heightDp = v.heightDp,
                viewportWidth = v.viewportWidth, viewportHeight = v.viewportHeight,
                rootAlpha = v.rootAlpha,
                nodes = v.nodes.map(::toUiVectorNode),
                name = v.name,
            )
        }

        is DrawablePreview.Layers -> UiDrawable.Layers(d.layers.map(::toUiLayer), d.adaptive)
        is DrawablePreview.States -> UiDrawable.States(
            states = d.states.map(::toUiStateLayer),
            defaultLayer = d.defaultLayer?.let(::toUi),
        )

        is DrawablePreview.BitmapRef -> UiDrawable.Bitmap(d.resType, d.resName, d.filePath)
        is DrawablePreview.Frames -> UiDrawable.Frames(d.frames.map { UiFrame(toUi(it.drawable), it.durationMs) }, d.oneShot)
        is DrawablePreview.AnimatedVector -> UiDrawable.AnimatedVector(
            vector = toUi(DrawablePreview.Vector(d.vector)) as UiDrawable.Vector,
            targets = d.targets.map { UiAnimationTarget(it.name, toUiAnimator(it.animator)) },
        )
        is DrawablePreview.Unsupported -> UiDrawable.Unsupported(d.rootTag, d.message)
    }

    private fun toUiGradient(g: GradientSpec) = UiGradient(
        kind = g.kind.name.lowercase(),
        startColor = g.startColor,
        centerColor = g.centerColor,
        endColor = g.endColor,
        angle = g.angle,
        centerX = g.centerX,
        centerY = g.centerY,
        radiusFraction = g.radiusFraction,
    )

    private fun toUiVectorNode(n: VectorNode): UiVectorNode = when (n) {
        is VectorPath -> UiVectorPath(
            pathData = n.pathData, fillColor = n.fillColor, strokeColor = n.strokeColor,
            strokeWidthVp = n.strokeWidthVp, fillAlpha = n.fillAlpha, strokeAlpha = n.strokeAlpha,
            fillRule = if (n.fillRule == FillRule.EVEN_ODD) "evenOdd" else "nonZero",
            strokeCap = n.strokeCap.name.lowercase(),
            strokeJoin = n.strokeJoin.name.lowercase(),
            strokeMiter = n.strokeMiter,
            name = n.name,
            trimPathStart = n.trimPathStart,
            trimPathEnd = n.trimPathEnd,
            trimPathOffset = n.trimPathOffset,
            fillGradient = n.fillGradient?.let(::toUiVectorGradient),
            strokeGradient = n.strokeGradient?.let(::toUiVectorGradient),
        )

        is VectorGroup -> UiVectorGroup(
            children = n.children.map(::toUiVectorNode),
            translateX = n.translateX, translateY = n.translateY,
            scaleX = n.scaleX, scaleY = n.scaleY,
            rotation = n.rotation, pivotX = n.pivotX, pivotY = n.pivotY,
            clipPathData = n.clipPathData,
            name = n.name,
        )
    }

    private fun toUiVectorGradient(g: VectorGradient) = UiVectorGradient(
        kind = g.kind.name.lowercase(),
        colors = g.colors, offsets = g.offsets,
        startX = g.startX, startY = g.startY, endX = g.endX, endY = g.endY,
        centerX = g.centerX, centerY = g.centerY, radius = g.radius,
        tile = g.tile.name.lowercase(),
    )

    private fun toUiAnimator(a: AnimatorSpec): UiAnimator = when (a) {
        is AnimatorSpec.Set -> UiAnimator.Set(a.children.map(::toUiAnimator), a.sequential)
        is AnimatorSpec.Property -> UiAnimator.Property(
            property = a.property,
            keyframes = a.keyframes.map { k -> UiKeyframe(k.fraction, k.value?.let(::toUiValue), k.interpolator?.let(::toUiInterpolator)) },
            durationMs = a.durationMs,
            startOffsetMs = a.startOffsetMs,
            repeatCount = a.repeatCount,
            reverse = a.reverse,
            interpolator = toUiInterpolator(a.interpolator),
        )
    }

    private fun toUiValue(v: AnimatedValue): UiAnimatedValue = when (v) {
        is AnimatedValue.Number -> UiAnimatedValue.Number(v.value)
        is AnimatedValue.Color -> UiAnimatedValue.Color(v.argb)
        is AnimatedValue.PathData -> UiAnimatedValue.PathData(v.data)
    }

    private fun toUiInterpolator(i: InterpolatorSpec) =
        UiInterpolator(i.kind.name.lowercase(), i.factor, i.extraTension, i.points, i.pathData)

    private fun toUiLayer(l: Layer) = UiLayer(
        drawable = toUi(l.drawable),
        insetLeftDp = l.insetLeftDp, insetTopDp = l.insetTopDp,
        insetRightDp = l.insetRightDp, insetBottomDp = l.insetBottomDp,
    )

    private fun toUiStateLayer(s: StateLayer) = UiStateLayer(s.states, toUi(s.drawable))
}
