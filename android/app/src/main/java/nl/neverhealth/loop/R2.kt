package nl.neverhealth.loop

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** AWS Signature V4 for a single-object PUT, as R2's S3 API expects (region "auto"). */
object SigV4 {
    const val CONTENT_TYPE = "application/octet-stream"
    private val AMZ_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    fun amzDate(now: Instant = Instant.now()): String = AMZ_DATE.format(now)

    /**
     * Headers to add to the request. [path] is the already URI-encoded path, e.g. /bucket/raw/x.json.nh.
     * [condition]: the name (lowercase) and the value of a header such as if-match, signed like the others.
     */
    fun signPut(
        host: String, path: String, body: ByteArray, accessKeyId: String, secretAccessKey: String,
        amzDate: String, region: String = "auto", condition: Pair<String, String>? = null,
    ): Map<String, String> {
        val day = amzDate.substring(0, 8)
        val payloadHash = sha256Hex(body)
        val headers = sortedMapOf(
            "content-type" to CONTENT_TYPE, "host" to host, "x-amz-content-sha256" to payloadHash, "x-amz-date" to amzDate,
        )
        condition?.let { (name, value) -> headers[name] = value }
        val signedHeaders = headers.keys.joinToString(";")
        val canonicalRequest = listOf(
            "PUT", path, "",
            headers.entries.joinToString("") { (name, value) -> "$name:$value\n" },
            signedHeaders, payloadHash,
        ).joinToString("\n")
        val scope = "$day/$region/s3/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${sha256Hex(canonicalRequest.toByteArray())}"
        var key = hmac("AWS4$secretAccessKey".toByteArray(), day)
        for (part in listOf(region, "s3", "aws4_request")) key = hmac(key, part)
        val signature = hmac(key, stringToSign).joinToString("") { "%02x".format(it) }
        return mapOf(
            "Authorization" to "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope, SignedHeaders=$signedHeaders, Signature=$signature",
            "x-amz-date" to amzDate,
            "x-amz-content-sha256" to payloadHash,
        ) + listOfNotNull(condition)
    }

    private fun hmac(key: ByteArray, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data.toByteArray())
        }
}

/** When a PUT may write the object. */
sealed interface PutIf {
    data object Always : PutIf
    /** There is no object with this name. */
    data object Absent : PutIf
    /** The object is still the version with this etag. */
    data class Unchanged(val etag: String) : PutIf
}

/** There is an object with this name, and the condition or a lock rule protects it. It did not change. */
class PutRefused(name: String) : IOException("Upload $name geweigerd: er staat een andere versie")

/** The bucket, as far as the phone uses it: it only writes. */
interface ObjectStore {
    /** Write an object. Returns its etag, or null when the answer has none. Throws [PutRefused]. */
    fun put(name: String, body: ByteArray, condition: PutIf): String?
}

class R2Client(private val cfg: Config) : ObjectStore {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override fun put(name: String, body: ByteArray, condition: PutIf): String? {
        val header = when (condition) {
            PutIf.Always -> null
            PutIf.Absent -> "if-none-match" to "*"
            is PutIf.Unchanged -> "if-match" to condition.etag
        }
        val url = "${cfg.endpoint.trimEnd('/')}/${cfg.bucket}/$name".toHttpUrl()
        val headers = SigV4.signPut(url.host, url.encodedPath, body, cfg.accessKeyId, cfg.secretAccessKey, SigV4.amzDate(), condition = header)
        val request = Request.Builder().url(url).put(body.toRequestBody(SigV4.CONTENT_TYPE.toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty()
                // 412: the condition failed. A 409 with a different code (a different write at the same time) says
                // nothing about the object: the file stays in the outbox for the next upload.
                val locked = resp.code == 409 && "<Code>ObjectLockedByBucketPolicy</Code>" in text
                if (header != null && (resp.code == 412 || locked)) throw PutRefused(name)
                throw IOException("Upload $name: HTTP ${resp.code} ${text.take(300)}")
            }
            return resp.header("ETag") // with its quotes, as If-Match needs it
        }
    }
}
