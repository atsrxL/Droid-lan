package net.droidlan;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

// JVM fixture only. DeviceKey in the APK always uses AndroidKeyStore.
final class DeviceKey {
    static SecretKey key;
    static SecretKey aes() throws Exception {
        if(key==null)key=KeyGenerator.getInstance("AES").generateKey();
        return key;
    }
}
