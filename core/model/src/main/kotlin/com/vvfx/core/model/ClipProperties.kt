package com.vvfx.core.model

/** Points at one animatable property of a clip: a transform property or an effect parameter. */
sealed interface PropertyRef {
    data class TransformProp(val property: TransformProperty) : PropertyRef
    data class EffectParam(val effectId: String, val key: String) : PropertyRef
}

/** An animated property of a clip, as the graph editor lists it. */
data class AnimatedProperty(
    val ref: PropertyRef,
    val label: String,
    val property: AnimatableProperty,
    /** Unit suffix for readouts, e.g. "°". */
    val unit: String,
)

/** Generic access to a clip's animatable properties, for the graph editor. */
object ClipProperties {

    /** Every property of [clip] with at least one keyframe, transform first, then effects in stack order. */
    fun animated(clip: Clip): List<AnimatedProperty> {
        val out = mutableListOf<AnimatedProperty>()
        clip.transformOrNull?.let { t ->
            TransformProperty.entries.forEach { p ->
                if (t[p].isAnimated) out += AnimatedProperty(PropertyRef.TransformProp(p), p.label, t[p], p.unit)
            }
        }
        clip.effectsOrNull?.forEach { e ->
            e.type.params.forEach { spec ->
                if (e.isAnimated(spec.key)) {
                    out += AnimatedProperty(PropertyRef.EffectParam(e.id, spec.key), "${e.type.label} · ${spec.label}", e.property(spec.key), if (spec.key == "hue") "°" else "")
                }
            }
        }
        return out
    }

    fun get(clip: Clip, ref: PropertyRef): AnimatableProperty? = when (ref) {
        is PropertyRef.TransformProp -> clip.transformOrNull?.get(ref.property)
        is PropertyRef.EffectParam -> clip.effectsOrNull?.firstOrNull { it.id == ref.effectId }?.property(ref.key)
    }

    /** [clip] with the property at [ref] replaced; unchanged if the clip has no such property. */
    fun set(clip: Clip, ref: PropertyRef, value: AnimatableProperty): Clip = when (ref) {
        is PropertyRef.TransformProp -> clip.transformOrNull?.let { clip.withTransform(it.with(ref.property, value)) } ?: clip
        is PropertyRef.EffectParam -> {
            val effects = clip.effectsOrNull
            if (effects == null) {
                clip
            } else {
                val updated = EffectStack.update(effects, ref.effectId) { it.withProperty(ref.key, value) }
                when (clip) {
                    is MediaClip -> clip.copy(effects = updated)
                    is EffectClip -> clip.copy(effects = updated)
                    else -> clip
                }
            }
        }
    }
}
