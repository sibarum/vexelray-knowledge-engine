package dev.vexelray.knowledge.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The known answers in the JVM (M6, W0); {@code KnownAnswersNativeTest} runs them as a native binary. */
final class KnownAnswersTest {

    @Test
    void everyKnownAnswerPasses() {
        assertEquals(List.of(), KnownAnswers.check());
    }

    @Test
    void aProofForAnotherExchangeIsRefused() {
        byte[] salt = Base64.getDecoder().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        byte[] clientKey = Scram.clientKey(Scram.saltedPassword("pencil".toCharArray(), salt, 4096));
        byte[] storedKey = Scram.storedKey(clientKey);
        String one = Scram.authMessage(KnownAnswers.CLIENT_FIRST_BARE, KnownAnswers.SERVER_FIRST,
                KnownAnswers.CLIENT_FINAL_WITHOUT_PROOF);
        String replayed = one.replace("%hvYD", "%hvYE");
        byte[] proof = Scram.clientProof(clientKey, one);
        assertTrue(Scram.verify(storedKey, one, proof));
        assertFalse(Scram.verify(storedKey, replayed, proof), "a proof made for one server nonce passes another");
    }

    @Test
    void aWrongPasswordIsRefused() {
        byte[] salt = Base64.getDecoder().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        String message = Scram.authMessage(KnownAnswers.CLIENT_FIRST_BARE, KnownAnswers.SERVER_FIRST,
                KnownAnswers.CLIENT_FINAL_WITHOUT_PROOF);
        byte[] stored = Scram.storedKey(Scram.clientKey(Scram.saltedPassword("pencil".toCharArray(), salt, 4096)));
        byte[] guess = Scram.clientProof(Scram.clientKey(Scram.saltedPassword("pencil!".toCharArray(), salt, 4096)),
                message);
        assertFalse(Scram.verify(stored, message, guess));
        assertFalse(Scram.verify(stored, message, new byte[5]), "a proof of the wrong length passes");
    }

    @Test
    void xorRefusesUnequalLengths() {
        assertThrows(IllegalArgumentException.class, () -> Crypto.xor(new byte[2], new byte[3]));
    }
}
