package com.kce.kmrl.user.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

@Component
public class EmailOutboxCrypto {

    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final ObjectMapper objectMapper;
    private final SecretKeySpec key;
    private final SecureRandom secureRandom = new SecureRandom();

    public EmailOutboxCrypto(ObjectMapper objectMapper, @Value("${app.email-outbox.encryption-key}") String secret) {
        this.objectMapper = objectMapper;
        try {
            byte[] keyBytes = MessageDigest.getInstance("SHA-256")
                    .digest(secret.getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("Unable to initialize email outbox encryption.", e);
        }
    }

    public String encrypt(Map<String, String> payload) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            secureRandom.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            byte[] encrypted = cipher.doFinal(objectMapper.writeValueAsBytes(payload));
            return Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
        } catch (Exception e) {
            throw new IllegalStateException("Unable to encrypt email outbox payload.", e);
        }
    }

    public Map<String, String> decrypt(String value) {
        try {
            byte[] combined = Base64.getDecoder().decode(value);
            if (combined.length <= NONCE_LENGTH) {
                throw new IllegalArgumentException("Invalid encrypted payload.");
            }
            ByteBuffer buffer = ByteBuffer.wrap(combined);
            byte[] nonce = new byte[NONCE_LENGTH];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH_BITS, nonce));
            return objectMapper.readValue(cipher.doFinal(encrypted), new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Unable to decrypt email outbox payload.", e);
        }
    }
}
