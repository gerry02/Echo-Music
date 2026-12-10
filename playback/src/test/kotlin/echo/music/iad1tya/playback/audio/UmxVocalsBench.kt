package echo.music.iad1tya.playback.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assume.assumeTrue
import org.junit.Test

/** -Pmix.vocals=<folder>: the voice of each song's last 40 s apart, its ranges against Silero's, timed. */
class UmxVocalsBench {
  private val rate = 48_000

  @Test
  fun bench() {
    val dir = System.getProperty("mix.vocals")
    assumeTrue(dir != null)
    val umx = UmxVocals(File("../app/src/main/assets/vocals_umxhq_int8.onnx").readBytes())
    val silero = SileroVocalDetector(File("src/main/assets/silero/silero_vad.onnx").readBytes())
    val out = File("../../mixbench-out/vocals").apply { mkdirs() }
    val exts = setOf("mp3", "flac", "m4a", "opus", "webm", "ogg", "wav")
    for (f in File(dir!!).listFiles { f -> f.extension.lowercase() in exts }!!.sortedBy { it.name }.take(8)) {
      val x = decode(f.path)
      val frames = x.size / 2
      val from = maxOf(0, frames - 40 * rate)
      val piece = x.copyOfRange(from * 2, frames * 2)
      val t0 = System.nanoTime()
      val s = umx.split(piece, rate)!!
      val ms = (System.nanoTime() - t0) / 1e6
      val u = umx.ranges(s)
      val mono = MonoPcm(FloatArray(piece.size / 2) { (piece[it * 2] + piece[it * 2 + 1]) / 2 }, rate)
      val sv = silero.vocals(mono)
      fun show(r: List<LongRange>) = r.joinToString(" ") { "%.1f-%.1f".format(it.first / 1000.0, it.last / 1000.0) }
      println("VOX ${f.name.take(40)}: split 40 s in %.0f ms; umx [${show(u)}]; silero [${show(sv)}]".format(ms))
      writeWav(File(out, f.nameWithoutExtension.take(40) + ".vocals.wav"), s.vocals)
      writeWav(File(out, f.nameWithoutExtension.take(40) + ".rest.wav"), s.rest)
    }
  }

  private fun decode(path: String): FloatArray {
    val proc = ProcessBuilder("ffmpeg", "-v", "error", "-i", path, "-f", "s16le", "-ac", "2", "-ar", "$rate", "-")
      .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val bytes = proc.inputStream.readBytes()
    check(proc.waitFor() == 0)
    val sh = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(sh.remaining()) { sh.get(it) / 32768f }
  }

  private fun writeWav(file: File, x: FloatArray) {
    val data = ByteBuffer.allocate(x.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (v in x) data.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
    RandomAccessFile(file, "rw").use { f ->
      f.setLength(0)
      val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
      h.put("RIFF".toByteArray()).putInt(36 + x.size * 2).put("WAVE".toByteArray())
      h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
      h.put("data".toByteArray()).putInt(x.size * 2)
      f.write(h.array())
      f.write(data.array())
    }
  }
}
