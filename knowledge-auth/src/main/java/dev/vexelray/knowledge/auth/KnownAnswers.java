package dev.vexelray.knowledge.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Known-answer checks of {@link Crypto} and {@link Scram} against published vectors (M6, A-10), as a crypto module's
 * self-test runs them at start:
 *
 * <ul>
 *   <li>SHA-256: FIPS 180-2's {@code "abc"} and the empty message;</li>
 *   <li>HMAC-SHA-256: RFC 4231's test cases 1 and 2;</li>
 *   <li>PBKDF2-HMAC-SHA-256: RFC 7914 §11's first vector;</li>
 *   <li>SCRAM-SHA-256: RFC 7677 §3's whole exchange, the client's proof and the server's signature, and a wrong proof
 *       refused;</li>
 *   <li>{@link SecureRandom}: two draws that differ.</li>
 * </ul>
 *
 * Run by the tests in the JVM, and by {@code main} as a native binary built with empty reachability config, which is
 * how W0 shows the JDK's crypto works under native-image without config. A server may run {@link #check} at start.
 */
public final class KnownAnswers {

    private KnownAnswers() {
    }

    /** RFC 7677 §3's exchange, user {@code user}, password {@code pencil}. */
    static final String CLIENT_FIRST_BARE = "n=user,r=rOprNGfwEbeRWgbNEkqO";
    static final String SERVER_FIRST =
            "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096";
    static final String CLIENT_FINAL_WITHOUT_PROOF = "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0";
    static final String PROOF = "dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=";
    static final String SERVER_SIGNATURE = "6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=";

    /** Runs every check, and answers the names of those that failed: empty when all pass. */
    public static List<String> check() {
        List<String> failed = new ArrayList<>();
        HexFormat hex = HexFormat.of();

        expect(failed, "SHA-256 of \"abc\"",
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                () -> hex.formatHex(Crypto.sha256(ascii("abc"))));
        expect(failed, "SHA-256 of the empty message",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                () -> hex.formatHex(Crypto.sha256(new byte[0])));

        byte[] key1 = new byte[20];
        Arrays.fill(key1, (byte) 0x0b);
        expect(failed, "HMAC-SHA-256, RFC 4231 case 1",
                "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
                () -> hex.formatHex(Crypto.hmacSha256(key1, ascii("Hi There"))));
        expect(failed, "HMAC-SHA-256, RFC 4231 case 2",
                "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
                () -> hex.formatHex(Crypto.hmacSha256(ascii("Jefe"), ascii("what do ya want for nothing?"))));

        expect(failed, "PBKDF2-HMAC-SHA-256, RFC 7914 §11",
                "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
                        + "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
                () -> hex.formatHex(Crypto.pbkdf2Sha256("passwd".toCharArray(), ascii("salt"), 1, 64)));

        String authMessage = Scram.authMessage(CLIENT_FIRST_BARE, SERVER_FIRST, CLIENT_FINAL_WITHOUT_PROOF);
        byte[] salt = Base64.getDecoder().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        byte[] salted = Scram.saltedPassword("pencil".toCharArray(), salt, 4096);
        byte[] clientKey = Scram.clientKey(salted);
        byte[] storedKey = Scram.storedKey(clientKey);
        byte[] serverKey = Scram.serverKey(salted);
        expect(failed, "SCRAM-SHA-256 client proof, RFC 7677",
                PROOF, () -> Base64.getEncoder().encodeToString(Scram.clientProof(clientKey, authMessage)));
        expect(failed, "SCRAM-SHA-256 server signature, RFC 7677",
                SERVER_SIGNATURE,
                () -> Base64.getEncoder().encodeToString(Scram.serverSignature(serverKey, authMessage)));
        byte[] proof = Base64.getDecoder().decode(PROOF);
        expect(failed, "SCRAM-SHA-256 proof verified, RFC 7677",
                "true", () -> String.valueOf(Scram.verify(storedKey, authMessage, proof)));
        byte[] wrong = proof.clone();
        wrong[0] ^= 1;
        expect(failed, "SCRAM-SHA-256 wrong proof refused",
                "false", () -> String.valueOf(Scram.verify(storedKey, authMessage, wrong)));

        expect(failed, "SecureRandom draws differ", "true", () -> {
            SecureRandom random = Crypto.secureRandom();
            byte[] a = new byte[Crypto.LENGTH];
            byte[] b = new byte[Crypto.LENGTH];
            random.nextBytes(a);
            random.nextBytes(b);
            return String.valueOf(!Arrays.equals(a, b));
        });
        return failed;
    }

    private interface Answer {
        String get();
    }

    private static void expect(List<String> failed, String name, String expected, Answer answer) {
        String got;
        try {
            got = answer.get();
        } catch (RuntimeException e) {
            got = e.toString();
        }
        if (!expected.equals(got)) {
            failed.add(name + ": expected " + expected + ", got " + got);
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** Prints each failure and exits 1, or prints {@code known answers: all pass} and exits 0. */
    public static void main(String[] args) {
        List<String> failed = check();
        if (failed.isEmpty()) {
            System.out.println("known answers: all pass");
            return;
        }
        failed.forEach(f -> System.out.println("FAILED " + f));
        System.exit(1);
    }
}
