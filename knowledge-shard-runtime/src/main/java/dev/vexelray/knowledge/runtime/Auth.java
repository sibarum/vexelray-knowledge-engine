package dev.vexelray.knowledge.runtime;

/**
 * The server's authentication settings (M6 plan §6.3).
 *
 * @param iterations the count a new password's verifier is made with, and an unknown name is answered with
 *                   ({@code knowledge.auth.iterations}, 600,000)
 * @param initFile   {@code knowledge.auth.init.file}: a file of two lines, a role's name and its password, from which
 *                   the first admin is made on a store with none (A-11); empty for none
 * @param consume    {@code knowledge.auth.init.consume}: delete the file once read, as {@code --init-admin} asks for
 * @param accept     {@code accept.clients.address}, where clients come from
 * @param plaintext  {@code knowledge.listen.plaintext}: whether to accept clients in clear beyond this machine (G1)
 */
public record Auth(int iterations, String initFile, boolean consume, String accept, boolean plaintext) {

    public Auth {
        if (iterations < dev.vexelray.knowledge.auth.Passwords.MIN_ITERATIONS) {
            throw new IllegalArgumentException("knowledge.auth.iterations is at least "
                    + dev.vexelray.knowledge.auth.Passwords.MIN_ITERATIONS + ", not " + iterations);
        }
    }
}
