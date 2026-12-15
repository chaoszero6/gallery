package app.gallery.search

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The embeddings of every indexed item, held in memory for search.
 *
 * A library with a Nextcloud account can have tens of thousands of items. Kept as one FloatArray
 * each (2 KB plus the database row it was read from) they did not fit in the app's memory, and
 * search failed with OutOfMemoryError. Here each vector takes two bytes per dimension (half the
 * size, 1 KB for CLIP) in a few large arrays: each value is stored as a 16-bit fraction of the
 * vector's largest component, which changes a similarity by less than 0.0001.
 */
internal class EmbeddingTable(private val dim: Int) {
    private val chunks = ArrayList<ShortArray>()
    /** Multiplier that turns a stored number back into the value; 0 marks an item without a vector. */
    private var scales = FloatArray(CHUNK)

    var size = 0
        private set

    /** Adds the next item. [blob] is the vector as stored in the database (see [ClipModel.toBytes]), or null. */
    fun add(blob: ByteArray?) {
        val i = size
        if (i == scales.size) scales = scales.copyOf(i * 2)
        if (i / CHUNK == chunks.size) chunks += ShortArray(CHUNK * dim)
        scales[i] = 0f
        size = i + 1
        if (blob == null || blob.size != dim * 4) return
        val src = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        var max = 0f
        for (j in 0 until dim) {
            val a = abs(src.getFloat(j * 4))
            if (!(a <= Float.MAX_VALUE)) return // NaN or infinite: unusable
            if (a > max) max = a
        }
        if (max == 0f) return
        val chunk = chunks[i / CHUNK]
        val off = (i % CHUNK) * dim
        val toStored = Short.MAX_VALUE / max
        for (j in 0 until dim) chunk[off + j] = (src.getFloat(j * 4) * toStored).roundToInt().toShort()
        scales[i] = max / Short.MAX_VALUE
    }

    /** Dot product of every item with [query]; NaN for items without a vector. */
    fun similarities(query: FloatArray): FloatArray {
        require(query.size == dim) { "query has ${query.size} values, expected $dim" }
        val out = FloatArray(size)
        for (i in 0 until size) {
            val scale = scales[i]
            if (scale == 0f) { out[i] = Float.NaN; continue }
            val chunk = chunks[i / CHUNK]
            val off = (i % CHUNK) * dim
            var s = 0f
            for (j in 0 until dim) s += chunk[off + j] * query[j]
            out[i] = s * scale
        }
        return out
    }

    private companion object {
        /** Vectors per array (2 MB each for CLIP's 512 dimensions). */
        const val CHUNK = 2048
    }
}
