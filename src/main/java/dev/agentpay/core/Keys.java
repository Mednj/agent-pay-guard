package dev.agentpay.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Key pairs, created on first use and kept in the data folder. EC means P-256. */
public final class Keys {
    private Keys() {}

    public static KeyPair generate() {
        return generate("EC");
    }

    public static KeyPair generate(String algorithm) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            if (algorithm.equals("EC")) {
                generator.initialize(new ECGenParameterSpec("secp256r1"));
            }
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static KeyPair loadOrCreate(Path file, String algorithm) throws IOException {
        if (!Files.exists(file)) {
            KeyPair pair = generate(algorithm);
            writeSecret(file, encode(pair.getPrivate().getEncoded()) + "\n" + encode(pair.getPublic().getEncoded()));
            return pair;
        }
        String[] lines = Files.readString(file).strip().split("\\R");
        try {
            KeyFactory factory = KeyFactory.getInstance(algorithm);
            return new KeyPair(
                    factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(lines[1]))),
                    factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines[0]))));
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("Unreadable key file: " + file, e);
        }
    }

    /** Creates the file readable by its owner only, where the file system supports it (not on Windows). */
    private static void writeSecret(Path file, String secret) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(file, secret);
    }

    private static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
