#import <Foundation/Foundation.h>
#import <Security/Security.h>

// Prefer a Secure Enclave key. Unsigned CLI builds can lack the entitlement
// for the data-protection keychain. Fall back to the user's login keychain
// only during initial creation. A lookup failure must never rotate a key.
SecKeyRef axiomKey(const char *tag, int create, unsigned char *publicBytes) {
    @autoreleasepool {
        NSData *label = [NSData dataWithBytes:tag length:strlen(tag)];
        SecKeyRef key = NULL;
        for (int enclave = 1; enclave >= 0 && !key; --enclave) {
            if (create) {
                NSMutableDictionary *priv = [@{
                    (id)kSecAttrApplicationTag: label,
                    (id)kSecAttrIsPermanent: @YES,
                    (id)kSecAttrLabel: @"AxiomCap PC"
                } mutableCopy];
                NSMutableDictionary *attrs = [@{
                    (id)kSecAttrKeyType: (id)kSecAttrKeyTypeECSECPrimeRandom,
                    (id)kSecAttrKeySizeInBits: @256,
                    (id)kSecPrivateKeyAttrs: priv
                } mutableCopy];
                if (enclave) {
                    attrs[(id)kSecAttrTokenID] = (id)kSecAttrTokenIDSecureEnclave;
                    attrs[(id)kSecUseDataProtectionKeychain] = @YES;
                    SecAccessControlRef access = SecAccessControlCreateWithFlags(NULL,
                        kSecAttrAccessibleWhenUnlockedThisDeviceOnly, kSecAccessControlPrivateKeyUsage, NULL);
                    if (!access) continue;
                    priv[(id)kSecAttrAccessControl] = CFBridgingRelease(access);
                } else {
                    priv[(id)kSecAttrIsExtractable] = @NO;
                }
                key = SecKeyCreateRandomKey((__bridge CFDictionaryRef)attrs, NULL);
            } else {
                NSMutableDictionary *query = [@{
                    (id)kSecClass: (id)kSecClassKey,
                    (id)kSecAttrKeyClass: (id)kSecAttrKeyClassPrivate,
                    (id)kSecAttrKeyType: (id)kSecAttrKeyTypeECSECPrimeRandom,
                    (id)kSecAttrApplicationTag: label,
                    (id)kSecReturnRef: @YES
                } mutableCopy];
                if (enclave) query[(id)kSecUseDataProtectionKeychain] = @YES;
                CFTypeRef result = NULL;
                if (SecItemCopyMatching((__bridge CFDictionaryRef)query, &result) == errSecSuccess) {
                    key = (SecKeyRef)result;
                }
            }
        }
        if (!key) return NULL;
        SecKeyRef pub = SecKeyCopyPublicKey(key);
        NSData *data = pub ? CFBridgingRelease(SecKeyCopyExternalRepresentation(pub, NULL)) : nil;
        if (pub) CFRelease(pub);
        if (data.length != 65) { CFRelease(key); return NULL; }
        memcpy(publicBytes, data.bytes, 65);
        return key;
    }
}

int axiomSign(SecKeyRef key, const unsigned char *digest, unsigned char *out) {
    @autoreleasepool {
        NSData *data = [NSData dataWithBytes:digest length:32];
        NSData *signature = CFBridgingRelease(SecKeyCreateSignature(key,
            kSecKeyAlgorithmECDSASignatureDigestX962SHA256, (__bridge CFDataRef)data, NULL));
        if (signature.length < 1 || signature.length > 72) return 0;
        memcpy(out, signature.bytes, signature.length);
        return (int)signature.length;
    }
}
