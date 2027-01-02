package dev.sweepwave.poc.recording

import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Saving and loading recordings in one app folder (rule D1). Blocking, plain
 * java.io; call from a background thread, never the main thread.
 */
class RecordingFiles(private val dir: File) {
    companion object {
        const val MAX_FILES = 10
    }

    /** Only the saved *.csv files, newest name first. Creates nothing. */
    fun list(): List<File> {
        val found = dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") } ?: return emptyList()
        return found.sortedByDescending { it.name }
    }

    /** Deletes leftover *.part files, for example after a process death. */
    fun clean() {
        val parts = dir.listFiles { f -> f.name.endsWith(".part") } ?: return
        for (p in parts) p.delete()
    }

    /**
     * Writes `name.csv` under a temporary name, reads it back, compares it and
     * renames. The .part file is deleted on every failure.
     */
    fun save(name: String, recording: Recording): File {
        if (name.isEmpty() || name.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '-' && it != '_' })
            throw IOException("File name may only contain letters, digits, '-' and '_': $name")
        if (!dir.isDirectory && !dir.mkdirs())
            throw IOException("Cannot create the folder: ${dir.path}")
        if (File(dir, "$name.csv").exists())
            throw IOException("A recording with this name exists: $name")
        if (list().size >= MAX_FILES)
            throw IOException("At most $MAX_FILES recordings can be saved")
        val part = File(dir, "$name.part")
        val target = File(dir, "$name.csv")
        try {
            part.outputStream().use { out ->
                recording.writeTo(out)
                out.flush()
                out.fd.sync()
            }
            val back = load(part)
            if (!back.sameAs(recording))
                throw IOException("The written file does not match the recording: $name")
            if (!part.renameTo(target))
                throw IOException("Cannot rename the temporary file to $name.csv")
            return target
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    /** The whole recording in [file], or a [RecordingException]; there is no partial result. */
    fun load(file: File): Recording = file.inputStream().use { Recording.read(it) }

    /** Checks the whole file first, then copies its bytes; flushes but does not close [out]. */
    fun copyTo(file: File, out: OutputStream) {
        file.inputStream().use { Recording.read(it) }
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }
}