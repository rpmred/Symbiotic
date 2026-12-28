package ai.symbiotic.core.host

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal fun moveInto(from: File, to: File) {
  Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

/** Readers see the old text or the new text, never part of either, even after a crash. */
fun writeAtomically(target: File, text: String) {
  target.parentFile?.mkdirs()
  val temp = File(target.parentFile, "${target.name}.tmp")
  temp.outputStream().use {
    it.write(text.encodeToByteArray())
    it.fd.sync()
  }
  Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
