// SPDX-License-Identifier: GPL-3.0-only
package dev.vibeboard

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The repository is meant to be public. Nothing derived from the maintainer's own typing, devices or development machines belongs in it:
 * no storage bucket or machine names, no host paths, no export file names, no device model. This test fails when one of those patterns
 * appears in the docs, the sources or the string resources (third-party code and build output are not looked at). The patterns are
 * written in pieces so that this file does not match itself.
 */
class PrivateDataGuardTest {
    private val appDir = File(".").absoluteFile.let { if (File(it, "src/main").isDirectory) it else File(it, "app") }.canonicalFile
    private val root = appDir.parentFile

    private val patterns: List<Pair<String, Regex>> = listOf(
        "storage bucket" to Regex("spot" + "-batch"),
        "storage path" to Regex("g" + "s://"),
        "development machine" to Regex("\\bvb" + "(dev|emu\\w*|fix\\w*)\\b"),
        "export file name" to Regex("[Ee]xport 20" + "2\\d-"),
        "export file name" to Regex("\\.json\\.gz\\b.*20" + "2\\d-\\d\\d-\\d\\d"),
        "device model" to Regex("Pixel" + " \\d"),
        "device model" to Regex("Tensor" + " G\\d"),
        "device model" to Regex("\\bpixel" + "8\\b"),
        "host path" to Regex("/home/" + "claude"),
        "host path" to Regex("claude" + "-stuff"),
        "host path" to Regex("runs/" + "vibeboard"),
    )

    private val scanned = setOf("kt", "java", "xml", "md", "txt", "kts", "gradle", "sh")
    private val skipDirs = setOf("build", "third_party", ".git", ".gradle")

    private fun files(): List<File> {
        val tops = listOf("app/src", "engine/src", "engine-eval/src", "llm/src", "docs", "tools").map { File(root, it) } +
            listOf("README.md", "PRIVACY.md", "NOTICE", "CONTRIBUTING.md", "CHANGELOG.md", "SECURITY.md", "AI_USAGE.md").map { File(root, it) }
        return tops.filter { it.exists() }.flatMap { t ->
            t.walkTopDown().onEnter { it.name !in skipDirs }.filter { it.isFile && (it.extension in scanned || it.name == "NOTICE") }.toList()
        }.filter { it.name != "PrivateDataGuardTest.kt" }
    }

    @Test fun patternsMatchWhatTheyShould() {
        // the guard itself must work: a sample of each kind of text it is meant to catch
        val bucket = "gs" + "://spot" + "-batch-1/results"
        val hits = patterns.filter { (_, re) -> re.containsMatchIn(bucket) }
        assertTrue(hits.size == 2, "bucket text matched by ${hits.map { it.first }}")
        assertTrue(patterns.any { (_, re) -> re.containsMatchIn("worked on VM vb" + "dev today") })
        assertTrue(patterns.any { (_, re) -> re.containsMatchIn("4 on a Pixel" + " 8") })
        assertTrue(patterns.any { (_, re) -> re.containsMatchIn("the export 2026" + "-11-23c") })
        assertTrue(patterns.none { (_, re) -> re.containsMatchIn("the keyboard view's pixel grid, a Pixel launcher") })
    }

    @Test fun noPrivateDataInTheRepository() {
        val all = files()
        assertTrue(all.size > 100, "found ${all.size} files: wrong working directory?")
        val bad = mutableListOf<String>()
        for (f in all) f.readLines().forEachIndexed { i, line ->
            for ((what, re) in patterns) if (re.containsMatchIn(line)) bad += "${f.relativeTo(root).path}:${i + 1}: $what: \"${line.trim().take(80)}\""
        }
        assertTrue(bad.isEmpty(), "private data in the repository (remove it; a public justification belongs in its place):\n" + bad.joinToString("\n"))
    }

    /**
     * docs/constants-provenance.md is the registry of where the numbers come from: every `const val` of each source file it has a section for must have a
     * row there with the same value, a class and a source, and every row must name a constant that exists. A new or changed constant in those files then
     * needs its public justification written next to it.
     */
    @Test fun everyRegisteredFileHasTheProvenanceOfEachConstant() {
        val classes = setOf("public", "geometry", "simulation", "assumption", "design", "heliboard")
        val sections = LinkedHashMap<String, MutableMap<String, List<String>>>()
        var cur: MutableMap<String, List<String>>? = null
        for (l in File(root, "docs/constants-provenance.md").readLines()) {
            val h = Regex("^## (\\w+\\.kt)\\b").find(l)
            if (h != null) { cur = LinkedHashMap(); sections[h.groupValues[1]] = cur; continue }
            if (l.startsWith("## ")) { cur = null; continue }
            val c = cur ?: continue
            if (!l.startsWith("| ") || l.startsWith("| constant")) continue
            val cells = l.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }
            if (cells.size >= 4) c[cells[0].substringAfterLast('.')] = cells
        }
        assertTrue(sections.size >= 5, "registry sections: ${sections.keys}")
        val decl = Regex("^\\s*(?:private |internal )?const val ([A-Z][A-Z0-9_]*)\\s*(?::\\s*\\w+\\s*)?=\\s*(.+?)\\s*(?://.*)?$")
        val mains = listOf("app/src/main", "engine/src/main").map { File(root, it) }
        val problems = ArrayList<String>()
        for ((file, rows) in sections) {
            val src = mains.flatMap { m -> m.walkTopDown().filter { it.isFile && it.name == file }.toList() }
            if (src.size != 1) { problems += "$file: ${src.size} source files of that name"; continue }
            val seen = HashSet<String>()
            for (line in src[0].readLines()) {
                val m = decl.find(line) ?: continue
                val name = m.groupValues[1]; val value = m.groupValues[2]
                seen += name
                val r = rows[name]
                when {
                    r == null -> problems += "$file: $name = $value has no row"
                    r[1] != value -> problems += "$file: $name is $value in the code but ${r[1]} in the registry"
                    r[2] !in classes -> problems += "$file: $name has class '${r[2]}' (one of $classes)"
                    r[3].isEmpty() -> problems += "$file: $name has no source"
                }
            }
            for (n in rows.keys - seen) problems += "$file: the registry lists $n, the code has no such constant"
        }
        assertTrue(problems.isEmpty(), "docs/constants-provenance.md and the code disagree:\n" + problems.joinToString("\n"))
    }
}
