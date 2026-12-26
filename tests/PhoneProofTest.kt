package app.family.igguard

import android.app.Application
import android.widget.Button
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import javax.security.auth.x500.X500Principal

/** The statement of the child phone's secure hardware about its pairing key: every part must hold, and nothing in it can stop a pairing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneProofTest {
    private val ctx: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = LocalVault.preferences(ctx)
    private val now = System.currentTimeMillis()
    private val release = "0eb6f30787c2d6dc23136a28cfd7a08a7956e5fe0565ba142f6711be38ca3f0e"

    // ---- a small certificate writer: the layout published for Android key attestation ----
    private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { all, part -> all + part }
        val head = if (tag in 0..255) byteArrayOf(tag.toByte()) else byteArrayOf(0xBF.toByte(), (0x80 or (tag - 1000 shr 7)).toByte(), (tag - 1000 and 127).toByte())
        val size = when { body.size < 128 -> byteArrayOf(body.size.toByte()); body.size < 256 -> byteArrayOf(0x81.toByte(), body.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte()) }
        return head + size + body
    }
    private fun seq(vararg parts: ByteArray) = der(0x30, *parts)
    private fun num(value: Int, tag: Int = 2) = der(tag, byteArrayOf(value.toByte()))
    private fun octets(value: ByteArray) = der(4, value)
    private fun context(number: Int, part: ByteArray) = der(1000 + number, part) // explicit tags above 127
    private fun oid(text: String): ByteArray {
        val n = text.split('.').map { it.toInt() }; var out = byteArrayOf((n[0] * 40 + n[1]).toByte())
        for (v in n.drop(2)) { var part = byteArrayOf((v and 127).toByte()); var rest = v shr 7; while (rest > 0) { part = byteArrayOf((rest and 127 or 128).toByte()) + part; rest = rest shr 7 }; out += part }
        return der(6, out)
    }
    private fun time(ms: Long) = der(0x17, java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(ms)).toByteArray())
    private fun key(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun extension(id: String, value: ByteArray) = seq(oid(id), octets(value))
    private val ca = extension("2.5.29.19", seq(num(255, 1)))
    private fun certificate(subject: KeyPair, issuer: KeyPair, vararg extensions: ByteArray, until: Long = now + 86_400_000L): ByteArray {
        val algorithm = seq(oid("1.2.840.10045.4.3.2")); val name = X500Principal("CN=Test").encoded
        val body = seq(der(0xA0, num(2)), num(1), algorithm, name, seq(time(now - 86_400_000L * 30), time(until)), name, subject.public.encoded, der(0xA3, seq(*extensions)))
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(issuer.private); update(body); sign() }
        return seq(body, algorithm, der(3, byteArrayOf(0), signature))
    }
    private val attestation = "1.3.6.1.4.1.11129.2.1.17"
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun statement(challenge: ByteArray, level: Int = 1, locked: Int = 255, boot: Int = 0, name: String = "app.family.igguard", signer: String = release) =
        extension(attestation, seq(num(100), num(level, 10), num(100), num(level, 10), octets(challenge), octets(ByteArray(0)),
            seq(context(709, octets(seq(der(0x31, seq(octets(name.toByteArray()), num(62))), der(0x31, octets(bytes(signer))))))),
            seq(context(704, seq(octets(ByteArray(32)), num(locked, 1), num(boot, 10), octets(ByteArray(32)))))))
    private val root = key(); private val middle = key()
    private fun text(vararg chain: ByteArray) = PhoneProof.encode(chain.toList())!!
    private fun chain(childKey: KeyPair, statement: ByteArray) = arrayOf(certificate(childKey, middle, statement), certificate(middle, root, ca), certificate(root, root, ca))
    private fun textOf(pair: KeyPair) = FamilySecurity.canonicalKeyText(Base64.getUrlEncoder().encodeToString(pair.public.encoded))!!

    private val child = key(); private val challenge = PhoneProof.challenge("a".repeat(32), "parent")
    private fun proves(text: String?, challenge: ByteArray = this.challenge, key: KeyPair = child, at: Long = now) = PhoneProof.proves(text, challenge, textOf(key), emptySet(), at)
    private fun proves(statement: ByteArray) = proves(text(*chain(child, statement)))

    @Before fun reset() {
        prefs.edit().clear().commit(); ctx.deleteDatabase("family_evidence.db"); GuardEngine.forgetLivePairingsForTest(); Lang.choose(ctx, "en"); ParentUiAuthFixture.autoApprove = true
        PhoneProof.roots = setOf(MessageDigest.getInstance("SHA-256").digest(root.public.encoded).joinToString("") { "%02x".format(it) })
    }
    @After fun restore() { PhoneProof.roots = PhoneProof.GOOGLE_ROOTS; Lang.choose(ctx, "auto") }

    @Test fun onlyAStatementThatHoldsInEveryPartIsAProof() {
        assertTrue(proves(statement(challenge))); assertTrue(proves(statement(challenge, level = 2, name = "app.family.convoy")))
        assertFalse("made for another QR code", proves(statement(PhoneProof.challenge("b".repeat(32), "parent"))))
        assertFalse("software", proves(statement(challenge, level = 0))); assertFalse("unlocked", proves(statement(challenge, locked = 0)))
        for (state in 1..3) assertFalse("boot state $state", proves(statement(challenge, boot = state)))
        assertFalse("another app", proves(statement(challenge, name = "com.example.other")))
        val other = "11".repeat(32); assertFalse("another signer", proves(statement(challenge, signer = other)))
        assertTrue("a store's key, if this phone's own app has it too", PhoneProof.proves(text(*chain(child, statement(challenge, signer = other))), challenge, textOf(child), setOf(other), now))
        assertFalse("another key", proves(text(*chain(child, statement(challenge))), key = key())); assertFalse("no statement", proves(ca))
        assertFalse(proves(null as String?)); assertFalse(proves(""))
    }
    @Test fun theChainMustEndAtAPinnedRootAndOnlyTheLeafMaySpeak() {
        val good = chain(child, statement(challenge)); val stranger = key()
        assertFalse("another root", proves(text(good[0], certificate(middle, stranger, ca), certificate(stranger, stranger, ca))))
        assertFalse("not signed by the next", proves(text(good[0], certificate(middle, stranger, ca), good[2])))
        assertFalse("an issuer that is no authority", proves(text(good[0], certificate(middle, root), good[2])))
        assertFalse("an attested key that signs", proves(text(good[0], certificate(middle, root, ca, statement(challenge)), good[2])))
        PhoneProof.roots = PhoneProof.GOOGLE_ROOTS; assertFalse("only Google's roots count in the app", proves(text(*good)))
    }
    @Test fun certificatesFromTheNetworkMustBeInDateAndFactoryOnesNeedNot() {
        val leaf = certificate(child, middle, statement(challenge)); val top = certificate(root, root, ca); val yesterday = now - 86_400_000L
        assertTrue(proves(text(leaf, certificate(middle, root, ca, until = yesterday), top)))
        assertFalse(proves(text(leaf, certificate(middle, root, ca, extension("1.3.6.1.4.1.11129.2.1.30", seq(num(1))), until = yesterday), top)))
    }
    @Test fun damagedAndOversizedInputIsNoProofAndNeverThrows() {
        val good = chain(child, statement(challenge)); val whole = text(*good)
        assertNull(PhoneProof.encode(listOf(good[0]))); assertNull(PhoneProof.encode(List(9) { good[0] })); assertNull(PhoneProof.encode(listOf(ByteArray(9_000), ByteArray(9_000))))
        assertFalse(proves("A".repeat(70_000))); assertFalse(proves(List(9) { whole.substringBefore('.') }.joinToString("."))); assertFalse(proves("%%.%%"))
        for (i in good[0].indices) { val bad = good[0].clone(); bad[i] = (bad[i].toInt() xor 0x55).toByte(); assertFalse("byte $i", proves(text(bad, good[1], good[2]))) }
        for (cut in 1 until good[0].size step 7) assertFalse("cut $cut", proves(text(good[0].copyOf(cut), good[1], good[2])))
        // The statement itself in every damaged form, properly signed: the reader of its own must stay inside it.
        val inner = statement(challenge)
        for (i in inner.indices) { val bad = inner.clone(); bad[i] = 0xFF.toByte(); try { proves(text(certificate(child, middle, bad), good[1], good[2])) } catch (e: Throwable) { fail("byte $i: $e") } }
    }

    /** The parent phone on this device against a child key of the test: [proof] makes the field of the first signed record. */
    private fun pair(proof: (ByteArray) -> String?): JSONObject {
        GuardEngine.setRole(ctx, "parent"); GuardEngine.setPin(ctx, QrPairing.PASSWORD)
        val rooms = FakeRooms(); val link = ParentPairingLink(ctx, {}, rooms.opener); link.begin(); rooms.rooms[0].ready()
        val pair = key(); val text = textOf(pair); var asked = ByteArray(0); val private = Base64.getUrlEncoder().encodeToString(pair.private.encoded)
        val machine = ChildPairing({ asked = it; FamilySecurity.ChildSigningKey("test", text) }, {}, QrPairing.palette, { _, signed -> FamilySecurity.signBytes(signed, private) })
        rooms.rooms[0].deliver(machine.start(link.qrText!!, "Pixel 7", now)!!.hello); assertTrue(machine.onReply(rooms.rooms[0].records().single(), now))
        assertTrue(link.enterDigits((machine.state as ChildPairingState.ShowingDigits).digits)); assertTrue(link.accept())
        assertFalse("nothing is said before the first report", GuardEngine.childTrust(ctx) == GuardEngine.ChildTrust.VERIFIED)
        childPair = pair
        val id = UUID.randomUUID().toString(); val token = GuardEngine.getOrCreateFamilyToken(ctx)
        val record = JSONObject().put("type", "alert").put("event_id", id).put("capture_source", "app_or_visible_screen").put("reason", "pairing_verified").put("sender", "Pixel 7")
            .put("text", "x").put("ts_ms", System.currentTimeMillis()).put("time", "x").put("trusted_csv", "").put("child_self_handle", "").put(PhoneProof.FIELD, proof(asked))
        val frame = ChildRecords.wrapForParent(record.toString(), id, GuardEngine.relayPublicKey(ctx), text, { FamilySecurity.signBytes(it, private) })
        for (part in AlertFrames.split(frame)) assertEquals(RelayConsumption.CONSUMED, GuardEngine.processIncomingRelayLine(ctx, JSONObject().put("event", "message").put("id", UUID.randomUUID().toString())
            .put("message", GuardEngine.encryptPayload(token, part.toString())).toString(), "parent", null))
        assertEquals("the pairing completes either way", GuardEngine.ChildTrust.VERIFIED, GuardEngine.childTrust(ctx))
        return FamilyEvidence(ctx).use { it.messages(GuardEngine.getChannelTopic(ctx), EvidenceQuery(filter = "any"), limit = 60) }.single { it.optString("reason") == "pairing_verified" }
    }
    private var childPair = child
    private fun note(tap: Boolean = false): Boolean {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup(); idle()
        try {
            MainActivity::class.java.getDeclaredMethod("navigateTo", String::class.java).apply { isAccessible = true }.invoke(c.get(), "overview"); idle()
            val found = UiSupport.all(c.get().window.decorView).firstOrNull { it.tag == "child_phone_not_proven" } ?: return false
            assertTrue(UiSupport.all(found).filterIsInstance<android.widget.TextView>().any { it.text.contains("This phone could not prove that it is an unmodified phone") })
            if (tap) UiSupport.all(found).filterIsInstance<Button>().single().performClick(); idle(); return true
        } finally { c.pause().stop().destroy() }
    }
    @Test fun aProvenPhoneGetsNoNoteAndItsCertificatesAreNotKept() {
        val stored = pair { asked -> text(*chain(childPair, statement(asked))) }
        assertFalse(stored.has(PhoneProof.FIELD)); assertFalse(GuardEngine.childPhoneNotProven(ctx)); assertFalse(note())
    }
    @Test fun aNewPhoneDoesNotTakeOverThePrivateTimeOfTheEarlierOne() {
        prefs.edit().putLong("private_until_ms", System.currentTimeMillis() + 600_000L).commit(); pair { null }; assertEquals(0L, GuardEngine.childPrivateUntil(ctx))
    }
    @Test fun aPhoneWithoutAProofIsPairedAndTheParentIsTold() {
        pair { null }; assertTrue(GuardEngine.childPhoneNotProven(ctx)); assertTrue(note(tap = true)); assertFalse("read", note())
    }
    @Test fun aStatementForAnotherPairingOnlyLeadsToTheNote() {
        val stored = pair { text(*chain(childPair, statement(challenge))) }; assertFalse(stored.has(PhoneProof.FIELD)); assertTrue(GuardEngine.childPhoneNotProven(ctx))
    }
    @Test fun theChildPhoneSendsTheStatementOfItsOwnKeyInItsFirstSignedRecord() {
        val factory = java.security.cert.CertificateFactory.getInstance("X.509"); TestKeyStore.attestationRequests.clear()
        TestKeyStore.chainFor = { public -> chain(KeyPair(public, null), statement(TestKeyStore.attestationRequests.last()!!)).map { factory.generateCertificate(it.inputStream()) }.toTypedArray() }
        try {
            val done = QrPairing.pairChild(ctx); val asked = TestKeyStore.attestationRequests.single()!!; val token = GuardEngine.getOrCreateFamilyToken(ctx)
            val frames = FamilyEvidence(ctx).use { it.due(GuardEngine.getChannelTopic(ctx), Long.MAX_VALUE) }.map { GuardEngine.decryptPayload(token, it.wire)!! }.filter { it.optString("type") == "alert_fragment" }.sortedBy { it.getInt("part") }
            val whole = JSONObject(String(frames.flatMap { Base64.getDecoder().decode(it.getString("data")).toList() }.toByteArray())); val record = JSONObject(whole.getString("child_signed"))
            assertEquals("pairing_verified", record.getString("reason")); assertTrue(PhoneProof.proves(record.getString(PhoneProof.FIELD), asked, done.childKey, emptySet()))
        } finally { TestKeyStore.chainFor = null }
    }
    @Test fun theChildKeyIsMadeForThisPairingAndAPhoneThatCannotAttestStillGetsAKey() {
        TestKeyStore.attestationRequests.clear(); FamilySecurity.createChildSigningKey(ctx, challenge)
        assertArrayEquals(challenge, TestKeyStore.attestationRequests.single()); TestKeyStore.attestationRequests.clear(); TestKeyStore.failAttestation = true
        try { val made = FamilySecurity.createChildSigningKey(ctx, challenge); assertEquals(2, TestKeyStore.attestationRequests.size); assertNull(TestKeyStore.attestationRequests.last()); assertNull(FamilySecurity.childKeyProof(made.alias)) }
        finally { TestKeyStore.failAttestation = false }
    }
}
