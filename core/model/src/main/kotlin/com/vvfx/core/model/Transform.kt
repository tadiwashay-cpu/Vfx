package com.vvfx.core.model

import kotlinx.serialization.Serializable

/** Animatable transform properties shared by video and text clips. */
enum class TransformProperty(
    val label: String,
    val min: Float,
    val max: Float,
    val default: Float,
    val unit: String,
) {
    POSITION_X("Position X", -1f, 1f, 0f, ""),
    POSITION_Y("Position Y", -1f, 1f, 0f, ""),
    SCALE("Scale", 0.1f, 4f, 1f, "×"),
    ROTATION("Rotation", -180f, 180f, 0f, "°"),
    OPACITY("Opacity", 0f, 1f, 1f, ""),
}

/** Evaluated transform at a single instant. Positions are fractions of the canvas size. */
data class TransformValues(
    val x: Float = 0f,
    val y: Float = 0f,
    val scale: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
) {
    val isIdentity: Boolean
        get() = x == 0f && y == 0f && scale == 1f && rotationDeg == 0f && opacity == 1f

    companion object {
        val IDENTITY = TransformValues()
    }
}

/**
 * Clip transform. Position is expressed as a fraction of canvas width/height (so 0.5 moves the
 * clip half a canvas to the right), which keeps projects resolution independent.
 */
@Serializable
data class Transform(
    val positionX: AnimatableProperty = AnimatableProperty(TransformProperty.POSITION_X.default),
    val positionY: AnimatableProperty = AnimatableProperty(TransformProperty.POSITION_Y.default),
    val scale: AnimatableProperty = AnimatableProperty(TransformProperty.SCALE.default),
    val rotation: AnimatableProperty = AnimatableProperty(TransformProperty.ROTATION.default),
    val opacity: AnimatableProperty = AnimatableProperty(TransformProperty.OPACITY.default),
) {
    fun evaluate(localUs: Long): TransformValues = TransformValues(
        x = positionX.valueAt(localUs),
        y = positionY.valueAt(localUs),
        scale = scale.valueAt(localUs),
        rotationDeg = rotation.valueAt(localUs),
        opacity = opacity.valueAt(localUs).coerceIn(0f, 1f),
    )

    operator fun get(property: TransformProperty): AnimatableProperty = when (property) {
        TransformProperty.POSITION_X -> positionX
        TransformProperty.POSITION_Y -> positionY
        TransformProperty.SCALE -> scale
        TransformProperty.ROTATION -> rotation
        TransformProperty.OPACITY -> opacity
    }

    fun with(property: TransformProperty, value: AnimatableProperty): Transform = when (property) {
        TransformProperty.POSITION_X -> copy(positionX = value)
        TransformProperty.POSITION_Y -> copy(positionY = value)
        TransformProperty.SCALE -> copy(scale = value)
        TransformProperty.ROTATION -> copy(rotation = value)
        TransformProperty.OPACITY -> copy(opacity = value)
    }

    fun map(block: (AnimatableProperty) -> AnimatableProperty): Transform = Transform(
        positionX = block(positionX),
        positionY = block(positionY),
        scale = block(scale),
        rotation = block(rotation),
        opacity = block(opacity),
    )

    /** Sorted distinct keyframe times across all properties, for drawing keyframe markers. */
    fun keyframeTimes(): List<Long> =
        TransformProperty.entries.flatMap { p -> this[p].keyframes.map { it.timeUs } }.distinct().sorted()

    val isAnimated: Boolean get() = TransformProperty.entries.any { this[it].isAnimated }

    companion object {
        /** An unanimated transform holding [v]. */
        fun static(v: TransformValues): Transform = Transform(
            positionX = AnimatableProperty(v.x),
            positionY = AnimatableProperty(v.y),
            scale = AnimatableProperty(v.scale),
            rotation = AnimatableProperty(v.rotationDeg),
            opacity = AnimatableProperty(v.opacity),
        )
    }
}
