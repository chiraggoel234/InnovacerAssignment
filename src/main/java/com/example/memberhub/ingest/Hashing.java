package com.example.memberhub.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Content hashes that do not depend on key order or whitespace in the source file. */
public final class Hashing {
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private Hashing() {}

    public static String canonicalJson(JsonNode node) {
        try {
            Object asJava = CANONICAL.treeToValue(node, Object.class);
            return CANONICAL.writeValueAsString(asJava instanceof Map<?, ?> m ? m : asJava);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unserialisable node", e);
        }
    }

    public static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hashNode(JsonNode node) {
        return sha256(canonicalJson(node));
    }
}
