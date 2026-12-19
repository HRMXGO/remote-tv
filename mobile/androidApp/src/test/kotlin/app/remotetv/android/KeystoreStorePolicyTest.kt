package app.remotetv.android

import android.security.keystore.KeyPermanentlyInvalidatedException
import app.remotetv.android.brain.KeystoreStore
import java.io.IOException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeystoreStorePolicyTest {
    @Test fun permanentDecryptFailuresAllowCleanup() {
        assertTrue(KeystoreStore.isPermanentDecryptFailure(AEADBadTagException("tag mismatch")))
        assertTrue(KeystoreStore.isPermanentDecryptFailure(BadPaddingException("bad pad")))
        assertTrue(KeystoreStore.isPermanentDecryptFailure(KeyPermanentlyInvalidatedException()))
        assertTrue(KeystoreStore.isPermanentDecryptFailure(InvalidKeyException("invalid")))
        assertTrue(KeystoreStore.isPermanentDecryptFailure(IllegalArgumentException("bad base64")))
    }

    @Test fun transientKeystoreFailuresPreserveEncryptedValues() {
        assertFalse(KeystoreStore.isPermanentDecryptFailure(ProviderException("keystore2 busy")))
        assertFalse(KeystoreStore.isPermanentDecryptFailure(KeyStoreException("daemon restarting")))
        assertFalse(KeystoreStore.isPermanentDecryptFailure(UnrecoverableKeyException("locked")))
        assertFalse(KeystoreStore.isPermanentDecryptFailure(IOException("transient io")))
        assertFalse(KeystoreStore.isPermanentDecryptFailure(IllegalStateException("unexpected")))
    }
}
