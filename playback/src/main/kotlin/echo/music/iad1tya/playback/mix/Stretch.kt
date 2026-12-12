package echo.music.iad1tya.playback.mix

/**
 * A time stretcher fed the input in order: [TimeStretcher] (WSOLA) in the app; the PC bench can
 * plug another in to compare (see [BlendRenderer.benchStretch]).
 */
interface Stretch {
  /** Input frames per output frame: above 1 plays faster. */
  var speed: Double

  /** Where the tempo puts the next output frame in the input (frames, fractional). */
  val nominalInputPosition: Double

  /** [frames] interleaved frames of [input] from [offset] (samples) in; what is ready out. */
  fun process(input: FloatArray, offset: Int, frames: Int): FloatArray
}
