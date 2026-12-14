package vn.tung.facedemo

import android.content.Context

/** Saved faces: name -> list of embeddings, persisted in SharedPreferences. */
class FaceStore(ctx: Context) {
    data class Match(val name: String?, val score: Float)

    private val prefs = ctx.getSharedPreferences("faces", Context.MODE_PRIVATE)
    private val faces = mutableMapOf<String, MutableList<FloatArray>>()

    init {
        reload()
    }

    @Synchronized
    fun reload() {
        faces.clear()
        prefs.getString(KEY, "")!!.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split('\t', limit = 2)
            if (parts.size == 2) {
                val (name, vec) = parts
                faces.getOrPut(name) { mutableListOf() } += vec.split(',').map { it.toFloat() }.toFloatArray()
            }
        }
    }

    val size @Synchronized get() = faces.size

    @Synchronized
    fun totalSamples(): Int = faces.values.sumOf { it.size }

    @Synchronized
    fun entries(): Map<String, Int> = faces.mapValues { it.value.size }

    @Synchronized
    fun add(name: String, embedding: FloatArray) {
        faces.getOrPut(name) { mutableListOf() } += embedding
        save()
    }

    @Synchronized
    fun remove(name: String) {
        faces.remove(name)
        save()
    }

    @Synchronized
    fun clear() {
        faces.clear()
        save()
    }

    /** Best cosine similarity against every saved embedding (embeddings are unit vectors). */
    @Synchronized
    fun match(e: FloatArray): Match {
        var best = Match(null, 0f)
        for ((name, list) in faces) for (v in list) {
            var dot = 0f
            for (i in v.indices) dot += v[i] * e[i]
            if (dot > best.score) best = Match(name, dot)
        }
        return best
    }

    private fun save() {
        val text = faces.flatMap { (name, list) -> list.map { "$name\t${it.joinToString(",")}" } }
            .joinToString("\n")
        prefs.edit().putString(KEY, text).apply()
    }

    private companion object { const val KEY = "embeddings" }
}
