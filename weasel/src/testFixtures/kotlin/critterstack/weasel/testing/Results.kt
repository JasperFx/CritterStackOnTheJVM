package critterstack.weasel.testing

import critterstack.weasel.*

import java.io.File

/** Measured evidence lands in build/spike-results/<name>.md, which FINDINGS.md quotes. */
object Results {
    private val dir = File("build/spike-results").apply { mkdirs() }
    private val started = HashSet<String>()

    @Synchronized
    fun line(name: String, text: String) {
        val f = File(dir, "$name.md")
        if (started.add(name)) f.writeText("")
        f.appendText(text + "\n")
        println("[$name] $text")
    }
}
