package app.tsukumo.live.core

import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.Key
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.spec.SecretKeySpec

class TokenCipherIvProviderTest {
    private enum class IvMode { NULL, SHORT }

    private object Mode {
        @Volatile
        var current: IvMode = IvMode.NULL
    }

    private class FakeProvider : Provider("FakeGcmIv", 1.0, "fake provider for IV tests") {
        override fun getService(type: String, algorithm: String): Service? {
            if (type != "Cipher" || algorithm != "AES/GCM/NoPadding") return null
            return object : Service(
                this,
                type,
                algorithm,
                FakeCipherSpi::class.java.name,
                emptyList(),
                emptyMap(),
            ) {
                override fun newInstance(constructorParameter: Any?): Any = FakeCipherSpi()
            }
        }
    }

    private class FakeCipherSpi : CipherSpi() {
        private val delegate = Cipher.getInstance("AES/GCM/NoPadding", "SunJCE")

        override fun engineSetMode(mode: String) {}
        override fun engineSetPadding(padding: String) {}
        override fun engineGetBlockSize(): Int = delegate.blockSize
        override fun engineGetOutputSize(inputLen: Int): Int = delegate.getOutputSize(inputLen)
        override fun engineGetIV(): ByteArray? = when (Mode.current) {
            IvMode.NULL -> null
            IvMode.SHORT -> ByteArray(5)
        }
        override fun engineGetParameters(): AlgorithmParameters? = delegate.parameters
        override fun engineInit(opmode: Int, key: Key?, params: AlgorithmParameterSpec?, random: SecureRandom?) {
            delegate.init(opmode, key, params, random)
        }
        override fun engineInit(opmode: Int, key: Key?, params: AlgorithmParameters?, random: SecureRandom?) {
            delegate.init(opmode, key, params, random)
        }
        override fun engineInit(opmode: Int, key: Key?, random: SecureRandom?) {
            delegate.init(opmode, key, random)
        }
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int): ByteArray =
            delegate.update(input, offset, len)
        override fun engineUpdate(input: ByteArray, offset: Int, len: Int, output: ByteArray, outputOffset: Int): Int =
            delegate.update(input, offset, len, output, outputOffset)
        override fun engineDoFinal(input: ByteArray, offset: Int, len: Int): ByteArray =
            delegate.doFinal(input, offset, len)
        override fun engineDoFinal(input: ByteArray, offset: Int, len: Int, output: ByteArray, outputOffset: Int): Int =
            delegate.doFinal(input, offset, len, output, outputOffset)
    }

    @Test
    fun `a missing or short cipher iv is rejected`() {
        val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 3 }, "AES"))
        val provider = FakeProvider()
        Security.insertProviderAt(provider, 1)
        try {
            Mode.current = IvMode.NULL
            assertThrows(GeneralSecurityException::class.java) { cipher.encrypt("x".toByteArray()) }
            Mode.current = IvMode.SHORT
            assertThrows(GeneralSecurityException::class.java) { cipher.encrypt("x".toByteArray()) }
        } finally {
            Security.removeProvider(provider.name)
        }
    }
}
