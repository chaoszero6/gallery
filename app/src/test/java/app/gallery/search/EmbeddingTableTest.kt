package app.gallery.search

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

class EmbeddingTableTest {
    private val dim = 512

    private fun bytes(v: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { bb.putFloat(it) }
        return bb.array()
    }

    private fun normalized(v: FloatArray): FloatArray {
        val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(v.size) { v[it] / n }
    }

    /** Shaped like a CLIP embedding: small values everywhere and one large component. */
    private fun vector(rnd: Random) = normalized(FloatArray(dim) { rnd.nextGaussian().toFloat() }.also { it[rnd.nextInt(dim)] = 12f })

    private fun dot(a: FloatArray, b: FloatArray): Float = a.indices.sumOf { (a[it] * b[it]).toDouble() }.toFloat()

    @Test fun similaritiesMatchExactDotProducts() {
        val rnd = Random(7)
        val vectors = List(5000) { vector(rnd) } // more than one internal array
        val table = EmbeddingTable(dim)
        vectors.forEach { table.add(bytes(it)) }
        assertThat(table.size).isEqualTo(vectors.size)
        val query = vector(rnd)
        val sims = table.similarities(query)
        var worst = 0f
        for (i in vectors.indices) worst = maxOf(worst, abs(sims[i] - dot(vectors[i], query)))
        assertWithMessage("largest error").that(worst).isLessThan(1e-4f)
        // An item compared with itself scores 1.
        assertThat(table.similarities(vectors[4321])[4321]).isWithin(1e-4f).of(1f)
    }

    @Test fun itemsWithoutAUsableVectorGiveNaN() {
        val table = EmbeddingTable(dim)
        val v = vector(Random(1))
        table.add(null)
        table.add(bytes(v))
        table.add(ByteArray(40)) // wrong length
        table.add(bytes(FloatArray(dim))) // all zeros
        table.add(bytes(FloatArray(dim) { if (it == 3) Float.NaN else 0.1f }))
        table.add(bytes(v))
        val sims = table.similarities(v)
        assertThat(sims.map { it.isNaN() }).containsExactly(true, false, true, true, true, false).inOrder()
        assertThat(sims[5]).isWithin(1e-4f).of(1f)
    }

    /** With real CLIP vectors (the fixtures of the on-device model test). */
    @Test fun realEmbeddingsKeepTheirScores() {
        val file = File("src/androidTest/assets/clip_expected.json")
        assumeTrue("run tools/export_clip.py first", file.exists())
        val json = Json.parseToJsonElement(file.readText()) as JsonObject
        fun vec(a: JsonArray) = FloatArray(a.size) { a[it].jsonPrimitive.float }
        val image = vec(json["image"] as JsonArray)
        val table = EmbeddingTable(dim)
        table.add(bytes(image))
        for ((text, v) in json["text"]!!.jsonObject) {
            val query = vec(v as JsonArray)
            assertWithMessage(text).that(table.similarities(query)[0]).isWithin(1e-4f).of(dot(image, query))
        }
    }
}
