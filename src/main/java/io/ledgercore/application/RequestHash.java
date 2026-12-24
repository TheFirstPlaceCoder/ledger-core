package io.ledgercore.application;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Hashes typed, canonical request values independently of their JSON serialization */
final class RequestHash {
	private RequestHash() { }

	static byte[] of(Object... fields) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			for (Object field : fields) {
				byte[] bytes = field.toString().getBytes(StandardCharsets.UTF_8);
				digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
				digest.update(bytes);
			}
			return digest.digest();
		} catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 unavailable", exception);
		}
	}
}
