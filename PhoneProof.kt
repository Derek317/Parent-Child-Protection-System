package app.family.igguard

import android.content.Context
import android.content.pm.PackageManager
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Android key attestation of the child's signing key: a certificate chain in which the phone's secure hardware states that it made this
 * key for this pairing, for a Convoy app signed by us, on a locked phone that started unmodified Android. Many ordinary phones cannot give
 * one, so the parent is only told; pairing never depends on it.
 * shortcut: Google's list of withdrawn hardware keys is not consulted (it would need a connection to Google), upgrade when the relay can serve it.
 */
object PhoneProof {
    const val FIELD = "phone_proof"
    private const val MAX_CERTIFICATES = 8
    private const val MAX_BYTES = 16 * 1024
    private const val ATTESTATION = "1.3.6.1.4.1.11129.2.1.17"
    private const val PROVISIONING = "1.3.6.1.4.1.11129.2.1.30"
    private const val RELEASE_CERTIFICATE = "0eb6f30787c2d6dc23136a28cfd7a08a7956e5fe0565ba142f6711be38ca3f0e"
    private val packages = setOf("app.family.igguard", "app.family.convoy")
    /** SHA-256 of the public keys (SPKI) of https://android.googleapis.com/attestation/root: the RSA root and the P-384 root of 2025. */
    internal val GOOGLE_ROOTS = setOf("feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae",
        "3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec")
    /** Test hook. */
    internal var roots = GOOGLE_ROOTS

    /** What the child's key is made for: the secret of this one QR code and the parent's key. */
    fun challenge(qrSecret: String, parentKey: String): ByteArray = sha256("igguard-phone-proof-v1\n$qrSecret\n$parentKey".toByteArray(Charsets.UTF_8))

    /** [chain] as text for the child's first signed record, or null when there is nothing worth sending. */
    fun encode(chain: List<ByteArray>): String? =
        chain.takeIf { it.size in 2..MAX_CERTIFICATES && it.sumOf(ByteArray::size) <= MAX_BYTES }?.joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    /** True only when every part holds; anything missing, unknown, too large or malformed is "not proven". Never throws. */
    fun proves(text: String?, challenge: ByteArray, childKey: String, signers: Set<String>, now: Long = System.currentTimeMillis()): Boolean = try {
        text != null && text.length <= MAX_BYTES * 2 && text.count { it == '.' } < MAX_CERTIFICATES && check(text, challenge, childKey, signers, now)
    } catch (_: Exception) { false }

    private fun check(text: String, challenge: ByteArray, childKey: String, signers: Set<String>, now: Long): Boolean {
        val raw = text.split('.').map { Base64.getUrlDecoder().decode(it) }
        if (raw.size < 2 || raw.sumOf { it.size } > MAX_BYTES) return false
        val factory = CertificateFactory.getInstance("X.509")
        val chain = raw.map { factory.generateCertificate(ByteArrayInputStream(it)) as X509Certificate }
        if (hex(sha256(chain.last().publicKey.encoded)) !in roots) return false
        for (i in chain.indices) chain[i].verify(chain[minOf(i + 1, chain.lastIndex)].publicKey)
        // Only the hardware may speak, and only about the child's key: an attested key that signs a further certificate proves nothing.
        val issuers = chain.drop(1)
        if (issuers.any { it.basicConstraints < 0 || it.getExtensionValue(ATTESTATION) != null }) return false
        // Google: certificates provisioned over the network must be in date; the older factory ones stay trusted past their date.
        if (issuers.any { it.getExtensionValue(PROVISIONING) != null }) issuers.forEach { it.checkValidity(java.util.Date(now)) }
        if (FamilySecurity.canonicalKeyText(Base64.getUrlEncoder().encodeToString(chain[0].publicKey.encoded)) != childKey) return false

        val description = Der.read(Der.read(chain[0].getExtensionValue(ATTESTATION) ?: return false).content()).children()
        val hardware = 1L..2L // trusted environment or StrongBox; 0 is software
        if (description[1].number() !in hardware || description[3].number() !in hardware) return false
        if (!MessageDigest.isEqual(description[4].content(), challenge)) return false
        val boot = (description[7].tagged(704) ?: return false).children()
        if (boot[1].number() == 0L || boot[2].number() != 0L) return false // locked, and started as verified
        val app = Der.read((description[6].tagged(709) ?: description[7].tagged(709) ?: return false).content()).children()
        val names = app[0].children().map { String(it.children()[0].content(), Charsets.UTF_8) }
        val signedBy = app[1].children().map { hex(it.content()) }
        return names.isNotEmpty() && packages.containsAll(names) && signedBy.isNotEmpty() && (signers + RELEASE_CERTIFICATE).containsAll(signedBy)
    }

    /** This app's own signing certificates: a store may sign with a key of its own, and both phones then carry the same one. */
    @Suppress("DEPRECATION")
    fun ownSigners(ctx: Context): Set<String> = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures.orEmpty().map { hex(sha256(it.toByteArray())) }.toSet()
    } catch (_: Exception) { emptySet() }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    /** One DER element inside [bytes]; every length is checked against its parent, and reading past the end throws. */
    private class Der(private val bytes: ByteArray, private val tag: Int, private val from: Int, private val until: Int) {
        fun content(): ByteArray = bytes.copyOfRange(from, until)
        fun number(): Long { require(until - from in 1..8); return content().fold(0L) { value, b -> (value shl 8) or (b.toLong() and 255) } }
        fun children(): List<Der> { val found = mutableListOf<Der>(); var at = from; while (at < until) found += at(bytes, at, until).also { at = it.until }; return found }
        /** The content of the explicit context tag [number]. */
        fun tagged(number: Int): Der? = children().firstOrNull { it.tag == number }?.children()?.single()
        companion object {
            fun read(bytes: ByteArray): Der = at(bytes, 0, bytes.size).also { require(it.until == bytes.size) }
            /** [tag] is the number of a context tag, and -1 for every other element. */
            private fun at(bytes: ByteArray, start: Int, end: Int): Der {
                var i = start
                fun next(): Int { require(i < end); return bytes[i++].toInt() and 255 }
                val first = next(); var tag = first and 31
                if (tag == 31) { tag = 0; do { val b = next(); tag = (tag shl 7) or (b and 127); require(tag < 1 shl 16) } while (b >= 128) }
                var length = next()
                if (length >= 128) { val size = length and 127; require(size in 1..3); length = 0; repeat(size) { length = (length shl 8) or next() } }
                require(length <= end - i)
                return Der(bytes, if (first and 0xC0 == 0x80) tag else -1, i, i + length)
            }
        }
    }
}
