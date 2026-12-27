package com.p2pscreen.core.protocol

import com.p2pscreen.core.protocol.Crypto.base64UrlDecode
import com.p2pscreen.core.protocol.Crypto.base64UrlEncode
import com.p2pscreen.core.protocol.Crypto.hexDecode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * 和宿主的参考实现 `src/shared/srp.js`（PROTOCOL.md 附录 A 指定的那一份）对照。
 *
 * [SrpReferenceCases] 里的输入和结果都由那份参考实现生成：两组是附录 A.5 的向量，其余是随机的和边界情况
 * （私钥最高字节是 0、位数是 260、a = 1 / b = 2）。这里用同样的输入从头算一遍，线路上出现的每个字段都要一样。
 */
class SrpReferenceInteropTest {
    @Test
    fun `every pairing the reference implementation produced is reproduced field by field`() {
        assertTrue(SrpReferenceCases.all.size >= 15)
        for (c in SrpReferenceCases.all) {
            val salt = base64UrlDecode(c.salt)!!
            val fpHost = hexDecode(c.fpHost)!!
            val fpPhone = hexDecode(c.fpPhone)!!
            val a = BigInteger(c.a, 16)
            val b = BigInteger(c.b, 16)

            // 手机：pair-start 的 a 字段
            val phone = Srp.begin(privateKey = a)
            assertEquals("${c.label}: a", c.aField, base64UrlEncode(phone.publicKey))

            // 手机收到参考实现给出的 b 字段：pair-confirm 的 m1，以及期待的 m2
            val hostPublic = base64UrlDecode(c.bField)!!
            val proofs = phone.confirm(c.password, salt, hostPublic, fpHost, fpPhone)
            assertEquals("${c.label}: m1", c.m1, base64UrlEncode(proofs.m1))
            assertEquals("${c.label}: m2", c.m2, base64UrlEncode(proofs.m2))

            // 宿主一侧（单元测试和本地回环宿主用）：同一个 b 字段，核对 m1 之后给出同一个 m2
            val host = Srp.hostBegin(Srp.HostSecret(salt, c.password), phone.publicKey, privateKey = b)!!
            assertEquals("${c.label}: b", c.bField, base64UrlEncode(host.publicKey))
            assertArrayEquals("${c.label}: m2 from the host side", base64UrlDecode(c.m2), host.verify(proofs.m1, fpHost, fpPhone))
        }
    }

    @Test
    fun `the fields as they travel on the wire decode back to the same values`() {
        for (c in SrpReferenceCases.all) {
            val method = if (Proto.PAIRING_CODE_PATTERN.matches(c.password)) PairMethod.CODE else PairMethod.TOKEN
            val start = InputEncoder.encode(PhoneMessage.PairStart(method, c.aField)).single()
            val confirm = InputEncoder.encode(PhoneMessage.PairConfirm(c.m1)).single()

            val startJson = Json.parseObject(start)
            assertEquals("${c.label}: type", "pair-start", startJson["type"])
            assertEquals("${c.label}: method", method.wireName, startJson["method"])
            assertEquals("${c.label}: no secret in pair-start", false, start.contains(c.password))
            assertEquals("${c.label}: no other fields", setOf("type", "method", "a"), startJson.keys)

            val confirmJson = Json.parseObject(confirm)
            assertEquals("pair-confirm", confirmJson["type"])
            assertEquals(setOf("type", "m1"), confirmJson.keys)

            val srpMessage = HostMessageDecoder.decode("""{"type":"pair-srp","method":"${method.wireName}","salt":"${c.salt}","b":"${c.bField}"}""")
            assertEquals(HostMessage.PairSrp(method.wireName, c.salt, c.bField), srpMessage)
            val paired = HostMessageDecoder.decode("""{"type":"paired","proto":2,"m2":"${c.m2}"}""") as HostMessage.Paired
            assertEquals(c.m2, paired.m2)
            assertEquals(Srp.decodeHash(c.m2)!!.size, Srp.HASH_BYTES)
        }
    }
}
