package world.willfrog.alphafrogmicro.frontend.util;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordResetTokensTest {

    @Test
    void generatedTokenIs43UrlSafeCharsDecodingTo32Bytes() {
        String token = PasswordResetTokens.generateToken();

        assertEquals(43, token.length());
        assertTrue(token.matches("[A-Za-z0-9_-]+"), "unexpected characters in token: " + token);
        assertFalse(token.contains("="));
        assertEquals(32, Base64.getUrlDecoder().decode(token).length);
    }

    @Test
    void consecutiveTokensDiffer() {
        assertNotEquals(PasswordResetTokens.generateToken(), PasswordResetTokens.generateToken());
    }

    @Test
    void sha256HexMatchesKnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                PasswordResetTokens.sha256Hex("abc"));
    }

    @Test
    void maskEmailKeepsFirstLocalCharAndDomain() {
        assertEquals("a***@example.com", PasswordResetTokens.maskEmail("alice@example.com"));
    }

    @Test
    void maskEmailReturnsStarsForNullOrMalformedInput() {
        assertEquals("***", PasswordResetTokens.maskEmail(null));
        assertEquals("***", PasswordResetTokens.maskEmail("alice"));
        assertEquals("***", PasswordResetTokens.maskEmail("@example.com"));
        assertEquals("***", PasswordResetTokens.maskEmail("alice@"));
    }

    @Test
    void maskUsernameKeepsFirstAndLastChar() {
        assertEquals("a***e", PasswordResetTokens.maskUsername("alice"));
        assertEquals("a***c", PasswordResetTokens.maskUsername("abc"));
    }

    @Test
    void maskUsernameReturnsStarsForShortOrNullInput() {
        assertEquals("***", PasswordResetTokens.maskUsername("ab"));
        assertEquals("***", PasswordResetTokens.maskUsername("a"));
        assertEquals("***", PasswordResetTokens.maskUsername(""));
        assertEquals("***", PasswordResetTokens.maskUsername(null));
    }
}
