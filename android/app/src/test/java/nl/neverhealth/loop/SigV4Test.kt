package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SigV4Test {
    @Test
    fun matchesBotocore() {
        // Reference produced by botocore's S3SigV4Auth for the same request (fake credentials).
        val headers = SigV4.signPut(
            host = "acc123.r2.cloudflarestorage.com",
            path = "/neverhealth/raw/ble_sleep/2026-11-12.json.nh",
            body = "NH1\nhello".toByteArray(),
            accessKeyId = "AKIDEXAMPLE",
            secretAccessKey = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY",
            amzDate = "20261109T120000Z",
        )
        assertEquals("88a8873933f0486a8901aa59e08b52b092e28e15f1de2dd64e5091ebdb4dde7d", headers["x-amz-content-sha256"])
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261109/auto/s3/aws4_request, " +
                "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date, " +
                "Signature=edc10a56104715d56435518663c901a4470472273dee3acc90db0ca4b019b0ad",
            headers["Authorization"],
        )
    }

    @Test
    fun theConditionIsSigned() {
        // References from botocore, for the same request with one more header.
        for ((condition, signature) in listOf(
            ("if-none-match" to "*") to "a7cbb85bf743ac6bead2ec81be8eb0afa1f1e4508e958743367ae26bf87645c7",
            ("if-match" to "\"abc123\"") to "f04642d6fb751bbd5d20b8818b2d1849495e12079ca051b7dcd4c69338bb84f8",
        )) {
            val headers = SigV4.signPut(
                "acc123.r2.cloudflarestorage.com", "/neverhealth/raw/ble_sleep/2026-11-12.json.nh", "NH1\nhello".toByteArray(),
                "AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "20261109T120000Z", condition = condition,
            )
            assertEquals(condition.second, headers[condition.first])
            assertEquals(signature, headers["Authorization"]!!.substringAfter("Signature="))
        }
    }

    /** R2Client against a local socket: the header on the wire, the etag, and what a refusal is. */
    @Test
    fun aRefusedConditionIsNoFailedUpload() {
        val requests = mutableListOf<String>()
        fun put(answer: String, condition: PutIf, body: String = ""): Result<String?> = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val thread = kotlin.concurrent.thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    requests += generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.joinToString("\n")
                    repeat(4) { input.read() } // the body
                    socket.getOutputStream().write("HTTP/1.1 $answer\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                }
            }
            val cfg = Config("http://127.0.0.1:${server.localPort}", "bucket", "id", "secret", "", "")
            runCatching { R2Client(cfg).put("raw/ble_sleep/x.json.nh", "NH1\n".toByteArray(), condition) }.also { thread.join() }
        }
        assertEquals("\"e1\"", put("200 OK\r\nETag: \"e1\"", PutIf.Absent).getOrThrow())
        assertTrue(requests.last().contains("if-none-match: *"))
        assertTrue(put("412 Precondition Failed", PutIf.Unchanged("\"e1\"")).exceptionOrNull() is PutRefused)
        assertTrue(requests.last().contains("if-match: \"e1\""))
        fun error(code: String) = "<?xml version=\"1.0\"?><Error><Code>$code</Code><Message>x</Message></Error>"
        assertTrue(put("409 Conflict", PutIf.Absent, error("ObjectLockedByBucketPolicy")).exceptionOrNull() is PutRefused)
        // Each other error keeps the file in the outbox, also a 409 for a different write at the same time.
        for (text in listOf("", error("OperationAborted"), error("ConditionalRequestConflict"))) {
            val busy = put("409 Conflict", PutIf.Absent, text).exceptionOrNull()
            assertTrue(text, busy is java.io.IOException && busy !is PutRefused)
        }
        val denied = put("403 Forbidden", PutIf.Absent).exceptionOrNull()
        assertTrue(denied is java.io.IOException && denied !is PutRefused)
    }
}
