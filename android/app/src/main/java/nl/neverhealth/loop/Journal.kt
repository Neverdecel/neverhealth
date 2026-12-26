package nl.neverhealth.loop

import java.io.File

/** The journals of trainings that Android stopped, or that the app could not save (docs/phone-app.md, "The record"). */
object Journal {
    /** The journal of the running training. */
    const val ACTIVE = "active.jsonl"
    private const val KEPT = "kept-"

    /**
     * [save] what each journal in [dir] holds, and then delete it. A journal that gives an error, also too little memory,
     * stays for the next start of the app or of a training. The others go on.
     */
    fun recover(dir: File, disk: Disk = Disk(), log: (String) -> Unit, save: (Recorder) -> Unit) {
        for (file in dir.listFiles { f -> f.name == ACTIVE || f.name.startsWith(KEPT) }.orEmpty().sortedBy { it.name }) {
            runCatching {
                orNoMemory {
                    val rec = Recorder.fromJournal(disk.read(file).bufferedReader().use { it.readLines() })
                    if (rec != null && rec.hrs.isNotEmpty()) {
                        save(rec)
                        log("Training van ${rec.start} hersteld uit het dagboek: ${rec.hrs.size} s")
                    }
                }
                disk.delete(file)
            }.onFailure { log("Training herstellen mislukt, het dagboek blijft: ${it.javaClass.simpleName} ${it.message}") }
        }
    }

    /** Before a new training: a journal that is still there gets a different name, thus the new one does not replace it. */
    fun setAside(dir: File, disk: Disk = Disk(), now: Long = System.currentTimeMillis()) {
        val file = File(dir, ACTIVE)
        if (file.exists()) disk.rename(file, generateSequence(now) { it + 1 }.map { File(dir, "$KEPT$it.jsonl") }.first { !it.exists() })
    }
}
