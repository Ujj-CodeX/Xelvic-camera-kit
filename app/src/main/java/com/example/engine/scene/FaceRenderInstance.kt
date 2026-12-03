package com.example.engine.scene

import com.example.engine.signal.FaceState

/**
 * One face's render-time instance of a shared [CompiledEffect].
 *
 * The effect's static compiled data is shared; `effect.signalBus`, `effect.behaviorRunner` and
 * `effect.propertySlots` are per-face for instances above zero. `evaluator` holds this face's world
 * matrices/visibility.
 */
data class FaceRenderInstance(
    val effect: CompiledEffect,
    val faceState: FaceState,
    val evaluator: SceneEvaluator
)
