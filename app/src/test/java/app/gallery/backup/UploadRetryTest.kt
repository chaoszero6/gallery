package app.gallery.backup

import app.gallery.data.db.UploadRecord
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UploadRetryTest {
    private val rec = UploadRecord(1, UploadRecord.UPLOADING, "/P/v.mp4", size = 1000)

    @Test fun `a dropped connection keeps the chunks already sent`() {
        val next = UploadRetry.afterError(rec.copy(attempts = 4), rec.copy(chunkSession = "s", nextChunk = 40), "timeout", refused = false)
        assertThat(next.status).isEqualTo(UploadRecord.QUEUED)
        assertThat(next.chunkSession).isEqualTo("s")
        assertThat(next.nextChunk).isEqualTo(40)
        assertThat(next.attempts).isEqualTo(1) // it got further, so the count starts again
    }

    @Test fun `gives up only after many attempts without progress`() {
        var r = rec
        repeat(UploadRetry.MAX_ATTEMPTS - 1) { r = UploadRetry.afterError(r, r, "timeout", refused = false) }
        assertThat(r.status).isEqualTo(UploadRecord.QUEUED)
        assertThat(UploadRetry.afterError(r, r, "timeout", refused = false).status).isEqualTo(UploadRecord.FAILED)
    }

    @Test fun `a refused file fails, a refused session starts afresh`() {
        assertThat(UploadRetry.afterError(rec, rec, "HTTP 403", refused = true).status).isEqualTo(UploadRecord.FAILED)
        val s = rec.copy(chunkSession = "s", nextChunk = 5)
        val next = UploadRetry.afterError(s, s, "HTTP 404", refused = true)
        assertThat(next.status).isEqualTo(UploadRecord.QUEUED)
        assertThat(next.chunkSession).isNull()
        assertThat(next.nextChunk).isEqualTo(1)
    }
}
